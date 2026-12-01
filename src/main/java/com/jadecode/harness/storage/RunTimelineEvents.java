package com.jadecode.harness.storage;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.task.TaskMaintainer.WaitOutcome;
import java.util.List;

/**
 * 供会话快照和增量回放展示的运行时间线。
 *
 * @param runs 会话内的 run 状态视图
 * @param messages 带原始证据序号的会话消息
 * @param turns Executor 模型 turn 视图
 * @param taskWaits 按提交顺序保存的 Task 等待结果
 * @param verificationRequests 按提交顺序保存的验收受理记录
 * @param verificationResults 按提交顺序保存的验收结果
 */
public record RunTimelineEvents(List<Run> runs, List<Evidence<SessionMessage>> messages, List<ModelTurn> turns,
        List<TaskContextWait> taskWaits, List<VerificationRequested> verificationRequests,
        List<VerificationResult> verificationResults) {

    /**
     * 固定本次读取所包含的六类时间线记录。
     *
     * @param runs 本次读取的 run 视图
     * @param messages 本次读取的消息
     * @param turns 本次读取的 Executor turn
     * @param taskWaits 已提交的 Task 等待结果
     * @param verificationRequests 已提交的验收受理记录
     * @param verificationResults 已提交的验收结果
     */
    public RunTimelineEvents {
        runs = List.copyOf(runs);
        messages = List.copyOf(messages);
        turns = List.copyOf(turns);
        taskWaits = List.copyOf(taskWaits);
        verificationRequests = List.copyOf(verificationRequests);
        verificationResults = List.copyOf(verificationResults);
    }

    /**
     * 保存一次等待已发布 Task 快照的结果。
     *
     * @param id 本次等待的独立回放 ID
     * @param runId 等待发生的 run
     * @param turnNumber 等待后准备的 Executor turn
     * @param trigger 发起等待的上下文重组时点
     * @param taskId 正在刷新的 Task
     * @param waitLimitMs 本次设置的等待上限，单位毫秒
     * @param waitedMs 实际阻塞等待的时长，单位毫秒
     * @param outcome 等待结束原因
     * @param taskVersionUsed 本次选用的已发布快照版本，无快照时为空
     * @param taskContentVersionUsed 快照对应的内容版本，无快照时为空
     */
    public record TaskContextWait(String id, String runId, long turnNumber, TaskWaitTrigger trigger,
            String taskId, long waitLimitMs, long waitedMs, WaitOutcome outcome, Long taskVersionUsed,
            Long taskContentVersionUsed) {
    }

    /** 指明 Executor 在哪个上下文准备时点等待 Task。 */
    public enum TaskWaitTrigger {
        /** 为当前 run 装入首份上下文。 */
        INITIAL_CONTEXT_LOAD,
        /** 续接或阶段切换后重新装入上下文。 */
        CONTEXT_RELOAD,
        /** 压缩成功提交后重新装入上下文。 */
        AFTER_COMPACTION
    }

    /**
     * 保存验收受理时可回放的概要。
     *
     * @param runId 提交交付的 run
     * @param verificationId 已受理的验收 ID
     * @param executorFinalReplyId 产生候选交付的 Executor 完整回复 ID
     * @param goalMessageId 本次验收采用的用户目标消息 ID
     * @param deliveryGoal 本次验收采用的交付目标
     */
    public record VerificationRequested(String runId, String verificationId, String executorFinalReplyId,
            String goalMessageId,
            String deliveryGoal) {
    }

    /**
     * 保存已提交的验收结论概要。
     *
     * @param runId 提交交付的 run
     * @param verificationId 本报告对应的验收 ID
     * @param passed 本次验收是否通过
     * @param summary 报告中的结论摘要
     * @param superseded 用户已替换目标或该候选已失效时为真，此时报告仅用于回放
     */
    public record VerificationResult(String runId, String verificationId, boolean passed, String summary,
            boolean superseded) {
    }
}
