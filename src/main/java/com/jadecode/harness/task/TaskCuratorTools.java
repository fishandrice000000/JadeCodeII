package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Memory Curator 的受限工具集，固定到本轮基线版本和冻结材料。
 * 读取工具只能访问本轮快照；提交工具复用发布校验并只接受一次成功提交。
 */
final class TaskCuratorTools {

    /** 读取基线 Task 的工具名。 */
    static final String READ_TASK = "read_task";

    /** 列出本轮材料的工具名。 */
    static final String LIST_MATERIALS = "list_materials";

    /** 读取单份材料正文的工具名。 */
    static final String READ_MATERIAL = "read_material";

    /** 提交显式记忆改动的工具名。 */
    static final String SUBMIT_TASK_MEMORY = "submit_task_memory";

    /** 默认分页条数。 */
    private static final int DEFAULT_PAGE_SIZE = 50;

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 本轮冻结输入。 */
    private final CurationContext context;

    /** 整理配置。 */
    private final TaskMaintenanceSettings.CurationSettings settings;

    /** 按材料标识索引的 rollout 摘要。 */
    private final Map<String, SummaryMaterial> summaries = new LinkedHashMap<>();

    /** 按材料标识索引的候选笔记。 */
    private final Map<String, MemoryNote> notes = new LinkedHashMap<>();

    /** 本轮材料标识的稳定顺序。 */
    private final List<String> materialOrder = new ArrayList<>();

    /** 已实际呈现正文的材料条目标记。 */
    private final Map<String, Set<Integer>> readItems = new HashMap<>();

    /** 工具已完整返回正文、但尚未随模型请求呈现的材料标识。 */
    private final Set<String> completedMaterials = new LinkedHashSet<>();

    /** 已随模型请求呈现给 Curator 的材料标识。 */
    private final Set<String> presentedMaterials = new LinkedHashSet<>();

    /** 已接受的提交。 */
    private Optional<CurationSubmission> submission = Optional.empty();

    /**
     * 创建本轮工具集。
     *
     * @param context 冻结输入
     * @param settings 整理配置
     */
    TaskCuratorTools(CurationContext context, TaskMaintenanceSettings.CurationSettings settings) {
        this.context = context;
        this.settings = settings;
        for (SummaryMaterial material : context.summaries()) {
            String id = TaskMaterialIds.rollout(material.request().id());
            summaries.put(id, material);
            materialOrder.add(id);
        }
        for (MemoryNote note : context.notes()) {
            String id = TaskMaterialIds.note(note.toolCallId());
            notes.put(id, note);
            materialOrder.add(id);
        }
    }

    /**
     * 返回本轮工具定义。
     *
     * @return 工具定义
     */
    List<ModelInput.ToolDefinition> definitions() {
        return List.of(
                new ModelInput.ToolDefinition(READ_TASK,
                        "读取基线版本的定义、覆盖范围和记忆条目。用 offset 和 limit 分段读取记忆。",
                        pageSchema()),
                new ModelInput.ToolDefinition(LIST_MATERIALS,
                        "列出本轮冻结的 rollout 摘要和候选笔记索引。列表本身不能作为已审阅依据。",
                        pageSchema()),
                new ModelInput.ToolDefinition(READ_MATERIAL,
                        "按材料标识读取候选事实及其证据。用 offset 和 limit 分段读取。",
                        readMaterialSchema()),
                new ModelInput.ToolDefinition(SUBMIT_TASK_MEMORY,
                        "提交基线版本、显式记忆改动和本轮实际审阅的材料标识。提交由 Harness 校验并发布。",
                        submitSchema()));
    }

    /**
     * 返回已接受提交。
     *
     * @return 已接受提交，尚未提交时为空
     */
    Optional<CurationSubmission> submission() {
        return submission;
    }

    /**
     * 把已经完整返回正文的材料提升为已随模型请求呈现。
     * 在执行读取工具的同一条回复内调用提交前，这些材料仍不能作为已审阅依据。
     */
    void promotePendingReads() {
        presentedMaterials.addAll(completedMaterials);
    }

    /**
     * 返回已随模型请求呈现给 Curator 的材料标识。
     *
     * @return 已呈现材料标识
     */
    Set<String> presentedMaterials() {
        return Set.copyOf(presentedMaterials);
    }

    /**
     * 执行一条工具调用。
     *
     * @param block 原始调用块
     * @return 成功或失败结果
     */
    ToolResult execute(ToolCallBlock block) {
        String callId = block.providerCallId();
        try {
            return switch (block.name()) {
                case READ_TASK -> readTask(callId, block.arguments());
                case LIST_MATERIALS -> listMaterials(callId, block.arguments());
                case READ_MATERIAL -> readMaterial(callId, block.arguments());
                case SUBMIT_TASK_MEMORY -> submit(callId, block.arguments());
                default -> failure(callId, "未知的整理工具: " + block.name());
            };
        } catch (IllegalArgumentException invalid) {
            return failure(callId, invalid.getMessage());
        }
    }

    /**
     * 读取基线 Task 的定义、覆盖范围和记忆分页。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 读取结果
     */
    private ToolResult readTask(String callId, ObjectNode arguments) {
        int offset = intArgument(arguments, "offset", 0, 0);
        int limit = intArgument(arguments, "limit", DEFAULT_PAGE_SIZE, 1);
        List<MemoryItem> memory = context.base().memory();
        int start = Math.min(offset, memory.size());
        int end = start + Math.min(limit, memory.size() - start);
        StringBuilder text = new StringBuilder();
        text.append("Task ").append(context.base().taskId()).append(" 基线版本 ")
                .append(context.base().version()).append("（内容版本 ")
                .append(context.base().contentVersion()).append("）\n")
                .append("共享目标:\n").append(context.base().definition().goal()).append('\n')
                .append("共享约束:\n");
        if (context.base().definition().constraints().isEmpty()) {
            text.append("（无）\n");
        } else {
            for (String constraint : context.base().definition().constraints()) {
                text.append("- ").append(constraint).append('\n');
            }
        }
        text.append("覆盖范围:\n").append(TaskCurationPrompts.coverage(context.base().coveredHistory()));
        text.append("记忆条目 (").append(start).append("..").append(Math.max(start, end - 1)).append(" / ")
                .append(memory.size()).append("):\n");
        if (start >= memory.size()) {
            text.append("（无）\n");
        } else {
            for (int index = start; index < end; index++) {
                text.append(TaskCurationPrompts.memoryItem(index, memory.get(index)));
            }
        }
        if (end < memory.size()) {
            text.append("下一页: offset=").append(end).append('\n');
        }
        return success(callId, limited(text.toString()));
    }

    /**
     * 列出本轮材料索引。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 列表结果
     */
    private ToolResult listMaterials(String callId, ObjectNode arguments) {
        int offset = intArgument(arguments, "offset", 0, 0);
        int limit = intArgument(arguments, "limit", DEFAULT_PAGE_SIZE, 1);
        int start = Math.min(offset, materialOrder.size());
        int end = start + Math.min(limit, materialOrder.size() - start);
        StringBuilder text = new StringBuilder();
        text.append("本轮材料 (").append(start).append("..").append(Math.max(start, end - 1)).append(" / ")
                .append(materialOrder.size()).append("):\n");
        if (start >= materialOrder.size()) {
            text.append("（无）\n");
        } else {
            for (int index = start; index < end; index++) {
                String materialId = materialOrder.get(index);
                SummaryMaterial summary = summaries.get(materialId);
                if (summary != null) {
                    text.append(materialId).append(" | 摘要 | Session ")
                            .append(summary.request().range().sessionId()).append(" | Workspace ")
                            .append(summary.workspace()).append(" | 区间 #")
                            .append(summary.request().range().afterEvidenceSequence()).append("..#")
                            .append(summary.request().range().throughEvidenceSequence()).append(" | 条目 ")
                            .append(summary.summary().items().size()).append('\n');
                    text.append("  主题: ").append(topics(summary.summary().items())).append('\n');
                } else {
                    MemoryNote note = notes.get(materialId);
                    text.append(materialId).append(" | 笔记 | Session ").append(note.sessionId())
                            .append(" | scope ").append(TaskCurationPrompts.scopeLabel(note.candidate().scope()))
                            .append(" | 条目 1\n");
                    text.append("  主题: ").append(note.candidate().topic()).append('\n');
                }
            }
        }
        if (end < materialOrder.size()) {
            text.append("下一页: offset=").append(end).append('\n');
        }
        return success(callId, limited(text.toString()));
    }

    /**
     * 读取单份材料正文并按页记录实际呈现的条目。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 读取结果
     */
    private ToolResult readMaterial(String callId, ObjectNode arguments) {
        String materialId = textArgument(arguments, "materialId");
        SummaryMaterial summary = summaries.get(materialId);
        MemoryNote note = notes.get(materialId);
        if (summary == null && note == null) {
            throw new IllegalArgumentException("材料不属于本轮范围: " + materialId);
        }
        List<MemoryItem> items = summary == null ? List.of(note.candidate()) : summary.summary().items();
        int offset = intArgument(arguments, "offset", 0, 0);
        int limit = intArgument(arguments, "limit", DEFAULT_PAGE_SIZE, 1);
        int start = Math.min(offset, items.size());
        int end = start + Math.min(limit, items.size() - start);
        StringBuilder header = new StringBuilder();
        header.append("材料 ").append(materialId).append(summary == null ? "（候选笔记）" : "（rollout 摘要）")
                .append('\n');
        if (summary == null) {
            header.append("来源 Session ").append(note.sessionId()).append('\n')
                    .append("scope ").append(TaskCurationPrompts.scopeLabel(note.candidate().scope())).append('\n');
        } else {
            header.append("来源 Session ").append(summary.request().range().sessionId()).append('\n')
                    .append("Workspace ").append(summary.workspace()).append('\n')
                    .append("区间 #").append(summary.request().range().afterEvidenceSequence()).append("..#")
                    .append(summary.request().range().throughEvidenceSequence()).append('\n');
        }
        header.append("条目 ").append(items.size()).append('\n');
        StringBuilder body = new StringBuilder();
        List<Integer> included = new ArrayList<>();
        int index = start;
        boolean truncated = false;
        while (index < end) {
            String itemText = TaskCurationPrompts.memoryItem(index, items.get(index));
            if (settings.readChars() > 0
                    && header.length() + body.length() + itemText.length() > settings.readChars()) {
                truncated = true;
                break;
            }
            body.append(itemText);
            included.add(index);
            index++;
        }
        if (items.isEmpty()) {
            body.append("（无新增事实）\n");
        }
        StringBuilder text = new StringBuilder(header).append(body);
        if (truncated) {
            text.append("（本次读取达到字符上限，请使用 offset=").append(index).append(" 继续）\n");
        } else if (index < items.size()) {
            text.append("下一页: offset=").append(index).append('\n');
        }
        recordReadItems(materialId, items.size(), included);
        return success(callId, text.toString());
    }

    /**
     * 记录本次实际呈现的材料条目，并在全部条目呈现后把材料标为已读。
     *
     * @param materialId 材料标识
     * @param total 材料条目总数
     * @param included 本次实际呈现的条目下标
     */
    private void recordReadItems(String materialId, int total, List<Integer> included) {
        Set<Integer> read = readItems.computeIfAbsent(materialId, ignored -> new LinkedHashSet<>());
        read.addAll(included);
        if (total == 0) {
            // 空摘要没有条目，读取一次即可视为已呈现
            completedMaterials.add(materialId);
            return;
        }
        for (int index = 0; index < total; index++) {
            if (!read.contains(index)) {
                return;
            }
        }
        completedMaterials.add(materialId);
    }

    /**
     * 提交显式改动。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 提交结果
     */
    private ToolResult submit(String callId, ObjectNode arguments) {
        if (submission.isPresent()) {
            return failure(callId, "本轮已经提交过整理结果");
        }
        long baselineVersion = longArgument(arguments, "baselineVersion");
        List<String> reviewed = stringArray(arguments.get("reviewedMaterials"), "reviewedMaterials");
        JsonNode changesNode = arguments.get("changes");
        if (changesNode == null || !changesNode.isArray()) {
            throw new IllegalArgumentException("changes 必须是数组");
        }
        List<MemoryEdit> edits = new ArrayList<>();
        for (JsonNode change : changesNode) {
            edits.add(parseEdit(change));
        }
        CurationSubmission candidateSubmission = new CurationSubmission(baselineVersion, edits, reviewed);
        TaskCurationValidator.CurationPlan plan = TaskCurationValidator.validate(context, candidateSubmission,
                presentedMaterials(), settings.maxEdits());
        submission = Optional.of(candidateSubmission);
        return success(callId, "提交已接受：改动 " + plan.edits().size() + " 条，审阅材料 "
                + candidateSubmission.reviewedMaterials().size() + " 份。");
    }

    /**
     * 解析一条显式改动。
     *
     * @param change 改动对象
     * @return 改动
     */
    private static MemoryEdit parseEdit(JsonNode change) {
        if (!change.isObject()) {
            throw new IllegalArgumentException("每条改动必须是对象");
        }
        String kindText = textArgument(change, "kind");
        MemoryEdit.Kind kind = switch (kindText) {
            case "add" -> MemoryEdit.Kind.ADD;
            case "update" -> MemoryEdit.Kind.UPDATE;
            case "remove" -> MemoryEdit.Kind.REMOVE;
            default -> throw new IllegalArgumentException("未知的改动类型: " + kindText);
        };
        String topic = textArgument(change, "topic");
        String scopeText = textArgument(change, "scope");
        Scope scope;
        if ("shared".equals(scopeText)) {
            JsonNode workspace = change.get("workspace");
            if (workspace != null && !workspace.isNull() && !workspace.asText().isBlank()) {
                throw new IllegalArgumentException("shared 作用域不能同时提供 workspace");
            }
            scope = Scope.shared();
        } else if ("workspace".equals(scopeText)) {
            scope = Scope.of(Path.of(textArgument(change, "workspace")));
        } else {
            throw new IllegalArgumentException("scope 必须是 shared 或 workspace");
        }
        String text = kind == MemoryEdit.Kind.REMOVE ? "" : textArgument(change, "text");
        String reason = optionalText(change, "reason");
        List<Long> evidence = longArray(change.get("evidenceSequences"), "evidenceSequences");
        List<String> sources = stringArray(change.get("sourceMaterials"), "sourceMaterials");
        return new MemoryEdit(kind, topic, scope, text, evidence, reason, sources);
    }

    /**
     * 生成成功结果。
     *
     * @param callId 调用 ID
     * @param output 输出正文
     * @return 成功结果
     */
    private static ToolResult success(String callId, String output) {
        return new ToolResult(callId, ToolResult.Status.SUCCESS, output, ToolResult.Source.HARNESS, Optional.empty());
    }

    /**
     * 生成失败结果。
     *
     * @param callId 调用 ID
     * @param message 失败原因
     * @return 失败结果
     */
    private static ToolResult failure(String callId, String message) {
        return new ToolResult(callId, ToolResult.Status.FAILURE, message, ToolResult.Source.HARNESS, Optional.empty());
    }

    /**
     * 按配置截断工具输出。
     *
     * @param text 完整输出
     * @return 截断后的输出
     */
    private String limited(String text) {
        if (settings.readChars() <= 0 || text.length() <= settings.readChars()) {
            return text;
        }
        return text.substring(0, settings.readChars()) + "\n（输出已截断，请使用 offset/limit 分段读取）\n";
    }

    /**
     * 读取条目主题列表。
     *
     * @param items 记忆条目
     * @return 主题列表文本
     */
    private static String topics(List<MemoryItem> items) {
        if (items.isEmpty()) {
            return "（无新增事实）";
        }
        return String.join(", ", items.stream().map(MemoryItem::topic).toList());
    }

    /**
     * 读取可选整数参数。
     *
     * @param arguments 参数对象
     * @param name 参数名
     * @param fallback 缺省值
     * @param minimum 最小值
     * @return 参数值
     */
    private static int intArgument(ObjectNode arguments, String name, int fallback, int minimum) {
        JsonNode value = arguments.get(name);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < minimum) {
            throw new IllegalArgumentException(name + " 必须是大于等于 " + minimum + " 的整数");
        }
        return value.asInt();
    }

    /**
     * 读取必填整数参数。
     *
     * @param arguments 参数对象
     * @param name 参数名
     * @return 参数值
     */
    private static long longArgument(ObjectNode arguments, String name) {
        JsonNode value = arguments.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalArgumentException("缺少整数参数 " + name);
        }
        return value.asLong();
    }

    /**
     * 读取必填文本参数。
     *
     * @param arguments 参数对象
     * @param name 参数名
     * @return 参数值
     */
    private static String textArgument(ObjectNode arguments, String name) {
        JsonNode value = arguments.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("缺少文本参数 " + name);
        }
        return value.asText();
    }

    /**
     * 读取必填文本参数。
     *
     * @param node 参数对象
     * @param name 参数名
     * @return 参数值
     */
    private static String textArgument(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("缺少文本参数 " + name);
        }
        return value.asText();
    }

    /**
     * 读取可选文本参数。
     *
     * @param node 参数对象
     * @param name 参数名
     * @return 参数值，未提供时为空字符串
     */
    private static String optionalText(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            return "";
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(name + " 必须是文本");
        }
        return value.asText();
    }

    /**
     * 读取字符串数组。
     *
     * @param node 数组节点
     * @param name 参数名
     * @return 字符串列表，节点缺失时为空列表
     */
    private static List<String> stringArray(JsonNode node, String name) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException(name + " 必须是数组");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isTextual() || element.asText().isBlank()) {
                throw new IllegalArgumentException(name + " 只能包含非空文本");
            }
            values.add(element.asText());
        }
        return List.copyOf(values);
    }

    /**
     * 读取正整数数组。
     *
     * @param node 数组节点
     * @param name 参数名
     * @return 正整数列表
     */
    private static List<Long> longArray(JsonNode node, String name) {
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException(name + " 必须是数组");
        }
        List<Long> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isIntegralNumber() || !element.canConvertToLong() || element.asLong() < 1) {
                throw new IllegalArgumentException(name + " 只能包含正整数");
            }
            values.add(element.asLong());
        }
        return List.copyOf(values);
    }

    /**
     * 构造分页参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode pageSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("offset").put("type", "integer").put("minimum", 0);
        properties.putObject("limit").put("type", "integer").put("minimum", 1);
        schema.putArray("required");
        return schema;
    }

    /**
     * 构造读取材料参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode readMaterialSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("materialId").put("type", "string");
        properties.putObject("offset").put("type", "integer").put("minimum", 0);
        properties.putObject("limit").put("type", "integer").put("minimum", 1);
        schema.putArray("required").add("materialId");
        return schema;
    }

    /**
     * 构造提交参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode submitSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("baselineVersion").put("type", "integer").put("minimum", 1);
        ObjectNode reviewed = properties.putObject("reviewedMaterials");
        reviewed.put("type", "array");
        reviewed.putObject("items").put("type", "string");
        ObjectNode changes = properties.putObject("changes");
        changes.put("type", "array");
        ObjectNode change = changes.putObject("items");
        change.put("type", "object");
        ObjectNode changeProperties = change.putObject("properties");
        ObjectNode kind = changeProperties.putObject("kind");
        kind.put("type", "string");
        ArrayNode kinds = kind.putArray("enum");
        kinds.add("add");
        kinds.add("update");
        kinds.add("remove");
        changeProperties.putObject("topic").put("type", "string");
        ObjectNode scope = changeProperties.putObject("scope");
        scope.put("type", "string");
        ArrayNode scopes = scope.putArray("enum");
        scopes.add("shared");
        scopes.add("workspace");
        changeProperties.putObject("workspace").put("type", "string");
        changeProperties.putObject("text").put("type", "string");
        ObjectNode evidence = changeProperties.putObject("evidenceSequences");
        evidence.put("type", "array");
        evidence.putObject("items").put("type", "integer").put("minimum", 1);
        changeProperties.putObject("reason").put("type", "string");
        ObjectNode sources = changeProperties.putObject("sourceMaterials");
        sources.put("type", "array");
        sources.putObject("items").put("type", "string");
        change.putArray("required").add("kind").add("topic").add("scope").add("evidenceSequences");
        schema.putArray("required").add("baselineVersion").add("reviewedMaterials").add("changes");
        return schema;
    }
}
