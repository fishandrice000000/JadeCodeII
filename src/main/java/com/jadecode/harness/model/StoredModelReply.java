package com.jadecode.harness.model;

import com.jadecode.harness.tool.ToolCall;
import java.util.List;
import java.util.Objects;

/**
 * 表示以同一个事务保存的模型回复与工具批次。
 * 工具请求均已取得 Harness 的持久 ID。
 *
 * @param id 回复的持久 ID
 * @param requestId 此回复对应的模型请求 ID
 * @param text 完整的回复正文
 * @param toolCalls 按回复顺序排列的持久 Tool Call
 */
public record StoredModelReply(String id, String requestId, String text, List<ToolCall> toolCalls) {

    /**
     * 创建待提交或已读出的完整回复及其调用记录。
     *
     * @param id 回复的持久 ID
     * @param requestId 此回复对应的模型请求 ID
     * @param text 完整的回复正文
     * @param toolCalls 按回复顺序排列的持久 Tool Call
     */
    public StoredModelReply {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(text, "text");
        toolCalls = List.copyOf(toolCalls);
    }

    /**
     * 还原适配器用于历史回放的正文和工具请求。
     * 提取工具请求时保留原顺序与协议配对标识。
     *
     * @return 可带入下一次模型请求的完整回复
     */
    public ModelReply toModelReply() {
        return new ModelReply(text, toolCalls.stream().map(ToolCall::invocation).toList());
    }
}
