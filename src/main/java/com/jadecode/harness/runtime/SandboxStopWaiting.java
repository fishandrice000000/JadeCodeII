package com.jadecode.harness.runtime;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import java.util.Optional;

/** 为 Run 记录和清除 Sandbox 停止等待原因。 */
final class SandboxStopWaiting {

    /** 识别因 Sandbox 停止未确认而产生的等待原因。 */
    private static final String REASON_PREFIX = "等待 Sandbox 停止确认";

    /** 等待原因通过静态方法读写。 */
    private SandboxStopWaiting() {
    }

    /**
     * 保存停止未确认的等待原因，包含容器名和具体问题。
     *
     * @param store 保存 Run 等待原因的执行存储
     * @param runId 等待停止确认的 Run ID
     * @param containerName 无法确认停止的容器名
     * @param detail 最后一次尝试的原因
     */
    static void record(ExecutionStore store, String runId, String containerName, String detail) {
        store.recordWaitingReason(runId, Optional.of(REASON_PREFIX + ": " + containerName + "（" + detail + "）"));
    }

    /**
     * 清除该 Run 的 Sandbox 停止等待原因，保留其他原因。
     *
     * @param store 保存 Run 等待原因的执行存储
     * @param runId 待清除停止等待原因的 Run ID
     */
    static void clear(ExecutionStore store, String runId) {
        store.findRun(runId).map(RunProgress::run).flatMap(Run::reason)
                .filter(reason -> reason.startsWith(REASON_PREFIX))
                .ifPresent(ignored -> store.recordWaitingReason(runId, Optional.empty()));
    }
}
