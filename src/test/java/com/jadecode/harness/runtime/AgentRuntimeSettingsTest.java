package com.jadecode.harness.runtime;

import com.jadecode.harness.model.ExecutionModelOptions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRoute;
import com.jadecode.harness.verifier.VerificationTools;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 验证角色工具目录与验收动作的装配约束。
 */
class AgentRuntimeSettingsTest {

    /**
     * 装配检查两个角色的工具目录、Verifier 报告动作和 Task 工具的归属。
     */
    @Test
    void requiresBothRoleCatalogsAndOwnedActions() {
        ModelInput.ToolDefinition read = new ModelInput.ToolDefinition("read_file", "读取",
                JsonNodeFactory.instance.objectNode());
        ToolCatalog executor = TestCatalogs.executor(List.of(read));
        ToolCatalog plainVerifier = new ToolCatalog(List.of(new ToolCatalog.Entry(read, ToolRoute.SANDBOX)));
        ToolCatalog report = TestCatalogs.verifier(List.of(read));
        ToolCatalog reportOnExecutor = new ToolCatalog(List.of(new ToolCatalog.Entry(read,
                ToolRoute.SUBMIT_VERIFICATION_REPORT)));
        ModelInput.ToolDefinition task = new ModelInput.ToolDefinition(TaskToolNames.MEMORY_NOTE, "Task 工具",
                JsonNodeFactory.instance.objectNode());
        ToolCatalog taskOnExecutor = TestCatalogs.executor(List.of(task));
        ToolCatalog taskWithWrongRoute = new ToolCatalog(List.of(
                new ToolCatalog.Entry(task, ToolRoute.SANDBOX)));
        ToolCatalog taskOnVerifier = new ToolCatalog(List.of(
                new ToolCatalog.Entry(task, ToolRoute.TASK),
                new ToolCatalog.Entry(VerificationTools.reportDefinition(), ToolRoute.SUBMIT_VERIFICATION_REPORT)));

        assertDoesNotThrow(() -> settings(Map.of(AgentRole.EXECUTOR, executor, AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, executor)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, executor, AgentRole.VERIFIER, plainVerifier)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, reportOnExecutor, AgentRole.VERIFIER, report)));
        assertDoesNotThrow(() -> settings(Map.of(AgentRole.EXECUTOR, taskOnExecutor, AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, taskWithWrongRoute, AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, executor, AgentRole.VERIFIER, taskOnVerifier)));
    }

    /**
     * 用指定目录创建最小设置。
     *
     * @param catalogs 角色目录
     * @return 运行设置
     */
    private static AgentRuntimeSettings settings(Map<AgentRole, ToolCatalog> catalogs) {
        return new AgentRuntimeSettings(8, 2,
                new ExecutionModelOptions(
                        new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                        "test-database", ExecutionModelOptions.uniformOutputLimits(64)),
                "执行角色", new ContextAssembler.Limits(1000, 800, 100), new ContextAssembler.Limits(1000, 800, 100),
                100_000, "test-image", Map.of(),
                Duration.ofSeconds(30), 10, "验收角色", catalogs);
    }
}
