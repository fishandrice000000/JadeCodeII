package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.tool.Sandbox.CacheMount;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
     * 写出再读取后保持状态目录、模型来源、执行参数和 Workspace 配置。
     *
     * @throws Exception 文件读写失败
     */
    @Test
    void roundTripsSettingsAndResolvesRelativePaths() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = Files.writeString(folder.resolve("script.json"), "{}", StandardCharsets.UTF_8);
        Settings original = new Settings(folder.resolve("state"), 0, new LocalService.ScriptedModel(script),
                new ExecutionSettings(12, 5, 0.4, 4, 3, 200_000, 150_000, Duration.ofSeconds(30), 120,
                        Duration.ofSeconds(3), List.of(Duration.ofSeconds(1), Duration.ofSeconds(2))),
                "image:test", Map.of(workspace, new WorkspaceExecution("image:project",
                        List.of(new CacheMount(workspace.resolve("cache"), "/cache")), List.of("make test"))));
        Path config = folder.resolve("service.json");
        LocalServiceConfig.write(config, original);
        Settings loaded = LocalServiceConfig.load(config);
        assertEquals(original, loaded);
    }

    /**
     * 省略 execution 时使用默认值，并支持相对状态目录和 DeepSeek 供应商。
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
        DeepSeekModel model = (DeepSeekModel) loaded.modelSource();
        assertEquals(Provider.OPENCODE_GO, model.provider());
        assertEquals(LocalServiceConfig.DEFAULT_SANDBOX_IMAGE, loaded.defaultSandboxImage());
        assertEquals(Map.of(), loaded.workspaces());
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
