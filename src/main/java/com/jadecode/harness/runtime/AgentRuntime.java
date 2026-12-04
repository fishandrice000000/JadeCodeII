package com.jadecode.harness.runtime;

import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;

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
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 对已登记授权范围作出的决定
     * @return 已持久化的请求和决定
     * @throws java.util.NoSuchElementException 指定调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或者调用所属的 run 正在中止或已经终结
     */
    ToolAuthorizationStore.Approval decideToolCall(String toolCallId, ToolAuthorizationStore.Decision decision,
            Choice directoryChoice);

    /**
     * 依据已提交记录完成服务启动恢复。对每个旧中止意图，在返回前提交中止终态或记录等待
     * Sandbox 停止确认并保留资格。随后安排进行中的 run 续接及符合资格的排队项。
     * 同一 Workspace 的后续 run 在中止终态提交释放资格后才能开始。
     *
     * @throws InterruptedException 启动恢复期间当前线程被中断
     */
    void recoverAfterRestart() throws InterruptedException;
}
