package com.jadecode.harness.context;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolContracts;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 执行 Harness 上下文工具。read_log 从当前角色历史读取已提交 Shell 日志的一页。
 * compact_context 登记压缩请求，由 Runtime 在批次收尾后的模型请求边界处理。
 */
public final class HarnessContextTools {

    /** 读取一次 Shell 命令已存日志的工具名。 */
    public static final String READ_LOG = "read_log";

    /** 请求压缩较早会话历史的工具名。 */
    public static final String COMPACT_CONTEXT = "compact_context";

    /** 构造工具定义使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Harness 直接执行的工具定义，随模型请求一起声明。 */
    private static final List<ModelInput.ToolDefinition> DEFINITIONS = List.of(
            ToolContracts.definition(READ_LOG),
            new ModelInput.ToolDefinition(COMPACT_CONTEXT,
                    "请求压缩较早的会话历史。压缩在当前工具批次收尾后、下一次模型请求组装前执行，"
                            + "已提交的近期完整批次保留原文",
                    emptySchema()));

    /** 读取已提交会话 History 的读取器。 */
    private final HistoryReader history;

    /**
     * 创建 Harness 侧的上下文工具集。
     *
     * @param history 读取已提交会话 History 的读取器
     */
    public HarnessContextTools(HistoryReader history) {
        this.history = Objects.requireNonNull(history, "history");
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
        if (READ_LOG.equals(block.name())) {
            return readLog(toolCallId, block, execution, excerptChars);
        }
        if (COMPACT_CONTEXT.equals(block.name())) {
            return compactionReceipt(toolCallId);
        }
        throw new IllegalArgumentException("未知的 Harness 工具: " + block.name());
    }

    /**
     * 判断紧邻的已完成批次是否包含已提交的压缩请求。
     * 只检查历史中最后一个模型 turn：该 turn 必须有完整回复与整批结果，
     * 且至少一条 {@code compact_context} 调用已提交 {@link ToolResult.Status#SUCCESS} 结果。
     * 未执行或失败的压缩调用不触发。下一份模型请求保存后，最后一个 turn 变为新请求，
     * 旧批次的触发自然退出。
     *
     * @param execution 本次推进使用的会话与角色历史
     * @return 紧邻批次要求在下一次新模型请求前压缩时为 true
     * @throws NoSuchElementException 会话不存在
     */
    public boolean compactionRequested(Execution execution) {
        Objects.requireNonNull(execution, "execution");
        List<ModelTurn> turns = execution.verificationId().isPresent()
                ? history.readVerifierHistory(execution.verificationId().orElseThrow())
                : history.readHistory(execution.sessionId())
                        .orElseThrow(() -> new NoSuchElementException("Session " + execution.sessionId())).turns();
        if (turns.isEmpty()) {
            return false;
        }
        ModelTurn latest = turns.getLast();
        if (latest.reply().isEmpty()) {
            return false;
        }
        StoredModelReply reply = latest.reply().orElseThrow().value();
        if (latest.results().size() != reply.toolCalls().size()) {
            // 批次尚未收尾，压缩在批次结束后才考虑
            return false;
        }
        for (ToolCall call : reply.toolCalls()) {
            if (!COMPACT_CONTEXT.equals(reply.resolveToolCall(call).name())) {
                continue;
            }
            boolean succeeded = latest.results().stream()
                    .anyMatch(result -> result.value().toolCallId().equals(call.id())
                            && result.value().status() == ToolResult.Status.SUCCESS);
            if (succeeded) {
                return true;
            }
        }
        return false;
    }

    /**
     * 读取当前角色历史中的 Shell 日志，返回一页或者具体参数错误。
     *
     * @param toolCallId 当前读取调用标识
     * @param block 模型提供的日志引用和分页参数
     * @param execution 由 Harness 提供的历史归属
     * @param excerptChars 本页允许的字符数
     * @return 待持久化的一页日志回执或失败说明
     */
    private ToolResult readLog(String toolCallId, ToolCallBlock block, Execution execution, int excerptChars) {
        ObjectNode arguments = block.arguments();
        try {
            ToolContracts.validate(READ_LOG, arguments);
            String logId = arguments.path("logId").asText();
            return history.readPage(execution.sessionId(), execution.verificationId(), logId,
                    ToolContracts.lineWindow(arguments), excerptChars)
                    .map(page -> new ToolResult(toolCallId, ToolResult.Status.SUCCESS, page, ToolResult.Source.HARNESS,
                            Optional.empty()))
                    .orElseGet(() -> failure(toolCallId, "当前历史没有此 Shell 日志: " + logId));
        } catch (IllegalArgumentException invalid) {
            return failure(toolCallId, "read_log 参数错误: " + invalid.getMessage());
        }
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

}
