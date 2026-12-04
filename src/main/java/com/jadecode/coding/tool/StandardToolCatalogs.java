package com.jadecode.coding.tool;

import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRoute;
import com.jadecode.harness.verifier.VerificationTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 按角色装配正式服务的工具目录。
 * Executor 获得 Coding、Harness 上下文和 Task 工具；
 * Verifier 获得不包含结构化写入的 Coding 工具、Harness 上下文和报告工具。
 * 目录项同时决定模型可见定义和执行路径，避免展示与调用分派使用不同清单。
 */
public final class StandardToolCatalogs {

    /** Verifier 可调用的 Sandbox 工具。 */
    private static final Set<String> VERIFIER_CODING = Set.of("read_file", "grep", "shell");

    /** 隐藏构造器，工具目录只提供静态装配入口。 */
    private StandardToolCatalogs() {
    }

    /**
     * 创建 Executor 的完整工具目录。
     *
     * @param coding 提供 Coding 工具定义和参数契约的工具集
     * @param context 提供 Harness 上下文工具定义的工具集
     * @param tasks 提供 Task 工具目录项的工具集
     * @return Executor 工具目录
     */
    public static ToolCatalog executor(CodingTools coding, HarnessContextTools context, TaskTools tasks) {
        Objects.requireNonNull(coding, "coding");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(tasks, "tasks");
        List<ToolCatalog.Entry> entries = new ArrayList<>();
        addCoding(entries, coding.definitions(), false);
        addContext(entries, context.definitions());
        entries.addAll(tasks.entries());
        return new ToolCatalog(entries);
    }

    /**
     * 创建 Verifier 的完整工具目录。
     * Verifier 保留读取、搜索和 Shell，移除结构化写入；可单独提交验收报告。
     *
     * @param coding 提供 Coding 工具定义和参数契约的工具集
     * @param context 提供 Harness 上下文工具定义的工具集
     * @return Verifier 工具目录
     */
    public static ToolCatalog verifier(CodingTools coding, HarnessContextTools context) {
        Objects.requireNonNull(coding, "coding");
        Objects.requireNonNull(context, "context");
        List<ToolCatalog.Entry> entries = new ArrayList<>();
        addCoding(entries, coding.definitions(), true);
        addContext(entries, context.definitions());
        entries.add(new ToolCatalog.Entry(VerificationTools.reportDefinition(),
                ToolRoute.SUBMIT_VERIFICATION_REPORT));
        return new ToolCatalog(entries);
    }

    /**
     * 添加 Coding 工具目录项。
     *
     * @param entries 目标目录项列表
     * @param definitions Coding 工具定义
     * @param verifier 是否为 Verifier 目录
     */
    private static void addCoding(List<ToolCatalog.Entry> entries, List<ModelInput.ToolDefinition> definitions,
            boolean verifier) {
        for (ModelInput.ToolDefinition definition : definitions) {
            if (verifier && !VERIFIER_CODING.contains(definition.name())) {
                continue;
            }
            if (verifier) {
                var schema = definition.inputSchema();
                ((com.fasterxml.jackson.databind.node.ObjectNode) schema.get("properties")).remove("workdir");
                definition = new ModelInput.ToolDefinition(definition.name(), definition.description(), schema);
            }
            entries.add(new ToolCatalog.Entry(definition, ToolRoute.SANDBOX));
        }
    }

    /**
     * 添加 Harness 上下文工具目录项。
     *
     * @param entries 目标目录项列表
     * @param definitions 上下文工具定义
     */
    private static void addContext(List<ToolCatalog.Entry> entries, List<ModelInput.ToolDefinition> definitions) {
        for (ModelInput.ToolDefinition definition : definitions) {
            entries.add(new ToolCatalog.Entry(definition, ToolRoute.CONTEXT));
        }
    }
}
