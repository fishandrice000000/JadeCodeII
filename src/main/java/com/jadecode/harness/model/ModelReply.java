package com.jadecode.harness.model;

import com.jadecode.harness.tool.ToolCall;
import java.util.List;
import java.util.Objects;

/**
 * 保存适配器组装完毕的回复正文和按模型给出顺序排列的整批工具请求。
 *
 * @param text 完整的回复正文，纯工具回复可以使用空字符串
 * @param toolCalls 按回复顺序排列的工具请求
 */
public record ModelReply(String text, List<ToolCall.Invocation> toolCalls) {

    /**
     * 固定完整回复和工具批次的顺序。
     *
     * @param text 完整的回复正文
     * @param toolCalls 按回复顺序排列的工具请求
     */
    public ModelReply {
        Objects.requireNonNull(text, "text");
        toolCalls = List.copyOf(toolCalls);
    }
}
