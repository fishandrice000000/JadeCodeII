package com.jadecode.harness.tool;

import java.util.Objects;

/**
 * 将 Harness 分配的持久 ID 与模型提出的工具请求关联。
 * 在回复批次中的位置由保存调用的顺序确定。
 *
 * @param id Harness 分配的 Tool Call ID，同一调用的重试沿用此值
 * @param invocation 模型返回的工具请求内容
 */
public record ToolCall(String id, Invocation invocation) {

    /**
     * 为模型提出的工具请求绑定持久身份。
     *
     * @param id Harness 分配的 Tool Call ID
     * @param invocation 模型返回的工具请求内容
     */
    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(invocation, "invocation");
    }

    /**
     * 表示适配器从完整模型回复中解析出的工具请求。
     *
     * @param providerCallId 模型协议用于将调用与结果配对的标识
     * @param name 模型选定的工具名
     * @param argumentsJson 已组装的工具参数 JSON 对象
     */
    public record Invocation(String providerCallId, String name, String argumentsJson) {

        /**
         * 保存协议配对标识、工具名和参数。
         *
         * @param providerCallId 模型协议用于将调用与结果配对的标识
         * @param name 模型选定的工具名
         * @param argumentsJson 已组装的工具参数 JSON 对象
         */
        public Invocation {
            Objects.requireNonNull(providerCallId, "providerCallId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(argumentsJson, "argumentsJson");
        }
    }
}
