package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.model.ExecutionModelOptions.RequestRole;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.tool.Sandbox.CacheMount;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验收服务 JSON 配置的默认值、相对路径和错误处理。
 */
class LocalServiceConfigTest {

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 写出再读取后保持状态目录、模型来源、执行参数、Task 预算和 Workspace 配置。
     *
     * @throws Exception 文件读写失败
     */
    @Test
    void roundTripsSettingsAndResolvesRelativePaths() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = Files.writeString(folder.resolve("script.json"), "{}", StandardCharsets.UTF_8);
        Settings original = new Settings(folder.resolve("state"), 0, new LocalService.ScriptedModel(script),
                new ExecutionSettings(12, 5, 0.4, 4, 200_000, OptionalInt.of(150_000), Duration.ofSeconds(30), 120,
                        Duration.ofSeconds(3), List.of(Duration.ofSeconds(1), Duration.ofSeconds(2)),
                        Map.of(RequestRole.EXECUTOR, 6144, RequestRole.VERIFIER, 4096, RequestRole.DELIVERY, 3072),
                        1024, 256, 0),
                new TaskMaintenanceConfig(0, OptionalInt.of(100_000), 1024, 14_000, 6_000, 25,
                        OptionalInt.of(200_000), 3072, 5, 7, 500, 2),
                "image:test",
                Map.of(workspace, new WorkspaceExecution("image:project",
                        List.of(new CacheMount(workspace.resolve("cache"), "/cache")), List.of("make test"))));
        Path config = folder.resolve("service.json");
        LocalServiceConfig.write(config, original);
        Settings loaded = LocalServiceConfig.load(config);
        assertEquals(original, loaded);
    }

    /**
     * 省略 execution 和 taskMaintenance 时使用默认值，并支持相对状态目录和 DeepSeek 供应商。
     *
     * @throws Exception 文件读写失败
     */
    @Test
    void appliesDefaultsAndParsesDeepSeekProvider() throws Exception {
        Path config = folder.resolve("nested/service.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                {
                  "stateDirectory": "state",
                  "model": {"type": "deepseek", "provider": "opencode-go"}
                }
                """, StandardCharsets.UTF_8);
        Settings loaded = LocalServiceConfig.load(config);
        assertEquals(folder.resolve("nested/state"), loaded.stateDirectory());
        assertEquals(ExecutionSettings.defaults(), loaded.execution());
        assertEquals(TaskMaintenanceConfig.defaults(), loaded.taskMaintenance());
        assertEquals(60, loaded.taskMaintenance().contextWaitSeconds());
        DeepSeekModel model = (DeepSeekModel) loaded.modelSource();
        assertEquals(Provider.OPENCODE_GO, model.provider());
        assertEquals(LocalServiceConfig.DEFAULT_SANDBOX_IMAGE, loaded.defaultSandboxImage());
        assertEquals(Map.of(), loaded.workspaces());
    }

    /**
     * 部分覆盖时各模型预算独立取值，零等待和零保留 turn 可经 JSON 传入。
     *
     * @throws Exception 文件读写失败
     */
    @Test
    void readsIndependentBudgetsAndAllowsZeroWaitAndRetention() throws Exception {
        Path config = folder.resolve("partial.json");
        Files.writeString(config, """
                {
                  "stateDirectory": "state",
                  "model": {"type": "scripted", "scriptFile": "script.json"},
                  "execution": {"maxOutputTokens": {"verifier": 6000}, "retainedCompleteTurns": 0},
                  "taskMaintenance": {"contextWaitSeconds": 0, "curationOutputTokens": 3000, "curationMaxEdits": 9}
                }
                """, StandardCharsets.UTF_8);
        Settings settings = LocalServiceConfig.load(config);
        assertEquals(Map.of(RequestRole.EXECUTOR, 32_768, RequestRole.VERIFIER, 6000,
                RequestRole.DELIVERY, 32_768), settings.execution().maxOutputTokens());
        assertEquals(32_768, settings.execution().summaryOutputTokens());
        assertEquals(4000, settings.execution().toolResultExcerptChars());
        assertEquals(0, settings.execution().retainedCompleteTurns());
        assertEquals(new TaskMaintenanceConfig(0, OptionalInt.empty(), 32_768, 16_000, 8_000, 50,
                OptionalInt.empty(), 3000, 12, 0, 0, 9), settings.taskMaintenance());
        LocalServiceConfig.write(config, settings);
        String written = Files.readString(config);
        assertFalse(written.contains("extractionInputWindowTokens"));
        assertFalse(written.contains("curationInputWindowTokens"));
    }

    /**
     * 拒绝无效预算和未知的 Task 维护字段。
     *
     * @throws Exception 文件写入失败
     */
    @Test
    void rejectsInvalidBudgets() throws Exception {
        Path config = folder.resolve("invalid-budget.json");
        for (String fields : List.of(
                "\"execution\": {\"maxOutputTokens\": 0}",
                "\"execution\": {\"maxOutputTokens\": {\"executor\": 0}}",
                "\"execution\": {\"maxOutputTokens\": {\"delivery\": 1.5}}",
                "\"execution\": {\"maxOutputTokens\": {\"verifier\": null}}",
                "\"execution\": {\"maxOutputTokens\": {\"unknown\": 4096}}",
                "\"execution\": {\"summaryOutputTokens\": 0}",
                "\"execution\": {\"toolResultExcerptChars\": 0}",
                "\"execution\": {\"retainedCompleteTurns\": -1}",
                "\"taskMaintenance\": {\"contextWaitSeconds\": -1}",
                "\"taskMaintenance\": {\"curationTurnLimit\": 0}",
                "\"taskMaintenance\": {\"extractionOutputTokens\": 0}",
                "\"taskMaintenance\": {\"curationOutputTokens\": 1.5}",
                "\"taskMaintenance\": {\"extractionToolResultExcerptChars\": 0}",
                "\"taskMaintenance\": {\"extractionExistingTopicBudgetTokens\": 0}",
                "\"taskMaintenance\": {\"extractionMaxSummaryItems\": 0}",
                "\"taskMaintenance\": {\"curationInputWindowTokens\": 0}",
                "\"taskMaintenance\": {\"curationToolCallLimit\": -1}",
                "\"taskMaintenance\": {\"curationReadChars\": -1}",
                "\"taskMaintenance\": {\"curationMaxEdits\": -1}",
                "\"taskMaintenance\": {\"contextWait\": 0}")) {
            Files.writeString(config, """
                    {"stateDirectory":"state","model":{"type":"scripted","scriptFile":"script.json"},%s}
                    """.formatted(fields), StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> LocalServiceConfig.load(config), fields);
        }
    }

    /**
     * 有效窗口应用模型输出预留、估算余量和显式输入上限。
     */
    @Test
    void derivesInputBudgetFromRequestedOutput() {
        ModelTokenLimits limits = ServiceModel.TOKEN_LIMITS;
        assertEquals(900_000, limits.defaultCompactionThreshold());
        assertEquals(920_000, limits.inputWindow(1_000_000, 32_768));
        assertEquals(890_000, limits.inputWindow(1_000_000, 80_000));
        assertEquals(100_000, limits.inputWindow(100_000, 80_000));
        assertThrows(IllegalArgumentException.class, () -> limits.inputWindow(1_000_000, 384_001));
    }

    /**
     * 未知字段被拒绝，避免配置拼写错误被静默忽略。
     *
     * @throws Exception 文件写入失败
     */
    @Test
    void rejectsUnknownFields() throws Exception {
        Path config = folder.resolve("bad.json");
        Files.writeString(config, """
                {"stateDirectory":"state","unexpected":1}
                """, StandardCharsets.UTF_8);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LocalServiceConfig.load(config));
        assertEquals("服务配置 含未知字段 unexpected", failure.getMessage());
    }
}
