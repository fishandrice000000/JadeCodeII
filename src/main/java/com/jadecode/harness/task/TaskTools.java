package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolRoute;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 由 Harness 直接执行的 Task 工具。
 * {@code memory_note} 保存候选记忆，默认限定到当前 Workspace，也可显式选择共享范围；
 * {@code read_task_memory} 返回最新已发布版本、全部 Workspace 分组内容和覆盖区间。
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
            new ModelInput.ToolDefinition(TaskToolNames.READ_TASK_MEMORY,
                    "读取当前 Session 绑定 Task 的最新已发布版本、共享与各 Workspace 的记忆以及覆盖区间。"
                            + "可选 version 参数用于读取同一 Task 的历史版本。",
                    readTaskSchema()));

    /** 保存候选笔记和 Task 快照。 */
    private final TaskStore store;

    /** 读取最新已发布版本。 */
    private final TaskMaintainer maintainer;

    /**
     * 创建 Task 工具集。
     *
     * @param store 保存候选笔记
     * @param maintainer 读取最新已发布版本
     */
    public TaskTools(TaskStore store, TaskMaintainer maintainer) {
        this.store = Objects.requireNonNull(store, "store");
        this.maintainer = Objects.requireNonNull(maintainer, "maintainer");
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
     * @return 成功回执或说明失败原因的结果
     * @throws IllegalArgumentException 工具名不属于 Task 工具
     */
    public ToolResult execute(String toolCallId, ToolCallBlock block, Execution execution) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(execution, "execution");
        if (execution.verificationId().isPresent()) {
            return failure(toolCallId, "Verifier 不能读写 Task 记忆");
        }
        if (TaskToolNames.MEMORY_NOTE.equals(block.name())) {
            return saveNote(toolCallId, block, execution);
        }
        if (TaskToolNames.READ_TASK_MEMORY.equals(block.name())) {
            return read(toolCallId, block, execution);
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
            MemoryItem candidate = new MemoryItem(topic, scope, text, evidence);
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
     * 读取 Task 内容，默认读取最新版，指定 version 时读取历史版本。
     *
     * @param toolCallId 当前调用 ID
     * @param block 原始调用块
     * @param execution 当前执行描述
     * @return 完整 Task 内容或失败说明
     */
    private ToolResult read(String toolCallId, ToolCallBlock block, Execution execution) {
        Optional<Long> version = optionalVersion(block.arguments().get("version"));
        TaskSnapshot snapshot;
        boolean historical = false;
        try {
            if (version.isPresent()) {
                snapshot = maintainer.readForSessionVersion(execution.sessionId(), version.orElseThrow()).orElse(null);
                if (snapshot == null) {
                    return failure(toolCallId, "Task 版本不存在: " + version.orElseThrow());
                }
                Optional<TaskSnapshot> latest = maintainer.readForSession(execution.sessionId());
                historical = latest.isEmpty() || latest.orElseThrow().version() != snapshot.version();
            } else {
                snapshot = maintainer.readForSession(execution.sessionId()).orElse(null);
            }
        } catch (NoSuchElementException missing) {
            return failure(toolCallId, "Session 不存在: " + missing.getMessage());
        } catch (IllegalArgumentException invalid) {
            return failure(toolCallId, "version 参数错误: " + invalid.getMessage());
        }
        if (snapshot == null) {
            return failure(toolCallId, "当前 Session 没有绑定 Task");
        }
        return new ToolResult(toolCallId, ToolResult.Status.SUCCESS,
                TaskMemoryText.forTool(snapshot, execution.workspace(), historical), ToolResult.Source.HARNESS,
                Optional.empty());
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
     * 读取可选的版本号。
     *
     * @param node 参数节点
     * @return 版本号，未提供时为空
     * @throws IllegalArgumentException 版本号不是正整数
     */
    private static Optional<Long> optionalVersion(JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 1) {
            throw new IllegalArgumentException("version 必须是正整数");
        }
        return Optional.of(node.asLong());
    }

    /**
     * 构造 {@code read_task_memory} 的参数 Schema。
     *
     * @return 参数对象 Schema
     */
    private static ObjectNode readTaskSchema() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("version").put("type", "integer").put("minimum", 1)
                .put("description", "可选；指定时读取同一 Task 的历史版本");
        schema.putArray("required");
        return schema;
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
