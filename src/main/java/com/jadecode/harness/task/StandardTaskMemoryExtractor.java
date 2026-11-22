package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutSummary;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 用固定结构化工具从 rollout 区间提炼 Task 事实。
 * 模型调用不写入 Session History，也不占 Executor 或 Verifier 的回复额度。
 * 输出必须包含 {@code record_task_memory} 工具调用；无效输出按有限次数重试，耗尽后请求保持待处理。
 */
public final class StandardTaskMemoryExtractor implements TaskMemoryExtractor {

    /** 表示供应商截断输出、不可作为完整摘要的结束原因。 */
    private static final Set<String> TRUNCATED_STOP_REASONS = Set.of("max_tokens",
            "model_context_window_exceeded");

    /** 发送提炼请求的模型适配器。 */
    private final ModelAdapter adapter;

    /** 提炼请求与窗口配置。 */
    private final TaskMaintenanceSettings settings;

    /**
     * 创建结构化 Task 记忆提炼器。
     *
     * @param adapter 发送提炼请求的模型适配器
     * @param settings 提炼请求与窗口配置
     */
    public StandardTaskMemoryExtractor(ModelAdapter adapter, TaskMaintenanceSettings settings) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 从请求区间的已提交 History 和验收报告提炼语义记忆。
     *
     * @param request 待处理的持久 rollout 请求
     * @param context 提炼所用的 Task 基线、来源 Workspace、History 和验收报告
     * @return 该区间的提炼结果，提炼失败时为空
     * @throws InterruptedException 提炼期间执行线程被中断
     */
    @Override
    public Optional<RolloutSummary> summarize(RolloutRequest request, RolloutContext context)
            throws InterruptedException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        ModelInput input = TaskRolloutPrompts.input(context, settings);
        if (TaskRolloutPrompts.estimateInput(input) > settings.extractionInputWindowTokens()) {
            // 分组规划已尽量保证单组可放入窗口；单 turn 过大时保持请求待处理
            return Optional.empty();
        }
        ModelRequest modelRequest = new ModelRequest("task-" + request.id(), "task-" + request.taskId(),
                Optional.empty(), 1, input);
        for (int attempt = 1; attempt <= settings.extractionAttemptLimit(); attempt++) {
            AttemptResult result = adapter.complete(modelRequest, attempt, update -> {
            });
            if (result instanceof Success success) {
                if (success.stopReason().filter(TRUNCATED_STOP_REASONS::contains).isPresent()) {
                    // 截断输出会丢失已提供证据，重试同一输入仍不可靠
                    return Optional.empty();
                }
                Optional<List<MemoryItem>> items = parse(success, request, context);
                if (items.isPresent()) {
                    return Optional.of(new RolloutSummary(request.id(), items.orElseThrow()));
                }
                continue;
            }
            Failure failure = (Failure) result;
            if (!failure.retryable()) {
                break;
            }
        }
        return Optional.empty();
    }

    /**
     * 解析结构化输出并校验适用范围、证据序号和条目上限。
     *
     * @param success 完整模型回复
     * @param request 当前 rollout 请求
     * @param context 提炼材料
     * @return 有效条目列表，输出结构无效时为空
     */
    private Optional<List<MemoryItem>> parse(Success success, RolloutRequest request, RolloutContext context) {
        for (com.jadecode.harness.model.ContentBlock block : success.reply().content()) {
            if (!(block instanceof ToolCallBlock call) || !TaskRolloutPrompts.RECORD_TOOL.equals(call.name())) {
                continue;
            }
            ObjectNode arguments = call.arguments();
            JsonNode itemsNode = arguments.get("items");
            if (itemsNode == null || !itemsNode.isArray()) {
                return Optional.empty();
            }
            List<Long> rangeEvidence = evidenceInRange(context);
            List<MemoryItem> items = new ArrayList<>();
            boolean invalid = false;
            for (JsonNode element : itemsNode) {
                Optional<MemoryItem> item = parseItem(element, context, request, rangeEvidence);
                if (item.isEmpty()) {
                    invalid = true;
                    continue;
                }
                if (items.size() < settings.maxSummaryItems()) {
                    items.add(item.orElseThrow());
                }
            }
            if (invalid && items.isEmpty() && !itemsNode.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(List.copyOf(items));
        }
        return Optional.empty();
    }

    /**
     * 解析一条事实。
     *
     * @param element 事实对象
     * @param context 提炼材料
     * @param request 当前请求
     * @param rangeEvidence 区间内的全部证据序号
     * @return 有效事实，结构非法时为空
     */
    private Optional<MemoryItem> parseItem(JsonNode element, RolloutContext context, RolloutRequest request,
            List<Long> rangeEvidence) {
        if (!element.isObject()) {
            return Optional.empty();
        }
        JsonNode topicNode = element.get("topic");
        JsonNode scopeNode = element.get("scope");
        JsonNode textNode = element.get("text");
        if (topicNode == null || !topicNode.isTextual() || scopeNode == null || !scopeNode.isTextual()
                || textNode == null || !textNode.isTextual()) {
            return Optional.empty();
        }
        Scope scope;
        if ("shared".equals(scopeNode.asText())) {
            scope = Scope.shared();
        } else if ("workspace".equals(scopeNode.asText())) {
            scope = Scope.of(context.workspace());
        } else {
            return Optional.empty();
        }
        List<Long> evidence = new ArrayList<>();
        JsonNode evidenceNode = element.get("evidenceSequences");
        if (evidenceNode != null && evidenceNode.isArray()) {
            for (JsonNode sequence : evidenceNode) {
                if (sequence.isIntegralNumber() && sequence.canConvertToLong()) {
                    long value = sequence.asLong();
                    if (value > request.range().afterEvidenceSequence()
                            && value <= request.range().throughEvidenceSequence()) {
                        evidence.add(value);
                    }
                }
            }
        }
        if (evidence.isEmpty()) {
            // 模型未给出可用序号时，使用区间内全部证据，保留可追溯来源
            evidence.addAll(rangeEvidence);
        }
        try {
            return Optional.of(new MemoryItem(topicNode.asText(), scope, textNode.asText(), evidence));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    /**
     * 收集当前提炼上下文中的全部证据序号。
     *
     * @param context 提炼材料
     * @return 按升序排列的证据序号
     */
    private static List<Long> evidenceInRange(RolloutContext context) {
        Set<Long> sequences = new LinkedHashSet<>();
        SessionHistory history = context.history();
        for (Evidence<SessionMessage> message : history.messages()) {
            sequences.add(message.sequence());
        }
        for (ModelTurn turn : history.turns()) {
            turn.reply().ifPresent(reply -> sequences.add(reply.sequence()));
            for (Evidence<ToolResult> result : turn.results()) {
                sequences.add(result.sequence());
            }
        }
        for (Evidence<VerificationReport> report : context.reports()) {
            sequences.add(report.sequence());
        }
        return sequences.stream().sorted().toList();
    }
}
