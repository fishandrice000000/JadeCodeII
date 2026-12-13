package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 验收服务 JSON 配置的默认值、相对路径和错误处理。
 */
class LocalServiceConfigTest {

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 写出再读取后保持状态目录、模型来源、执行参数、Task 预算和 Workspace 配置，包括预授权命令原文。
     *
     * @throws Exception 文件读写失败
     */
    @Test
    void roundTripsSettingsAndResolvesRelativePaths() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = Files.writeString(folder.resolve("script.json"), "{}", StandardCharsets.UTF_8);
        Settings original = new Settings(folder.resolve("state"), 0, new LocalService.ScriptedModel(script),
                new ExecutionSettings(12, 5, 4, 200_000, 10, 4, 75, OptionalInt.of(150_000),
                        Duration.ofSeconds(30), 120,
                        Duration.ofSeconds(3), List.of(Duration.ofSeconds(1), Duration.ofSeconds(2)),
                        Map.of(RequestRole.EXECUTOR, 6144, RequestRole.VERIFIER, 4096),
                        1024, 256, 0),
                new TaskMaintenanceConfig(0, OptionalInt.of(100_000), 1024, 14_000, 6_000, 25,
                        OptionalInt.of(200_000), 3072, 5, 7, 500, 2),
                "image:test",
                Map.of(workspace, new WorkspaceExecution("image:project",
                        List.of(new CacheMount(workspace.resolve("cache"), "/cache")),
                        List.of("  make test  ", "./gradlew test"))));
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
                  "model": {"type": "deepseek", "provider": "opencode-go",
                            "reasoningEffort": "high", "apiKey": "test-local-secret"}
                }
                """, StandardCharsets.UTF_8);
        Settings loaded = LocalServiceConfig.load(config);
        assertEquals(folder.resolve("nested/state"), loaded.stateDirectory());
        assertEquals(ExecutionSettings.defaults(), loaded.execution());
        assertEquals(TaskMaintenanceConfig.defaults(), loaded.taskMaintenance());
        assertEquals(Map.of(RequestRole.EXECUTOR, 32_768, RequestRole.VERIFIER, 32_768),
                loaded.execution().maxOutputTokens());
        assertEquals(160, loaded.execution().executorReplyLimit());
        assertEquals(80, loaded.execution().verifierReplyLimit());
        assertEquals(0, loaded.taskMaintenance().contextWaitSeconds());
        assertEquals(30, loaded.taskMaintenance().curationTurnLimit());
        DeepSeekModel model = (DeepSeekModel) loaded.modelSource();
        assertEquals(Provider.OPENCODE_GO, model.provider());
        assertEquals("high", model.reasoningEffort().orElseThrow());
        assertEquals("test-local-secret", model.apiKey().orElseThrow());
        assertFalse(model.toString().contains("test-local-secret"));
        Path archive = folder.resolve("expanded.json");
        LocalServiceConfig.write(archive, loaded);
        assertFalse(Files.readString(archive).contains("test-local-secret"));
        DeepSeekModel archived = (DeepSeekModel) LocalServiceConfig.load(archive).modelSource();
        assertEquals("high", archived.reasoningEffort().orElseThrow());
        assertTrue(archived.apiKey().isEmpty());
        assertEquals(LocalServiceConfig.DEFAULT_SANDBOX_IMAGE, loaded.defaultSandboxImage());
        assertEquals(Map.of(), loaded.workspaces());
    }

    /**
     * 模型类型使用精确拼写，拒绝旧别名与形式不同的名称。
     *
     * @param type 非正式的模型类型值
     * @throws Exception 文件写入失败
     */
    @ParameterizedTest
    @ValueSource(strings = { "script", "SCRIPTED", "Scripted", "DEEPSEEK", "DeepSeek", " scripted " })
    void rejectsNoncanonicalModelType(String type) throws Exception {
        Path config = Files.writeString(folder.resolve("noncanonical-type.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "%s", "scriptFile": "script.json"}
                }
                """.formatted(type), StandardCharsets.UTF_8);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LocalServiceConfig.load(config));
        assertEquals("未知的模型来源类型: " + type, failure.getMessage());
    }

    /**
     * 真实模型供应商只接受精确配置值，拒绝历史别名、大小写变体、下划线和首尾空格。
     *
     * @param provider 非正式的供应商配置值
     * @throws Exception 文件写入失败
     */
    @ParameterizedTest
    @ValueSource(strings = { "deepseek", "official", "opencode", "go", "OPENCODE-GO", "DeepSeek-Official",
            "opencode_go", "deepseek_official", " opencode-go ", " deepseek-official " })
    void rejectsNoncanonicalProvider(String provider) throws Exception {
        Path config = Files.writeString(folder.resolve("noncanonical-provider.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "deepseek", "provider": "%s"}
                }
                """.formatted(provider), StandardCharsets.UTF_8);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LocalServiceConfig.load(config));
        assertEquals("未知的模型供应商: " + provider, failure.getMessage());
    }

    /**
     * 拒绝数组之外的预授权命令配置和数组中的非字符串、空白项，并指明出错的 Workspace。
     *
     * @param commands 无效的预授权命令 JSON
     * @throws Exception 文件写入失败
     */
    @ParameterizedTest
    @ValueSource(strings = { "null", "\"make test\"", "[1]", "[null]", "[\"\"]", "[\"make test\", \"  \"]" })
    void rejectsInvalidPreapprovedShellCommands(String commands) throws Exception {
        Path config = Files.writeString(folder.resolve("invalid-commands.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "scripted", "scriptFile": "script.json"},
                  "workspaces": {"workspace": {"preapprovedShellCommands": %s}}
                }
                """.formatted(commands), StandardCharsets.UTF_8);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LocalServiceConfig.load(config));
        assertTrue(failure.getMessage().startsWith("preapprovedShellCommands "));
        assertTrue(failure.getMessage().endsWith(": workspace"));
    }

    /**
     * 部分覆盖时各模型预算独立取值，零等待和零保留 turn 可经 JSON 传入。
     * 省略工具结果片段额度时，按模型总窗口计算默认值。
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
                  "execution": {"inputWindowTokens": 200000,
                                "maxOutputTokens": {"verifier": 6000}, "retainedCompleteTurns": 0,
                                "outputReservePercent": 0, "estimationMarginPercent": 0,
                                "compactionThresholdPercent": 100},
                  "taskMaintenance": {"contextWaitSeconds": 0, "curationOutputTokens": 3000, "curationMaxEdits": 9}
                }
                """, StandardCharsets.UTF_8);
        Settings settings = LocalServiceConfig.load(config);
        assertEquals(Map.of(RequestRole.EXECUTOR, 32_768, RequestRole.VERIFIER, 6000),
                settings.execution().maxOutputTokens());
        assertEquals(32_768, settings.execution().summaryOutputTokens());
        assertEquals(200_000, settings.execution().inputWindowTokens());
        assertEquals(ServiceModel.TOKEN_LIMITS.contextWindowTokens() / 100,
                settings.execution().toolResultExcerptChars());
        assertEquals(0, settings.execution().retainedCompleteTurns());
        assertEquals(0, settings.execution().outputReservePercent());
        assertEquals(0, settings.execution().estimationMarginPercent());
        assertEquals(100, settings.execution().compactionThresholdPercent());
        assertEquals(new TaskMaintenanceConfig(0, OptionalInt.empty(), 32_768, 16_000, 16_000, 50,
                OptionalInt.empty(), 3000, 30, 0, 0, 9), settings.taskMaintenance());
        LocalServiceConfig.write(config, settings);
        String written = Files.readString(config);
        assertFalse(written.contains("extractionInputWindowTokens"));
        assertFalse(written.contains("curationInputWindowTokens"));
    }

    /**
     * 拒绝无效的窗口比例、预算和未声明的配置字段。
     *
     * @throws Exception 文件写入失败
     */
    @Test
    void rejectsInvalidBudgets() throws Exception {
        Path config = folder.resolve("invalid-budget.json");
        for (String fields : List.of(
                "\"execution\": {\"verifierReplyLimit\": 0}",
                "\"execution\": {\"verifierReplyLimit\": 1.5}",
                "\"execution\": {\"verifierReplyMinimum\": 10}",
                "\"execution\": {\"verifierReplyRatio\": 0.5}",
                "\"execution\": {\"maxOutputTokens\": 0}",
                "\"execution\": {\"maxOutputTokens\": {\"executor\": 0}}",
                "\"execution\": {\"maxOutputTokens\": {\"executor\": 1.5}}",
                "\"execution\": {\"maxOutputTokens\": {\"verifier\": null}}",
                "\"execution\": {\"maxOutputTokens\": {\"unknown\": 4096}}",
                "\"execution\": {\"summaryOutputTokens\": 0}",
                "\"execution\": {\"toolResultExcerptChars\": 0}",
                "\"execution\": {\"retainedCompleteTurns\": -1}",
                "\"execution\": {\"outputReservePercent\": -1}",
                "\"execution\": {\"outputReservePercent\": 2.5}",
                "\"execution\": {\"estimationMarginPercent\": -1}",
                "\"execution\": {\"outputReservePercent\": 99, \"estimationMarginPercent\": 1}",
                "\"execution\": {\"compactionThresholdPercent\": 0}",
                "\"execution\": {\"compactionThresholdPercent\": 101}",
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
     * 拒绝旧交付判定预算，即使填写的是有效的正整数。
     *
     * @throws Exception 文件写入失败
     */
    @Test
    void rejectsRetiredDeliveryOutputLimit() throws Exception {
        Path config = Files.writeString(folder.resolve("retired-budget.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "scripted", "scriptFile": "script.json"},
                  "execution": {"maxOutputTokens": {"delivery": 32768}}
                }
                """, StandardCharsets.UTF_8);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LocalServiceConfig.load(config));
        assertEquals("execution.maxOutputTokens 含未知字段 delivery", failure.getMessage());
    }

    /**
     * 使用精确模型窗口和配置的比例计算预算，预留向上取整，压缩门限向下取整。
     */
    @Test
    void derivesInputBudgetFromRequestedOutput() {
        ModelTokenLimits limits = ServiceModel.TOKEN_LIMITS;
        ExecutionSettings defaults = ExecutionSettings.defaults();
        assertEquals(943_718, limits.compactionThreshold(defaults.compactionThresholdPercent()));
        assertEquals(964_689, limits.inputWindow(1_048_576, 32_768,
                defaults.outputReservePercent(), defaults.estimationMarginPercent()));
        assertEquals(937_118, limits.inputWindow(1_048_576, 80_000, 5, 3));
        assertEquals(100_000, limits.inputWindow(100_000, 80_000, 5, 3));
        assertEquals(1_015_808, limits.inputWindow(1_048_576, 32_768, 0, 0));
        assertEquals(860_001, new ModelTokenLimits(1_000_003, 384_000).inputWindow(1_000_003, 32_768, 10, 4));
        assertEquals(750_002, new ModelTokenLimits(1_000_003, 384_000).compactionThreshold(75));
        assertThrows(IllegalArgumentException.class, () -> limits.inputWindow(1_048_576, 393_217, 5, 3));
        assertThrows(IllegalArgumentException.class, () -> limits.inputWindow(1_048_576, 32_768, 0, 99));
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
