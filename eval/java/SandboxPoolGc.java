package com.jadecode.eval;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.storage.ExecutorEnvironmentStore;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.tool.SessionSandbox;
import java.nio.file.Path;
import java.time.Duration;

/** 在独立实验状态库上触发闲置容器回收，输出回收循环的单调时钟耗时。 */
public final class SandboxPoolGc {
    /** 实验通过进程入口调用。 */
    private SandboxPoolGc() {
    }

    /**
     * 打开已完成所有工具调用的试次数据库，以零保留期执行生产回收逻辑。
     *
     * @param args 当前试次的数据库路径
     * @throws Exception 打开试次数据库、查询容器或回收失败
     */
    public static void main(String[] args) throws Exception {
        try (var database = SqliteDatabase.open(Path.of(args[0]))) {
            var collector = new SessionSandbox(new DockerSandbox(), new ExecutorEnvironmentStore(database),
                    Duration.ZERO, 0, FaultHook.NONE);
            long started = System.nanoTime();
            collector.collectIdle();
            System.out.println((System.nanoTime() - started) / 1_000_000.0);
        }
    }
}
