package com.jadecode.harness.fixture;

import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRoute;
import com.jadecode.harness.verifier.VerificationTools;
import java.util.ArrayList;
import java.util.List;

/** 为测试装配角色工具目录。 */
public final class TestCatalogs {

    /** 禁止创建工具目录装配器实例。 */
    private TestCatalogs() {
    }

    /**
     * 创建 Executor 目录。
     *
     * @param tools 普通工具定义
     * @return 含提交验收动作的 Executor 目录
     */
    public static ToolCatalog executor(List<ModelInput.ToolDefinition> tools) {
        List<ToolCatalog.Entry> entries = ordinary(tools, false);
        entries.add(new ToolCatalog.Entry(VerificationTools.submissionDefinition(), ToolRoute.SUBMIT_VERIFICATION));
        return new ToolCatalog(entries);
    }

    /**
     * 创建 Verifier 目录。
     *
     * @param tools 普通工具定义
     * @return Verifier 目录
     */
    public static ToolCatalog verifier(List<ModelInput.ToolDefinition> tools) {
        List<ToolCatalog.Entry> entries = ordinary(tools, true);
        entries.add(new ToolCatalog.Entry(VerificationTools.reportDefinition(),
                ToolRoute.SUBMIT_VERIFICATION_REPORT));
        return new ToolCatalog(entries);
    }

    /**
     * 把普通工具定义转换为目录项。
     *
     * @param tools 工具定义
     * @param verifier 是否为 Verifier 目录
     * @return 目录项
     */
    private static List<ToolCatalog.Entry> ordinary(List<ModelInput.ToolDefinition> tools, boolean verifier) {
        List<ToolCatalog.Entry> entries = new ArrayList<>();
        for (ModelInput.ToolDefinition tool : tools) {
            if (VerificationTools.isSubmission(tool.name()) || VerificationTools.isReport(tool.name())) {
                continue;
            }
            if (verifier && ("write_file".equals(tool.name()) || "edit_file".equals(tool.name())
                    || TaskToolNames.MEMORY_NOTE.equals(tool.name())
                    || TaskToolNames.READ_TASK_MEMORY.equals(tool.name()))) {
                continue;
            }
            ToolRoute route = HarnessContextTools.READ_LOG.equals(tool.name())
                    || HarnessContextTools.COMPACT_CONTEXT.equals(tool.name())
                            ? ToolRoute.CONTEXT
                            : TaskToolNames.INTERNAL_TOOL_NAMES.contains(tool.name())
                                    ? ToolRoute.TASK
                                    : ToolRoute.SANDBOX;
            entries.add(new ToolCatalog.Entry(tool, route));
        }
        return entries;
    }
}
