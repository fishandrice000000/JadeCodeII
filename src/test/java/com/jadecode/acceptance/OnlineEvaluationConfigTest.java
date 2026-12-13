package com.jadecode.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalServiceConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 在线评估的显式开关、配置路径、Provider 选择和缺凭据分支。
 */
class OnlineEvaluationConfigTest {

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 普通构建没有显式开关时跳过，不受环境变量影响。
     */
    @Test
    void onlineEvaluationRequiresExplicitSwitch() {
        assertFalse(OnlineEvaluationConfig.enabled(null));
        assertFalse(OnlineEvaluationConfig.enabled("false"));
        assertTrue(OnlineEvaluationConfig.enabled("true"));
    }

    /**
     * 显式启用缺少配置路径时给出明确错误。
     */
    @Test
    void enabledWithoutConfigFailsClearly() {
        assertThrows(IllegalStateException.class, () -> OnlineEvaluationConfig.configPath(null));
        assertThrows(IllegalStateException.class, () -> OnlineEvaluationConfig.configPath("  "));
        assertThrows(IllegalArgumentException.class,
                () -> OnlineEvaluationConfig.configPath(folder.resolve("missing.json").toString()));
    }

    /**
     * 配置选择的供应商决定凭据变量，缺失时指出实际变量名和供应商。
     *
     * @param provider 正式配置使用的供应商值
     * @param keyName 供应商的凭据环境变量
     * @param label 供应商展示名称
     * @throws Exception 配置写入失败
     */
    @ParameterizedTest
    @CsvSource({ "opencode-go, OPENCODE_GO_API_KEY, OpenCode Go",
            "deepseek-official, DEEPSEEK_API_KEY, DeepSeek 官方" })
    void missingProviderCredentialNamesActualEnvironmentVariable(String provider, String keyName, String label)
            throws Exception {
        Path config = writeConfig(provider);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> OnlineEvaluationConfig.load(config, folder.resolve("state"),
                        Files.createDirectories(folder.resolve("workspace")), key -> null));
        assertTrue(error.getMessage().contains(keyName), error.getMessage());
        assertTrue(error.getMessage().contains(label), error.getMessage());
    }

    /**
     * 服务 JSON 选择 DeepSeek 官方时，配置和报告身份来自同一个 Provider。
     *
     * @throws Exception 配置写入失败
     */
    @Test
    void configSelectsDeepSeekOfficialModel() throws Exception {
        Path config = writeConfig("deepseek-official");
        Path workspace = Files.createDirectories(folder.resolve("deepseek-workspace"));
        OnlineEvaluationConfig.Loaded loaded = OnlineEvaluationConfig.load(config, folder.resolve("deepseek-state"),
                workspace, key -> key.equals("DEEPSEEK_API_KEY") ? "test-key" : null);
        assertEquals(Provider.DEEPSEEK_OFFICIAL, loaded.provider());
        assertEquals("DeepSeek 官方", loaded.providerLabel());
        assertEquals("deepseek-flash", loaded.modelId());
        assertEquals(OnlineEvaluationConfig.IMAGE, loaded.settings().defaultSandboxImage());
        assertEquals(OnlineEvaluationConfig.IMAGE, loaded.settings().workspaces().get(workspace).image());
        assertEquals(workspace, loaded.settings().workspaces().keySet().iterator().next());
    }

    /**
     * 显式配置的凭据优先，加载时无需查询任何供应商环境变量。
     *
     * @throws Exception 配置写入或读取失败
     */
    @Test
    void explicitApiKeyTakesPrecedenceOverEnvironment() throws Exception {
        Path config = Files.writeString(folder.resolve("explicit-service.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "deepseek", "provider": "opencode-go", "apiKey": "configured-test-key"}
                }
                """, StandardCharsets.UTF_8);
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        OnlineEvaluationConfig.Loaded loaded = OnlineEvaluationConfig.load(config, folder.resolve("state"), workspace,
                key -> {
                    throw new AssertionError("已有显式凭据，无需读取 " + key);
                });
        assertEquals(Provider.OPENCODE_GO, loaded.provider());
        assertEquals("deepseek-v4.1-flash", loaded.modelId());
        assertEquals("configured-test-key", ((DeepSeekModel) loaded.settings().modelSource()).apiKey().orElseThrow());
    }

    /**
     * 脚本模型配置不能用于在线评估。
     *
     * @throws Exception 配置写入失败
     */
    @Test
    void scriptedConfigIsRejected() throws Exception {
        Path script = folder.resolve("script.json");
        Files.writeString(script, "{\"requests\":{}}", StandardCharsets.UTF_8);
        Path config = folder.resolve("scripted-service.json");
        Files.writeString(config, "{\"stateDirectory\":\"state\",\"model\":{\"type\":\"scripted\","
                + "\"scriptFile\":\"" + script + "\"}}", StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
                () -> OnlineEvaluationConfig.load(config, folder.resolve("scripted-state"),
                        Files.createDirectories(folder.resolve("scripted-workspace")), key -> "test-key"));
    }

    /**
     * 写出最小在线评估服务配置。
     *
     * @param provider 供应商名称
     * @return 配置文件
     * @throws Exception 写入失败
     */
    private Path writeConfig(String provider) throws Exception {
        Path config = folder.resolve("service-" + provider + ".json");
        Files.writeString(config, "{\"stateDirectory\":\"configured-state\","
                + "\"model\":{\"type\":\"deepseek\",\"provider\":\"" + provider + "\"}}", StandardCharsets.UTF_8);
        // 确认配置本身能被现有加载器接受。
        LocalServiceConfig.load(config);
        return config;
    }
}
