package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 从离线预检的实际 JSON 核对现行模板覆盖的请求额度。 */
class CompactionProfileMainTest {

    /** 存放临时越界模板的目录。 */
    @TempDir
    Path folder;

    /**
     * 核对默认输入、显式压缩门限和 32K 模板的独立 Curator 窗口。
     *
     * @throws Exception 无法读取模板或解析预检输出
     */
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void expandsExactlyFiveRequestBudgets() throws Exception {
        assertBudgets(readRoles(Path.of("local-service.example.json")), 964_689, 943_718, 964_689);
        assertBudgets(readRoles(Path.of("eval/profiles/compaction-window-1m.json")), 964_689, 943_718, 964_689);
        assertBudgets(readRoles(Path.of("eval/profiles/compaction-window-128k.json")), 94_371, 94_371, 94_371);
        assertBudgets(readRoles(Path.of("eval/profiles/compaction-window-32k.json")), 30_801, 30_801, 348_651);
    }

    /**
     * Executor 覆盖的输出仅缩小自身输入窗口和自动压缩门限。
     *
     * @throws Exception 模板读写或 JSON 解析失败
     */
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void singleOutputOverrideOnlyChangesThatRole() throws Exception {
        Path template = writeTemplate("""
                "execution": {"maxOutputTokens": {"executor": 131072}}
                """);
        JsonNode roles = readRoles(template);
        assertEquals(886_046, roles.path("executor").path("inputWindowTokens").asInt());
        assertEquals(886_046, roles.path("executor").path("compactionThresholdTokens").asInt());
        assertEquals(131_072, roles.path("executor").path("maxOutputTokens").asInt());
        assertEquals(943_718, roles.path("verifier").path("compactionThresholdTokens").asInt());
        for (String name : Set.of("verifier", "compaction", "rollout", "curator")) {
            assertEquals(964_689, roles.path(name).path("inputWindowTokens").asInt(), name);
            assertEquals(32_768, roles.path(name).path("maxOutputTokens").asInt(), name);
        }
    }

    /**
     * 显式门限按角色窗口截断，提炼继承原始执行输入上限，Curator 可独立覆盖。
     *
     * @throws Exception 模板读写或 JSON 解析失败
     */
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void derivesEachWindowFromItsOwnOutputAndConfiguredInput() throws Exception {
        Path template = writeTemplate("""
                "execution": {
                  "inputWindowTokens": 900000,
                  "compactionThresholdTokens": 890000,
                  "maxOutputTokens": {"executor": 131072},
                  "summaryOutputTokens": 160000
                },
                "taskMaintenance": {
                  "extractionOutputTokens": 60000,
                  "curationInputWindowTokens": 950000,
                  "curationOutputTokens": 64000
                }
                """);
        JsonNode roles = readRoles(template);
        assertEquals(886_046, roles.path("executor").path("compactionThresholdTokens").asInt());
        assertEquals(890_000, roles.path("verifier").path("compactionThresholdTokens").asInt());
        assertEquals(857_118, roles.path("compaction").path("inputWindowTokens").asInt());
        assertEquals(160_000, roles.path("compaction").path("maxOutputTokens").asInt());
        assertEquals(900_000, roles.path("rollout").path("inputWindowTokens").asInt());
        assertEquals(60_000, roles.path("rollout").path("maxOutputTokens").asInt());
        assertEquals(950_000, roles.path("curator").path("inputWindowTokens").asInt());
        assertEquals(64_000, roles.path("curator").path("maxOutputTokens").asInt());
    }

    /**
     * 任一用途输出超限或窗口预留耗尽时，离线预检拒绝配置。
     *
     * @param fields 路由之外的模板字段
     * @throws Exception 写入临时模板失败
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "\"execution\": {\"maxOutputTokens\": {\"executor\": 393217}}",
            "\"execution\": {\"maxOutputTokens\": {\"verifier\": 393217}}",
            "\"execution\": {\"summaryOutputTokens\": 393217}",
            "\"taskMaintenance\": {\"extractionOutputTokens\": 393217}",
            "\"taskMaintenance\": {\"curationOutputTokens\": 393217}",
            "\"execution\": {\"outputReservePercent\": 0, \"estimationMarginPercent\": 99}"
    })
    void rejectsOutputBeyondModelLimitOrExhaustedWindow(String fields) throws Exception {
        Path template = writeTemplate(fields);
        assertThrows(IllegalArgumentException.class,
                () -> CompactionProfileMain.main(new String[] { template.toString() }));
    }

    /**
     * 写出一个带有指定执行或 Task 字段的 DeepSeek 服务模板。
     *
     * @param fields 要填入的 JSON 字段
     * @return 临时模板的路径
     * @throws Exception 写入临时模板失败
     */
    private Path writeTemplate(String fields) throws Exception {
        return Files.writeString(folder.resolve("template.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "deepseek", "provider": "opencode-go"},
                  %s
                }
                """.formatted(fields), StandardCharsets.UTF_8);
    }

    /**
     * 执行离线入口并读取标准输出中的 JSON，结束后恢复标准输出。
     *
     * @param template 服务模板路径
     * @return 展开的各用途额度
     * @throws Exception 无法读取模板或解析预检输出
     */
    private static JsonNode readRoles(Path template) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try (PrintStream output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            CompactionProfileMain.main(new String[] { template.toString() });
        } finally {
            System.setOut(original);
        }
        return new JsonMapper().readTree(bytes.toByteArray()).path("roles");
    }

    /**
     * 检查模板的五类请求、实际窗口、输出上限，以及两个主角色的压缩门限。
     *
     * @param roles 预检输出中的额度对象
     * @param input 主角色、摘要和提炼的窗口
     * @param threshold 主角色的压缩门限
     * @param curationInput 整理请求的窗口
     */
    private static void assertBudgets(JsonNode roles, int input, int threshold, int curationInput) {
        assertEquals(5, roles.size());
        for (String role : Set.of("executor", "verifier", "compaction", "rollout", "curator")) {
            JsonNode budget = roles.path(role);
            assertEquals(role.equals("curator") ? curationInput : input, budget.path("inputWindowTokens").asInt(),
                    role);
            assertEquals(32_768, budget.path("maxOutputTokens").asInt(), role);
            if (role.equals("executor") || role.equals("verifier")) {
                assertEquals(threshold, budget.path("compactionThresholdTokens").asInt(), role);
            } else {
                assertEquals(2, budget.size(), role);
            }
        }
    }
}
