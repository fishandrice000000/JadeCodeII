package com.jadecode.app.web.http;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.VerificationRequested;
import com.jadecode.harness.storage.RunTimelineEvents.VerificationResult;
import java.util.List;

/**
 * 保存 HTTP 接入层使用的请求和响应记录。
 * 所有记录只描述线上形状，不包含业务校验；可选字段用空值表达，列表保持非空。
 */
public final class WebDtos {

    /** 工具类隐藏构造器。 */
    private WebDtos() {
    }

    /**
     * 保存统一错误体中的错误信息。
     *
     * @param code 稳定的英文错误代码
     * @param message 可直接展示的中文说明
     */
    public record ErrorBody(String code, String message) {
    }

    /**
     * 保存统一错误响应。
     *
     * @param error 错误信息
     */
    public record ErrorResponse(ErrorBody error) {
    }

    /**
     * 保存会话身份、Workspace 和固定 Task 归属。
     *
     * @param sessionId 会话 ID
     * @param workspace 创建时保存的绝对真实路径
     * @param taskId 固定 Task ID
     */
    public record SessionView(String sessionId, String workspace, String taskId) {
    }

    /**
     * 保存打开会话所需的 Session 和当前授权模式。
     *
     * @param session 会话身份与归属
     * @param mode Shell 授权模式
     */
    public record SessionDetailsView(SessionView session, String mode) {
    }

    /**
     * 保存 run 当前状态、阶段和原因。
     *
     * @param runId run ID
     * @param sessionId 所属会话 ID
     * @param number 会话内序号
     * @param acceptedOrder 跨会话受理顺序
     * @param status 运行状态
     * @param phase 当前阶段，排队时为空
     * @param reason 排队、等待或中止原因
     */
    public record RunView(String runId, String sessionId, long number, long acceptedOrder, String status, String phase,
            String reason) {
    }

    /**
     * 保存创建 Session 时选择 Task 的摘要。
     *
     * @param taskId Task ID
     * @param goal 当前共享目标
     * @param version 当前版本号
     */
    public record TaskSummaryView(String taskId, String goal, long version) {
    }

    /**
     * 保存 Task 的共享目标和约束。
     *
     * @param goal 共享目标
     * @param constraints 共享约束
     */
    public record TaskDefinitionView(String goal, List<String> constraints) {
    }

    /**
     * 保存记忆条目的适用范围。
     *
     * @param workspace 适用的绝对 Workspace 路径，共享范围为空
     */
    public record MemoryScopeView(String workspace) {
    }

    /**
     * 保存一条语义记忆。
     *
     * @param topic 记忆主题
     * @param scope 适用范围
     * @param readWhen 本版本中提示何时读取正文的说明
     * @param text 记忆正文
     * @param evidenceSequences 支持结论的原始证据序号
     */
    public record MemoryItemView(String topic, MemoryScopeView scope, String readWhen, String text,
            List<Long> evidenceSequences) {
    }

    /**
     * 保存原始证据区间。
     *
     * @param sessionId 来源会话 ID
     * @param afterEvidenceSequence 排除的下界
     * @param throughEvidenceSequence 包含的上界
     */
    public record HistoryRangeView(String sessionId, long afterEvidenceSequence, long throughEvidenceSequence) {
    }

    /**
     * 保存 Task 某一版本的完整快照。
     *
     * @param taskId Task ID
     * @param version 版本号
     * @param contentVersion 最近一次内容变化的版本号
     * @param definition 冻结的共享目标和约束
     * @param memory 冻结的语义记忆
     * @param coveredHistory 该版本实际覆盖的原始证据区间
     */
    public record TaskSnapshotView(String taskId, long version, long contentVersion, TaskDefinitionView definition,
            List<MemoryItemView> memory, List<HistoryRangeView> coveredHistory) {
    }

    /**
     * 保存一条显式记忆改动。
     *
     * @param kind 改动类型
     * @param topic 目标条目主题
     * @param scope 目标条目适用范围
     * @param readWhen 新增或更新后的读取提示，移除时为空
     * @param text 新增或更新后的正文，移除时为空
     * @param reason 移除理由，其他改动为空
     * @param evidenceSequences 支持结论或移除的证据序号
     * @param sourceMaterials 依据的材料标识
     */
    public record MemoryEditView(String kind, String topic, MemoryScopeView scope, String readWhen, String text,
            String reason,
            List<Long> evidenceSequences, List<String> sourceMaterials) {
    }

    /**
     * 保存一个已发布版本的实际变化。
     *
     * @param version 版本号
     * @param description 变更说明
     * @param sourceHistory 本版本纳入的原始证据区间
     * @param completedRolloutIds 本版本完成的 rollout 请求
     * @param incorporatedNoteIds 本版本采用的笔记调用
     * @param memoryEdits 本版本应用的显式改动
     * @param definitionChanged 是否修改共享目标和约束
     * @param contentChanged 是否修改定义或记忆正文
     */
    public record VersionChangeView(long version, String description, List<HistoryRangeView> sourceHistory,
            List<String> completedRolloutIds, List<String> incorporatedNoteIds, List<MemoryEditView> memoryEdits,
            boolean definitionChanged, boolean contentChanged) {
    }

    /**
     * 保存一条已提交的会话消息。
     *
     * @param messageId 消息 ID
     * @param sessionId 所属会话 ID
     * @param originalRunId 受理时的原始 run ID
     * @param number 会话内消息序号
     * @param source 消息来源
     * @param body 消息正文
     * @param clientRequestId 用户提交时的请求 ID，Harness 消息为空
     * @param includedModelRequestId 实际纳入的模型请求 ID，尚未纳入时为空
     */
    public record MessageView(String messageId, String sessionId, String originalRunId, long number, String source,
            String body, String clientRequestId, String includedModelRequestId) {
    }

    /**
     * 保存携带原始证据序号的消息。
     *
     * @param sequence 原始证据序号
     * @param message 消息内容
     */
    public record MessageEvidenceView(long sequence, MessageView message) {
    }

    /**
     * 保存模型回复中的有序内容块。
     * 具体类型由 `type` 字段区分，思考块不携带供应商原始载荷。
     */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ContentBlockView.Thinking.class, name = "thinking"),
            @JsonSubTypes.Type(value = ContentBlockView.Text.class, name = "text"),
            @JsonSubTypes.Type(value = ContentBlockView.ToolCall.class, name = "tool_call"),
            @JsonSubTypes.Type(value = ContentBlockView.ToolResultContent.class, name = "tool_result_content")
    })
    public sealed interface ContentBlockView {

        /**
         * 返回内容块在原回复中的下标。
         *
         * @return 从零开始、计入正文和思考块的下标
         */
        int blockIndex();

        /**
         * 保存思考块的位置，不暴露供应商原始载荷。
         *
         * @param blockIndex 原回复中的内容块下标
         */
        record Thinking(int blockIndex) implements ContentBlockView {
        }

        /**
         * 保存可见正文块。
         *
         * @param blockIndex 原回复中的内容块下标
         * @param text 可见正文
         */
        record Text(int blockIndex, String text) implements ContentBlockView {
        }

        /**
         * 保存模型提出的工具调用块。
         *
         * @param blockIndex 原回复中的内容块下标
         * @param toolCallId Harness 分配的持久 Tool Call ID
         * @param providerCallId 供应商用于配对调用与结果的标识
         * @param name 工具名
         * @param arguments 完整工具参数
         */
        record ToolCall(int blockIndex, String toolCallId, String providerCallId, String name, ObjectNode arguments)
                implements ContentBlockView {
        }

        /**
         * 保存已经组装的模型可见工具结果块。
         *
         * @param blockIndex 原消息中的内容块下标
         * @param providerCallId 供应商配对标识
         * @param content 模型可见的结果正文
         */
        record ToolResultContent(int blockIndex, String providerCallId, String content) implements ContentBlockView {
        }
    }

    /**
     * 保存一条完整模型回复。
     *
     * @param replyId 回复 ID
     * @param requestId 对应的模型请求 ID
     * @param blocks 有序内容块
     */
    public record ReplyView(String replyId, String requestId, List<ContentBlockView> blocks) {
    }

    /**
     * 保存携带原始证据序号的完整回复。
     *
     * @param sequence 原始证据序号
     * @param reply 完整回复
     */
    public record ReplyEvidenceView(long sequence, ReplyView reply) {
    }

    /**
     * 保存一条已提交的工具结果。
     *
     * @param toolCallId 对应的持久 Tool Call ID
     * @param status 结束状态
     * @param output 已保存的回执正文
     * @param source 结果来源
     * @param evidence 核对依据，未提供时为空
     * @param exitCode Shell 退出码，其他工具或命令未完成时为空
     */
    public record ToolResultView(String toolCallId, String status, String output, String source, String evidence,
            Integer exitCode) {
    }

    /**
     * 保存携带原始证据序号的工具结果。
     *
     * @param sequence 原始证据序号
     * @param result 工具结果
     */
    public record ToolResultEvidenceView(long sequence, ToolResultView result) {
    }

    /**
     * 保存一个模型 turn 的已提交回复和工具结果。
     *
     * @param runId 所属 run ID
     * @param verificationId 所属验收 ID，Executor turn 为空
     * @param requestId 模型请求 ID
     * @param turnNumber 模型请求位置
     * @param reply 已提交的完整回复，尚未提交时为空
     * @param results 已提交的工具结果
     */
    public record TurnView(String runId, String verificationId, String requestId, long turnNumber,
            ReplyEvidenceView reply,
            List<ToolResultEvidenceView> results) {
    }

    /**
     * 保存会话的 run、消息和模型 turn。
     *
     * @param runs 会话内的 run
     * @param messages 会话消息
     * @param turns Executor 模型 turn
     * @param taskWaits 已记录的 Task 等待
     * @param verificationRequests 已受理的验收请求
     * @param verificationResults 已提交的验收结果
     */
    public record HistoryView(List<RunView> runs, List<MessageEvidenceView> messages, List<TurnView> turns,
            List<TaskContextWait> taskWaits, List<VerificationRequested> verificationRequests,
            List<VerificationResult> verificationResults) {
    }

    /**
     * 保存回放游标。
     *
     * @param sessionId 游标所属会话 ID
     * @param commitPosition 已覆盖的最后提交位置
     */
    public record CursorView(String sessionId, long commitPosition) {
    }

    /**
     * 保存同一提交位置的 History、最近 run 和游标。
     *
     * @param history 当前可见 History
     * @param latestRun 最近受理的 run，尚未受理 run 时为空
     * @param cursor 快照游标
     */
    public record SnapshotView(HistoryView history, RunView latestRun, CursorView cursor) {
    }

    /**
     * 保存一个已提交更新的游标和变更。
     *
     * @param cursor 应用该更新后的游标
     * @param changes 该次提交的变更视图
     */
    public record CommittedEventView(CursorView cursor, HistoryView changes) {
    }

    /**
     * 保存模型片段预览的类型和内容。
     *
     * @param kind `text_delta` 或 `tool_arguments_delta`
     * @param text 正文片段，工具参数预览时为空
     * @param providerCallId 工具参数预览的供应商调用 ID
     * @param toolName 工具参数预览的工具名
     * @param fragment 工具参数 JSON 片段
     */
    public record PreviewUpdateView(String kind, String text, String providerCallId, String toolName, String fragment) {
    }

    /**
     * 保存一条模型片段预览。
     *
     * @param runId 片段所属 run ID
     * @param verificationId Verifier 片段所属验收 ID，Executor 片段为空
     * @param modelRequestId 逻辑模型请求 ID
     * @param attemptNumber 已登记的尝试序号
     * @param update 片段内容
     */
    public record PreviewEventView(String runId, String verificationId, String modelRequestId, int attemptNumber,
            PreviewUpdateView update) {
    }

    /**
     * 保存一次独立验收报告。
     *
     * @param verificationId 正式验收 ID
     * @param passed 是否通过
     * @param summary 结论及失败原因
     * @param evidence 支撑判断的依据
     */
    public record VerificationReportView(String verificationId, boolean passed, String summary,
            List<String> evidence) {
    }

    /**
     * 保存携带原始证据序号的验收报告。
     *
     * @param sequence 原始证据序号
     * @param report 验收报告
     */
    public record VerificationReportEvidenceView(long sequence, VerificationReportView report) {
    }

    /**
     * 保存待审批原调用的展示信息。
     *
     * @param toolCallId 原 Tool Call ID
     * @param runId 所属 run ID
     * @param verificationId Verifier 验收 ID，Executor 调用为空
     * @param toolName 工具名
     * @param arguments 完整工具参数
     * @param directory 外部目录审批范围，普通调用为空
     * @param networkTargets 联网目标
     */
    public record PendingApprovalView(String toolCallId, String runId, String verificationId, String toolName,
            JsonNode arguments, List<String> networkTargets, ExternalWorkspaceStore.Request directory) {
    }

    /**
     * 保存已经提交的审批决定及原调用展示信息。
     *
     * @param toolCallId 原 Tool Call ID
     * @param runId 所属 run ID
     * @param verificationId Verifier 验收 ID，Executor 调用为空
     * @param toolName 工具名
     * @param networkTargets 联网目标
     * @param decision 已保存的决定
     */
    public record DecisionView(String toolCallId, String runId, String verificationId, String toolName,
            List<String> networkTargets, String decision) {
    }

    /**
     * 保存受理消息后的稳定回执。
     *
     * @param messageId 已受理的消息 ID
     * @param runId 消息归属的 run ID
     */
    public record MessageAcceptedView(String messageId, String runId) {
    }

    /**
     * 保存切换后的会话模式。
     *
     * @param mode 已保存的模式
     */
    public record ModeView(String mode) {
    }

    /**
     * 保存登记中止意图后的回执。
     *
     * @param runId run ID
     * @param reason 首次登记的中止原因
     */
    public record AbortAcceptedView(String runId, String reason) {
    }

    /**
     * 保存创建 Session 的请求。
     *
     * @param workspace 绝对 Workspace 路径
     * @param existingTaskId 已有 Task ID，与 newTask 二选一
     * @param newTask 新 Task 定义，与 existingTaskId 二选一
     */
    public record CreateSessionRequest(String workspace, String existingTaskId, NewTaskRequest newTask) {
    }

    /**
     * 保存新 Task 的定义。
     *
     * @param goal 共享目标
     * @param constraints 共享约束
     */
    public record NewTaskRequest(String goal, List<String> constraints) {
    }

    /**
     * 保存用户消息提交请求。
     *
     * @param requestId 客户端请求 ID
     * @param body 消息正文
     */
    public record SubmitMessageRequest(String requestId, String body) {
    }

    /**
     * 保存会话模式切换请求。
     *
     * @param mode 目标模式
     */
    public record SetModeRequest(String mode) {
    }

    /**
     * 保存中止意图请求。
     *
     * @param reason 中止原因，省略时使用默认原因
     */
    public record AbortRequest(String reason) {
    }

    /**
     * 保存审批决定请求。
     *
     * @param decision 批准或拒绝
     * @param directoryChoice 目录范围与期限，省略时仅本次请求目录
     */
    public record DecisionRequest(String decision, Choice directoryChoice) {
    }

    /**
     * 保存 Task 定义编辑请求。
     *
     * @param goal 新的共享目标
     * @param constraints 新的共享约束
     */
    public record TaskDefinitionRequest(String goal, List<String> constraints) {
    }
}
