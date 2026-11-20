package com.jadecode.harness.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;

/** 表示模型消息中的一个有序内容块。 */
public sealed interface ContentBlock permits ContentBlock.TextBlock, ContentBlock.ThinkingBlock,
        ContentBlock.ToolCallBlock, ContentBlock.ToolResultContent {

    /**
     * 保存一个原始正文块。
     *
     * @param text 当前块的正文
     */
    record TextBlock(String text) implements ContentBlock {

        /**
         * 保存正文块的完整文本。
         *
         * @param text 当前块的正文
         */
        public TextBlock {
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * 保存恢复模型协议所需的完整思考块。
     *
     * @param payload 供应商返回的原思考块 JSON 对象，包含回传所需的原始字段和值
     */
    record ThinkingBlock(ObjectNode payload) implements ContentBlock {

        /**
         * 深复制原始思考块载荷，固定回传所需的字段和值。
         *
         * @param payload 供应商返回的原思考块 JSON 对象
         */
        public ThinkingBlock {
            payload = Objects.requireNonNull(payload, "payload").deepCopy();
        }

        /**
         * 返回思考块载荷的独立副本，供适配器组装回传消息。
         *
         * @return 含原始字段和值的思考块 JSON 对象
         */
        @Override
        public ObjectNode payload() {
            return payload.deepCopy();
        }
    }

    /**
     * 保存模型提出的工具调用。工具名和参数以完整回复中的原块为准。
     *
     * @param providerCallId 供应商用于配对调用与结果的标识
     * @param name 工具名
     * @param arguments 已组装且通过校验的工具参数 JSON 对象
     */
    record ToolCallBlock(String providerCallId, String name, ObjectNode arguments) implements ContentBlock {

        /**
         * 保存工具调用的配对标识和工具名，深复制完整参数。
         *
         * @param providerCallId 供应商用于配对调用与结果的标识
         * @param name 工具名
         * @param arguments 已组装且通过校验的工具参数 JSON 对象
         */
        public ToolCallBlock {
            Objects.requireNonNull(providerCallId, "providerCallId");
            Objects.requireNonNull(name, "name");
            arguments = Objects.requireNonNull(arguments, "arguments").deepCopy();
        }

        /**
         * 返回工具参数的独立副本，供工具解释参数或适配器组装历史消息。
         *
         * @return 完整的工具参数 JSON 对象
         */
        @Override
        public ObjectNode arguments() {
            return arguments.deepCopy();
        }
    }

    /**
     * 保存已经组装的模型可见工具结果。内容包含模型判断后续动作所需的执行结果信息。
     *
     * @param providerCallId 原工具调用在供应商协议中的配对标识
     * @param content 本次发给模型的结果正文，可以包含状态说明、输出片段及完整结果引用
     */
    record ToolResultContent(String providerCallId, String content) implements ContentBlock {

        /**
         * 保存原调用的配对标识与结果正文。
         *
         * @param providerCallId 原工具调用在供应商协议中的配对标识
         * @param content 本次发给模型的结果正文
         */
        public ToolResultContent {
            Objects.requireNonNull(providerCallId, "providerCallId");
            Objects.requireNonNull(content, "content");
        }
    }
}
