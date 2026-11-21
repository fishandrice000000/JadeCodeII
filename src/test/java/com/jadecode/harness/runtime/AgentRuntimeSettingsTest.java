package com.jadecode.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRoute;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 验证角色工具目录的装配一致性。
 */
class AgentRuntimeSettingsTest {

    /**
     * 验收动作必须同时启用或同时关闭，单边启用和角色错配在装配时拒绝。
     */
    @Test
    void validatesRoleCatalogsTogether() {
        ModelInput.ToolDefinition read = new ModelInput.ToolDefinition("read_file", "读取",
                JsonNodeFactory.instance.objectNode());
        ToolCatalog plain = TestCatalogs.executor(List.of(read), false);
        ToolCatalog submit = TestCatalogs.executor(List.of(read), true);
        ToolCatalog report = TestCatalogs.verifier(List.of(read));
        ToolCatalog reportOnExecutor = new ToolCatalog(List.of(new ToolCatalog.Entry(read,
                ToolRoute.SUBMIT_VERIFICATION_REPORT)));
        ToolCatalog submitOnVerifier = new ToolCatalog(List.of(new ToolCatalog.Entry(read,
                ToolRoute.SUBMIT_VERIFICATION)));

        assertDoesNotThrow(() -> settings(Map.of(AgentRole.EXECUTOR, plain)));
        assertDoesNotThrow(() -> settings(Map.of(AgentRole.EXECUTOR, submit, AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, submit)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, plain, AgentRole.VERIFIER, report)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, reportOnExecutor)));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of(AgentRole.EXECUTOR, plain, AgentRole.VERIFIER, submitOnVerifier)));
        assertTrue(settings(Map.of(AgentRole.EXECUTOR, submit, AgentRole.VERIFIER, report)).deliveryEnabled());
        assertTrue(!settings(Map.of(AgentRole.EXECUTOR, plain)).deliveryEnabled());
    }

    /**
     * 用指定目录创建最小设置。
     *
     * @param catalogs 角色目录
     * @return 运行设置
     */
    private static AgentRuntimeSettings settings(Map<AgentRole, ToolCatalog> catalogs) {
        return new AgentRuntimeSettings(8, 2, 2,
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64),
                "执行角色", new ContextAssembler.Limits(1000, 800, 100), "test-image", List.of(),
                Duration.ofSeconds(30), Map.<java.nio.file.Path, List<String>>of(), 10, "验收角色", catalogs);
    }
}
