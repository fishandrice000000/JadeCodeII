package com.jadecode.harness.verifier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInputTokenEstimator;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.tool.ToolCall;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 在新用户消息首次进入 Executor 请求前，用独立模型请求判断这批消息是否要求交付。
 * 判定输入包含已提交的会话历史和明确标出的本批新用户消息，因此模型可以依据前文理解指代。
 * 结果通过独立工具调用返回；有限次尝试仍无有效结论时回退为要求交付，避免漏掉应验收的工作。
 * 判定请求不写入模型请求表，也不占用 Executor 或 Verifier 的完整回复额度。
 */
public final class StandardDeliveryRequirementJudge {

    /** 判定工具名。 */
    public static final String DECISION_TOOL = "record_delivery_decision";

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 判定工具定义。 */
    private static final ModelInput.ToolDefinition DECISION_DEFINITION = new ModelInput.ToolDefinition(
            DECISION_TOOL,
            "记录本批新用户消息是否要求实际交付。交付指需要实现、修改、修复、构建、测试或运行代码并提交验收；"
                    + "纯咨询、解释、状态追问不要求交付",
            decisionSchema());

    /** 登记并发送交付判定请求的入口。 */
    private final ModelCalls modelCalls;

    /** 读取已提交会话历史的读取器。 */
    private final HistoryReader history;

    /** 判定请求使用的模型配置和尝试上限。 */
    private final AgentRuntimeSettings settings;

    /**
     * 创建交付判定器。
     *
     * @param modelCalls 登记并发送交付判定请求的入口
     * @param history 读取会话历史的读取器
     * @param settings 模型配置与尝试上限
     */
    public StandardDeliveryRequirementJudge(ModelCalls modelCalls, HistoryReader history,
            AgentRuntimeSettings settings) {
        this.modelCalls = Objects.requireNonNull(modelCalls, "modelCalls");
        this.history = Objects.requireNonNull(history, "history");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 判断本批新用户消息是否要求交付。
     * 没有新用户消息时返回空值。输入超窗或判定失败时返回要求交付的回退结论。
     *
     * @param execution 正在准备 Executor 请求的执行描述
     * @param nextTurn 即将保存的 Executor 请求序号
     * @param pending 本次准备纳入的全部待处理消息，其中 Harness 消息不参与判定
     * @return 本批新用户消息的判定，没有新用户消息时为空
     * @throws InterruptedException 等待模型回复时线程被中断
     */
    public Optional<DeliveryJudgement> judge(Execution execution, long nextTurn, List<SessionMessage> pending)
            throws InterruptedException {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(pending, "pending");
        if (execution.verificationId().isPresent()) {
            throw new IllegalArgumentException("Verifier 执行不进行交付判定");
        }
        List<SessionMessage> newUserMessages = pending.stream()
                .filter(message -> message.source() == SessionMessage.Source.USER).toList();
        if (newUserMessages.isEmpty()) {
            return Optional.empty();
        }
        SessionHistory committed = history.readHistory(execution.sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + execution.sessionId()));
        ModelRequest request = new ModelRequest("delivery-" + execution.runId() + "-t" + nextTurn,
                execution.runId(), Optional.empty(), nextTurn,
                input(execution.sessionId(), committed, newUserMessages));
        int estimatedTokens = ModelInputTokenEstimator.estimateInput(request.input());
        if (estimatedTokens > settings.deliveryInputWindowTokens()) {
            return Optional.of(new DeliveryJudgement(true, "交付判定输入超过窗口，按需要验收处理: 估算 "
                    + estimatedTokens + " tokens，窗口 " + settings.deliveryInputWindowTokens() + " tokens", 0));
        }
        String lastFailure = "响应没有给出有效的结构化结论";
        String logicalRequestId = "aux-" + UUID.randomUUID();
        int attempts = 0;
        for (int attempt = 1; attempt <= settings.modelRetryLimit(); attempt++) {
            attempts = attempt;
            AttemptResult result = modelCalls.completeAuxiliary(request, Purpose.DELIVERY, logicalRequestId,
                    Optional.empty(), attempt);
            if (result instanceof Success success) {
                Optional<DeliveryJudgement> parsed = parse(success, attempts);
                if (parsed.isPresent()) {
                    return parsed;
                }
                lastFailure = "响应没有给出有效的结构化结论";
                continue;
            }
            Failure failure = (Failure) result;
            lastFailure = failure.kind() + ": " + failure.message();
            if (!failure.retryable()) {
                break;
            }
        }
        return Optional.of(new DeliveryJudgement(true,
                "交付判定失败，按需要验收处理: " + lastFailure, attempts));
    }

    /**
     * 构造判定请求的固定输入。
     *
     * @param sessionId 原 Session ID，用于派生交付判定的会话身份
     * @param committed 已提交的会话历史
     * @param newUserMessages 本批新用户消息，按会话消息序号排列
     * @return 判定模型输入
     */
    private ModelInput input(String sessionId, SessionHistory committed, List<SessionMessage> newUserMessages) {
        Map<String, List<SessionMessage>> included = new LinkedHashMap<>();
        for (HistoryReader.Evidence<SessionMessage> message : committed.messages()) {
            message.value().includedModelRequestId().ifPresent(requestId -> included
                    .computeIfAbsent(requestId, ignored -> new ArrayList<>()).add(message.value()));
        }
        StringBuilder transcript = new StringBuilder();
        transcript.append("已有会话历史:\n");
        for (ModelTurn turn : committed.turns()) {
            for (SessionMessage message : included.getOrDefault(turn.requestId(), List.of())) {
                transcript.append("【用户消息 #").append(message.number()).append("】\n")
                        .append(message.body()).append('\n');
            }
            if (turn.reply().isEmpty()) {
                transcript.append("【助手上一轮未完成】\n");
                continue;
            }
            transcript.append("【助手回复】\n");
            for (ContentBlock block : turn.reply().orElseThrow().value().message().content()) {
                if (block instanceof TextBlock text) {
                    transcript.append(text.text()).append('\n');
                } else if (block instanceof ToolCallBlock call) {
                    transcript.append("【工具调用 ").append(call.name()).append("】\n");
                }
            }
        }
        transcript.append("\n本批新用户消息（需要判断是否要求交付）:\n");
        for (SessionMessage message : newUserMessages) {
            transcript.append("【新用户消息 #").append(message.number()).append("】\n")
                    .append(message.body()).append('\n');
        }
        Message message = new Message(Message.Role.USER, List.of(new TextBlock(transcript.toString())),
                Optional.of(SessionMessage.Source.HARNESS));
        return new ModelInput(settings.modelOptions().forDeliveryJudgement(sessionId),
                "判断本批新用户消息是否要求实际交付。用已有历史理解“继续”“按方案做”等指代，以本批要求为准。"
                        + "要求实现、修复、产出文件或继续已确认的交付时，判为需要交付。仅要求在会话中解释、比较或对齐方案时，判为无需交付。"
                        + "只做判定，调用 " + DECISION_TOOL + " 返回结论和简短依据。",
                List.of(message), List.of(DECISION_DEFINITION));
    }

    /**
     * 从成功回复中解析判定结论。
     *
     * @param success 模型成功回复
     * @param attempts 当前尝试次数
     * @return 有效判定，缺少结构化工具结论或参数无效时为空
     */
    private static Optional<DeliveryJudgement> parse(Success success, int attempts) {
        for (ContentBlock block : success.reply().content()) {
            if (block instanceof ToolCallBlock call && DECISION_TOOL.equals(call.name())) {
                JsonNode required = call.arguments().get("requiresDelivery");
                JsonNode reason = call.arguments().get("reason");
                if (required != null && required.isBoolean()) {
                    String detail = reason != null && reason.isTextual() && !reason.asText().isBlank()
                            ? reason.asText()
                            : "模型交付判定";
                    return Optional.of(new DeliveryJudgement(required.asBoolean(), detail, attempts));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 构造交付判定工具的参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode decisionSchema() {
        ObjectNode root = NODES.objectNode();
        root.put("type", "object");
        ObjectNode properties = root.putObject("properties");
        ObjectNode required = properties.putObject("requiresDelivery");
        required.put("type", "boolean");
        required.put("description", "本批新用户消息是否要求实际交付");
        ObjectNode reason = properties.putObject("reason");
        reason.put("type", "string");
        reason.put("description", "判定依据");
        root.putArray("required").add("requiresDelivery").add("reason");
        return root;
    }
}
