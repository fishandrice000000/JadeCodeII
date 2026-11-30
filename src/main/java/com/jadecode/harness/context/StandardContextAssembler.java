package com.jadecode.harness.context;

import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.context.ContextSummaryStore.SummaryAppendix;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInputTokenEstimator;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskContextSnapshot.Injection;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * 基于已提交 History 和最近已提交 Context Summary 组装模型请求。
 * 先放摘要，再按历史位置重放各 Turn 的 Task 自动快照、实际纳入的用户与 Harness 消息、助手回复和配对工具结果。
 * 本次新注入的 Task 快照位于保留历史之后、本次纳入的待处理消息之前。
 * 摘要覆盖范围内的消息不再重复出现，按 Q130 从中止 run 带入的消息只在实际纳入的位置出现。
 * 工具结果正文过大时提供有限片段和持久 Tool Call ID，完整结果仍可通过 History 读取。
 * 请求的输入按字符估算 token 占用，供 Runtime 触发压缩或中止。
 */
public final class StandardContextAssembler implements ContextAssembler {

    /** Executor 解释自动快照的固定指令，适用范围和证据规则遵循 Q108。 */
    private static final String TASK_CONTEXT_INSTRUCTIONS = """
            【Harness Task 自动快照】内是当前 Workspace 适用的 Task 记忆。最近一次自动快照完整替代同一 Task 的旧快照，
            缺少的旧条目已退出当前 Task 记忆。旧快照用于理解当时的执行。
            Task、Context Summary 和近期 History 冲突时，先判断证据对当前交付和 Workspace 的适用范围，
            再采用最新且直接相关的证据。证据不足时核对现场。共享目标与约束遵循用户明确设定的适用范围。""";

    /** 读取已提交会话历史的读取器。 */
    private final HistoryReader history;

    /** 读取每个历史作用域最近已提交的摘要。 */
    private final ContextSummaryStore summaries;

    /** 在计算占用前调整模型输入，普通组装直接使用原输入。 */
    private final BiFunction<Request, ModelInput, ModelInput> configureInput;

    /**
     * 创建基于已提交记录组装上下文的组装器。
     *
     * @param history 读取已提交会话历史的读取器
     * @param summaries 读取最近已提交摘要的存储
     */
    public StandardContextAssembler(HistoryReader history, ContextSummaryStore summaries) {
        this(history, summaries, (request, input) -> input);
    }

    /**
     * 创建组装器，并允许调用方在估算上下文和持久化之前调整展开的输入。
     *
     * @param history 读取已提交会话历史的读取器
     * @param summaries 读取最近已提交摘要的存储
     * @param configureInput 接收本次组装请求和展开的输入，返回实际用于占用检查的输入
     */
    public StandardContextAssembler(HistoryReader history, ContextSummaryStore summaries,
            BiFunction<Request, ModelInput, ModelInput> configureInput) {
        this.history = Objects.requireNonNull(history, "history");
        this.summaries = Objects.requireNonNull(summaries, "summaries");
        this.configureInput = Objects.requireNonNull(configureInput, "configureInput");
    }

    /**
     * 按角色组装下一个模型请求，Executor 同时重放已提交的自动快照并定位本次新增快照。
     *
     * @param request 当前角色、模型配置及 Executor 本次可纳入的待处理消息
     * @return 组装后的输入、纳入的消息 ID、窗口占用和可选的自动注入位置
     * @throws IllegalArgumentException 限制取值不合法，Verifier 请求归属不符或携带 Executor 的消息或快照
     * @throws NoSuchElementException 会话或验收不存在，或摘要边界不属于该历史
     */
    @Override
    public Assembly assemble(Request request) {
        Objects.requireNonNull(request, "request");
        Limits limits = request.limits();
        validateLimits(limits);
        String sessionId = request.execution().sessionId();
        SessionHistory committed = history.readHistory(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        List<Message> messages = new ArrayList<>();
        List<ModelTurn> turns;
        Optional<ContextSummary> summary;
        Map<String, List<SessionMessage>> includedByRequest;
        Map<String, Run> runsById;
        Map<String, TaskContextSnapshot> injections;
        String instructions = request.systemInstructions();
        if (request.verification().isPresent()) {
            VerificationRun verification = request.verification().orElseThrow();
            if (request.execution().verificationId().isEmpty()
                    || !request.execution().verificationId().orElseThrow().equals(verification.id())) {
                throw new IllegalArgumentException("Verifier 请求与验收执行描述不一致");
            }
            if (!request.pendingMessages().isEmpty() || request.taskMemory().isPresent()) {
                throw new IllegalArgumentException("Verifier 请求不能携带待处理会话消息或 Task 快照");
            }
            messages.add(verificationTask(verification, committed));
            summary = summaries.findLatest(sessionId, Optional.of(verification.id()));
            turns = history.readVerifierHistory(verification.id());
            includedByRequest = Map.of();
            runsById = Map.of();
            injections = Map.of();
        } else {
            if (request.execution().verificationId().isPresent()) {
                throw new IllegalArgumentException("Verifier 执行缺少正式验收资料");
            }
            summary = summaries.findLatest(sessionId, Optional.empty());
            turns = committed.turns();
            includedByRequest = includedMessages(committed);
            runsById = runsById(committed);
            injections = history.readTaskContextInjections(sessionId,
                    summary.map(ContextSummary::coveredThroughRequestId));
            instructions += "\n\n" + TASK_CONTEXT_INSTRUCTIONS;
        }
        summary.ifPresent(value -> messages.add(summaryMessage(value)));
        int firstTurn = firstTurnAfter(turns, summary);
        TaskContextSnapshot lastInjection = null;
        for (int index = firstTurn; index < turns.size(); index++) {
            ModelTurn turn = turns.get(index);
            TaskContextSnapshot saved = injections.get(turn.requestId());
            if (saved != null) {
                messages.add(saved.message());
                lastInjection = saved;
            }
            appendTurn(messages, turn, includedByRequest, runsById, limits.toolResultExcerptChars());
        }
        Optional<Injection> taskInjection = appendTaskContext(messages, request.taskMemory(), lastInjection);
        for (SessionMessage pending : request.pendingMessages()) {
            messages.add(new Message(Message.Role.USER, List.of(new TextBlock(pending.body())),
                    Optional.of(pending.source())));
        }
        ModelInput input = configureInput.apply(request,
                new ModelInput(request.options(), instructions, messages, request.tools()));
        int estimated = estimate(input, turns);
        return new Assembly(input, request.pendingMessages().stream().map(SessionMessage::id).toList(), estimated,
                windowStatus(estimated, limits), taskInjection);
    }

    /**
     * 读取当前摘要之后最后一次已提交的自动快照。
     *
     * @param sessionId 当前 Executor 的会话 ID
     * @return 最近仍可按原文重放的自动快照，无该快照时为空
     */
    @Override
    public Optional<TaskContextSnapshot> lastVisibleTaskContext(String sessionId) {
        Optional<String> boundary = summaries.findLatest(sessionId, Optional.empty())
                .map(ContextSummary::coveredThroughRequestId);
        return Optional.ofNullable(history.readTaskContextInjections(sessionId, boundary).lastEntry())
                .map(Map.Entry::getValue);
    }

    /**
     * 在保留历史末尾追加新选定的完整快照，最近自动注入与选定版本一致时沿用原位置。
     *
     * @param messages 已放入摘要和保留历史的有序输入消息
     * @param selected 本次选定的 Task 快照
     * @param lastInjection 有效历史的最近一次自动注入，没有该快照时为空引用
     * @return 新增快照在输入中的位置，本次无需注入时为空
     */
    private static Optional<Injection> appendTaskContext(List<Message> messages, Optional<TaskContextSnapshot> selected,
            TaskContextSnapshot lastInjection) {
        return selected.filter(snapshot -> lastInjection == null || !snapshot.taskId().equals(lastInjection.taskId())
                || snapshot.version() != lastInjection.version()).map(snapshot -> {
                    int messageIndex = messages.size();
                    messages.add(snapshot.message());
                    return new Injection(snapshot.taskId(), snapshot.version(), messageIndex);
                });
    }

    /**
     * 估算本次输入占用的 token 数。
     * 当上一份已提交请求的供应商、模型、系统指令和工具定义与本次一致，且它的消息序列原样保留在
     * 本次输入开头时，以上次实测输入量加上新增消息的估算作为结果；否则对整份输入重新估算。
     * 压缩替换历史前缀、请求配置变化或实测用量缺失时都会回到整份估算。
     *
     * @param input 本次组装完成的输入
     * @param turns 本次历史作用域中已提交的模型 turn
     * @return 估算的输入 token 数
     */
    private int estimate(ModelInput input, List<ModelTurn> turns) {
        Optional<ModelTurn> lastCompleted = lastCompletedTurn(turns);
        if (lastCompleted.isEmpty()) {
            return ModelInputTokenEstimator.estimateInput(input);
        }
        Optional<HistoryReader.MeasuredInput> measured = history.readMeasuredInput(
                lastCompleted.orElseThrow().requestId());
        if (measured.isEmpty() || measured.orElseThrow().inputTokens().isEmpty()) {
            return ModelInputTokenEstimator.estimateInput(input);
        }
        ModelInput previous = measured.orElseThrow().input();
        if (!previous.options().provider().equals(input.options().provider())
                || !previous.options().model().equals(input.options().model())
                || !previous.systemInstructions().equals(input.systemInstructions())
                || !previous.tools().equals(input.tools())) {
            return ModelInputTokenEstimator.estimateInput(input);
        }
        List<Message> previousMessages = previous.messages();
        if (previousMessages.size() > input.messages().size()
                || !previousMessages.equals(input.messages().subList(0, previousMessages.size()))) {
            return ModelInputTokenEstimator.estimateInput(input);
        }
        long added = ModelInputTokenEstimator.estimateMessages(
                input.messages().subList(previousMessages.size(), input.messages().size()));
        long total = measured.orElseThrow().inputTokens().orElseThrow() + added;
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /**
     * 查找历史中最后一个已提交完整回复的模型 turn。
     *
     * @param turns 已提交的 Executor 模型 turn
     * @return 最后一个有回复的 turn，尚无完整回复时为空
     */
    private static Optional<ModelTurn> lastCompletedTurn(List<ModelTurn> turns) {
        for (int index = turns.size() - 1; index >= 0; index--) {
            if (turns.get(index).reply().isPresent()) {
                return Optional.of(turns.get(index));
            }
        }
        return Optional.empty();
    }

    /**
     * 校验窗口与片段限制的取值关系。
     *
     * @param limits 本次组装使用的限制
     * @throws IllegalArgumentException 输入窗口或片段上限小于一，或压缩阈值不在输入窗口内
     */
    private static void validateLimits(Limits limits) {
        if (limits.inputWindowTokens() < 1) {
            throw new IllegalArgumentException("输入窗口必须为正数");
        }
        if (limits.compactionThresholdTokens() < 1
                || limits.compactionThresholdTokens() > limits.inputWindowTokens()) {
            throw new IllegalArgumentException("压缩阈值须为正数且不超过输入窗口");
        }
        if (limits.toolResultExcerptChars() < 1) {
            throw new IllegalArgumentException("工具结果片段上限必须为正数");
        }
    }

    /**
     * 生成 Verifier 的固定验收任务消息，包含冻结要求、交付目标和验收条件。
     * 该消息位于每次 Verifier 输入开头，不进入摘要覆盖范围，因此压缩后仍保留。
     *
     * @param verification 本次正式验收的受理资料
     * @param committed 已提交的会话历史，用于按消息 ID 读取冻结要求正文
     * @return 保留 Harness 来源的验收任务消息
     * @throws NoSuchElementException 冻结的要求消息不存在
     */
    private static Message verificationTask(VerificationRun verification, SessionHistory committed) {
        Map<String, SessionMessage> byId = new LinkedHashMap<>();
        for (HistoryReader.Evidence<SessionMessage> evidence : committed.messages()) {
            byId.put(evidence.value().id(), evidence.value());
        }
        StringBuilder text = new StringBuilder();
        text.append("验收任务 ").append(verification.id()).append('\n')
                .append("交付目标:\n").append(verification.delivery().goal()).append('\n')
                .append("验收条件:\n");
        for (String criterion : verification.delivery().acceptanceCriteria()) {
            text.append("- ").append(criterion).append('\n');
        }
        text.append("冻结的用户要求（按会话顺序）:\n");
        for (String messageId : verification.requirementMessageIds()) {
            SessionMessage message = byId.get(messageId);
            if (message == null) {
                throw new NoSuchElementException("要求消息不存在: " + messageId);
            }
            text.append("【消息 #").append(message.number()).append("】\n")
                    .append(message.body()).append('\n');
        }
        text.append("请在验收副本中独立检查代码、Diff、构建和测试证据，"
                + "并使用 submit_verification_report 提交结构化结论。");
        return new Message(Message.Role.USER, List.of(new TextBlock(text.toString())),
                Optional.of(SessionMessage.Source.HARNESS));
    }

    /**
     * 把已发布的正文和文件清单合并成一条正式请求消息。读取清单在写入清单之前，空组省略。
     *
     * @param summary 同一事务提交的正文、文件清单与端点
     * @return 保留 Harness 来源的摘要消息
     */
    private static Message summaryMessage(ContextSummary summary) {
        SummaryAppendix appendix = summary.appendix();
        StringBuilder text = new StringBuilder("上下文摘要:\n").append(summary.body());
        appendFileList(text, "read-files", appendix.readFiles());
        appendFileList(text, "modified-files", appendix.writtenFiles());
        return new Message(Message.Role.USER, List.of(new TextBlock(text.toString())),
                Optional.of(SessionMessage.Source.HARNESS));
    }

    /**
     * 将非空文件清单追加到正文之后，每行呈现一个路径。
     *
     * @param text 用来组装摘要的文本
     * @param tag 标记读取或写入清单的标签名
     * @param paths 已排序的路径列表
     */
    private static void appendFileList(StringBuilder text, String tag, List<String> paths) {
        if (!paths.isEmpty()) {
            text.append("\n\n<").append(tag).append(">\n").append(String.join("\n", paths))
                    .append("\n</").append(tag).append('>');
        }
    }

    /**
     * 按实际纳入的模型请求 ID 归集会话消息，保持会话消息序号顺序。
     *
     * @param committed 已提交的会话历史
     * @return 每个模型请求实际纳入的消息
     */
    private static Map<String, List<SessionMessage>> includedMessages(SessionHistory committed) {
        Map<String, List<SessionMessage>> byRequest = new LinkedHashMap<>();
        for (HistoryReader.Evidence<SessionMessage> evidence : committed.messages()) {
            SessionMessage message = evidence.value();
            message.includedModelRequestId().ifPresent(requestId -> byRequest
                    .computeIfAbsent(requestId, ignored -> new ArrayList<>()).add(message));
        }
        return byRequest;
    }

    /**
     * 按 run ID 归集已提交的 run 状态，用于说明中止事实。
     *
     * @param committed 已提交的会话历史
     * @return 每个 run 的状态
     */
    private static Map<String, Run> runsById(SessionHistory committed) {
        Map<String, Run> byId = new LinkedHashMap<>();
        for (Run run : committed.runs()) {
            byId.put(run.id(), run);
        }
        return byId;
    }

    /**
     * 定位摘要覆盖边界之后的首个模型 turn。尚无摘要时从历史起点开始。
     *
     * @param turns 已提交的 Executor 模型 turn
     * @param summary 最近已提交的摘要
     * @return 首个需要按原文进入输入的 turn 下标
     * @throws NoSuchElementException 摘要的覆盖端点不在该历史中
     */
    private static int firstTurnAfter(List<ModelTurn> turns, Optional<ContextSummary> summary) {
        if (summary.isEmpty()) {
            return 0;
        }
        String boundary = summary.orElseThrow().coveredThroughRequestId();
        for (int index = 0; index < turns.size(); index++) {
            if (turns.get(index).requestId().equals(boundary)) {
                return index + 1;
            }
        }
        throw new NoSuchElementException("摘要覆盖端点不属于该历史: " + boundary);
    }

    /**
     * 把一个模型 turn 追加为纳入的消息、助手回复和配对的工具结果。
     * 回复缺失时写入 Harness 说明，已中止 run 的请求由此保留当时已纳入的要求和中止事实。
     *
     * @param messages 组装中的有序消息
     * @param turn 该次模型请求的已提交回复与工具结果
     * @param includedByRequest 每个模型请求实际纳入的会话消息
     * @param runsById 每个 run 的已提交状态
     * @param excerptChars 单条工具结果的片段字符上限
     */
    private static void appendTurn(List<Message> messages, ModelTurn turn,
            Map<String, List<SessionMessage>> includedByRequest, Map<String, Run> runsById, int excerptChars) {
        for (SessionMessage included : includedByRequest.getOrDefault(turn.requestId(), List.of())) {
            messages.add(new Message(Message.Role.USER, List.of(new TextBlock(included.body())),
                    Optional.of(included.source())));
        }
        if (turn.reply().isEmpty()) {
            Optional<String> abortedReason = abortedRunReason(turn.runId(), runsById);
            messages.add(new Message(Message.Role.USER,
                    List.of(new TextBlock(ContextTexts.unfinishedTurnNote(turn, abortedReason))),
                    Optional.of(SessionMessage.Source.HARNESS)));
            return;
        }
        messages.add(turn.reply().orElseThrow().value().message());
        List<ToolCall> calls = turn.reply().orElseThrow().value().toolCalls();
        if (calls.isEmpty()) {
            return;
        }
        List<ToolResult> results = turn.results().stream().map(HistoryReader.Evidence::value).toList();
        List<com.jadecode.harness.model.ContentBlock> blocks = new ArrayList<>();
        for (ToolCall call : calls) {
            String content = resultOf(call, results)
                    .map(result -> ContextTexts.toolResultForModel(
                            turn.reply().orElseThrow().value().resolveToolCall(call).name(),
                            result, excerptChars))
                    .orElseGet(() -> ContextTexts.missingToolResult(call));
            blocks.add(new ToolResultContent(callProviderId(turn, call), content));
        }
        messages.add(new Message(Message.Role.USER, List.copyOf(blocks), Optional.empty()));
        if (results.size() != calls.size()) {
            // 残缺批次说明所属 run 的中止事实，缺失结果保持未知
            Optional<String> abortedReason = abortedRunReason(turn.runId(), runsById);
            if (abortedReason.isPresent()) {
                messages.add(new Message(Message.Role.USER,
                        List.of(new TextBlock(ContextTexts.abortedBatchNote(abortedReason))),
                        Optional.of(SessionMessage.Source.HARNESS)));
            }
        }
    }

    /**
     * 读取所属 run 已中止时的持久原因。
     *
     * @param runId 待读取的 run ID
     * @param runsById 每个 run 的已提交状态
     * @return 中止原因，run 未中止或缺省时为空
     */
    private static Optional<String> abortedRunReason(String runId, Map<String, Run> runsById) {
        return Optional.ofNullable(runsById.get(runId))
                .filter(run -> run.status() == Run.Status.ABORTED)
                .map(run -> run.reason().orElse("未记录原因"));
    }

    /**
     * 按持久调用 ID 查找该 turn 的已提交结果。
     *
     * @param call 待查找的调用引用
     * @param results 该 turn 已提交的工具结果
     * @return 对应的最终结果，尚未提交时为空
     */
    private static Optional<ToolResult> resultOf(ToolCall call, List<ToolResult> results) {
        return results.stream().filter(result -> result.toolCallId().equals(call.id())).findFirst();
    }

    /**
     * 读取调用块在供应商协议中使用的配对标识。
     *
     * @param turn 调用所属的模型 turn
     * @param call 待读取的调用引用
     * @return 原回复块携带的供应商调用 ID
     */
    private static String callProviderId(ModelTurn turn, ToolCall call) {
        return turn.reply().orElseThrow().value().resolveToolCall(call).providerCallId();
    }

    /**
     * 按估算占用判定窗口状态。
     *
     * @param estimated 估算的输入 token 数
     * @param limits 本次组装使用的限制
     * @return 未达阈值、达到压缩阈值或超过输入窗口
     */
    private static WindowStatus windowStatus(int estimated, Limits limits) {
        if (estimated > limits.inputWindowTokens()) {
            return WindowStatus.OVER_LIMIT;
        }
        if (estimated >= limits.compactionThresholdTokens()) {
            return WindowStatus.COMPACTION_RECOMMENDED;
        }
        return WindowStatus.WITHIN_THRESHOLD;
    }
}
