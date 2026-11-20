package com.jadecode.harness.model;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.session.SessionMessage.Source;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 表示一条内部模型消息。内容块按原顺序保存。用户或 Harness 输入各自携带来源，
 * 适配器发送时按供应商协议合并相邻消息。
 *
 * @param role 消息在模型协议中的角色
 * @param content 此消息按顺序包含的内容块
 * @param source 用户或 Harness 输入的来源，助手回复与工具结果消息使用空值
 */
public record Message(Role role, List<ContentBlock> content, Optional<Source> source) {

    /**
     * 固定模型消息及其来源，检查角色与内容的对应关系。
     *
     * @param role 消息在模型协议中的角色
     * @param content 此消息按顺序包含的内容块
     * @param source 用户或 Harness 输入的来源，助手回复与工具结果消息使用空值
     * @throws IllegalArgumentException 来源对应的消息含有非文本块，或消息角色与内容块不匹配
     */
    public Message {
        Objects.requireNonNull(role, "role");
        content = List.copyOf(content);
        Objects.requireNonNull(source, "source");
        if (source.isPresent()) {
            if (role != Role.USER || !content.stream().allMatch(TextBlock.class::isInstance)) {
                throw new IllegalArgumentException("Sourced messages require user text blocks");
            }
        } else if (role == Role.USER && !content.stream().allMatch(ToolResultContent.class::isInstance)) {
            throw new IllegalArgumentException("User text messages require a source");
        } else if (role == Role.ASSISTANT && content.stream().anyMatch(ToolResultContent.class::isInstance)) {
            throw new IllegalArgumentException("Tool result blocks require the user role");
        }
    }

    /** 供模型适配器组装协议消息使用的角色。 */
    public enum Role {
        /** 用户与 Harness 输入，以及返回给模型的工具结果。 */
        USER,
        /** 模型生成的回复。 */
        ASSISTANT
    }
}
