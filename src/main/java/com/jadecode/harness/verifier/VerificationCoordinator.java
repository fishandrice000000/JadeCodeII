package com.jadecode.harness.verifier;

import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.Delivery;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.io.IOException;
import java.util.Optional;

/** 根据用户要求控制交付验收，并受理 Executor 的显式验收提交。 */
public interface VerificationCoordinator {

    /**
     * 在 Executor 准备给出最终答复时检查完成条件。
     * 交付门槛根据首条用户消息和已处理的补充要求确定，包含从中止 run 带入的要求。
     * 普通咨询可以直接结束。要求交付时须取得当前交付对应的通过报告，并处理用户补充。
     *
     * @param runId Executor 准备结束的 run ID
     * @return 可以尝试提交完成，或需要采取的下一步
     * @throws java.util.NoSuchElementException run 不存在
     */
    CompletionDecision checkCompletion(String runId);

    /**
     * 处理已持久化回复中的提交验收动作。动作须独占工具批次。
     * 混入普通调用时，为提交动作保存提示，普通调用仍按原规则推进。
     * 正式受理前先准备可写副本。若已受理过该动作，返回原验收和原工具结果。
     *
     * @param submission 原调用位置与提交时的交付目标
     * @return 该提交动作的持久结果，以及正式受理后可运行的验收
     * @throws java.util.NoSuchElementException run、模型回复或工具调用不存在
     * @throws IllegalArgumentException 指定的调用与 run 或回复不匹配
     * @throws IOException 无法准备验收副本
     * @throws InterruptedException 副本准备期间执行线程被中断
     */
    SubmissionResult submit(Submission submission) throws IOException, InterruptedException;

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

    /**
     * 描述 Executor 通过已提交的工具调用请求验收的交付。
     *
     * @param runId 原 run ID
     * @param replyId 包含提交验收动作的完整模型回复 ID
     * @param toolCallId 提交动作的持久 Tool Call ID
     * @param delivery 本次提交的目标和验收条件
     */
    record Submission(String runId, String replyId, String toolCallId, Delivery delivery) {
    }

    /**
     * 保存执行提交验收动作获得的结果。
     *
     * @param verification 已受理的验收，动作未受理时为空
     * @param toolResult 对应原提交动作的持久结果
     */
    record SubmissionResult(Optional<VerificationRun> verification, ToolResult toolResult) {
    }

    /** 表示当前交付达到完成条件的情况。 */
    enum CompletionDecision {
        /** 可以尝试提交完成，提交时再次核对待处理的用户补充。 */
        READY,
        /** 需要提示 Executor 单独提交当前交付验收。 */
        SUBMISSION_REQUIRED,
        /** 存在仍需由 Executor 处理的用户补充。 */
        USER_MESSAGES_PENDING,
        /** 当前正式验收仍在进行。 */
        VERIFICATION_IN_PROGRESS
    }
}
