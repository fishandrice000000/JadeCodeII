package com.jadecode.harness.fixture;

import com.jadecode.harness.verifier.VerificationCoordinator;

/**
 * 不启用验收的协调器替身。既有 Runtime 与 Loop 验收只关注非验收路径。
 */
public final class NoVerificationCoordinator implements VerificationCoordinator {

    /**
     * 创建不启用验收的协调器。
     */
    public NoVerificationCoordinator() {
    }

    /**
     * 固定允许普通 run 完成。
     *
     * @param runId 准备结束的 run ID
     * @return 可以直接完成
     */
    @Override
    public CompletionDecision checkCompletion(String runId) {
        return CompletionDecision.READY;
    }

    /**
     * 既有非验收路径不应提交验收。
     *
     * @param submission 提交动作
     * @return 不会返回
     */
    @Override
    public SubmissionResult submit(Submission submission) {
        throw new UnsupportedOperationException("当前验收不覆盖提交动作");
    }

    /**
     * 没有需要清理的验收副本。
     *
     * @param runId 已结束的 run ID
     */
    @Override
    public void cleanupEnded(String runId) {
        // 没有验收副本
    }

    /**
     * 没有需要恢复的验收副本。
     */
    @Override
    public void recoverCleanup() {
        // 没有验收副本
    }
}
