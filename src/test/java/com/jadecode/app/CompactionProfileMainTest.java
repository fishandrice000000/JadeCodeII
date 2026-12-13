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

/** 从离线预检的实际 JSON 核对现行模板覆盖的请求额度。 */
class CompactionProfileMainTest {

    /** 存放临时越界模板的目录。 */
    @TempDir
    Path folder;

    /**
     * 核对默认输入、显式压缩门限和校园模板的独立 Curator 窗口。
     *
     * @throws Exception 无法读取模板或解析预检输出
     */
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void expandsExactlyFiveRequestBudgets() throws Exception {
        assertBudgets(readRoles("local-service.example.json"), 964_689, 943_718, 964_689);
        assertBudgets(readRoles("eval/profiles/compaction-window-1m.json"), 964_689, 943_718, 964_689);
        assertBudgets(readRoles("eval/profiles/compaction-window-128k.json"), 94_371, 94_371, 94_371);
        assertBudgets(readRoles("eval/cases/campus-transfer/profile.json"), 30_801, 30_801, 348_651);
    }

    /**
     * 离线预检拒绝超出模型输出上限的配置。
     *
     * @throws Exception 写入临时模板失败
     */
    @Test
    void rejectsOutputBeyondModelLimit() throws Exception {
        Path template = Files.writeString(folder.resolve("too-large.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "deepseek", "provider": "opencode-go"},
                  "execution": {"maxOutputTokens": {"verifier": 393217}}
                }
                """, StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
                () -> CompactionProfileMain.main(new String[] { template.toString() }));
    }

    /**
     * 执行离线入口并读取标准输出中的 JSON，结束后恢复标准输出。
     *
     * @param template 相对于项目根目录的服务模板路径
     * @return 展开的各用途额度
     * @throws Exception 无法读取模板或解析预检输出
     */
    private static JsonNode readRoles(String template) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try (PrintStream output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            CompactionProfileMain.main(new String[] { template });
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
