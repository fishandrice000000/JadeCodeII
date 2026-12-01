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
import com.jadecode.harness.task.TaskReadPage.Cursor;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.tool.ToolContracts;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolResultOutput;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Memory Curator 的受限工具集，固定到本轮基线版本和冻结材料。
 * 读取工具只能访问本轮快照；提交工具复用发布校验并只接受一次成功提交。
 */
final class TaskCuratorTools {

    /** 生成模型可据此修正调用的错误回执。 */
    private static final TaskCurationDiagnostics DIAGNOSTICS = new StandardTaskCurationDiagnostics();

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

    /** 工具已完整返回正文的材料条目标记。 */
    private final Map<String, Set<Integer>> readItems = new HashMap<>();

    /** 已返回但尚未读完的条目，从正文开头连续读到的字符位置。 */
    private final Map<String, Map<Integer, Integer>> partialReads = new HashMap<>();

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
     * 恢复工具读取用的材料断点。
     *
     * @param progress 已提交的阅读和输入呈现进度
     */
    void restore(CuratorRunStore.ReadProgress progress) {
        progress.readItems().forEach((id, items) -> readItems.put(id, new LinkedHashSet<>(items)));
        progress.partialReads().forEach((id, offsets) -> partialReads.put(id, new HashMap<>(offsets)));
        completedMaterials.addAll(progress.completedMaterials());
        presentedMaterials.addAll(progress.presentedMaterials());
    }

    /**
     * 返回当前工具状态的持久化副本。
     *
     * @return 已读取条目、字符位置和已呈现材料
     */
    CuratorRunStore.ReadProgress readProgress() {
        Map<String, Set<Integer>> items = new HashMap<>();
        readItems.forEach((id, indices) -> items.put(id, Set.copyOf(indices)));
        Map<String, Map<Integer, Integer>> partial = new HashMap<>();
        partialReads.forEach((id, offsets) -> partial.put(id, Map.copyOf(offsets)));
        return new CuratorRunStore.ReadProgress(items, partial, Set.copyOf(completedMaterials),
                Set.copyOf(presentedMaterials));
    }

    /**
     * 返回本轮工具定义。
     *
     * @return 工具定义
     */
    List<ModelInput.ToolDefinition> definitions() {
        return List.of(
                new ModelInput.ToolDefinition(READ_TASK,
                        "读取冻结基线的定义、覆盖范围与记忆，或提供 scope 与 topic 精读一条。按回执给出的参数续页。",
                        readTaskSchema()),
                ToolContracts.definition(TaskToolNames.TASK_MEMORY_SEARCH),
                new ModelInput.ToolDefinition(LIST_MATERIALS,
                        "列出本轮冻结的 rollout 摘要和候选笔记索引。按回执给出的 offset 和 charOffset 续读，列表本身不能作为已审阅依据。",
                        pageSchema()),
                new ModelInput.ToolDefinition(READ_MATERIAL,
                        "按材料标识读取候选事实及其证据。按回执给出的 offset 和 charOffset 续读正文。",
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
                case TaskToolNames.TASK_MEMORY_SEARCH -> lookup(callId, block.name(), block.arguments());
                case LIST_MATERIALS -> listMaterials(callId, block.arguments());
                case READ_MATERIAL -> readMaterial(callId, block.arguments());
                case SUBMIT_TASK_MEMORY -> submit(callId, block.arguments());
                default -> failure(callId, "未知的整理工具: " + block.name());
            };
        } catch (IllegalArgumentException invalid) {
            String diagnostic = invalid.getMessage();
            if (settings.readChars() > 0
                    && (READ_TASK.equals(block.name()) || TaskToolNames.TASK_MEMORY_SEARCH.equals(block.name()))) {
                diagnostic = ToolResultOutput.excerpt(diagnostic, settings.readChars());
            }
            return failure(callId, diagnostic);
        }
    }

    /**
     * 读取基线 Task 的定义、覆盖范围和记忆分页。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 带续读位置的读取结果
     */
    private ToolResult readTask(String callId, ObjectNode arguments) {
        if (arguments.has("topic") || arguments.has("scope") || arguments.has("cursor")) {
            return lookup(callId, READ_TASK, arguments);
        }
        if (arguments.has("version") && longArgument(arguments, "version") != context.base().version()) {
            throw new IllegalArgumentException("仅可读取本轮冻结基线版本 " + context.base().version());
        }
        List<MemoryItem> memory = context.base().memory();
        StringBuilder header = new StringBuilder();
        header.append("Task ").append(context.base().taskId()).append(" 基线版本 ")
                .append(context.base().version()).append("（内容版本 ")
                .append(context.base().contentVersion()).append("）。\n")
                .append("共享目标:\n").append(context.base().definition().goal()).append('\n')
                .append("共享约束:\n");
        if (context.base().definition().constraints().isEmpty()) {
            header.append("（无）\n");
        } else {
            for (String constraint : context.base().definition().constraints()) {
                header.append("- ").append(constraint).append('\n');
            }
        }
        header.append("覆盖范围:\n").append(TaskCurationPrompts.coverage(context.base().coveredHistory()))
                .append("记忆条目 ").append(memory.size()).append(" 条。\n");
        TaskReadPage page = readPage(arguments, readCursor(arguments), header.toString(), memory.size(), "（无）\n",
                index -> TaskCurationPrompts.memoryItem(index, memory.get(index)));
        return success(callId, page.text());
    }

    /**
     * 在冻结基线内搜索或精读，回执不改变候选材料的阅读进度。
     *
     * @param callId 工具调用 ID
     * @param tool 搜索或精读工具名
     * @param arguments 首次调用或续页的参数
     * @return 一页带定位的搜索结果或条目正文
     * @throws IllegalArgumentException 范围、版本、游标或定位无效
     */
    private ToolResult lookup(String callId, String tool, ObjectNode arguments) {
        ToolContracts.validate(READ_TASK.equals(tool) ? TaskToolNames.READ_TASK_MEMORY : tool, arguments);
        TaskMemoryLookup lookup = TaskMemoryLookup.parse(tool, context.base(), Optional.empty(), arguments,
                context.base().version());
        return success(callId, lookup.page(context.base(), Optional.empty(), settings.readChars()));
    }

    /**
     * 列出本轮材料索引。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 带续读位置的列表结果
     */
    private ToolResult listMaterials(String callId, ObjectNode arguments) {
        String header = "本轮材料 " + materialOrder.size() + " 份。\n";
        TaskReadPage page = readPage(arguments, readCursor(arguments), header, materialOrder.size(), "（无）\n",
                index -> materialListing(materialOrder.get(index)));
        return success(callId, page.text());
    }

    /**
     * 格式化单条材料索引的来源、范围和主题。
     *
     * @param materialId 本轮冻结材料的标识
     * @return 材料索引文本
     */
    private String materialListing(String materialId) {
        SummaryMaterial summary = summaries.get(materialId);
        if (summary != null) {
            return materialId + " | 摘要 | Session " + summary.request().range().sessionId()
                    + " | Workspace " + summary.workspace() + " | 区间 #"
                    + summary.request().range().afterEvidenceSequence() + "..#"
                    + summary.request().range().throughEvidenceSequence() + " | 条目 "
                    + summary.summary().items().size() + "\n  主题: " + topics(summary.summary().items()) + "\n";
        }
        MemoryNote note = notes.get(materialId);
        return materialId + " | 笔记 | Session " + note.sessionId()
                + " | scope " + TaskCurationPrompts.scopeLabel(note.candidate().scope())
                + " | 条目 1\n  主题: " + note.candidate().topic() + "\n";
    }

    /**
     * 按条目及字符位置读取材料正文，累计可以作为审阅依据的完整条目。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 带续读位置的读取结果
     * @throws IllegalArgumentException 材料不在本轮范围内，或续读位置跳过了未返回的正文
     */
    private ToolResult readMaterial(String callId, ObjectNode arguments) {
        String materialId = textArgument(arguments, "materialId");
        SummaryMaterial summary = summaries.get(materialId);
        MemoryNote note = notes.get(materialId);
        if (summary == null && note == null) {
            throw new IllegalArgumentException(DIAGNOSTICS.unknownMaterial(materialId));
        }
        List<MemoryFact> items = summary == null ? List.of(note.candidate()) : summary.summary().items();
        Cursor start = readCursor(arguments);
        Set<Integer> completed = readItems.computeIfAbsent(materialId, ignored -> new LinkedHashSet<>());
        Map<Integer, Integer> partial = partialReads.computeIfAbsent(materialId, ignored -> new HashMap<>());
        if (start.charOffset() > partial.getOrDefault(start.offset(), 0) && !completed.contains(start.offset())) {
            throw new IllegalArgumentException("charOffset 跳过了未读正文，请从条目开头或已返回的续读位置读取");
        }
        StringBuilder header = new StringBuilder();
        header.append("材料 ").append(materialId).append(summary == null ? "（候选笔记）" : "（rollout 摘要）")
                .append('\n');
        if (summary == null) {
            header.append("来源 Session ").append(note.sessionId()).append('\n')
                    .append("scope ").append(TaskCurationPrompts.scopeLabel(note.candidate().scope())).append('\n');
        } else {
            header.append("来源 Session ").append(summary.request().range().sessionId()).append('\n')
                    .append("Workspace ").append(summary.workspace()).append('\n')
                    .append("区间 #").append(summary.request().range().afterEvidenceSequence())
                    .append("..#").append(summary.request().range().throughEvidenceSequence()).append('\n');
        }
        header.append("条目 ").append(items.size()).append('\n');
        TaskReadPage page = readPage(arguments, start, header.toString(), items.size(), "（无新增事实）\n",
                index -> TaskCurationPrompts.fact(index, items.get(index)));
        Cursor next = page.next();
        for (int index = start.offset(); index < next.offset(); index++) {
            completed.add(index);
            partial.remove(index);
        }
        if (next.charOffset() > 0 && !completed.contains(next.offset())) {
            partial.merge(next.offset(), next.charOffset(), Math::max);
        }
        // 空摘要也须实际读取一次完整说明。审阅资格在下次发送包含该回执的模型请求时生效
        if (completed.size() == Math.max(1, items.size())) {
            completedMaterials.add(materialId);
        }
        return success(callId, page.text());
    }

    /**
     * 读取工具的条目和字符位置，缺省从第一条开头读取。
     *
     * @param arguments 工具参数
     * @return 本页开始位置
     */
    private static Cursor readCursor(ObjectNode arguments) {
        return new Cursor(intArgument(arguments, "offset", 0, 0), intArgument(arguments, "charOffset", 0, 0));
    }

    /**
     * 按回执字符数和条目数分页。页头随首条正文读取，空列表时可单独续读页头。
     * 没有字符上限时，后续页也附带完整页头。
     *
     * @param arguments 工具参数，用于读取分页条数
     * @param start 本页开始位置
     * @param header 列表或材料的固定页头
     * @param total 正文条目数
     * @param empty 无条目时显示的正文
     * @param render 根据条目下标生成正文
     * @return 本页正文及下一次续读位置
     * @throws IllegalArgumentException 读取位置无效，或字符上限无法容纳正文和续读位置
     */
    private TaskReadPage readPage(ObjectNode arguments, Cursor start, String header, int total, String empty,
            IntFunction<String> render) {
        int limit = intArgument(arguments, "limit", DEFAULT_PAGE_SIZE, 1);
        TaskReadPage page = TaskReadPage.read(start, limit, Math.max(1, total), settings.readChars(), index -> {
            String item = total == 0 ? empty : render.apply(index);
            return index == 0 ? header + item : item;
        });
        if (settings.readChars() == 0 && start.offset() > 0) {
            return new TaskReadPage(header + page.text(), page.next());
        }
        return page;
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
            try {
                edits.add(parseEdit(change));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("changes[" + edits.size() + "]: " + invalid.getMessage(), invalid);
            }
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
        String readWhen = kind == MemoryEdit.Kind.REMOVE ? "" : textArgument(change, "readWhen");
        String text = kind == MemoryEdit.Kind.REMOVE ? "" : textArgument(change, "text");
        String reason = optionalText(change, "reason");
        List<Long> evidence = longArray(change.get("evidenceSequences"), "evidenceSequences");
        List<String> sources = stringArray(change.get("sourceMaterials"), "sourceMaterials");
        return new MemoryEdit(kind, topic, scope, readWhen, text, evidence, reason, sources);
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
     * 读取条目主题列表。
     *
     * @param items 记忆条目
     * @return 主题列表文本
     */
    private static String topics(List<MemoryFact> items) {
        if (items.isEmpty()) {
            return "（无新增事实）";
        }
        return String.join(", ", items.stream().map(MemoryFact::topic).toList());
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
        properties.putObject("limit").put("type", "integer").put("minimum", 1)
                .put("description", "本页最多读取的条目数");
        properties.putObject("charOffset").put("type", "integer").put("minimum", 0)
                .put("description", "当前条目内的续读位置，按上一页回执填写，读取新条目时省略");
        schema.putArray("required");
        return schema;
    }

    /**
     * 为旧有按位置读取和固定主题精读提供同一工具定义。
     *
     * @return 冻结基线读取参数
     */
    private static ObjectNode readTaskSchema() {
        ObjectNode schema = pageSchema();
        ObjectNode properties = (ObjectNode) schema.get("properties");
        properties.setAll((ObjectNode) ToolContracts.definition(TaskToolNames.READ_TASK_MEMORY)
                .inputSchema().get("properties"));
        properties.withObjectProperty("version").put("description", "仅可指定冻结基线版本，可省略");
        return schema;
    }

    /**
     * 构造读取材料参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode readMaterialSchema() {
        ObjectNode schema = pageSchema();
        ((ObjectNode) schema.get("properties")).putObject("materialId").put("type", "string");
        ((ArrayNode) schema.get("required")).add("materialId");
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
        changeProperties.putObject("readWhen").put("type", "string").put("minLength", 1)
                .put("description", "add 和 update 时必填，以非空单行文本说明何时值得读取该条正文");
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
