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

    /** 保存一个主题的草稿编辑。 */
    static final String EDIT_TASK_MEMORY = "edit_task_memory";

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

    /** 用于提示本轮净改动证据归属的冻结索引。 */
    private final TaskCurationEvidence evidence;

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

    /** 已受理编辑形成的本轮私有草稿。 */
    private TaskMemoryDraft draft = TaskMemoryDraft.EMPTY;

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
        this.evidence = new TaskCurationEvidence(context);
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
     * @param saved 已保存的本轮草稿
     * @param progress 已提交的阅读和输入呈现进度
     */
    void restore(TaskMemoryDraft saved, CuratorRunStore.ReadProgress progress) {
        draft = saved;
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
                ToolContracts.definition(TaskToolNames.READ_TASK_MEMORY),
                ToolContracts.definition(TaskToolNames.SEARCH_TASK_MEMORY),
                new ModelInput.ToolDefinition(LIST_MATERIALS,
                        "列出本轮冻结的 rollout 摘要和候选笔记索引。按回执给出的 offset 和 charOffset 续读，列表本身不能作为已审阅依据。",
                        pageSchema()),
                new ModelInput.ToolDefinition(READ_MATERIAL,
                        "按材料标识读取候选事实及其证据。按回执给出的 offset 和 charOffset 续读正文。",
                        readMaterialSchema()),
                ToolContracts.definition(EDIT_TASK_MEMORY),
                ToolContracts.definition(SUBMIT_TASK_MEMORY));
    }

    /**
     * 返回当前私有草稿的修订号和净改动。
     *
     * @return 当前修订的草稿
     */
    TaskMemoryDraft draft() {
        return draft;
    }

    /**
     * 展开本轮已保存的编辑，保留仍待修订的超额条目。
     *
     * @return 草稿当前逻辑内容
     */
    private List<MemoryItem> memory() {
        return TaskMemoryEditor.overlay(context.base().memory(), draft.edits());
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
                case EDIT_TASK_MEMORY -> edit(callId, block.arguments());
                case TaskToolNames.READ_TASK_MEMORY, TaskToolNames.SEARCH_TASK_MEMORY ->
                    lookup(callId, block.name(), block.arguments());
                case LIST_MATERIALS -> listMaterials(callId, block.arguments());
                case READ_MATERIAL -> readMaterial(callId, block.arguments());
                case SUBMIT_TASK_MEMORY -> submit(callId, block.arguments());
                default -> failure(callId, "未知的整理工具: " + block.name());
            };
        } catch (IllegalArgumentException invalid) {
            String diagnostic = invalid.getMessage();
            if (settings.readChars() > 0
                    && (TaskToolNames.READ_TASK_MEMORY.equals(block.name())
                            || TaskToolNames.SEARCH_TASK_MEMORY.equals(block.name()))) {
                diagnostic = ToolResultOutput.excerpt(diagnostic, settings.readChars());
            }
            return failure(callId, diagnostic);
        }
    }

    /**
     * 搜索或精读冻结基线叠加当前草稿后的一条记忆，保留材料阅读进度。
     *
     * @param callId 工具调用 ID
     * @param tool 搜索或精读工具名
     * @param arguments 查询表达式或精读的版本、作用域和主题
     * @return 带定位的命中目录或指定主题的正文和证据
     * @throws IllegalArgumentException 范围、版本、游标或定位无效
     */
    private ToolResult lookup(String callId, String tool, ObjectNode arguments) {
        ToolContracts.validate(tool, arguments);
        if (arguments.path("version").asLong(context.base().version()) != context.base().version()) {
            throw new IllegalArgumentException("仅可读取本轮冻结基线版本 " + context.base().version());
        }
        return success(callId, TaskMemoryLookup.read(tool, arguments, context.base(), memory(), Optional.empty(),
                settings.readChars()));
    }

    /**
     * 修改当前草稿中的一个主题，并在成功回执里指出容量超额或本条净改动缺少的依据。
     *
     * @param callId 本次调用 ID
     * @param arguments 编辑类型、定位和本条内容
     * @return 已保存的主题、新修订号及需核对的问题
     * @throws IllegalArgumentException 编辑字段或目标无效
     */
    private ToolResult edit(String callId, ObjectNode arguments) {
        ToolContracts.validate(EDIT_TASK_MEMORY, arguments);
        String topic = textArgument(arguments, "topic");
        Scope scope = TaskMemoryLookup.concreteScope(textArgument(arguments, "scope"));
        MemoryEdit edit = parseEdit(arguments, topic, scope);
        TaskMemoryDraft next = draft.edit(context.base().memory(), edit);
        List<MemoryItem> candidate = TaskMemoryEditor.overlay(context.base().memory(), next.edits());
        List<MemoryItem> edited = candidate.stream().filter(item -> item.scope().equals(scope)
                && item.topic().equals(edit.topic())).toList();
        List<String> issues = TaskMemoryEditor.capacityIssues(candidate.size(), edited);
        // 删掉本轮新增项或抄回基线会抵消净改动，此时没有待发布的依据要核对。
        next.edits().stream().filter(net -> net.scope().equals(scope) && net.topic().equals(edit.topic()))
                .findFirst().ifPresent(net -> issues.addAll(evidence.advice(net, presentedMaterials)));
        String route = edited.isEmpty() ? "已移除" : edited.getFirst().readWhen();
        draft = next;
        return success(callId, "草稿已保存，draftRevision=" + draft.revision() + "，"
                + TaskCurationPrompts.scopeLabel(scope) + " / " + edit.topic() + " — " + route
                + (issues.isEmpty() ? "" : "\n" + String.join("\n", issues)));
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
     * 核对当前修订、净改动和已呈现材料，固定待发布的候选。
     *
     * @param callId 调用 ID
     * @param arguments 参数
     * @return 提交结果
     */
    private ToolResult submit(String callId, ObjectNode arguments) {
        if (submission.isPresent()) {
            return failure(callId, "本轮已经提交过整理结果");
        }
        ToolContracts.validate(SUBMIT_TASK_MEMORY, arguments);
        long baselineVersion = arguments.required("baselineVersion").longValue();
        if (arguments.required("draftRevision").longValue() != draft.revision()) {
            throw new IllegalArgumentException("草稿修订号不符，当前 draftRevision=" + draft.revision());
        }
        List<String> reviewed = stringArray(arguments.get("reviewedMaterials"), "reviewedMaterials");
        CurationSubmission candidateSubmission = new CurationSubmission(baselineVersion, draft.edits(), reviewed);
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
     * @param topic 完整主题名
     * @param scope 目标作用域
     * @return 改动
     */
    private static MemoryEdit parseEdit(JsonNode change, String topic, Scope scope) {
        String kindText = textArgument(change, "kind");
        MemoryEdit.Kind kind = switch (kindText) {
            case "add" -> MemoryEdit.Kind.ADD;
            case "update" -> MemoryEdit.Kind.UPDATE;
            case "remove" -> MemoryEdit.Kind.REMOVE;
            default -> throw new IllegalArgumentException("未知的改动类型: " + kindText);
        };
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

}
