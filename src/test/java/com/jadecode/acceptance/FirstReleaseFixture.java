package com.jadecode.acceptance;

import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.FaultHook.CrashPoint;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * 为首版端到端验收控制独立的 Java 服务进程。使用固定模型脚本和实际的 HTTP、SQLite、Docker 与 Worker。
 * 验收通过 HTTP 驱动业务操作，并从真实持久记录、Sandbox 与 Workspace 核对恢复结果。
 */
public interface FirstReleaseFixture extends AutoCloseable {

    /**
     * 启动一个独立服务进程，等待 HTTP 入口可用后返回地址。
     * 崩溃后的下一次启动使用原数据库、脚本、Workspace 与测试 Sandbox 环境。
     *
     * @param settings 独立服务进程使用的 SQLite 文件、监听端口和固定脚本
     * @return 本次服务实际监听的 HTTP 地址
     * @throws IOException 启动进程失败，或服务未能进入可用状态
     * @throws InterruptedException 等待服务就绪期间线程被中断
     * @throws IllegalStateException 之前启动的测试服务仍在运行
     */
    URI start(Settings settings) throws IOException, InterruptedException;

    /**
     * 为当前服务进程登记一次故障。进程下次到达指定边界时，在越过边界之前被终止。
     * 测试先登记，再通过 HTTP 发起能到达该边界的操作。
     *
     * @param point 当前测试要命中的故障边界
     * @throws IOException 无法向测试进程登记故障
     * @throws IllegalStateException 没有运行中的测试进程，或已有尚未触发的故障
     */
    void armCrash(CrashPoint point) throws IOException;

    /**
     * 等待已登记的故障触发并确认原进程已经退出。返回前保留 SQLite、Workspace 和遗留 Sandbox 供新进程恢复。
     *
     * @param timeout 等待故障触发和进程退出的最长时间
     * @return 已核对断点和原进程退出状态的回执
     * @throws TimeoutException 到达时限仍未确认故障触发及进程退出
     * @throws IOException 进程在到达故障边界之前退出，或无法确认退出原因
     * @throws InterruptedException 等待期间线程被中断
     * @throws IllegalStateException 尚未为当前进程登记故障
     */
    CrashHit awaitCrash(Duration timeout) throws IOException, TimeoutException, InterruptedException;

    /**
     * 在验收完成后关闭测试持有的进程与 Sandbox 资源。
     *
     * @throws IOException 无法关闭测试持有的资源
     */
    @Override
    void close() throws IOException;

    /**
     * 记录验收子进程实际命中的边界和已确认的退出信息。
     *
     * @param point 与故障登记匹配的断点
     * @param subjectId 断点关联的持久业务 ID
     * @param pid 命中断点后退出的服务子进程 ID
     * @param exitCode 验收子进程的实际退出码
     */
    record CrashHit(CrashPoint point, String subjectId, long pid, int exitCode) {
    }
}
