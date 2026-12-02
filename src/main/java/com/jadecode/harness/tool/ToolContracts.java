package com.jadecode.harness.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ModelInput.ToolDefinition;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/** 从同一资源装配模型工具定义并检查参数形状。 */
public final class ToolContracts {

    /** 保存随构建产物发布的工具定义。 */
    private static final JsonNode CONTRACTS = load();

    /** 工具类通过静态方法提供契约。 */
    private ToolContracts() {
    }

    /**
     * 读取指定工具的模型定义。
     *
     * @param name 工具名
     * @return 名称、用途及参数约束
     */
    public static ToolDefinition definition(String name) {
        JsonNode entry = CONTRACTS.required(name);
        return new ToolDefinition(name, entry.required("description").asText(),
                (ObjectNode) entry.required("inputSchema"));
    }

    /**
     * 校验资源使用的 JSON Schema 子集，包括对象、必填字段、类型、下限和数组成员。
     * 容器路径、编辑定位和游标归属由各工具校验。
     *
     * @param name 工具名
     * @param arguments 原始工具参数对象
     * @throws IllegalArgumentException 参数违反契约
     */
    public static void validate(String name, ObjectNode arguments) {
        validate(arguments, CONTRACTS.required(name).required("inputSchema"), name);
    }

    /**
     * 在通过参数校验后补齐文件或日志的分页缺省值。
     *
     * @param arguments 已校验的分页工具参数
     * @return 读取范围
     */
    public static LineReadWindow lineWindow(ObjectNode arguments) {
        return new LineReadWindow(arguments.path("offset").asInt(1),
                arguments.path("limit").asInt(LineReadWindow.DEFAULT_LIMIT), arguments.path("charOffset").asInt(0));
    }

    /**
     * 读取已通过校验的可选文本属性。
     *
     * @param arguments 已校验的工具参数
     * @param name 属性名
     * @return 字段值，未指定时为空
     */
    public static Optional<String> optionalText(ObjectNode arguments, String name) {
        return Optional.ofNullable(arguments.get(name)).map(JsonNode::asText);
    }

    /**
     * 按字段路径检查值及其子节点。
     *
     * @param value 实际值
     * @param schema 当前层的契约
     * @param location 用于错误回执的参数路径
     * @throws IllegalArgumentException 值违反类型或约束
     */
    private static void validate(JsonNode value, JsonNode schema, String location) {
        String type = schema.required("type").asText();
        boolean valid = switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray() && value.size() >= schema.path("minItems").asInt(0);
            case "string" -> value.isTextual() && value.textValue().length() >= schema.path("minLength").asInt(0);
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber() && value.canConvertToLong()
                    && value.longValue() >= schema.path("minimum").asLong(Long.MIN_VALUE)
                    && (schema.path("format").asText().equals("int64") || value.canConvertToInt());
            default -> throw new IllegalStateException("未支持的工具契约类型: " + type);
        };
        if (!valid) {
            throw new IllegalArgumentException(location + " 不满足 " + type + " 参数约束");
        }
        if (value.isObject()) {
            JsonNode properties = schema.required("properties");
            schema.path("required").forEach(field -> {
                if (!value.has(field.asText())) {
                    throw new IllegalArgumentException(location + " 缺少 " + field.asText());
                }
            });
            for (var field : value.properties()) {
                JsonNode child = properties.get(field.getKey());
                String fieldPath = location + "." + field.getKey();
                if (child == null) {
                    throw new IllegalArgumentException(fieldPath + " 不在工具契约中");
                }
                validate(field.getValue(), child, fieldPath);
            }
        } else if (value.isArray()) {
            for (int index = 0; index < value.size(); index++) {
                validate(value.get(index), schema.required("items"), location + "[" + index + "]");
            }
        }
    }

    /**
     * 从类路径加载工具契约资源。
     *
     * @return 按工具名索引的契约
     * @throws IllegalStateException 资源缺失或无法读取
     */
    private static JsonNode load() {
        try (InputStream input = ToolContracts.class.getResourceAsStream("/tool-contracts.json")) {
            if (input == null) {
                throw new IllegalStateException("缺少 tool-contracts.json");
            }
            return new ObjectMapper().readTree(input);
        } catch (IOException failure) {
            throw new IllegalStateException("无法加载工具契约", failure);
        }
    }
}
