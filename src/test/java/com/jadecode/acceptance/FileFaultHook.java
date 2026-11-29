package com.jadecode.acceptance;

import com.jadecode.harness.FaultHook;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * 通过临时目录中的登记文件接收一次性故障，并在命中断点及可选的业务 ID 时写入回执后强制退出进程。
 * 业务线程在返回前完成回执落盘；父测试据此区分命中断点、普通异常退出和未触发超时。
 */
public final class FileFaultHook implements FaultHook {

    /** 验收进程命中断点后使用的约定退出码。 */
    public static final int EXIT_CODE = 86;

    /** 父测试登记待命中断点的文件名。 */
    public static final String ARMED_FILE = "armed";

    /** 子进程命中断点后写出的回执文件名。 */
    public static final String HIT_FILE = "hit";

    /** 故障登记目录。 */
    private final Path directory;

    /** 命中文件的独占监视器，避免多个执行线程同时触发。 */
    private final Object monitor = new Object();

    /**
     * 创建文件故障处理器。
     *
     * @param directory 父测试与子进程共享的一次性故障目录
     */
    public FileFaultHook(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
    }

    /**
     * 在业务线程越过边界前读取登记并命中断点。
     *
     * @param point 实际到达的边界
     * @param subjectId 该边界对应的持久业务 ID
     */
    @Override
    public void reached(CrashPoint point, String subjectId) {
        synchronized (monitor) {
            Path hit = directory.resolve(HIT_FILE);
            if (Files.exists(hit)) {
                return;
            }
            Path armed = directory.resolve(ARMED_FILE);
            if (!Files.isRegularFile(armed)) {
                return;
            }
            String[] registered;
            try {
                registered = Files.readString(armed, StandardCharsets.UTF_8).strip().split("\\R", -1);
            } catch (IOException unreadable) {
                return;
            }
            if (!point.name().equals(registered[0]) || registered.length > 2
                    || (registered.length == 2 && !subjectId.equals(registered[1]))) {
                return;
            }
            writeHit(point, subjectId, hit);
            Runtime.getRuntime().halt(EXIT_CODE);
        }
    }

    /**
     * 原子写出命中回执并强制落盘。
     *
     * @param point 命中的边界
     * @param subjectId 持久业务 ID
     * @param target 回执文件
     */
    private void writeHit(CrashPoint point, String subjectId, Path target) {
        String text = point.name() + "\n" + subjectId + "\n" + ProcessHandle.current().pid() + "\n";
        Path temporary = directory.resolve(HIT_FILE + ".tmp-" + ProcessHandle.current().pid());
        try {
            Files.createDirectories(directory);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            // 回执无法落盘时仍必须退出，父测试会用退出码和日志给出诊断
            Runtime.getRuntime().halt(EXIT_CODE);
        }
    }
}
