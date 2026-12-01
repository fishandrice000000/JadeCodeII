package com.jadecode.harness.verifier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.util.List;
import java.util.Objects;

/**
 * 定义 Verifier 提交报告时使用的工具，并解析其结论和证据。
 */
public final class VerificationTools {

    /** Verifier 提交结构化报告的工具名。 */
    public static final String SUBMIT_VERIFICATION_REPORT = "submit_verification_report";

    /** 归一化验收报告中的证据列表。 */
    private static final VerificationEvidenceParser EVIDENCE = new StandardVerificationEvidenceParser();

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Verifier 提交验收报告的工具定义。 */
    private static final ModelInput.ToolDefinition REPORT_DEFINITION = new ModelInput.ToolDefinition(
            SUBMIT_VERIFICATION_REPORT,
            "提交本次独立验收的结构化结论。该动作必须独占工具批次；提供是否通过、结论摘要和实际依据",
            reportSchema());

    /**
     * 禁止创建工具契约实例。
     */
    private VerificationTools() {
    }

    /**
     * 返回 Verifier 提交报告的工具定义。
     *
     * @return 报告动作的名称、用途和参数 Schema
     */
    public static ModelInput.ToolDefinition reportDefinition() {
        return REPORT_DEFINITION;
    }

    /**
     * 判断工具名是否为 Verifier 的报告动作。
     *
     * @param toolName 模型回复中的工具名
     * @return 是报告动作时为 true
     */
    public static boolean isReport(String toolName) {
        return SUBMIT_VERIFICATION_REPORT.equals(toolName);
    }

    /**
     * 解析 Verifier 提交报告的参数。
     *
     * @param block 原模型回复中的调用块
     * @param verificationId 当前正式验收 ID
     * @return 本次验收结论
     * @throws IllegalArgumentException 工具名不符、参数缺失或依据为空
     */
    public static VerificationReport parseReport(ToolCallBlock block, String verificationId) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(verificationId, "verificationId");
        if (!isReport(block.name())) {
            throw new IllegalArgumentException("不是验收报告动作: " + block.name());
        }
        ObjectNode arguments = block.arguments();
        JsonNode passed = arguments.get("passed");
        if (passed == null || !passed.isBoolean()) {
            throw new IllegalArgumentException("submit_verification_report 需要 boolean 类型的 passed");
        }
        JsonNode summary = arguments.get("summary");
        if (summary == null || !summary.isTextual() || summary.asText().isBlank()) {
            throw new IllegalArgumentException("submit_verification_report 需要非空 summary");
        }
        List<String> evidence = EVIDENCE.parse(arguments.get("evidence"));
        return new VerificationReport(verificationId, passed.asBoolean(), summary.asText(), evidence);
    }

    /**
     * 构造验收报告的参数 Schema。
     *
     * @return 完整参数对象 Schema
     */
    private static ObjectNode reportSchema() {
        ObjectNode root = NODES.objectNode();
        root.put("type", "object");
        ObjectNode properties = root.putObject("properties");
        ObjectNode passed = properties.putObject("passed");
        passed.put("type", "boolean");
        passed.put("description", "当前交付是否通过验收；环境故障导致无法判断时填 false");
        ObjectNode summary = properties.putObject("summary");
        summary.put("type", "string");
        summary.put("description", "结论摘要及失败或环境故障原因");
        ObjectNode evidence = properties.putObject("evidence");
        evidence.put("type", "array");
        evidence.put("minItems", 1);
        evidence.putObject("items").put("type", "string");
        evidence.put("description", "支撑结论的实际测试结果、代码差异或环境故障信息");
        ArrayNode required = root.putArray("required");
        required.add("passed");
        required.add("summary");
        required.add("evidence");
        return root;
    }
}
