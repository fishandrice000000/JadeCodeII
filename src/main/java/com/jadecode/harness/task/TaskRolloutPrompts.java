package com.jadecode.harness.task;

import static com.jadecode.harness.model.ModelInputTokenEstimator.estimateText;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInputTokenEstimator;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 生成 Task rollout 提炼的固定输入、历史说明和内部结构化工具定义。
 * 规划分组和实际提炼复用同一套文本，使按窗口选择的分组与发送的输入保持一致。
 */
final class TaskRolloutPrompts {

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 内部结构化输出工具名。 */
    static final String RECORD_TOOL = "record_task_memory";

    /** 内部结构化输出工具定义。 */
    private static final ModelInput.ToolDefinition RECORD_DEFINITION = new ModelInput.ToolDefinition(RECORD_TOOL,
            "记录从本段历史中提炼出的 Task 事实。每项事实给出稳定主题、适用范围、正文和支持它的原始证据序号。"
                    + "局部证据默认使用 workspace；只有明确适用于整个 Task 时才使用 shared。"
                    + "没有可记录的事实时返回空数组。",
            recordSchema());

    /** 工具类隐藏构造器。 */
    private TaskRolloutPrompts() {
    }

    /**
     * 生成提炼请求输入，并记录说明文本中实际呈现的证据序号。
     *
     * @param context 提炼材料
     * @param settings 提炼配置
     * @param topicBudgetTokens 登记本区间时使用的主题清单估算 token 上限
     * @return 固定模型输入和可引用的证据序号
     */
    static Prompt prepare(RolloutContext context, TaskMaintenanceSettings.ExtractionSettings settings,
            int topicBudgetTokens) {
        Set<Long> evidence = new LinkedHashSet<>();
        String transcript = transcript(context, settings, topicBudgetTokens, evidence);
        Message message = new Message(Message.Role.USER, List.of(new TextBlock(transcript)),
                Optional.of(SessionMessage.Source.HARNESS));
        ModelInput.Options options = new ModelInput.Options(settings.modelOptions().provider(),
                settings.modelOptions().model(), Optional.of("task-" + context.base().taskId()),
                settings.modelOptions().maxOutputTokens(), settings.modelOptions().reasoningEffort());
        ModelInput input = new ModelInput(options, instructions(settings), List.of(message),
                List.of(RECORD_DEFINITION));
        return new Prompt(input, evidence.stream().sorted().toList());
    }

    /**
     * 估算系统指令、工具定义、主题和任务标题的占用。
     *
     * @param context 提炼材料
     * @param settings 提炼配置
     * @return 不含历史说明的估算输入 token 数
     */
    static int fixedTokens(RolloutContext context, TaskMaintenanceSettings.ExtractionSettings settings) {
        return estimateText(instructions(settings))
                + estimateText(RECORD_DEFINITION.name() + RECORD_DEFINITION.description()
                        + RECORD_DEFINITION.inputSchema())
                + estimateText(header(context, settings.existingTopicBudgetTokens()));
    }

    /**
     * 将每份摘要可以保留的事实条数告知模型。规划和发送使用相同指令。
     *
     * @param settings 提炼配置
     * @return 包含本次事实条数上限的系统指令
     */
    private static String instructions(TaskMaintenanceSettings.ExtractionSettings settings) {
        return settings.instructions() + "\n本段历史最多记录 " + settings.maxSummaryItems() + " 条事实，请优先保留有证据且有长期价值的结论。";
    }

    /**
     * 生成完整历史说明并收集实际呈现的证据序号。
     *
     * @param context 提炼材料
     * @param settings 提炼配置
     * @param topicBudgetTokens 登记时的主题清单估算 token 上限
     * @param evidence 接收实际呈现的证据序号
     * @return 含 Task 定义、已有主题、历史块和报告块的说明
     */
    private static String transcript(RolloutContext context, TaskMaintenanceSettings.ExtractionSettings settings,
            int topicBudgetTokens, Set<Long> evidence) {
        SessionHistory history = context.history();
        Map<String, List<Evidence<SessionMessage>>> included = includedEvidence(history);
        Map<String, Run> runs = runsById(history);
        StringBuilder text = new StringBuilder(header(context, topicBudgetTokens));
        List<ModelTurn> turns = history.turns();
        for (ModelTurn turn : turns) {
            text.append(turnBlock(turn, included.getOrDefault(turn.requestId(), List.of()), runs,
                    settings.toolResultExcerptChars(), evidence));
        }
        for (Evidence<SessionMessage> message : orphanMessages(history)) {
            String block = messageBlock(message);
            text.append(block);
            if (!block.isEmpty()) {
                evidence.add(message.sequence());
            }
        }
        for (Evidence<VerificationReport> report : context.reports()) {
            text.append(reportBlock(report));
            evidence.add(report.sequence());
        }
        return text.toString();
    }

    /**
     * 生成任务固定标题和受预算限制的已有主题。
     *
     * @param context 提炼材料
     * @param topicBudgetTokens 主题清单估算 token 上限
     * @return 标题文本
     */
    private static String header(RolloutContext context, int topicBudgetTokens) {
        StringBuilder text = new StringBuilder(headerPrefix(context));
        text.append(topics(context.base().memory(), topicBudgetTokens));
        text.append(headerSuffix());
        return text.toString();
    }

    /**
     * 生成标题中目标、约束、Workspace 和主题段起始。
     *
     * @param context 提炼材料
     * @return 固定前缀
     */
    private static String headerPrefix(RolloutContext context) {
        TaskSnapshot base = context.base();
        StringBuilder text = new StringBuilder();
        text.append("Task ").append(base.taskId()).append(" 版本 ").append(base.version()).append('\n')
                .append("共享目标:\n").append(base.definition().goal()).append('\n')
                .append("共享约束:\n");
        if (base.definition().constraints().isEmpty()) {
            text.append("（无）\n");
        } else {
            for (String constraint : base.definition().constraints()) {
                text.append("- ").append(constraint).append('\n');
            }
        }
        text.append("来源 Workspace: ").append(context.workspace()).append('\n');
        return text.toString();
    }

    /**
     * 生成标题中的提炼指令和新增历史标题。
     *
     * @return 固定后缀
     */
    private static String headerSuffix() {
        return "请只根据下面的原始历史与验收报告提炼事实。每项事实保留支持它的证据序号；"
                + "没有新增事实时返回空数组。\n新增历史:\n";
    }

    /**
     * 按作用域分组渲染基线主题，只在完整清单超限时跳过放不下的整行。
     * 标题始终报告总数、可见数和省略数。
     *
     * @param memory 已发布记忆
     * @param budget 含作用域和数量说明的主题段估算 token 上限
     * @return 用于规划和提炼的完整主题段
     */
    static String topics(List<MemoryItem> memory, int budget) {
        Map<Scope, List<String>> groups = new LinkedHashMap<>();
        for (MemoryItem item : memory) {
            groups.computeIfAbsent(item.scope(), ignored -> new ArrayList<>()).add(item.topic());
        }
        long capacity = ModelInputTokenEstimator.textCapacity(budget);
        int total = memory.size();
        long fullLength = topicCounts(total, total).length();
        for (var group : groups.entrySet()) {
            fullLength += scopeLabel(group.getKey()).length() + 2L;
            for (String topic : group.getValue()) {
                fullLength += topic.length() + 3L;
            }
        }
        boolean fitsAll = fullLength <= capacity;
        StringBuilder body = new StringBuilder();
        int shown = 0;
        for (var group : groups.entrySet()) {
            String heading = scopeLabel(group.getKey()) + ":\n";
            boolean groupStarted = false;
            for (String topic : group.getValue()) {
                if (!fitsAll) {
                    long length = (long) body.length() + (groupStarted ? 0 : heading.length())
                            + topic.length() + 3L + topicCounts(total, shown + 1).length();
                    if (length > capacity) {
                        continue;
                    }
                }
                if (!groupStarted) {
                    body.append(heading);
                    groupStarted = true;
                }
                body.append("- ").append(topic).append('\n');
                shown++;
            }
        }
        return topicCounts(total, shown) + body;
    }

    /**
     * 构造主题数量说明。
     *
     * @param total 基线中的全部主题数
     * @param shown 本次呈现的主题数
     * @return 清单标题和可见范围
     */
    private static String topicCounts(int total, int shown) {
        return "已有主题（共" + total + "，已列" + shown + "，省略" + (total - shown) + "）\n";
    }

    /**
     * 生成一个模型 turn 的说明，跳过 Task 内部工具的调用和结果。
     *
     * @param turn 模型 turn
     * @param included 实际纳入该请求的会话消息
     * @param runsById 每个 run 的状态
     * @param excerptChars 工具结果片段上限
     * @return 该 turn 的说明
     */
    static String turnBlock(ModelTurn turn, List<Evidence<SessionMessage>> included, Map<String, Run> runsById,
            int excerptChars) {
        return turnBlock(turn, included, runsById, excerptChars, new LinkedHashSet<>());
    }

    /**
     * 生成一个模型 turn 的说明，并记录说明中实际呈现的证据序号。
     *
     * @param turn 模型 turn
     * @param included 实际纳入该请求的会话消息
     * @param runsById 每个 run 的状态
     * @param excerptChars 工具结果片段上限
     * @param presented 接收实际呈现的证据序号
     * @return 该 turn 的说明
     */
    static String turnBlock(ModelTurn turn, List<Evidence<SessionMessage>> included, Map<String, Run> runsById,
            int excerptChars, Set<Long> presented) {
        StringBuilder text = new StringBuilder();
        long turnSequence = turn.reply().map(Evidence::sequence).orElse(0L);
        for (Evidence<SessionMessage> message : included) {
            String block = messageBlock(message);
            text.append(block);
            if (!block.isEmpty()) {
                presented.add(message.sequence());
            }
        }
        if (turn.reply().isEmpty()) {
            Optional<String> aborted = abortedReason(turn.runId(), runsById);
            text.append("[请求 ").append(turn.requestId()).append("] 未提交完整回复。");
            aborted.ifPresent(reason -> text.append(" 所属 run 已中止：").append(reason).append('。'));
            text.append('\n');
            return text.toString();
        }
        StoredModelReply reply = turn.reply().orElseThrow().value();
        Map<String, Evidence<ToolResult>> results = new LinkedHashMap<>();
        for (Evidence<ToolResult> evidence : turn.results()) {
            results.put(evidence.value().toolCallId(), evidence);
        }
        // 调用引用与消息中的调用块一一同序，先在原位置附上配对结果的证据号，再按批次返回回执。
        var calls = reply.toolCalls().iterator();
        for (ContentBlock block : reply.message().content()) {
            if (block instanceof TextBlock value) {
                text.append("[#").append(turnSequence).append("] 助手: ").append(value.text()).append('\n');
                presented.add(turnSequence);
            } else if (block instanceof ThinkingBlock value) {
                text.append("[#").append(turnSequence).append("] 思考: ").append(value.payload()).append('\n');
                presented.add(turnSequence);
            } else if (block instanceof ToolCallBlock value) {
                ToolCall call = calls.next();
                if (TaskToolNames.INTERNAL_TOOL_NAMES.contains(value.name())) {
                    continue;
                }
                Evidence<ToolResult> receipt = results.get(call.id());
                text.append("[#").append(turnSequence).append("] 调用 ").append(value.name()).append(" 参数 ")
                        .append(value.arguments());
                if (receipt == null) {
                    text.append("（尚未提交结果）");
                } else {
                    text.append("（回执 #").append(receipt.sequence()).append("）");
                }
                text.append('\n');
                presented.add(turnSequence);
            }
        }
        for (ToolCall call : reply.toolCalls()) {
            ToolCallBlock block = (ToolCallBlock) reply.message().content().get(call.blockIndex());
            Evidence<ToolResult> receipt = results.get(call.id());
            if (receipt != null && !TaskToolNames.INTERNAL_TOOL_NAMES.contains(block.name())) {
                text.append("[#").append(receipt.sequence()).append("] 结果 ").append(block.name()).append(' ')
                        .append(toolResultText(receipt.value(), excerptChars)).append('\n');
                presented.add(receipt.sequence());
            }
        }
        return text.toString();
    }

    /**
     * 生成一条孤立会话消息的说明。
     *
     * @param message 消息及其证据序号
     * @return 消息说明
     */
    static String messageBlock(Evidence<SessionMessage> message) {
        SessionMessage value = message.value();
        if (isTaskReminder(value)) {
            return "";
        }
        return "[#" + message.sequence() + "] " + value.source() + ": " + value.body() + "\n";
    }

    /**
     * 生成一条验收报告的说明。
     *
     * @param report 报告及其证据序号
     * @return 报告说明
     */
    static String reportBlock(Evidence<VerificationReport> report) {
        VerificationReport value = report.value();
        StringBuilder text = new StringBuilder();
        text.append("[#").append(report.sequence()).append("] 验收报告 ").append(value.verificationId())
                .append(value.passed() ? " 通过: " : " 未通过: ").append(value.summary()).append('\n');
        for (String item : value.evidence()) {
            text.append("  证据: ").append(item).append('\n');
        }
        return text.toString();
    }

    /**
     * 读取工具结果进入提炼输入的正文。
     *
     * @param result 完整结果
     * @param excerptChars 片段上限
     * @return 状态、来源、核对依据和有限正文
     */
    private static String toolResultText(ToolResult result, int excerptChars) {
        StringBuilder text = new StringBuilder();
        text.append("状态 ").append(result.status()).append(" 来源 ").append(result.source());
        result.exitCode().ifPresent(exit -> text.append(" 命令退出码 ").append(exit));
        result.evidence().ifPresent(evidence -> text.append(" 核对依据 ").append(evidence));
        text.append('\n');
        String output = result.output();
        if (output.length() <= excerptChars) {
            text.append(output);
        } else {
            int end = Character.isLowSurrogate(output.charAt(excerptChars)) ? excerptChars - 1 : excerptChars;
            text.append(output, 0, end).append("\n…（提炼片段已截断，原回执共 ").append(output.length())
                    .append(" 字符）");
        }
        return text.toString();
    }

    /**
     * 按实际纳入的模型请求归集消息。
     *
     * @param history 当前 History
     * @return 每个请求纳入的消息
     */
    static Map<String, List<Evidence<SessionMessage>>> includedEvidence(SessionHistory history) {
        Map<String, List<Evidence<SessionMessage>>> included = new LinkedHashMap<>();
        for (Evidence<SessionMessage> evidence : history.messages()) {
            evidence.value().includedModelRequestId().ifPresent(requestId -> included
                    .computeIfAbsent(requestId, ignored -> new ArrayList<>()).add(evidence));
        }
        return included;
    }

    /**
     * 归集 run 状态。
     *
     * @param history 当前 History
     * @return 每个 run 的状态
     */
    static Map<String, Run> runsById(SessionHistory history) {
        Map<String, Run> runs = new LinkedHashMap<>();
        for (Run run : history.runs()) {
            runs.put(run.id(), run);
        }
        return runs;
    }

    /**
     * 列出未纳入任何当前 turn 的消息，用于保留请求缺失时的原始要求。
     *
     * @param history 当前 History
     * @param included 每个请求纳入的消息
     * @return 未被当前 turn 纳入的消息
     */
    private static List<Evidence<SessionMessage>> orphanMessages(SessionHistory history) {
        Map<String, Boolean> turnRequests = new LinkedHashMap<>();
        for (ModelTurn turn : history.turns()) {
            turnRequests.put(turn.requestId(), Boolean.TRUE);
        }
        List<Evidence<SessionMessage>> orphans = new ArrayList<>();
        for (Evidence<SessionMessage> evidence : history.messages()) {
            Optional<String> requestId = evidence.value().includedModelRequestId();
            if (requestId.isEmpty() || !turnRequests.containsKey(requestId.orElseThrow())) {
                orphans.add(evidence);
            }
        }
        return List.copyOf(orphans);
    }

    /**
     * 读取所属 run 的中止原因。
     *
     * @param runId run ID
     * @param runsById run 状态
     * @return 中止原因，未中止时为空
     */
    private static Optional<String> abortedReason(String runId, Map<String, Run> runsById) {
        return Optional.ofNullable(runsById.get(runId))
                .filter(run -> run.status() == Run.Status.ABORTED)
                .map(run -> run.reason().orElse("未记录原因"));
    }

    /**
     * 判断消息是否为 Task 版本提醒。
     *
     * @param message 会话消息
     * @return 是 Task 提醒时为 true
     */
    private static boolean isTaskReminder(SessionMessage message) {
        return message.source() == SessionMessage.Source.HARNESS
                && message.body().startsWith(TaskToolNames.TASK_REMINDER_PREFIX);
    }

    /**
     * 返回适用范围标签。
     *
     * @param scope 适用范围
     * @return 共享或 Workspace 路径
     */
    private static String scopeLabel(Scope scope) {
        return scope.workspace().map(Path::toString).orElse("共享");
    }

    /**
     * 保存提炼提示的固定输入和实际呈现的证据序号。
     *
     * @param input 固定模型输入
     * @param evidenceSequences 说明文本中实际出现的证据序号
     */
    record Prompt(ModelInput input, List<Long> evidenceSequences) {

        /**
         * 保存提示材料。
         *
         * @param input 固定模型输入
         * @param evidenceSequences 说明文本中实际出现的证据序号
         */
        Prompt {
            Objects.requireNonNull(input, "input");
            evidenceSequences = List.copyOf(evidenceSequences);
        }
    }

    /**
     * 构造内部结构化输出工具 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode recordSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode items = properties.putObject("items");
        items.put("type", "array");
        ObjectNode item = items.putObject("items");
        item.put("type", "object");
        ObjectNode itemProperties = item.putObject("properties");
        ObjectNode topic = itemProperties.putObject("topic");
        topic.put("type", "string");
        topic.put("description", "稳定主题，用于合并同一事项；优先复用已有主题");
        ObjectNode scope = itemProperties.putObject("scope");
        scope.put("type", "string");
        ArrayNode allowed = scope.putArray("enum");
        allowed.add("shared");
        allowed.add("workspace");
        scope.put("description", "workspace 表示来源 Workspace（默认）；shared 表示明确适用于整个 Task 的共享范围");
        ObjectNode text = itemProperties.putObject("text");
        text.put("type", "string");
        text.put("description", "计划、进展、决策、阻塞或排查事实");
        ObjectNode evidence = itemProperties.putObject("evidenceSequences");
        evidence.put("type", "array");
        ObjectNode sequence = evidence.putObject("items");
        sequence.put("type", "integer");
        sequence.put("minimum", 1);
        evidence.put("minItems", 1);
        evidence.put("description", "支持该结论的原始证据序号");
        item.putArray("required").add("topic").add("scope").add("text").add("evidenceSequences");
        schema.putArray("required").add("items");
        return schema;
    }
}
