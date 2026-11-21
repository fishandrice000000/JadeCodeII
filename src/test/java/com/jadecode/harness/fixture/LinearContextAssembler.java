package com.jadecode.harness.fixture;

import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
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

/**
 * 供 Runtime 验收使用的线性上下文组装替身。
 * 按模型请求位置排列会话历史：先放入纳入该请求的用户与 Harness 消息，再放助手回复，
 * 工具结果以供应商调用 ID 配对成独立用户消息，待处理消息按会话顺序追加在末尾。
 * 不做窗口估算与摘要，输入始终报告处于阈值内。Verifier 输入的真实组装随上下文模块交付。
 */
public final class LinearContextAssembler implements ContextAssembler {

    /** 读取已提交会话历史的读取器。 */
    private final HistoryReader history;

    /**
     * 创建基于会话历史的线性组装替身。
     *
     * @param history 读取已提交会话历史的读取器
     */
    public LinearContextAssembler(HistoryReader history) {
        this.history = Objects.requireNonNull(history, "history");
    }

    /**
     * 按线性顺序组装 Executor 输入。Verifier 请求随上下文模块交付后接入。
     *
     * @param request 当前角色、模型配置及 Executor 本次可纳入的待处理消息
     * @return 组装后的输入、纳入的消息 ID 和固定为阈值内的窗口状态
     */
    @Override
    public Assembly assemble(Request request) {
        Objects.requireNonNull(request, "request");
        if (request.execution().verificationId().isPresent()) {
            throw new UnsupportedOperationException("Verifier 输入组装随上下文模块交付");
        }
        SessionHistory committed = history.readHistory(request.execution().sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + request.execution().sessionId()));
        Map<String, List<SessionMessage>> messagesByRequest = new LinkedHashMap<>();
        for (Evidence<SessionMessage> item : committed.messages()) {
            SessionMessage message = item.value();
            if (message.includedModelRequestId().isPresent()) {
                messagesByRequest
                        .computeIfAbsent(message.includedModelRequestId().orElseThrow(), ignored -> new ArrayList<>())
                        .add(message);
            }
        }
        List<Message> messages = new ArrayList<>();
        for (ModelTurn turn : committed.turns()) {
            for (SessionMessage included : messagesByRequest.getOrDefault(turn.requestId(), List.of())) {
                messages.add(new Message(Message.Role.USER, List.of(new TextBlock(included.body())),
                        Optional.of(included.source())));
            }
            turn.reply().ifPresent(replyEvidence -> appendTurn(messages, turn, replyEvidence.value()));
        }
        for (SessionMessage pending : request.pendingMessages()) {
            messages.add(new Message(Message.Role.USER, List.of(new TextBlock(pending.body())),
                    Optional.of(pending.source())));
        }
        ModelInput input = new ModelInput(request.options(), systemInstructions(request),
                List.copyOf(messages), request.tools());
        return new Assembly(input, request.pendingMessages().stream().map(SessionMessage::id).toList(), 0,
                WindowStatus.WITHIN_THRESHOLD);
    }

    /**
     * 把一次已提交的模型 turn 追加为助手回复和配对的工具结果消息。
     * 工具结果按原批次中的调用位置与调用引用配对，尚未提交结果的调用标记为待定。
     *
     * @param messages 组装中的有序消息
     * @param turn 该次模型请求的已提交回复与结果
     * @param reply 该 turn 已提交的完整回复
     */
    private static void appendTurn(List<Message> messages, ModelTurn turn, StoredModelReply reply) {
        messages.add(reply.message());
        List<ContentBlock> resultBlocks = new ArrayList<>();
        List<ToolCall> calls = reply.toolCalls();
        for (int index = 0; index < calls.size(); index++) {
            ToolCallBlock block = reply.resolveToolCall(calls.get(index));
            String content = index < turn.results().size()
                    ? describe(turn.results().get(index).value())
                    : "PENDING: " + block.providerCallId();
            resultBlocks.add(new ToolResultContent(block.providerCallId(), content));
        }
        if (!resultBlocks.isEmpty()) {
            messages.add(new Message(Message.Role.USER, List.copyOf(resultBlocks), Optional.empty()));
        }
    }

    /**
     * 把一条工具结果整理为模型可见的文本。
     *
     * @param result 已提交的工具最终结果
     * @return 含状态、输出和核对依据的正文
     */
    private static String describe(ToolResult result) {
        String text = result.status() + ": " + result.output();
        return result.evidence().map(evidence -> text + " 依据: " + evidence).orElse(text);
    }

    /**
     * 组装本次请求的系统指令，可选的 Task 记忆置于指令之前。
     *
     * @param request 当前组装请求
     * @return 本次输入使用的系统指令
     */
    private static String systemInstructions(Request request) {
        return request.taskMemory()
                .map(memory -> "Task 记忆:\n" + memory + "\n\n" + request.systemInstructions())
                .orElseGet(request::systemInstructions);
    }
}
