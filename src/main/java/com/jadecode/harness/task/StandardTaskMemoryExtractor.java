package com.jadecode.harness.task;

import com.jadecode.harness.model.ModelInputTokenEstimator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.Scope;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.logging.Logger;

/**
 * 用固定结构化工具从 rollout 区间提炼 Task 事实。
 * 模型调用不写入 Session History，也不占 Executor 或 Verifier 的回复额度。
 * 输出必须包含 {@code record_task_memory} 工具调用；每条事实必须引用提炼输入中实际呈现的证据序号。
 * 缺失或无效引用按提炼失败处理，按有限次数重试，耗尽后请求保持待处理。
 */
public final class StandardTaskMemoryExtractor implements TaskMemoryExtractor {

    /** 记录输入超窗等提炼失败的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardTaskMemoryExtractor.class.getName());

    /** 登记并发送 rollout 提炼请求的入口。 */
    private final ModelCalls modelCalls;

    /** 提炼请求与窗口配置。 */
    private final TaskMaintenanceSettings.ExtractionSettings settings;

    /**
     * 创建结构化 Task 记忆提炼器。
     *
     * @param modelCalls 登记并发送提炼请求的入口
     * @param settings 提炼请求与窗口配置
     */
    public StandardTaskMemoryExtractor(ModelCalls modelCalls, TaskMaintenanceSettings.ExtractionSettings settings) {
        this.modelCalls = Objects.requireNonNull(modelCalls, "modelCalls");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 从请求区间的已提交 History 和验收报告提炼语义记忆。使用该区间的 rollout 请求 ID 关联模型尝试。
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
        TaskRolloutPrompts.Prompt prompt = TaskRolloutPrompts.prepare(context, settings, request.topicBudgetTokens());
        int estimated = ModelInputTokenEstimator.estimateInput(prompt.input());
        if (estimated > settings.inputWindowTokens()) {
            // 分组规划已尽量保证单组可放入窗口；单 turn 过大时保持请求待处理
            LOGGER.warning("rollout 提炼输入超过窗口: request=" + request.id() + " 估算=" + estimated
                    + " 窗口=" + settings.inputWindowTokens());
            return Optional.empty();
        }
        ModelRequest modelRequest = new ModelRequest("task-" + request.id(), "task-" + request.taskId(),
                Optional.empty(), 1, prompt.input());
        String logicalRequestId = "aux-" + UUID.randomUUID();
        Set<Long> presentedEvidence = new HashSet<>(prompt.evidenceSequences());
        for (int attempt = 1; attempt <= settings.attemptLimit(); attempt++) {
            AttemptResult result = modelCalls.completeAuxiliary(modelRequest, Purpose.ROLLOUT, logicalRequestId,
                    request.id(), attempt);
            if (result instanceof Success success) {
                if (success.truncated()) {
                    // 截断输出会丢失已提供证据，重试同一输入仍不可靠
                    return Optional.empty();
                }
                Optional<List<MemoryFact>> items = parse(success, context, presentedEvidence);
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
     * 解析结构化输出并校验适用范围、证据引用和条目上限。
     * 任一事实缺少有效证据时整次提炼失败；空数组仍是合法的无新增事实结果。
     *
     * @param success 完整模型回复
     * @param context 提炼材料
     * @param presentedEvidence 提炼输入中实际呈现的证据序号
     * @return 有效条目列表，输出结构或证据引用无效时为空
     */
    private Optional<List<MemoryFact>> parse(Success success, RolloutContext context, Set<Long> presentedEvidence) {
        for (com.jadecode.harness.model.ContentBlock block : success.reply().content()) {
            if (!(block instanceof ToolCallBlock call) || !TaskRolloutPrompts.RECORD_TOOL.equals(call.name())) {
                continue;
            }
            ObjectNode arguments = call.arguments();
            JsonNode itemsNode = arguments.get("items");
            if (itemsNode == null || !itemsNode.isArray()) {
                return Optional.empty();
            }
            List<MemoryFact> items = new ArrayList<>();
            for (JsonNode element : itemsNode) {
                Optional<MemoryFact> item = parseItem(element, context, presentedEvidence);
                if (item.isEmpty()) {
                    return Optional.empty();
                }
                if (items.size() < settings.maxSummaryItems()) {
                    items.add(item.orElseThrow());
                }
            }
            return Optional.of(List.copyOf(items));
        }
        return Optional.empty();
    }

    /**
     * 解析一条事实，要求至少一个且全部证据都出现在提炼输入中。
     *
     * @param element 事实对象
     * @param context 提炼材料
     * @param presentedEvidence 提炼输入中实际呈现的证据序号
     * @return 有效事实，结构或证据无效时为空
     */
    private Optional<MemoryFact> parseItem(JsonNode element, RolloutContext context, Set<Long> presentedEvidence) {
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
        JsonNode evidenceNode = element.get("evidenceSequences");
        if (evidenceNode == null || !evidenceNode.isArray() || evidenceNode.isEmpty()) {
            return Optional.empty();
        }
        List<Long> evidence = new ArrayList<>();
        for (JsonNode sequence : evidenceNode) {
            if (!sequence.isIntegralNumber() || !sequence.canConvertToLong()) {
                return Optional.empty();
            }
            long value = sequence.asLong();
            if (!presentedEvidence.contains(value)) {
                return Optional.empty();
            }
            evidence.add(value);
        }
        try {
            return Optional.of(new MemoryFact(topicNode.asText(), scope, textNode.asText(), evidence));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }
}
