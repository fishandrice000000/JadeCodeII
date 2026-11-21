package com.jadecode.harness.context;

import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 按完整工具批次边界压缩已提交 History，发布新的 Context Summary 与累计覆盖端点。
 * 每次压缩以上一份已提交摘要为基线，选取覆盖端点之后可用原文表达的历史前缀；
 * 默认保留最近若干个完整 turn 不进入摘要，配置为零时压缩全部完整 turn。
 * 摘要输入本身也按窗口限制选取能让摘要请求放得下的最长前缀，生成调用复用同一份固定输入。
 * 模型生成在数据库事务之外，发布时由 {@link ContextSummaryStore#publish} 核对基线、归属、
 * 推进顺序与批次完整性。生成失败按允许次数重试，仍失败时保留上一份已提交摘要。
 * 供应商声明输出被额度截断（例如 {@code max_tokens}）的摘要视为不可用，按失败回退而不是发布。
 */
public final class StandardContextCompactor implements ContextCompactor {

    /** 摘要提示中上一份摘要的标题。 */
    private static final String PREVIOUS_SUMMARY_HEADING = "已有摘要:\n";

    /** 摘要提示中新增历史的标题。 */
    private static final String NEW_HISTORY_HEADING = "\n\n新增历史:\n";

    /** 尚无上一份摘要时填入的占位文本。 */
    private static final String NO_SUMMARY = "（无）";

    /** 表示输出未完成、摘要不可发布的供应商结束原因。 */
    private static final Set<String> TRUNCATED_STOP_REASONS = Set.of("max_tokens",
            "model_context_window_exceeded");

    /** 读取已提交 History 的读取器。 */
    private final HistoryReader history;

    /** 读取与发布摘要的存储。 */
    private final ContextSummaryStore summaries;

    /** 生成摘要使用的模型适配器。 */
    private final ModelAdapter adapter;

    /** 摘要请求使用的模型路由，沿用当前角色的供应商、模型与会话标识，并使用独立输出上限。 */
    private final ModelInput.Options options;

    /** 摘要请求使用的专用系统指令。 */
    private final String instructions;

    /** 摘要请求与工具结果片段使用的限制。 */
    private final ContextAssembler.Limits limits;

    /** 每次压缩保留在摘要之外的最近完整 turn 数。 */
    private final int retainedCompleteTurns;

    /**
     * 创建按完整批次边界压缩已提交 History 的压缩器。
     *
     * @param history 读取已提交 History 的读取器
     * @param summaries 读取与发布摘要的存储
     * @param adapter 生成摘要使用的模型适配器
     * @param roleOptions 当前角色的请求配置，摘要沿用其中的供应商、模型与 Provider 会话标识
     * @param summaryOutputTokens 摘要请求独立使用的输出 token 上限
     * @param instructions 摘要请求使用的专用系统指令
     * @param limits 摘要输入窗口与工具结果片段限制
     * @param retainedCompleteTurns 保留在摘要之外的最近完整 turn 数，零表示全部压缩
     * @throws IllegalArgumentException 输出上限、保留数或窗口限制不合要求
     */
    public StandardContextCompactor(HistoryReader history, ContextSummaryStore summaries, ModelAdapter adapter,
            ModelInput.Options roleOptions, int summaryOutputTokens, String instructions,
            ContextAssembler.Limits limits, int retainedCompleteTurns) {
        this.history = Objects.requireNonNull(history, "history");
        this.summaries = Objects.requireNonNull(summaries, "summaries");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.instructions = Objects.requireNonNull(instructions, "instructions");
        this.limits = Objects.requireNonNull(limits, "limits");
        ModelInput.Options current = Objects.requireNonNull(roleOptions, "roleOptions");
        if (summaryOutputTokens < 1) {
            throw new IllegalArgumentException("摘要输出上限必须为正数");
        }
        if (retainedCompleteTurns < 0) {
            throw new IllegalArgumentException("保留的完整 turn 数不能为负数");
        }
        if (limits.inputWindowTokens() < 1 || limits.toolResultExcerptChars() < 1) {
            throw new IllegalArgumentException("输入窗口与片段上限必须为正数");
        }
        // 摘要沿用当前角色路由，只替换输出上限，保证 Provider 会话标识稳定
        this.options = new ModelInput.Options(current.provider(), current.model(), current.providerSessionId(),
                summaryOutputTokens);
        this.retainedCompleteTurns = retainedCompleteTurns;
    }

    /**
     * 选择可压缩的完整历史前缀并生成摘要。压缩请求按窗口限制选择能放下的完整 turn 前缀，
     * 各次尝试复用同一份输入；生成成功后与累计覆盖端点一起发布。Verifier 的独立
     * History 压缩随 SPEC 06 接入。
     *
     * @param execution 需要压缩的 Executor 会话历史
     * @param maxAttempts 本轮摘要生成允许的总尝试次数
     * @param minimumCoveredRequestId 本次必须覆盖的模型请求 ID，通常为主动压缩请求所在的完整 turn；
     *        指定时覆盖端点至少包含该请求，仍须落在完整批次末尾
     * @return 已提交、无需修改或生成失败的结果及当前最新已提交摘要
     * @throws IllegalArgumentException 允许的尝试次数小于一
     * @throws UnsupportedOperationException 请求属于需压缩独立 History 的 Verifier 执行
     * @throws NoSuchElementException 会话不存在，最小覆盖端点或摘要覆盖端点不属于该历史
     * @throws InterruptedException 生成摘要期间执行线程被中断
     */
    @Override
    public Result compact(Execution execution, int maxAttempts, Optional<String> minimumCoveredRequestId)
            throws InterruptedException {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(minimumCoveredRequestId, "minimumCoveredRequestId");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("摘要生成尝试次数必须为正数");
        }
        if (execution.verificationId().isPresent()) {
            throw new UnsupportedOperationException("Verifier 的独立 History 压缩随 SPEC 06 接入");
        }
        String sessionId = execution.sessionId();
        Optional<ContextSummary> latest = summaries.findLatest(sessionId, Optional.empty());
        SessionHistory committed = history.readHistory(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        List<ModelTurn> turns = committed.turns();
        int base = baseIndex(turns, latest);
        int floor = minimumCoveredRequestId.map(requestId -> requiredIndex(turns, requestId)).orElse(-1);
        if (floor >= 0 && floor <= base) {
            // 必须覆盖的请求已在摘要范围内，本轮无需再压缩
            return new Result(Status.UNCHANGED, latest);
        }
        List<Integer> boundaries = compressibleBoundaries(turns, base, retainedCompleteTurns, floor);
        if (boundaries.isEmpty()) {
            return new Result(Status.UNCHANGED, latest);
        }
        Map<String, List<SessionMessage>> includedByRequest = includedMessages(committed);
        Map<String, Run> runsById = runsById(committed);
        for (int index = boundaries.size() - 1; index >= 0; index--) {
            int end = boundaries.get(index);
            String transcript = transcript(turns.subList(base + 1, end + 1), includedByRequest, runsById);
            ModelInput input = summaryInput(latest, transcript);
            if (ContextTokenEstimator.estimateInput(input) > limits.inputWindowTokens()) {
                // 当前前缀放不进摘要请求窗口，改选更短的完整 turn 前缀
                continue;
            }
            return generate(execution, latest, turns.get(end), input, maxAttempts);
        }
        return new Result(Status.UNCHANGED, latest);
    }

    /**
     * 定位上一份摘要覆盖端点在历史中的位置。尚无摘要时返回负一，从历史起点开始压缩。
     *
     * @param turns 已提交的 Executor 模型 turn
     * @param latest 最近已提交的摘要
     * @return 覆盖端点的下标，尚无摘要时为负一
     * @throws NoSuchElementException 摘要覆盖端点不属于该历史
     */
    private static int baseIndex(List<ModelTurn> turns, Optional<ContextSummary> latest) {
        if (latest.isEmpty()) {
            return -1;
        }
        String boundary = latest.orElseThrow().coveredThroughRequestId();
        for (int index = 0; index < turns.size(); index++) {
            if (turns.get(index).requestId().equals(boundary)) {
                return index;
            }
        }
        throw new NoSuchElementException("摘要覆盖端点不属于该历史: " + boundary);
    }

    /**
     * 定位必须覆盖的模型请求在历史中的下标。
     *
     * @param turns 已提交的 Executor 模型 turn
     * @param requestId 必须覆盖的模型请求 ID
     * @return 该请求所在 turn 的下标
     * @throws NoSuchElementException 请求不属于该历史
     */
    private static int requiredIndex(List<ModelTurn> turns, String requestId) {
        for (int index = 0; index < turns.size(); index++) {
            if (turns.get(index).requestId().equals(requestId)) {
                return index;
            }
        }
        throw new NoSuchElementException("必须覆盖的模型请求不属于该历史: " + requestId);
    }

    /**
     * 列出可作为覆盖端点的完整 turn 下标，并去掉需要保留原文的最近若干个完整 turn。
     * 指定必须覆盖的请求时，端点至少包含该请求，因此保留数不会让请求停留在摘要之外。
     * 端点必须位于完整工具批次末尾，因此残缺 turn 只会出现在被覆盖的区间中间。
     *
     * @param turns 已提交的 Executor 模型 turn
     * @param base 上一份摘要覆盖端点的下标，尚无摘要时为负一
     * @param retained 保留在摘要之外的最近完整 turn 数
     * @param floor 必须覆盖的请求下标，无需覆盖时为负一
     * @return 按历史顺序排列的候选端点下标
     */
    private static List<Integer> compressibleBoundaries(List<ModelTurn> turns, int base, int retained, int floor) {
        List<Integer> complete = new ArrayList<>();
        for (int index = base + 1; index < turns.size(); index++) {
            if (ContextTexts.isCompleteBatch(turns.get(index))) {
                complete.add(index);
            }
        }
        if (complete.isEmpty()) {
            return List.of();
        }
        int desiredPosition = complete.size() - 1 - retained;
        if (desiredPosition < 0) {
            if (floor < 0) {
                return List.of();
            }
            desiredPosition = 0;
        }
        int desired = complete.get(desiredPosition);
        if (floor >= 0 && desired < floor) {
            // 主动请求所在的 turn 必须被覆盖，把端点扩展到该 turn 起的首个完整批次
            desired = -1;
            for (int index : complete) {
                if (index >= floor) {
                    desired = index;
                    break;
                }
            }
            if (desired < 0) {
                return List.of();
            }
        }
        int lower = floor >= 0 ? floor : base + 1;
        List<Integer> boundaries = new ArrayList<>();
        for (int index : complete) {
            if (index >= lower && index <= desired) {
                boundaries.add(index);
            }
        }
        return List.copyOf(boundaries);
    }

    /**
     * 生成摘要请求的输入：上一份摘要与本次新增的完整历史前缀。
     *
     * @param latest 最近已提交的摘要
     * @param transcript 本次新增前缀的说明文本
     * @return 空工具列表的摘要模型输入
     */
    private ModelInput summaryInput(Optional<ContextSummary> latest, String transcript) {
        String body = PREVIOUS_SUMMARY_HEADING + latest.map(ContextSummary::text).orElse(NO_SUMMARY)
                + NEW_HISTORY_HEADING + transcript;
        Message message = new Message(Message.Role.USER, List.of(new TextBlock(body)),
                Optional.of(SessionMessage.Source.HARNESS));
        return new ModelInput(options, instructions, List.of(message), List.of());
    }

    /**
     * 在固定输入上按允许次数生成摘要，成功后发布新的摘要与覆盖端点。
     * 摘要生成失败的可重试错误在同一输入上继续尝试，不可重试错误立即停止。
     * 发布基线已被推进时丢弃候选并返回最新已提交摘要。
     *
     * @param execution 本次压缩使用的执行描述
     * @param latest 生成摘要时使用的上一份摘要
     * @param boundary 本次候选覆盖端点所在的模型 turn
     * @param input 固定的摘要请求输入
     * @param maxAttempts 本次允许的总尝试次数
     * @return 本次压缩结果
     * @throws InterruptedException 生成摘要期间执行线程被中断
     */
    private Result generate(Execution execution, Optional<ContextSummary> latest, ModelTurn boundary,
            ModelInput input, int maxAttempts) throws InterruptedException {
        String sessionId = execution.sessionId();
        String requestId = "compact-" + sessionId + "-" + boundary.requestId();
        ModelRequest request = new ModelRequest(requestId, execution.runId(), execution.verificationId(),
                boundary.turnNumber(), input);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            AttemptResult result = adapter.complete(request, attempt, update -> {
            });
            if (result instanceof Success success) {
                if (success.stopReason().filter(TRUNCATED_STOP_REASONS::contains).isPresent()) {
                    // 输出被供应商截断，摘要会丢失已在原始 History 中的信息；同一输入重试仍会截断
                    return new Result(Status.FAILED, summaries.findLatest(sessionId, Optional.empty()));
                }
                String text = summaryText(success.reply());
                if (text.isBlank()) {
                    // 空白摘要不可用，按一次失败的生成处理
                    continue;
                }
                ContextSummary candidate = new ContextSummary(sessionId, Optional.empty(),
                        boundary.requestId(), text);
                try {
                    if (summaries.publish(candidate, latest.map(ContextSummary::coveredThroughRequestId))) {
                        return new Result(Status.COMMITTED, summaries.findLatest(sessionId, Optional.empty()));
                    }
                } catch (IllegalArgumentException invalidBoundary) {
                    return new Result(Status.FAILED, summaries.findLatest(sessionId, Optional.empty()));
                }
                // 基线已被其他摘要推进，丢弃候选并继续使用最新已提交摘要
                return new Result(Status.UNCHANGED, summaries.findLatest(sessionId, Optional.empty()));
            }
            if (!((Failure) result).retryable()) {
                break;
            }
        }
        return new Result(Status.FAILED, summaries.findLatest(sessionId, Optional.empty()));
    }

    /**
     * 提取摘要回复中的正文块，按原顺序以换行连接。
     *
     * @param reply 摘要模型交付的完整回复
     * @return 去掉首尾空白后的摘要正文
     */
    private static String summaryText(Message reply) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : reply.content()) {
            if (block instanceof TextBlock value) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(value.text());
            }
        }
        return text.toString().strip();
    }

    /**
     * 生成参与摘要的历史前缀说明。已纳入该 turn 的用户与 Harness 消息、助手正文和工具调用、
     * 已提交的工具结果以及工具结果缺失时的未确定说明都按顺序写入。
     * 中止 run 中残缺的 turn 额外携带持久化的中止原因。
     *
     * @param turns 参与本次摘要的模型 turn，按历史顺序排列
     * @param includedByRequest 每个模型请求实际纳入的会话消息
     * @param runsById 每个 run 的已提交状态
     * @return 供摘要模型阅读的历史说明
     */
    private String transcript(List<ModelTurn> turns, Map<String, List<SessionMessage>> includedByRequest,
            Map<String, Run> runsById) {
        StringBuilder transcript = new StringBuilder();
        for (ModelTurn turn : turns) {
            for (SessionMessage message : includedByRequest.getOrDefault(turn.requestId(), List.of())) {
                transcript.append("【用户消息 #").append(message.number()).append("（")
                        .append(message.source()).append("）】\n").append(message.body()).append('\n');
            }
            if (turn.reply().isEmpty()) {
                transcript.append("【模型请求 ").append(turn.requestId()).append(" 未提交完整回复】\n");
                appendAbortFact(transcript, turn, runsById);
                continue;
            }
            List<ToolCall> calls = turn.reply().orElseThrow().value().toolCalls();
            transcript.append("【助手回复 ").append(turn.requestId()).append("】\n");
            Message message = turn.reply().orElseThrow().value().message();
            int callIndex = 0;
            for (ContentBlock block : message.content()) {
                if (block instanceof TextBlock text) {
                    transcript.append(text.text()).append('\n');
                } else if (block instanceof ToolCallBlock callBlock) {
                    ToolCall call = calls.get(callIndex++);
                    transcript.append("工具调用 ").append(callBlock.name()).append(" [").append(call.id())
                            .append("]: ").append(callBlock.arguments()).append('\n');
                }
            }
            List<ToolResult> results = turn.results().stream().map(HistoryReader.Evidence::value).toList();
            boolean missing = false;
            for (ToolCall call : calls) {
                Optional<ToolResult> result = results.stream()
                        .filter(saved -> saved.toolCallId().equals(call.id())).findFirst();
                if (result.isPresent()) {
                    transcript.append("【工具结果 ").append(call.id()).append("】\n")
                            .append(ContextTexts.toolResultForModel(result.orElseThrow(),
                                    limits.toolResultExcerptChars()))
                            .append('\n');
                } else {
                    missing = true;
                    transcript.append("【工具结果 ").append(call.id()).append("】未提交，保持结果未知\n");
                }
            }
            if (missing) {
                appendAbortFact(transcript, turn, runsById);
            }
        }
        return transcript.toString();
    }

    /**
     * 在残缺 turn 之后写入所属 run 的持久中止事实。
     *
     * @param transcript 正在生成的说明文本
     * @param turn 残缺的模型 turn
     * @param runsById 每个 run 的已提交状态
     */
    private static void appendAbortFact(StringBuilder transcript, ModelTurn turn, Map<String, Run> runsById) {
        Run run = runsById.get(turn.runId());
        if (run != null && run.status() == Run.Status.ABORTED) {
            transcript.append("【中止事实】所属 run 已中止：").append(run.reason().orElse("未记录原因"))
                    .append('\n');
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
     * 按 run ID 归集已提交的 run 状态。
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
}
