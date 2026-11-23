package com.jadecode.harness.runtime;

import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;

/**
 * 接收 Session 的执行请求并协调 run 的启动、中止与恢复。
 * 每个 Session 同时保留一个未结束的 run。启动前同时取得 Workspace 和已绑定 Task 的执行资格，
 * 从满足全部资格的候选中选择受理最早的一轮。资格随完成或中止终态一起释放。
 */
public interface AgentRuntime {

    /**
     * 持久化用户消息后安排后续执行。空闲 Session 创建 run，已有未结束的 run 接收追加消息。
     * 重复的请求 ID 和正文返回原回执，重复使用 ID 提交不同正文时返回冲突。
     *
     * @param sessionId 接收消息的 Session ID
     * @param requestId 客户端请求 ID
     * @param body 用户消息正文
     * @return 已提交的受理回执或请求 ID 冲突
     * @throws java.util.NoSuchElementException 指定的 Session 不存在
     */
    MessageAcceptance submitMessage(String sessionId, String requestId, String body);

    /**
     * 先持久化中止意图，再安排停止发起调用并结束在途执行。
     * 确认在途执行已结束后提交中止终态，未纳入模型请求的用户追加消息保留在原 run。
     *
     * @param runId 待中止的 run ID
     * @param reason 需要持久保存的中止原因
     * @return 已登记意图时返回首次有效原因，run 已终结时为空
     * @throws java.util.NoSuchElementException 指定的 run 不存在
     */
    java.util.Optional<String> requestAbort(String runId, String reason);

    /**
     * 保存用户对原 Tool Call 的批准或拒绝，并安排仍在等待的 run 继续推进。
     * 批准后执行授权所指的原调用。拒绝后提交拒绝执行的工具结果，再推进同批下一项。
     *
     * @param toolCallId 等待决定的原 Tool Call ID
     * @param decision 对已登记授权范围作出的决定
     * @return 已持久化的请求和决定
     * @throws java.util.NoSuchElementException 指定调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或者调用所属的 run 正在中止或已经终结
     */
    ToolAuthorizationStore.Approval decideToolCall(String toolCallId, ToolAuthorizationStore.Decision decision);

    /**
     * 依据已提交记录恢复服务启动时的执行。先处理已登记的中止意图，再续接进行中的 run，
     * 并按资格与受理顺序启动可推进的排队项。续接沿用原 run 及其资格。
     * 旧环境仍可能运行时，先协调停止并确认，再推进恢复中的工具调用。
     */
    void recoverAfterRestart();
}
