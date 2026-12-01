package com.jadecode.harness.context;

import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.RunGoal;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskContextSnapshot.Injection;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 为新的模型请求组装上下文，并报告输入对模型窗口的占用。 */
public interface ContextAssembler {

    /**
     * Executor 组装固定系统指令、最近已提交的摘要和摘要之后的会话 History。
     * History 按原 Turn 位置重放 Task 自动快照，需要注入新快照时放在本次纳入的消息之前。
     * Verifier 依据验收 ID 读取正式验收记录，组装系统指令、本次用户目标原文、该次验收的摘要与 History。
     * 消息按实际使用位置组装，保留用户和 Harness 文本各自的来源及助手回复的原始块顺序。
     *
     * <p>按原调用顺序组装模型可见的工具结果块，使用原调用块的供应商 ID 配对。结果正文说明执行失败、结果未知或未执行。
     * 过大的结果携带有限片段和持久 Tool Call ID，Agent 可以按该 ID 从 History 读取完整结果。
     * Runtime 根据窗口占用触发压缩，随后重新组装并检查。请求提交时一起保存展开的输入和实际纳入的消息关联。
     * 重启后的新请求沿用同样的组装过程，重试中的请求直接使用原持久化快照。</p>
     *
     * @param request 当前角色、模型配置及 Executor 本次可纳入的待处理消息
     * @return 待保存的输入、Executor 实际纳入的新消息 ID、注入位置和窗口检查结果
     * @throws IllegalArgumentException Verifier 请求携带待处理会话消息或 Task 快照
     */
    Assembly assemble(Request request);

    /**
     * 读取 Executor 最近仍按原文保留的自动快照，供刷新失败时回退。
     *
     * @param sessionId 当前 Executor 的会话 ID
     * @return 摘要覆盖端点之后最后一次自动注入，未保留时为空
     */
    Optional<TaskContextSnapshot> lastVisibleTaskContext(String sessionId);

    /**
     * 指定需要组装的新模型请求。
     *
     * @param execution 本次使用的原 Session 或独立验收历史
     * @param options 本次选定的模型供应商、模型与请求配置
     * @param systemInstructions 当前角色使用的指令
     * @param tools 本次请求可使用的工具定义
     * @param pendingMessages Executor 按会话顺序选择的待处理消息，Verifier 使用空列表
     * @param taskMemory 当前选定的完整 Task 快照，尚未装入或独立验收时为空
     * @param limits 窗口与工具结果片段的配置
     * @param verification 本次独立验收的受理资料，Executor 请求为空
     * @param executorGoal 本次输入已纳入的 Run 目标，Verifier 请求为空
     */
    record Request(Execution execution, ModelInput.Options options, String systemInstructions,
            List<ModelInput.ToolDefinition> tools, List<SessionMessage> pendingMessages,
            Optional<TaskContextSnapshot> taskMemory, Limits limits, Optional<VerificationRun> verification,
            Optional<RunGoal> executorGoal) {

        /**
         * 保存一次上下文组装请求。
         *
         * @param execution 本次使用的原 Session 或独立验收历史
         * @param options 本次选定的模型供应商、模型与请求配置
         * @param systemInstructions 当前角色使用的指令
         * @param tools 本次请求可使用的工具定义
         * @param pendingMessages Executor 按会话顺序选择的待处理消息，Verifier 使用空列表
         * @param taskMemory 当前选定的完整 Task 快照，尚未装入或独立验收时为空
         * @param limits 窗口与工具结果片段的配置
         * @param verification 本次独立验收的受理资料，Executor 请求为空
         * @param executorGoal 本次输入已纳入的 Run 目标，Verifier 请求为空
         */
        public Request {
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(options, "options");
            Objects.requireNonNull(systemInstructions, "systemInstructions");
            tools = List.copyOf(tools);
            pendingMessages = List.copyOf(pendingMessages);
            Objects.requireNonNull(taskMemory, "taskMemory");
            Objects.requireNonNull(limits, "limits");
            Objects.requireNonNull(verification, "verification");
            Objects.requireNonNull(executorGoal, "executorGoal");
        }
    }

    /**
     * 指定上下文组装所用的限制。
     *
     * @param inputWindowTokens 模型可接收的输入 token 上限
     * @param compactionThresholdTokens 适用的自动压缩阈值，取值在输入窗口内
     * @param toolResultExcerptChars 每条大工具结果进入输入的片段字符上限
     */
    record Limits(int inputWindowTokens, int compactionThresholdTokens, int toolResultExcerptChars) {
    }

    /**
     * 一次上下文组装的结果。Runtime 发送前须确认输入符合窗口限制。
     *
     * @param input 组装后的模型输入
     * @param includedMessageIds Executor 已纳入本次输入的待处理 Session 消息 ID，按受理顺序排列，Verifier 使用空列表
     * @param estimatedInputTokens 按所用模型估算的输入 token 数
     * @param windowStatus 输入与配置限制的关系
     * @param taskInjection 本次新增的自动快照位置，复用历史或未注入时为空
     */
    record Assembly(ModelInput input, List<String> includedMessageIds, int estimatedInputTokens,
            WindowStatus windowStatus, Optional<Injection> taskInjection) {
    }

    /** 提供 Runtime 判断是否压缩或中止所需的窗口状态。 */
    enum WindowStatus {
        /** 输入处于压缩阈值内。 */
        WITHIN_THRESHOLD,
        /** 输入已达到压缩阈值，仍可放入模型窗口。 */
        COMPACTION_RECOMMENDED,
        /** 输入超过窗口限制。压缩或回退后仍超限时，Runtime 中止 run 并保存原因。 */
        OVER_LIMIT
    }
}
