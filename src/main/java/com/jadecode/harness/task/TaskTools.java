package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolContracts;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolResultOutput;
import com.jadecode.harness.tool.ToolRoute;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 由 Harness 直接执行的 Task 工具。
 * {@code memory_note} 保存候选记忆，默认限定到当前 Workspace，也可显式选择共享范围；
 * {@code read_task_memory} 与 {@code search_task_memory} 按固定版本返回正文或命中。
 * 工具失败以 {@link ToolResult.Status#FAILURE} 交付，不中断同批其他调用。
 */
public final class TaskTools {

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Task 工具的模型定义，默认只登记给 Executor。 */
    private static final List<ModelInput.ToolDefinition> DEFINITIONS = List.of(
            new ModelInput.ToolDefinition(TaskToolNames.MEMORY_NOTE,
                    "提出一条候选 Task 记忆。默认适用于当前 Workspace；scope=shared 时适用于共享范围。"
                            + "Harness 按原 Tool Call 溯源并去重，候选由 Task Maintainer 合并。",
                    memoryNoteSchema()),
            ToolContracts.definition(TaskToolNames.READ_TASK_MEMORY),
            ToolContracts.definition(TaskToolNames.SEARCH_TASK_MEMORY));

    /** 保存候选笔记和 Task 快照。 */
    private final TaskStore store;

    /** 读取已发布 Task 版本的一页。 */
    private final TaskMemoryPageReader pageReader;

    /**
     * 创建 Task 工具集。
     *
     * @param store 保存候选笔记
     * @param maintainer 读取最新已发布版本
     */
    public TaskTools(TaskStore store, TaskMaintainer maintainer) {
        this(store, maintainer, TaskMemoryView.PUBLISHED);
    }

    /**
     * 使用同一 Task 读取范围执行精读和搜索，候选笔记仍交给真实维护器。
     *
     * @param store 保存候选笔记
     * @param maintainer 读取真实的已发布版本
     * @param view 选择 Executor 能读的记忆版本
     */
    public TaskTools(TaskStore store, TaskMaintainer maintainer, TaskMemoryView view) {
        this.store = Objects.requireNonNull(store, "store");
        this.pageReader = new TaskMemoryPageReader(Objects.requireNonNull(maintainer, "maintainer"), view);
    }

    /**
     * 返回 Task 工具的模型定义。
     *
     * @return 工具名、用途和参数 Schema
     */
    public List<ModelInput.ToolDefinition> definitions() {
        return DEFINITIONS;
    }

    /**
     * 返回带 Task 执行路径的工具目录项，供 Executor 工具目录装配。
     *
     * @return Task 工具目录项
     */
    public List<ToolCatalog.Entry> entries() {
        return DEFINITIONS.stream().map(definition -> new ToolCatalog.Entry(definition, ToolRoute.TASK)).toList();
    }

    /**
     * 执行一条 Task 工具调用。
     *
     * @param toolCallId 该调用的持久 ID
     * @param block 原始调用块
     * @param execution 当前 Executor 执行描述
     * @param excerptChars 读取回执的字符额度
     * @param visibleVersion 本次请求实际可见的目录版本
     * @return 成功回执或说明失败原因的结果
     * @throws IllegalArgumentException 工具名不属于 Task 工具
     */
    public ToolResult execute(String toolCallId, ToolCallBlock block, Execution execution, int excerptChars,
            OptionalLong visibleVersion) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(execution, "execution");
        if (execution.verificationId().isPresent()) {
            return failure(toolCallId, "Verifier 不能读写 Task 记忆");
        }
        if (TaskToolNames.MEMORY_NOTE.equals(block.name())) {
            return saveNote(toolCallId, block, execution);
        }
        if (TaskToolNames.READ_TASK_MEMORY.equals(block.name())
                || TaskToolNames.SEARCH_TASK_MEMORY.equals(block.name())) {
            return read(toolCallId, block, execution, excerptChars, visibleVersion);
        }
        throw new IllegalArgumentException("未知的 Task 工具: " + block.name());
    }

    /**
     * 解析并保存候选笔记。
     *
     * @param toolCallId 当前调用 ID
     * @param block 原始调用块
     * @param execution 当前执行描述
     * @return 保存结果
     */
    private ToolResult saveNote(String toolCallId, ToolCallBlock block, Execution execution) {
        ObjectNode arguments = block.arguments();
        try {
            String topic = requireText(arguments, "topic");
            String text = requireText(arguments, "text");
            JsonNode scopeNode = arguments.get("scope");
            String scopeValue = scopeNode == null || scopeNode.isNull() ? "workspace" : scopeNode.asText();
            Scope scope;
            if ("shared".equals(scopeValue)) {
                scope = Scope.shared();
            } else if ("workspace".equals(scopeValue)) {
                scope = Scope.of(execution.workspace());
            } else {
                return failure(toolCallId, "scope 必须是 shared 或 workspace");
            }
            List<Long> evidence = optionalEvidence(arguments.get("evidenceSequences"));
            MemoryFact candidate = new MemoryFact(topic, scope, text, evidence);
            TaskStore.MemoryNote note = store.saveMemoryNote(toolCallId, candidate);
            return new ToolResult(toolCallId, ToolResult.Status.SUCCESS,
                    "候选记忆已保存: [" + note.candidate().topic() + "] " + note.candidate().text()
                            + "；来源 Session " + note.sessionId() + "。",
                    ToolResult.Source.HARNESS, Optional.empty());
        } catch (IllegalArgumentException invalid) {
            return failure(toolCallId, "memory_note 参数错误: " + invalid.getMessage());
        } catch (NoSuchElementException missing) {
            return failure(toolCallId, "memory_note 来源不存在: " + missing.getMessage());
        } catch (IllegalStateException conflict) {
            return failure(toolCallId, "memory_note 冲突: " + conflict.getMessage());
        }
    }

    /**
     * 校验模型参数，从 Session 绑定的已发布版本读取一页。
     *
     * @param toolCallId 当前调用标识
     * @param block 原始调用块
     * @param execution 当前执行描述
     * @param excerptChars 回执字符额度
     * @param visibleVersion 本次请求实际可见的目录版本
     * @return 本页或错误回执
     */
    private ToolResult read(String toolCallId, ToolCallBlock block, Execution execution, int excerptChars,
            OptionalLong visibleVersion) {
        ObjectNode arguments = block.arguments();
        try {
            ToolContracts.validate(block.name(), arguments);
            String page = pageReader.readPage(execution.sessionId(), execution.workspace(), block.name(), arguments,
                    visibleVersion, excerptChars);
            return new ToolResult(toolCallId, ToolResult.Status.SUCCESS, page, ToolResult.Source.HARNESS,
                    Optional.empty());
        } catch (NoSuchElementException | IllegalArgumentException invalid) {
            return failure(toolCallId,
                    ToolResultOutput.excerpt(block.name() + ": " + invalid.getMessage(), excerptChars));
        }
    }

    /**
     * 读取必填非空文本参数。
     *
     * @param arguments 参数对象
     * @param name 参数名
     * @return 参数文本
     * @throws IllegalArgumentException 参数缺失、不是文本或为空白
     */
    private static String requireText(ObjectNode arguments, String name) {
        JsonNode value = arguments.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("缺少文本参数 " + name);
        }
        return value.asText();
    }

    /**
     * 读取可选的证据序号数组。
     *
     * @param node 参数节点
     * @return 证据序号，未提供时为空列表
     * @throws IllegalArgumentException 数组含非正整数
     */
    private static List<Long> optionalEvidence(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("evidenceSequences 必须是数组");
        }
        List<Long> evidence = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isIntegralNumber() || !element.canConvertToLong() || element.asLong() < 1) {
                throw new IllegalArgumentException("evidenceSequences 必须是正整数");
            }
            evidence.add(element.asLong());
        }
        return List.copyOf(evidence);
    }

    /**
     * 生成失败工具结果。
     *
     * @param toolCallId 当前调用 ID
     * @param message 失败原因
     * @return Harness 失败结果
     */
    private static ToolResult failure(String toolCallId, String message) {
        return new ToolResult(toolCallId, ToolResult.Status.FAILURE, message, ToolResult.Source.HARNESS,
                Optional.empty());
    }

    /**
     * 构造 {@code memory_note} 的参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode memoryNoteSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("topic").put("type", "string").put("description", "识别同一事项的稳定主题");
        properties.putObject("text").put("type", "string").put("description", "候选记忆正文");
        ObjectNode scope = properties.putObject("scope");
        scope.put("type", "string");
        ArrayNode allowed = scope.putArray("enum");
        allowed.add("workspace");
        allowed.add("shared");
        scope.put("description", "默认 workspace；shared 表示跨 Workspace 共享");
        ObjectNode evidence = properties.putObject("evidenceSequences");
        evidence.put("type", "array");
        ObjectNode sequence = evidence.putObject("items");
        sequence.put("type", "integer");
        sequence.put("minimum", 1);
        evidence.put("description", "可选的原始证据序号");
        schema.putArray("required").add("topic").add("text");
        return schema;
    }
}
