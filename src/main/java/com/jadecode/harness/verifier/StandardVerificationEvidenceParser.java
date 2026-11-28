package com.jadecode.harness.verifier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.util.ArrayList;
import java.util.List;

/** 归一化报告的 evidence，同时保留输入顺序和非空白项的原文。 */
final class StandardVerificationEvidenceParser implements VerificationEvidenceParser {

    /** 读取字符串内部的单个 JSON 数组，拒绝尾随 JSON 值。 */
    private static final ObjectReader JSON = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 创建验收报告证据解析器。 */
    StandardVerificationEvidenceParser() {
    }

    /**
     * 将字符串、字符串化数组和实际数组统一为有效证据列表。
     *
     * @param evidence 模型提供的 evidence 节点，缺失时为 null
     * @return 过滤空白项后按原顺序排列的证据
     * @throws IllegalArgumentException 参数缺失、数组含非文本项，或过滤后没有有效证据
     */
    @Override
    public List<String> parse(JsonNode evidence) {
        if (evidence == null || (!evidence.isArray() && !evidence.isTextual())) {
            throw new IllegalArgumentException("evidence 需要文本数组或非空文本");
        }
        JsonNode value = evidence.isTextual() ? decode(evidence) : evidence;
        if (value.isTextual() && !value.textValue().isBlank()) {
            return List.of(value.textValue());
        }
        List<String> values = new ArrayList<>();
        if (value.isArray()) {
            for (int index = 0; index < value.size(); index++) {
                JsonNode item = value.get(index);
                if (!item.isTextual()) {
                    throw new IllegalArgumentException("evidence[" + index + "] 应为字符串");
                }
                if (!item.textValue().isBlank()) {
                    values.add(item.textValue());
                }
            }
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException("evidence 至少需要一条非空白验收依据");
        }
        return List.copyOf(values);
    }

    /**
     * 将文本形状的 JSON 数组解码一次，普通正文原样返回。
     *
     * @param evidence 原文本节点
     * @return 解码后的数组或原文本
     */
    private static JsonNode decode(JsonNode evidence) {
        if (evidence.textValue().stripLeading().startsWith("[")) {
            try {
                JsonNode parsed = JSON.readTree(evidence.textValue());
                if (parsed.isArray()) {
                    return parsed;
                }
            } catch (JsonProcessingException invalid) {
                // 解析失败的方括号文本仍然可作为普通日志依据。
            }
        }
        return evidence;
    }
}
