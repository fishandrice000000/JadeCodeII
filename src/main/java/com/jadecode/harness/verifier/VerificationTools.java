package com.jadecode.harness.verifier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.verifier.VerificationStore.Delivery;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 定义并解析 Executor 提交验收和 Verifier 提交报告的 Harness 工具。
 * 两个动作都要求独占工具批次；这里的解析只核对参数形状，是否允许受理由协调器和存储决定。
 */
public final class VerificationTools {

    /** Executor 提交交付验收的工具名。 */
    public static final String SUBMIT_VERIFICATION = "submit_verification";

    /** Verifier 提交结构化报告的工具名。 */
    public static final String SUBMIT_VERIFICATION_REPORT = "submit_verification_report";

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Executor 提交验收的工具定义。 */
    private static final ModelInput.ToolDefinition SUBMISSION_DEFINITION = new ModelInput.ToolDefinition(
            SUBMIT_VERIFICATION,
            "提交当前交付进入独立验收。该动作必须独占工具批次；提供交付目标和可独立检查的验收条件",
            deliverySchema());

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
     * 返回 Executor 提交验收的工具定义。
     *
     * @return 提交动作的名称、用途和参数 Schema
     */
    public static ModelInput.ToolDefinition submissionDefinition() {
        return SUBMISSION_DEFINITION;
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
     * 判断工具名是否为 Executor 的提交验收动作。
     *
     * @param toolName 模型回复中的工具名
     * @return 是提交动作时为 true
     */
    public static boolean isSubmission(String toolName) {
        return SUBMIT_VERIFICATION.equals(toolName);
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
     * 解析 Executor 提交验收的参数。
     *
     * @param block 原模型回复中的调用块
     * @return 本次提交的交付目标和验收条件
     * @throws IllegalArgumentException 工具名不符、参数缺失或验收条件为空
     */
    public static Delivery parseDelivery(ToolCallBlock block) {
        Objects.requireNonNull(block, "block");
        if (!isSubmission(block.name())) {
            throw new IllegalArgumentException("不是提交验收动作: " + block.name());
        }
        ObjectNode arguments = block.arguments();
        JsonNode goal = arguments.get("goal");
        if (goal == null || !goal.isTextual() || goal.asText().isBlank()) {
            throw new IllegalArgumentException("submit_verification 需要非空 goal");
        }
        List<String> criteria = stringList(arguments, "acceptanceCriteria", true);
        return new Delivery(goal.asText(), criteria);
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
        List<String> evidence = stringList(arguments, "evidence", true);
        return new VerificationReport(verificationId, passed.asBoolean(), summary.asText(), evidence);
    }

    /**
     * 生成 Verifier 使用的工具列表。移除结构化写入工具，避免 Verifier 直接修改业务代码，
     * 再补充结构化报告动作。
     *
     * @param tools 角色配置中声明的工具定义
     * @return 不含结构化写入并包含报告动作的工具定义
     */
    public static List<ModelInput.ToolDefinition> verifierTools(List<ModelInput.ToolDefinition> tools) {
        Objects.requireNonNull(tools, "tools");
        List<ModelInput.ToolDefinition> filtered = tools.stream()
                .filter(tool -> !"write_file".equals(tool.name()))
                .toList();
        return withAction(filtered, REPORT_DEFINITION);
    }

    /**
     * 在工具列表中补充一个 Harness 动作定义，同名定义只保留一次。
     *
     * @param tools 角色原有的工具定义
     * @param action 需要补充的 Harness 动作
     * @return 保持原顺序并追加动作的工具定义
     */
    public static List<ModelInput.ToolDefinition> withAction(List<ModelInput.ToolDefinition> tools,
            ModelInput.ToolDefinition action) {
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(action, "action");
        List<ModelInput.ToolDefinition> combined = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (ModelInput.ToolDefinition tool : tools) {
            if (names.add(tool.name())) {
                combined.add(tool);
            }
        }
        if (names.add(action.name())) {
            combined.add(action);
        }
        return List.copyOf(combined);
    }

    /**
     * 读取字符串数组参数。
     *
     * @param arguments 调用参数
     * @param field 字段名
     * @param required 是否要求非空数组
     * @return 去重后保持原顺序的字符串列表
     * @throws IllegalArgumentException 字段缺失、不是数组、含非字符串或要求非空时为空
     */
    private static List<String> stringList(ObjectNode arguments, String field, boolean required) {
        JsonNode node = arguments.get(field);
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException("submit 动作需要 string 数组类型的 " + field);
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " 不能包含空白项");
            }
            values.add(item.asText());
        }
        if (required && values.isEmpty()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return List.copyOf(values);
    }

    /**
     * 构造提交验收的参数 Schema。
     *
     * @return 完整参数对象 Schema
     */
    private static ObjectNode deliverySchema() {
        ObjectNode root = NODES.objectNode();
        root.put("type", "object");
        ObjectNode properties = root.putObject("properties");
        ObjectNode goal = properties.putObject("goal");
        goal.put("type", "string");
        goal.put("description", "本次交付要达成的目标");
        ObjectNode criteria = properties.putObject("acceptanceCriteria");
        criteria.put("type", "array");
        criteria.put("minItems", 1);
        criteria.putObject("items").put("type", "string");
        criteria.put("description", "可独立检查的验收条件列表");
        ArrayNode required = root.putArray("required");
        required.add("goal");
        required.add("acceptanceCriteria");
        return root;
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
