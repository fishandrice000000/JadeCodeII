package com.jadecode.harness.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 提供由 Harness 直接执行的上下文工具。
 * {@code read_tool_result} 按持久 Tool Call ID 从当前 History 读取完整工具结果，
 * 支持按偏移和长度分次读取大结果；{@code compact_context} 只在工具回执中登记压缩请求，
 * 由 Runtime 在批次收尾后的下一次模型请求前执行压缩。工具在 Harness 进程内执行，
 * 不登记 Sandbox 启动记录，也不产生文件或网络副作用，因此可直接提交最终结果。
 * 压缩请求从已提交 History 中识别：尚未被摘要覆盖的完整 turn 内出现已提交的压缩调用即为待执行。
 */
public final class HarnessContextTools {

    /** 读取完整工具结果的工具名。 */
    public static final String READ_TOOL_RESULT = "read_tool_result";

    /** 请求压缩较早会话历史的工具名。 */
    public static final String COMPACT_CONTEXT = "compact_context";

    /** 未指定长度时单次读取的字符数。 */
    public static final int DEFAULT_READ_LENGTH = 4000;

    /** 构造工具定义使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Harness 直接执行的工具定义，随模型请求一起声明。 */
    private static final List<ModelInput.ToolDefinition> DEFINITIONS = List.of(
            new ModelInput.ToolDefinition(READ_TOOL_RESULT,
                    "按持久 Tool Call ID 读取当前 History 中一条工具结果。大结果用 offset 与 length 分次读取，"
                            + "offset 从零开始；整条回执不超过当前片段额度，范围说明的结束位置即模型实际收到的末字符",
                    readResultSchema()),
            new ModelInput.ToolDefinition(COMPACT_CONTEXT,
                    "请求压缩较早的会话历史。压缩在当前工具批次收尾后、下一次模型请求组装前执行，"
                            + "已提交的近期完整批次保留原文",
                    emptySchema()));

    /** 读取已提交会话 History 的读取器。 */
    private final HistoryReader history;

    /** 读取当前已提交摘要，用于识别尚未覆盖的压缩请求。 */
    private final ContextSummaryStore summaries;

    /**
     * 创建 Harness 侧的上下文工具集。
     *
     * @param history 读取已提交会话 History 的读取器
     * @param summaries 读取最近已提交摘要的存储
     */
    public HarnessContextTools(HistoryReader history, ContextSummaryStore summaries) {
        this.history = Objects.requireNonNull(history, "history");
        this.summaries = Objects.requireNonNull(summaries, "summaries");
    }

    /**
     * 返回随模型请求声明的 Harness 工具定义。
     *
     * @return 工具名、用途和参数 Schema
     */
    public List<ModelInput.ToolDefinition> definitions() {
        return DEFINITIONS;
    }

    /**
     * 判断工具名是否由 Harness 直接执行。
     *
     * @param toolName 模型回复中的工具名
     * @return 属于本工具集时为 true
     */
    public boolean handles(String toolName) {
        return READ_TOOL_RESULT.equals(toolName) || COMPACT_CONTEXT.equals(toolName);
    }

    /**
     * 执行一条 Harness 工具调用并返回可提交的最终结果。
     * 参数错误、结果不属于当前 History 或偏移越界时返回失败结果，不抛出异常。
     * 回读分页按调用方给出的片段额度裁剪，使整条回执进入下一次模型输入时不因组装截断而丢失正文。
     *
     * @param toolCallId 该调用的持久 ID
     * @param block 根据持久引用读取的原始调用块
     * @param execution 本次执行使用的会话与角色历史
     * @param excerptChars 单条工具结果进入模型输入的片段字符上限，须为正数
     * @return 成功读取的片段或说明失败原因的结果
     * @throws IllegalArgumentException 工具名不由本工具集执行，或片段额度不为正数
     * @throws NoSuchElementException 会话不存在
     */
    public ToolResult execute(String toolCallId, ToolCallBlock block, Execution execution, int excerptChars) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(execution, "execution");
        if (excerptChars < 1) {
            throw new IllegalArgumentException("工具结果片段额度必须为正数");
        }
        if (READ_TOOL_RESULT.equals(block.name())) {
            return readToolResult(toolCallId, block, execution, excerptChars);
        }
        if (COMPACT_CONTEXT.equals(block.name())) {
            return compactionReceipt(toolCallId);
        }
        throw new IllegalArgumentException("未知的 Harness 工具: " + block.name());
    }

    /**
     * 查询当前 History 中是否有尚未被摘要覆盖的压缩请求。
     * 识别从最近已提交摘要的覆盖端点之后开始，只统计已有最终结果的压缩调用，
     * 因此重启后仍可按已提交记录继续执行请求的压缩。
     *
     * @param execution 本次推进使用的会话与角色历史
     * @return 存在待执行的压缩请求时为 true
     * @throws NoSuchElementException 会话不存在
     */
    public boolean compactionRequested(Execution execution) {
        return pendingCompactionRequest(execution).isPresent();
    }

    /**
     * 读取当前 History 中尚未被摘要覆盖的最后一个压缩请求所在 turn 的请求 ID。
     * 该 ID 用作本轮压缩的最小覆盖端点，使请求的处理状态不再依赖保留数自然覆盖其 turn。
     *
     * @param execution 本次推进使用的会话与角色历史
     * @return 待执行的压缩请求所在 turn 的请求 ID，没有待执行请求时为空
     * @throws NoSuchElementException 会话不存在
     */
    public Optional<String> pendingCompactionRequest(Execution execution) {
        Objects.requireNonNull(execution, "execution");
        if (execution.verificationId().isPresent()) {
            return Optional.empty();
        }
        SessionHistory committed = history.readHistory(execution.sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + execution.sessionId()));
        Optional<ContextSummary> latest = summaries.findLatest(execution.sessionId(), Optional.empty());
        boolean afterBoundary = latest.isEmpty();
        Optional<String> pending = Optional.empty();
        for (ModelTurn turn : committed.turns()) {
            if (!afterBoundary) {
                afterBoundary = turn.requestId().equals(latest.orElseThrow().coveredThroughRequestId());
                continue;
            }
            if (turn.reply().isEmpty()) {
                continue;
            }
            StoredModelReply reply = turn.reply().orElseThrow().value();
            for (ToolCall call : reply.toolCalls()) {
                if (!COMPACT_CONTEXT.equals(reply.resolveToolCall(call).name())) {
                    continue;
                }
                boolean settled = turn.results().stream()
                        .anyMatch(result -> result.value().toolCallId().equals(call.id()));
                if (settled) {
                    pending = Optional.of(turn.requestId());
                }
            }
        }
        return pending;
    }

    /**
     * 从当前 History 中读取一条工具结果的指定片段。
     * 先核对结果属于该会话的 Executor History，再从持久结果中按偏移和长度截取正文。
     *
     * @param toolCallId 该读取调用的持久 ID
     * @param block 原始调用块，携带目标结果 ID 与可选的偏移和长度
     * @param execution 本次执行使用的会话与角色历史
     * @param excerptChars 整条回执可用的字符额度
     * @return 结果片段或说明失败原因的结果
     * @throws NoSuchElementException 会话不存在
     */
    private ToolResult readToolResult(String toolCallId, ToolCallBlock block, Execution execution, int excerptChars) {
        if (execution.verificationId().isPresent()) {
            return failure(toolCallId, "验收 History 的结果回读随 SPEC 06 接入");
        }
        ObjectNode arguments = block.arguments();
        String resultId;
        int offset;
        int length;
        try {
            resultId = requireText(arguments, "toolCallId");
            offset = optionalInt(arguments, "offset", 0);
            length = optionalInt(arguments, "length", DEFAULT_READ_LENGTH);
        } catch (IllegalArgumentException invalid) {
            return failure(toolCallId, "参数错误: " + invalid.getMessage());
        }
        if (offset < 0) {
            return failure(toolCallId, "offset 不能为负数: " + offset);
        }
        if (length < 1) {
            return failure(toolCallId, "length 必须为正数: " + length);
        }
        SessionHistory committed = history.readHistory(execution.sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + execution.sessionId()));
        if (!belongsToHistory(committed, resultId)) {
            return failure(toolCallId, "Tool Call ID 不属于当前 History: " + resultId);
        }
        ToolResult result = history.readToolResult(resultId)
                .orElseThrow(() -> new IllegalStateException("结果缺失: " + resultId));
        String output = result.output();
        if (offset > output.length()) {
            return failure(toolCallId, "offset 超出结果长度 " + output.length() + ": " + offset);
        }
        int end = (int) Math.min((long) output.length(), (long) offset + length);
        String text = page(result, offset, end, output.substring(offset, end));
        for (int guard = 0; guard < 8 && text.length() > excerptChars && end > offset; guard++) {
            // 页头也占用片段额度，逐步收缩正文直到整条回执可完整进入下一次输入
            end = Math.max(offset, end - (text.length() - excerptChars));
            text = page(result, offset, end, output.substring(offset, end));
        }
        if (text.length() > excerptChars) {
            return new ToolResult(toolCallId, ToolResult.Status.SUCCESS, "工具结果 " + resultId + " 共 "
                    + output.length() + " 字符；当前片段额度不足以包含回执页头与正文。",
                    ToolResult.Source.HARNESS, Optional.empty());
        }
        return new ToolResult(toolCallId, ToolResult.Status.SUCCESS, text, ToolResult.Source.HARNESS, Optional.empty());
    }

    /**
     * 生成一页工具结果回执。范围说明中的结束位置是本次实际返回的最后一个字符位置。
     *
     * @param result 被读取的完整工具结果
     * @param offset 本次读取起点
     * @param end 本次读取终点，不含
     * @param content 本次返回的正文片段
     * @return 含目标结果信息、实际范围和正文的回执
     */
    private static String page(ToolResult result, int offset, int end, String content) {
        return "工具结果 " + result.toolCallId() + "（状态 " + result.status() + "，来源 " + result.source()
                + "，共 " + result.output().length() + " 字符）第 " + offset + " 至 " + end + " 字符:\n" + content;
    }

    /**
     * 核对目标结果是否属于已提交的当前 History。
     *
     * @param committed 已提交的会话历史
     * @param resultId 目标 Tool Call ID
     * @return 该历史中存在此调用的已提交结果时为 true
     */
    private static boolean belongsToHistory(SessionHistory committed, String resultId) {
        for (HistoryReader.ModelTurn turn : committed.turns()) {
            for (Evidence<ToolResult> evidence : turn.results()) {
                if (evidence.value().toolCallId().equals(resultId)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 生成压缩请求的工具回执。实际压缩由 Runtime 在批次收尾后的下一次模型请求前执行。
     *
     * @param toolCallId 该压缩调用的持久 ID
     * @return 成功回执，说明压缩的执行时点
     */
    private static ToolResult compactionReceipt(String toolCallId) {
        return new ToolResult(toolCallId, ToolResult.Status.SUCCESS,
                "压缩请求已收到；当前工具批次收尾后、下一次模型请求组装前执行一次上下文压缩。",
                ToolResult.Source.HARNESS, Optional.empty());
    }

    /**
     * 生成一条失败的工具结果。
     *
     * @param toolCallId 当前读取调用的持久 ID
     * @param message 失败原因
     * @return 由 Harness 记录的失败结果
     */
    private static ToolResult failure(String toolCallId, String message) {
        return new ToolResult(toolCallId, ToolResult.Status.FAILURE, message, ToolResult.Source.HARNESS,
                Optional.empty());
    }

    /**
     * 读取必填的非空文本参数。
     *
     * @param arguments 工具参数对象
     * @param name 参数名
     * @return 参数文本
     * @throws IllegalArgumentException 参数缺失、不是文本或为空白
     */
    private static String requireText(ObjectNode arguments, String name) {
        JsonNode value = arguments.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("缺少文本参数 " + name);
        }
        return value.asText();
    }

    /**
     * 读取可选的整数参数。
     *
     * @param arguments 工具参数对象
     * @param name 参数名
     * @param fallback 参数缺失时使用的默认值
     * @return 参数值或默认值
     * @throws IllegalArgumentException 参数不是整数
     */
    private static int optionalInt(ObjectNode arguments, String name, int fallback) {
        JsonNode value = arguments.get(name);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException("参数 " + name + " 必须是整数");
        }
        return value.asInt();
    }

    /**
     * 构造不接受参数的 Harness 工具 Schema。
     *
     * @return 空参数对象 Schema
     */
    private static ObjectNode emptySchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        schema.putArray("required");
        return schema;
    }

    /**
     * 构造 {@code read_tool_result} 的参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode readResultSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode resultId = properties.putObject("toolCallId");
        resultId.put("type", "string");
        resultId.put("description", "工具结果对应的持久 Tool Call ID，例如 call-run-1-t2-b0");
        ObjectNode offset = properties.putObject("offset");
        offset.put("type", "integer");
        offset.put("minimum", 0);
        offset.put("description", "读取起点，从零开始，缺省为 0");
        ObjectNode length = properties.putObject("length");
        length.put("type", "integer");
        length.put("minimum", 1);
        length.put("description", "本次读取的最大字符数，缺省为 " + DEFAULT_READ_LENGTH
                + "；整条回执仍受当前片段额度约束");
        schema.putArray("required").add("toolCallId");
        return schema;
    }
}
