package com.jadecode.harness.model;

import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.Objects;

/**
 * 保存发给模型的输入快照。重试使用相同的模型、指令、工具定义和消息顺序。
 *
 * @param model 本次请求选定的模型
 * @param systemInstructions 当前角色的系统指令
 * @param messages 按发送顺序排列的上下文消息
 * @param tools 按发送顺序排列的可用工具定义
 */
public record ModelInput(String model, String systemInstructions, List<Message> messages, List<ToolDefinition> tools) {

    /**
     * 将当前上下文和工具定义固定为可重复使用的输入。
     *
     * @param model 本次请求选定的模型
     * @param systemInstructions 当前角色的系统指令
     * @param messages 按发送顺序排列的上下文消息
     * @param tools 按发送顺序排列的可用工具定义
     */
    public ModelInput {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(systemInstructions, "systemInstructions");
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }

    /** 表示适配器组装模型协议时使用的一条上下文消息。 */
    public sealed interface Message permits InputMessage, AssistantMessage, ToolMessage {
    }

    /**
     * 将已纳入的会话输入带入模型上下文。
     *
     * @param source 用户或 Harness 来源
     * @param text 发给模型的正文
     */
    public record InputMessage(SessionMessage.Source source, String text) implements Message {

        /**
         * 保存输入的来源及正文。
         *
         * @param source 用户或 Harness 来源
         * @param text 发给模型的正文
         */
        public InputMessage {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * 将先前完整回复及其中的工具请求带入模型上下文。
     *
     * @param reply 先前的完整回复
     */
    public record AssistantMessage(ModelReply reply) implements Message {

        /**
         * 保存先前完整回复的模型协议数据。
         *
         * @param reply 先前的完整回复
         */
        public AssistantMessage {
            Objects.requireNonNull(reply, "reply");
        }
    }

    /**
     * 在上下文中表示工具结果，并携带模型协议配对所需的标识。
     *
     * @param providerCallId 原回复中模型协议使用的调用标识
     * @param status 最终工具结果的状态
     * @param text 本次发给模型的结果内容，可由上下文组装提供输出片段和引用
     */
    public record ToolMessage(String providerCallId, ToolResult.Status status, String text) implements Message {

        /**
         * 保存工具结果的配对标识、状态及发送内容。
         *
         * @param providerCallId 原回复中模型协议使用的调用标识
         * @param status 最终工具结果的状态
         * @param text 本次发给模型的结果内容
         */
        public ToolMessage {
            Objects.requireNonNull(providerCallId, "providerCallId");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * 表示向模型声明的一个工具。
     *
     * @param name 工具名
     * @param description 提供给模型的用途说明
     * @param inputSchemaJson 描述参数的 JSON Schema
     */
    public record ToolDefinition(String name, String description, String inputSchemaJson) {

        /**
         * 保存工具名、说明和参数约束。
         *
         * @param name 工具名
         * @param description 提供给模型的用途说明
         * @param inputSchemaJson 描述参数的 JSON Schema
         */
        public ToolDefinition {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(inputSchemaJson, "inputSchemaJson");
        }
    }
}
