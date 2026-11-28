package com.jadecode.harness.verifier;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** 归一化 submit_verification_report 的 evidence 参数，供验收报告按条保存和展示。 */
@FunctionalInterface
public interface VerificationEvidenceParser {

    /**
     * 按原顺序提取证据文本。普通字符串作为一项，保留其内部换行；内容为完整 JSON 数组的字符串
     * 只解码一次，再按数组规则校验。丢弃空白字符串，保留其他字符串的正文及重复项。
     * 数组含非文本元素时指出原数组下标。验收依据的事实判断由报告提交者负责。
     *
     * @param evidence 原调用中的 evidence 节点，字段缺失时为 null
     * @return 至少包含一项有效文本的证据列表
     * @throws IllegalArgumentException 字段缺失、形状无效、数组含非文本项，或过滤后没有有效证据
     */
    List<String> parse(JsonNode evidence);
}
