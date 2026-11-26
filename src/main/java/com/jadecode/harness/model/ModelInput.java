package com.jadecode.harness.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 保存本次请求展开后的完整模型输入。重试使用相同的请求配置、指令、工具定义和有序消息，
 * 包括本次选用的上下文摘要和工具结果片段。
 *
 * @param options 本次请求选定的供应商、模型与请求配置
 * @param systemInstructions 当前角色的系统指令
 * @param messages 按发送顺序排列的上下文消息
 * @param tools 按发送顺序排列的可用工具定义
 */
public record ModelInput(Options options, String systemInstructions, List<Message> messages,
        List<ToolDefinition> tools) {

    /**
     * 将当前上下文和工具定义固定为可重复使用的输入。
     *
     * @param options 本次请求选定的供应商、模型与请求配置
     * @param systemInstructions 当前角色的系统指令
     * @param messages 按发送顺序排列的上下文消息
     * @param tools 按发送顺序排列的可用工具定义
     */
    public ModelInput {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(systemInstructions, "systemInstructions");
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }

    /**
     * 固定本次模型请求选用的路由、输出限制和思考档位。认证凭据由对应供应商的运行配置提供。
     *
     * @param provider 选定的模型供应商标识
     * @param model 该供应商请求使用的模型 ID
     * @param providerSessionId 续接时使用的供应商会话标识，按供应商要求填写
     * @param maxOutputTokens 该次请求使用的输出 token 上限
     * @param reasoningEffort 明确请求的思考档位，缺省时采用供应商默认行为
     */
    public record Options(String provider, String model, Optional<String> providerSessionId, int maxOutputTokens,
            Optional<String> reasoningEffort) {

        /**
         * 保存请求路由、会话身份、输出上限和思考档位。
         *
         * @param provider 选定的模型供应商标识
         * @param model 该供应商请求使用的模型 ID
         * @param providerSessionId 续接时使用的供应商会话标识，按供应商要求填写
         * @param maxOutputTokens 该次请求使用的输出 token 上限
         * @param reasoningEffort 明确请求的思考档位，缺省时采用供应商默认行为
         * @throws IllegalArgumentException 输出 token 上限小于一
         */
        public Options {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(providerSessionId, "providerSessionId");
            Objects.requireNonNull(reasoningEffort, "reasoningEffort");
            if (maxOutputTokens < 1) {
                throw new IllegalArgumentException("Output limit must be positive");
            }
        }
    }

    /**
     * 表示向模型声明的一个工具。
     *
     * @param name 工具名
     * @param description 提供给模型的用途说明
     * @param inputSchema 描述参数的 JSON Schema 对象
     */
    public record ToolDefinition(String name, String description, ObjectNode inputSchema) {

        /**
         * 保存工具名、说明和参数约束的独立副本。
         *
         * @param name 工具名
         * @param description 提供给模型的用途说明
         * @param inputSchema 描述参数的 JSON Schema 对象
         */
        public ToolDefinition {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(description, "description");
            inputSchema = Objects.requireNonNull(inputSchema, "inputSchema").deepCopy();
        }

        /**
         * 返回参数约束的独立副本，供适配器组装协议工具定义。
         *
         * @return 完整的参数 JSON Schema 对象
         */
        @Override
        public ObjectNode inputSchema() {
            return inputSchema.deepCopy();
        }
    }
}
