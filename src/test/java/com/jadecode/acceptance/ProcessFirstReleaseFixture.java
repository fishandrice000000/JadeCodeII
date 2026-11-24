package com.jadecode.acceptance;

import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.harness.FaultHook.CrashPoint;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 以独立 Java 进程运行正式服务，并用共享临时目录登记一次性故障。
 * 子进程命中断点后同步写出断点、业务 ID、PID 和约定退出码；父测试在重启前读取并核对现场。
 */
public final class ProcessFirstReleaseFixture implements FirstReleaseFixture {

    /** 等待服务地址文件出现的上限。 */
    private static final Duration START_TIMEOUT = Duration.ofSeconds(90);

    /** 关闭进程时等待正常退出的上限。 */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(30);

    /** 当前服务进程。 */
    private Process process;

    /** 本次验收使用的设置。 */
    private Settings settings;

    /** 共享故障目录。 */
    private Path faultDirectory;

    /** 本次启动的日志文件。 */
    private Path logFile;

    /** 启动序号，用于保留每次进程的日志。 */
    private int generation;

    /**
     * 启动一个独立服务进程。重启沿用同一状态目录、脚本和 Workspace。
     *
     * @param settings 独立服务进程使用的设置
     * @return 实际监听地址
     * @throws IOException 启动进程失败或服务未就绪
     * @throws InterruptedException 等待就绪期间线程被中断
     */
    @Override
    public synchronized URI start(Settings settings) throws IOException, InterruptedException {
        Objects.requireNonNull(settings, "settings");
        if (process != null && process.isAlive()) {
            throw new IllegalStateException("之前的验收服务仍在运行");
        }
        this.settings = settings;
        Files.createDirectories(settings.stateDirectory());
        faultDirectory = settings.stateDirectory().resolve(".acceptance-faults");
        Files.createDirectories(faultDirectory);
        clearFaultFiles();
        generation++;
        Path config = faultDirectory.resolve("settings-" + generation + ".json");
        Path ready = faultDirectory.resolve("ready-" + generation);
        logFile = faultDirectory.resolve("service-" + generation + ".log");
        LocalServiceConfig.write(config, settings);
        ProcessBuilder builder = new ProcessBuilder(javaCommand(), "-cp", classPath(),
                AcceptanceServiceMain.class.getName(), config.toString(), faultDirectory.toString(),
                ready.toString());
        builder.redirectErrorStream(true);
        builder.redirectOutput(logFile.toFile());
        process = builder.start();
        long deadline = System.nanoTime() + START_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(ready)) {
                String text = Files.readString(ready, StandardCharsets.UTF_8).strip();
                if (!text.isEmpty()) {
                    return URI.create(text);
                }
            }
            if (!process.isAlive()) {
                throw new IOException("服务在就绪前退出，退出码 " + process.exitValue() + "；日志:\n"
                        + logTail());
            }
            Thread.sleep(50);
        }
        throw new IOException("等待服务就绪超时；日志:\n" + logTail());
    }

    /**
     * 登记一次性故障。已有未触发登记时拒绝覆盖。
     *
     * @param point 要命中的边界
     * @throws IOException 无法写入登记文件
     */
    @Override
    public synchronized void armCrash(CrashPoint point) throws IOException {
        Objects.requireNonNull(point, "point");
        if (process == null || !process.isAlive()) {
            throw new IllegalStateException("没有运行中的验收服务");
        }
        if (Files.exists(faultDirectory.resolve(FileFaultHook.ARMED_FILE))
                || Files.exists(faultDirectory.resolve(FileFaultHook.HIT_FILE))) {
            throw new IllegalStateException("已有尚未触发的故障登记");
        }
        Path armed = faultDirectory.resolve(FileFaultHook.ARMED_FILE);
        Path temporary = faultDirectory.resolve(FileFaultHook.ARMED_FILE + ".tmp");
        Files.writeString(temporary, point.name() + "\n", StandardCharsets.UTF_8);
        Files.move(temporary, armed, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * 等待已登记故障触发并确认原进程退出。
     *
     * @param timeout 等待上限
     * @return 已核对的断点回执
     * @throws IOException 进程未按约定方式退出
     * @throws TimeoutException 超过等待上限
     * @throws InterruptedException 等待期间线程被中断
     */
    @Override
    public synchronized CrashHit awaitCrash(Duration timeout) throws IOException, TimeoutException,
            InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        if (process == null) {
            throw new IllegalStateException("尚未启动验收服务");
        }
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            throw new TimeoutException("等待故障触发超时；日志:\n" + logTail());
        }
        int exitCode = process.exitValue();
        Path hit = faultDirectory.resolve(FileFaultHook.HIT_FILE);
        if (!Files.isRegularFile(hit)) {
            throw new IOException("进程在未命中断点的情况下退出，退出码 " + exitCode + "；日志:\n" + logTail());
        }
        List<String> lines = Files.readAllLines(hit, StandardCharsets.UTF_8);
        if (lines.size() < 3) {
            throw new IOException("故障回执不完整: " + hit);
        }
        CrashPoint point;
        try {
            point = CrashPoint.valueOf(lines.get(0).strip());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("故障回执含未知断点: " + lines.get(0), invalid);
        }
        long pid;
        try {
            pid = Long.parseLong(lines.get(2).strip());
        } catch (NumberFormatException invalid) {
            throw new IOException("故障回执含无效 PID: " + lines.get(2), invalid);
        }
        if (pid != process.pid()) {
            throw new IOException("故障回执 PID 与当前进程不一致: " + pid + " != " + process.pid());
        }
        if (exitCode != FileFaultHook.EXIT_CODE) {
            throw new IOException("故障进程退出码不是约定值: " + exitCode + "，日志:\n" + logTail());
        }
        return new CrashHit(point, lines.get(1).strip(), pid, exitCode);
    }

    /**
     * 关闭验收进程并清理数据库登记对应的容器、代理和网络。清理失败不覆盖首个关闭异常。
     *
     * @throws IOException 关闭进程失败
     */
    @Override
    public synchronized void close() throws IOException {
        IOException failure = null;
        if (process != null && process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure = new IOException("等待验收进程退出时被中断", interrupted);
            }
        }
        process = null;
        if (settings != null) {
            cleanupDocker(settings);
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * 清除上一轮一次性故障文件。
     *
     * @throws IOException 无法删除旧文件
     */
    private void clearFaultFiles() throws IOException {
        Files.deleteIfExists(faultDirectory.resolve(FileFaultHook.ARMED_FILE));
        Files.deleteIfExists(faultDirectory.resolve(FileFaultHook.HIT_FILE));
        Files.deleteIfExists(faultDirectory.resolve(FileFaultHook.HIT_FILE + ".tmp"));
    }

    /**
     * 读取当前子进程日志尾部，供失败报告定位启动或恢复错误。
     *
     * @return 最多四千字符的日志尾部
     */
    private String logTail() {
        if (logFile == null || !Files.isRegularFile(logFile)) {
            return "（无日志）";
        }
        try {
            String text = Files.readString(logFile, StandardCharsets.UTF_8);
            return text.length() <= 4000 ? text : text.substring(text.length() - 4000);
        } catch (IOException unreadable) {
            return "（日志无法读取: " + unreadable.getMessage() + "）";
        }
    }

    /**
     * 按数据库登记的容器名清理本用例资源。
     *
     * @param settings 本次验收设置
     */
    private static void cleanupDocker(Settings settings) {
        Path database = settings.databaseFile();
        if (!Files.isRegularFile(database)) {
            return;
        }
        List<String> containers = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT container_name FROM sandbox_registrations")) {
            while (rows.next()) {
                containers.add(rows.getString(1));
            }
        } catch (Exception unreadable) {
            return;
        }
        for (String container : containers) {
            command("docker", "rm", "-f", container);
            command("docker", "rm", "-f", container + "-proxy");
            command("docker", "network", "rm", container + "-net");
            command("docker", "network", "rm", container + "-egress");
        }
    }

    /**
     * 执行清理命令并忽略失败，资源可能已经被服务正常清理。
     *
     * @param command 命令及参数
     */
    private static void command(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.waitFor(30, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException ignored) {
            if (ignored instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 返回当前 JVM 的 Java 可执行文件。
     *
     * @return Java 命令路径
     */
    private static String javaCommand() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /**
     * 返回子进程使用的完整测试类路径。
     * Maven Surefire 会提供覆盖测试依赖的属性；直接运行测试时从构建目录补齐。
     *
     * @return 类路径
     * @throws IOException 无法读取构建类路径文件
     */
    private static String classPath() throws IOException {
        String configured = System.getProperty("surefire.test.class.path");
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty("java.class.path");
        }
        StringBuilder path = new StringBuilder();
        appendPath(path, Path.of("target/classes").toAbsolutePath());
        appendPath(path, Path.of("target/test-classes").toAbsolutePath());
        if (configured != null && !configured.isBlank()) {
            if (path.length() > 0) {
                path.append(java.io.File.pathSeparator);
            }
            path.append(configured);
        }
        Path dependencies = Path.of("target/test-classpath.txt");
        if (Files.isRegularFile(dependencies)) {
            String text = Files.readString(dependencies, StandardCharsets.UTF_8).strip();
            if (!text.isEmpty()) {
                path.append(java.io.File.pathSeparator).append(text);
            }
        }
        return path.toString();
    }

    /**
     * 追加一个类路径条目。
     *
     * @param path 当前类路径
     * @param entry 条目
     */
    private static void appendPath(StringBuilder path, Path entry) {
        if (path.length() > 0) {
            path.append(java.io.File.pathSeparator);
        }
        path.append(entry);
    }
}
