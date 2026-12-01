package com.jadecode.harness.verifier;

/** 根据用户设定的 Run 目标控制完工送验和副本回收。 */
public interface VerificationCoordinator {

    /**
     * 根据已提交的最终回复准备验收，或返回普通答复和待处理输入所需的收尾动作。
     *
     * @param runId Executor 所属 run
     * @return 下一步收尾或调度动作
     * @throws InterruptedException 准备副本期间线程被中断
     */
    CompletionDecision checkCompletion(String runId) throws InterruptedException;

    /**
     * 在 run 验收结束并确认 Verifier 执行停止后标记并清理该次验收副本。
     * 已有报告的验收保持报告记录；删除失败时保留待清理状态，供重启后继续处理。
     *
     * @param runId 原 run ID
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    void cleanupEnded(String runId) throws InterruptedException;

    /**
     * 在服务启动时处理上次未完成的副本清理，并删除未被任何在途验收登记的残留副本。
     * 单个副本无法删除时保留待清理记录并继续处理其他副本。
     *
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    void recoverCleanup() throws InterruptedException;

    /** 表示当前交付达到完成条件的情况。 */
    enum CompletionDecision {
        /** 可以尝试提交完成，提交时再次核对待处理的用户补充。 */
        READY,
        /** 已登记中止意图，需要停止执行。 */
        ABORT_REQUESTED,
        /** 存在仍需由 Executor 处理的用户补充。 */
        USER_MESSAGES_PENDING,
        /** 当前正式验收仍在进行。 */
        VERIFICATION_IN_PROGRESS
    }
}
