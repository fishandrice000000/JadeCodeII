package com.jadecode.harness.context;

import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.session.SessionMessage;
import java.util.List;
import java.util.Optional;

/** 为新的模型请求组装上下文，并报告输入对模型窗口的占用。 */
public interface ContextAssembler {

    /**
     * 按执行角色组装系统指令、可选的 Task 记忆、最近已提交的摘要、摘要之后的 History 和本次纳入的消息。
     * 根据消息关联的模型请求定位其使用位置，保留原始消息来源和工具调用配对关系。
     *
     * <p>过大的工具结果以有限片段和持久 Tool Call ID 进入上下文。按该 ID 可从 History 读取完整结果。
     * Runtime 根据窗口占用触发压缩，随后重新组装并检查。本次请求提交时一起保存实际纳入的消息关联。
     * 重启后的新请求沿用同样的组装过程，重试中的请求直接使用原持久化快照。</p>
     *
     * @param request 当前角色、模型配置和准备纳入的新消息
     * @return 待保存的输入、已纳入的消息和窗口检查结果
     */
    Assembly assemble(Request request);

    /**
     * 指定需要组装的新模型请求。
     *
     * @param execution 本次使用的原 Session 或独立验收历史
     * @param model 本次选定的模型
     * @param systemInstructions 当前角色使用的指令
     * @param tools 本次请求可使用的工具定义
     * @param pendingMessages 按会话顺序选择的待处理消息，验收使用独立输入
     * @param taskMemory 当前适用的已发布 Task 记忆，独立会话可以为空
     * @param limits 窗口与工具结果片段的配置
     */
    record Request(Execution execution, String model, String systemInstructions, List<ModelInput.ToolDefinition> tools,
            List<SessionMessage> pendingMessages, Optional<String> taskMemory, Limits limits) {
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
     * @param includedMessageIds 已纳入本次输入的 Session 消息 ID，按受理顺序排列
     * @param estimatedInputTokens 按所用模型估算的输入 token 数
     * @param windowStatus 输入与配置限制的关系
     */
    record Assembly(ModelInput input, List<String> includedMessageIds, int estimatedInputTokens,
            WindowStatus windowStatus) {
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
