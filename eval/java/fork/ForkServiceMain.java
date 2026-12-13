package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.HarnessService;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.FaultHook;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 从评测专用命令装配共享 Harness，并在安全边界确认退出。 */
public final class ForkServiceMain {

    /** 建立一个检查点允许的最长排空时间。 */
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(120);

    /** 已有维护轮结束后最多主动追赶两轮。 */
    private static final int MAX_CATCH_UP_ROUNDS = 2;

    /** 只提供命令行入口。 */
    private ForkServiceMain() {
    }

    /**
     * 提供只展开设置的准备入口和受标准输入控制的独立服务入口。
     *
     * @param args 操作、模板、试次目录、源仓库、工作区、镜像、真实模型许可、分支声明
     * @throws IOException 设置、状态或命令回执无法读取和保存，或服务退出未确认
     * @throws InterruptedException 等待服务工作退出时被中断
     * @throws SQLException 试次库的维护边界或持久状态无法读取
     * @throws IllegalArgumentException 命令参数或评测声明不合法
     */
    public static void main(String[] args) throws IOException, InterruptedException, SQLException {
        if (args.length != 8 || !Set.of("prepare", "serve").contains(args[0])
                || !Set.of("true", "false").contains(args[6])) {
            throw new IllegalArgumentException("用法: ForkServiceMain <prepare|serve> <template> <scratch> "
                    + "<repository> <workspace> <image> <allow-real-model> <branch.json>");
        }
        Path scratch = Path.of(args[2]).toAbsolutePath().normalize();
        Path worktree = Path.of(args[4]).toRealPath();
        if (scratch.startsWith(worktree)) {
            throw new IllegalArgumentException("评测控制文件不得保存到工作区");
        }
        Files.createDirectories(scratch);
        if (!scratch.equals(scratch.toRealPath())) {
            throw new IllegalArgumentException("试次目录必须使用真实路径");
        }
        ForkServicePlan plan = ForkServicePlan.read(Path.of(args[7]));
        Settings settings = plan.settings(Path.of(args[1]), scratch, Path.of(args[3]), Path.of(args[4]),
                args[5], Boolean.parseBoolean(args[6]));
        plan.writeEffective(scratch, settings);
        if (args[0].equals("serve")) {
            serve(scratch, plan, settings);
        }
    }

    /**
     * 在派生库的活动状态和版本范围通过预检后启动服务。
     *
     * @param scratch 试次目录及控制文件位置
     * @param plan 选定的分支组件
     * @param settings 已展开服务配置
     * @throws IOException 启动、关闭或回执发布失败
     * @throws InterruptedException 等待排空被中断
     * @throws SQLException 当前快照的持久状态无法查询
     */
    private static void serve(Path scratch, ForkServicePlan plan, Settings settings)
            throws IOException, InterruptedException, SQLException {
        Path database = settings.databaseFile();
        Path restored = scratch.resolve("restore.json");
        if (Files.isRegularFile(database) != Files.isRegularFile(restored)) {
            throw new IOException("试次 SQLite 与派生回执必须同时存在");
        }
        ForkServiceAudit.Snapshot derived = null;
        if (Files.isRegularFile(database)) {
            derived = ForkServiceAudit.inspect(database);
            verifyStable(derived);
            var restore = ForkServicePlan.JSON.readTree(restored.toFile());
            String source = restore.path("sourceDatabaseId").asText("");
            if (source.isBlank() || source.equals(derived.databaseId())
                    || !restore.path("databaseId").asText("").equals(derived.databaseId())
                    || !settings.workspaces().containsKey(Path.of(restore.path("workspace").asText("")))
                    || !derived.versions().containsKey(restore.path("taskId").asText(""))) {
                throw new IOException("派生回执中的新数据库、Workspace 或 Task 身份不符");
            }
        }
        if (plan.version().equals("FIXED") && (derived == null || derived.versions().size() != 1)) {
            throw new IOException("固定 Task 版本视图需要一个 Task 的已封存派生库");
        }
        Map<String, Long> ceilings = derived == null ? Map.of() : derived.versions();
        String namespace = derived == null ? UUID.randomUUID().toString() : derived.databaseId();
        Path workspace = settings.workspaces().keySet().iterator().next();
        ForkServicePolicies policies = new ForkServicePolicies(plan, ceilings, namespace, workspace);
        HarnessService service = new HarnessService(FaultHook.NONE, policies.components());
        Thread shutdown = new Thread(() -> closeOnSignal(service), "fork-service-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try (service) {
            var address = service.start(settings, ForkStateMain.sandbox(scratch));
            System.out.println("JADECODEII_SERVICE_URL=" + address);
            System.out.flush();
            BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String instruction = input.readLine();
            if (!"SEAL".equals(instruction) && !"STOP".equals(instruction)) {
                throw new IOException("试次控制命令必须为 SEAL 或 STOP");
            }
            drain(service, database, scratch.resolve("drain.json"), "SEAL".equals(instruction));
        } finally {
            Runtime.getRuntime().removeShutdownHook(shutdown);
            policies.write(scratch.resolve("policy.json"));
        }
    }

    /**
     * 进程收到结束信号时释放共享服务的状态锁与执行资源。
     *
     * @param service 持有本次试次资源的服务
     */
    private static void closeOnSignal(HarnessService service) {
        try {
            service.close();
        } catch (IOException failure) {
            System.getLogger(ForkServiceMain.class.getName()).log(System.Logger.Level.ERROR,
                    "关闭试次服务失败", failure);
        }
    }

    /**
     * 关闭输入，等已有后台轮退出后关停服务并复核停机库。仅在封存检查点时主动补齐遗漏的材料。
     *
     * @param service 在本试次运行的 Harness
     * @param database 服务持有的 SQLite 文件
     * @param output 排空结果回执
     * @param checkpoint 是否要求全部材料已发布、可以据此派生新试次
     * @throws IOException 停止、排空、关闭或回执发布失败
     * @throws InterruptedException 排空等待被中断
     * @throws SQLException 无法读取 SQLite 现场
     */
    private static void drain(HarnessService service, Path database, Path output, boolean checkpoint)
            throws IOException, InterruptedException, SQLException {
        long started = System.nanoTime();
        int rounds = 0;
        ForkServiceAudit.Snapshot state = null;
        ObjectNode receipt = ForkServicePlan.JSON.createObjectNode();
        try {
            state = ForkServiceAudit.inspect(database);
            long before = state.modelAttempts();
            receipt.put("modelAttemptsBefore", before);
            service.stopWork(remaining(started));
            // Curator 的进程内工具也写入尝试表。等待已有轮次退出再检查全库的在途写入。
            if (!service.settleMaintenance(List.of(), remaining(started))) {
                throw new IOException("已有 Task 维护轮未退出");
            }
            state = ForkServiceAudit.inspect(database);
            if (!state.execution().isEmpty()) {
                throw new IOException("Run 边界仍有未完成工作: " + state.execution());
            }
            while (checkpoint && !state.pendingTasks().isEmpty() && rounds < MAX_CATCH_UP_ROUNDS) {
                rounds++;
                if (!service.settleMaintenance(state.pendingTasks(), remaining(started))) {
                    throw new IOException("Task 主动追赶时超时");
                }
                state = ForkServiceAudit.inspect(database);
            }
            if (checkpoint) {
                verifyStable(state);
            }
            remaining(started);
            service.close();
            var closed = ForkServiceAudit.inspect(database);
            if (!state.equals(closed)) {
                throw new IOException("停止服务后执行或维护状态发生变化");
            }
            state = closed;
            receipt.set("modelUsage", ForkServicePlan.JSON.valueToTree(ForkServiceAudit.usage(database, before)));
            remaining(started);
            receipt.put("status", checkpoint ? "COMPLETE" : "SETTLED");
        } catch (IOException | InterruptedException | SQLException | RuntimeException failure) {
            receipt.put("status", "FAILED").put("error", failure.getMessage());
            throw failure;
        } finally {
            receipt.put("rounds", rounds).put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (state != null) {
                receipt.put("modelAttemptsAfter", state.modelAttempts());
                receipt.set("sessions", ForkServicePlan.JSON.valueToTree(state.sessions()));
                receipt.set("versions", ForkServicePlan.JSON.valueToTree(state.versions()));
                receipt.set("pendingTasks", ForkServicePlan.JSON.valueToTree(state.pendingTasks()));
                receipt.set("blockedExecution", ForkServicePlan.JSON.valueToTree(state.execution()));
            }
            ForkServicePlan.write(output, receipt);
        }
    }

    /**
     * 核对数据库没有可由启动逻辑恢复的执行及后台任务。
     *
     * @param state 当前数据库的完整边界观察
     * @throws IOException 存在未终结工作、未登记或未覆盖材料、未确认的模型调用
     */
    private static void verifyStable(ForkServiceAudit.Snapshot state) throws IOException {
        if (!state.execution().isEmpty() || !state.pendingTasks().isEmpty() || state.unfinishedModelAttempts() != 0) {
            throw new IOException("试次库尚未排空: " + state.execution() + ", Task " + state.pendingTasks()
                    + ", 未确认模型尝试 " + state.unfinishedModelAttempts());
        }
    }

    /**
     * 使用单调时钟计算共享排空时限的余量。
     *
     * @param started 收到封存命令时的单调时钟
     * @return 此步骤剩余的等待时间
     * @throws IOException 总排空时限已到
     */
    private static Duration remaining(long started) throws IOException {
        long nanos = DRAIN_TIMEOUT.toNanos() - (System.nanoTime() - started);
        if (nanos <= 0) {
            throw new IOException("试次排空超过总时限");
        }
        return Duration.ofNanos(nanos);
    }
}
