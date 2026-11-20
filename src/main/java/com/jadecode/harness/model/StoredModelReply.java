package com.jadecode.harness.model;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.tool.ToolCall;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 表示以同一个事务保存的完整模型回复和工具调用引用。
 * 每个工具调用块关联一个 Harness 持久 ID。
 *
 * @param id 回复的持久 ID
 * @param requestId 此回复对应的模型请求 ID
 * @param message 包含全部有序内容块的助手消息
 * @param toolCalls 按内容块下标排列的持久工具调用引用
 */
public record StoredModelReply(String id, String requestId, Message message, List<ToolCall> toolCalls) {

    /**
     * 确认完整回复中的每个调用块都有唯一的持久引用，再固定整批记录。
     *
     * @param id 回复的持久 ID
     * @param requestId 此回复对应的模型请求 ID
     * @param message 包含全部有序内容块的助手消息
     * @param toolCalls 按内容块下标排列的持久工具调用引用
     * @throws IllegalArgumentException 消息不是助手回复，或调用引用的归属、身份、位置、顺序或数量与回复不符
     */
    public StoredModelReply {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(message, "message");
        toolCalls = List.copyOf(toolCalls);
        if (message.role() != Message.Role.ASSISTANT) {
            throw new IllegalArgumentException("Stored model replies require the assistant role");
        }

        int nextCall = 0;
        Set<String> callIds = new HashSet<>();
        for (int blockIndex = 0; blockIndex < message.content().size(); blockIndex++) {
            if (message.content().get(blockIndex) instanceof ToolCallBlock) {
                if (nextCall == toolCalls.size()) {
                    throw new IllegalArgumentException("Missing reference for content block " + blockIndex);
                }
                ToolCall call = toolCalls.get(nextCall++);
                if (!call.modelResponseId().equals(id) || call.blockIndex() != blockIndex || !callIds.add(call.id())) {
                    throw new IllegalArgumentException("Invalid tool call reference for content block " + blockIndex);
                }
            }
        }
        if (nextCall != toolCalls.size()) {
            throw new IllegalArgumentException("Tool call references exceed the invocation blocks");
        }
    }

    /**
     * 根据已登记的持久调用读取原回复中的工具调用块。
     *
     * @param call 此回复登记的工具调用引用
     * @return 原块的供应商调用 ID、工具名和参数
     * @throws IllegalArgumentException 指定引用不属于此回复的调用批次
     */
    public ToolCallBlock resolveToolCall(ToolCall call) {
        if (!toolCalls.contains(call)) {
            throw new IllegalArgumentException("Tool call reference is absent from this reply");
        }
        return (ToolCallBlock) message.content().get(call.blockIndex());
    }
}
