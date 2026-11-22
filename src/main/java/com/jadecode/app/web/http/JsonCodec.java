package com.jadecode.app.web.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 提供 HTTP 接入层共用的 Jackson 编解码。
 * 读取拒绝未知字段，把无法解析的请求转换为 400；写出失败属于内部错误。
 */
final class JsonCodec {

    /** 线程安全的 JSON 映射器，保持默认的未知字段拒绝行为。 */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 工具类隐藏构造器。 */
    private JsonCodec() {
    }

    /**
     * 将对象编码为 JSON 文本。
     *
     * @param value 要编码的响应对象
     * @return UTF-8 可写出的 JSON 文本
     * @throws IllegalStateException 对象无法序列化
     */
    static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法序列化 HTTP 响应", failure);
        }
    }

    /**
     * 从 JSON 文本读取指定类型。
     *
     * @param json 请求正文
     * @param type 目标类型
     * @param <T> 目标类型
     * @return 解析后的请求对象
     * @throws ApiException JSON 无效、缺少字段或含有未知字段
     */
    static <T> T read(String json, Class<T> type) {
        try {
            T value = MAPPER.readValue(json, type);
            if (value == null) {
                throw ApiException.invalidInput("请求正文不能为空");
            }
            return value;
        } catch (JsonProcessingException failure) {
            throw ApiException.invalidInput("请求正文不是有效的 JSON");
        }
    }

    /**
     * 从 JSON 文本读取对象节点。
     *
     * @param json 请求正文
     * @return JSON 对象节点
     * @throws ApiException JSON 无效或根节点不是对象
     */
    static ObjectNode readObject(String json) {
        JsonNode node = readTree(json);
        if (!node.isObject()) {
            throw ApiException.invalidInput("请求正文必须是 JSON 对象");
        }
        return (ObjectNode) node;
    }

    /**
     * 从 JSON 文本读取任意节点。
     *
     * @param json 请求正文
     * @return JSON 节点
     * @throws ApiException JSON 无效
     */
    static JsonNode readTree(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node == null) {
                throw ApiException.invalidInput("请求正文不能为空");
            }
            return node;
        } catch (JsonProcessingException failure) {
            throw ApiException.invalidInput("请求正文不是有效的 JSON");
        }
    }
}
