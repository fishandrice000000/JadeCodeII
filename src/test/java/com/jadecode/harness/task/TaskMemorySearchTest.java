package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 在两个真实主题构造的冻结基线上复核搜索范围、游标和精读行为。 */
class TaskMemorySearchTest {

    /** 从工具给出的可复制续读调用取出游标。 */
    private static final Pattern CURSOR = Pattern.compile("\"cursor\":\"([^\"]+)\"");

    /** 测试中用于核对字面命中的原待办主题。 */
    private static final String PENDING = "validate-command-pending-work";

    /**
     * 关闭待办前命中主题和两份正文，关闭后仍能从不同作用域检出残留句子。
     */
    @Test
    void findsBothStaleInstructionsAcrossFrozenScopes() {
        Scope workspace = Scope.of(Path.of("/project"));
        MemoryItem todo = new MemoryItem(PENDING, workspace, "处理 validate 收尾时读", "补文档与测试", List.of(1L));
        MemoryItem shared = new MemoryItem("validate-command-spec", Scope.shared(), "核对只读校验时读",
                "只校验，不修改数据库。测试及 README 收尾仍待完成（" + PENDING + "）。", List.of(2L));
        MemoryItem local = new MemoryItem("dependency-tests-plan", workspace, "检查依赖测试时读",
                "还没有对应测试类（" + PENDING + "）。", List.of(3L));
        TaskCuratorTools before = curator(36, List.of(todo, local, shared), 2_000);
        TaskCuratorTools after = curator(38, List.of(local, shared), 2_000);
        ObjectNode query = JsonNodeFactory.instance.objectNode().put("query", PENDING);
        String old = successful(before, TaskToolNames.TASK_MEMORY_SEARCH, query);
        assertEquals(3, old.lines().filter(line -> line.contains("read_task(")).count());
        assertTrue(old.indexOf("主题：") < old.indexOf("正文："));
        String current = successful(after, TaskToolNames.TASK_MEMORY_SEARCH, query);
        assertEquals(2, current.lines().filter(line -> line.contains("read_task(")).count());
        assertTrue(current.contains("\"scope\":\"/project\""));
        assertTrue(current.contains("\"scope\":\"shared\""));
        String detail = successful(after, TaskCuratorTools.READ_TASK, JsonNodeFactory.instance.objectNode()
                .put("version", 38).put("scope", "shared").put("topic", shared.topic()));
        assertTrue(detail.contains("只校验，不修改数据库"));
        assertTrue(after.presentedMaterials().isEmpty());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("other-version",
                TaskToolNames.TASK_MEMORY_SEARCH, query.deepCopy().put("version", 36))).status());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("bad-scope",
                TaskToolNames.TASK_MEMORY_SEARCH, query.deepCopy().put("scope", "workspace"))).status());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("bad-cursor",
                TaskToolNames.TASK_MEMORY_SEARCH, JsonNodeFactory.instance.objectNode().put("cursor", "bnVsbA")))
                .status());
    }

    /**
     * 超长的未知工作区和主题仍返回能放入角色页额度的错误定位。
     */
    @Test
    void boundsDiagnosticsForMissingScopesAndTopics() {
        TaskCuratorTools tools = curator(36, List.of(), 80);
        String longText = "😀".repeat(100);
        ObjectNode search = JsonNodeFactory.instance.objectNode().put("scope", "/" + longText).put("query", "x");
        ToolResult scopeFailure = tools.execute(new ToolCallBlock("scope", TaskToolNames.TASK_MEMORY_SEARCH, search));
        assertEquals(ToolResult.Status.FAILURE, scopeFailure.status());
        assertTrue(scopeFailure.output().startsWith("scope"));
        assertTrue(scopeFailure.output().length() <= 80);
        ObjectNode read = JsonNodeFactory.instance.objectNode().put("scope", "shared").put("topic", longText);
        ToolResult topicFailure = tools.execute(new ToolCallBlock("topic", TaskCuratorTools.READ_TASK, read));
        assertEquals(ToolResult.Status.FAILURE, topicFailure.status());
        assertTrue(topicFailure.output().contains("topic"));
        assertTrue(topicFailure.output().length() <= 80);
    }

    /**
     * 跨页查询使用同一组参数，排序按完整主题、部分主题、读取提示、正文排列，每条命中只出现一次。
     */
    @Test
    void returnsCompleteRankedHitsAndRejectsConflictingCursors() {
        List<MemoryItem> memory = new ArrayList<>();
        memory.add(new MemoryItem("fix", Scope.shared(), "fix 时读取", "fix", List.of(1L)));
        memory.add(new MemoryItem("fix-mode", Scope.shared(), "查看设置时读", "fix", List.of(2L)));
        memory.add(new MemoryItem("cue", Scope.shared(), "执行 fix 时读", "fix", List.of(3L)));
        for (int index = 0; index < 25; index++) {
            memory.add(new MemoryItem("entry-" + index, Scope.shared(), "检查时读", "正文 fix。", List.of(4L)));
        }
        TaskCuratorTools tools = curator(36, memory, 480);
        ObjectNode args = JsonNodeFactory.instance.objectNode().put("query", "fix");
        List<String> matches = new ArrayList<>();
        for (int pages = 0; pages <= memory.size(); pages++) {
            String page = successful(tools, TaskToolNames.TASK_MEMORY_SEARCH, args);
            assertTrue(page.length() <= 480);
            matches.addAll(page.lines().filter(line -> line.stripLeading().startsWith("read_task(")).toList());
            var token = CURSOR.matcher(page);
            if (!token.find()) {
                break;
            }
            args = JsonNodeFactory.instance.objectNode().put("cursor", token.group(1));
            assertEquals(ToolResult.Status.FAILURE, tools.execute(new ToolCallBlock("conflict",
                    TaskToolNames.TASK_MEMORY_SEARCH, args.deepCopy().put("query", "different"))).status());
            assertEquals(ToolResult.Status.FAILURE, tools.execute(new ToolCallBlock("wrong-tool",
                    TaskCuratorTools.READ_TASK, args)).status());
        }
        assertEquals(memory.size(), matches.size());
        assertEquals(memory.size(), matches.stream().distinct().count());
        assertTrue(matches.get(0).contains("\"topic\":\"fix\""));
        assertTrue(matches.get(1).contains("\"topic\":\"fix-mode\""));
        assertTrue(matches.get(2).contains("\"topic\":\"cue\""));
        assertFalse(matches.get(3).contains("\"topic\":\"fix"));
    }

    /**
     * 创建可从持久版本读取记忆的 Curator 工具。
     *
     * @param version 冻结版本
     * @param items 该版本的全部条目
     * @param readChars 回执字符额度
     * @return 独立的整理工具集
     */
    private static TaskCuratorTools curator(long version, List<MemoryItem> items, int readChars) {
        TaskSnapshot snapshot = new TaskSnapshot("task-1", version, version, new TaskDefinition("迁移", List.of()),
                items, List.of());
        var options = new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty());
        var settings = new TaskMaintenanceSettings.CurationSettings(12, 3, 100_000, 0, readChars, 0, "整理", options);
        return new TaskCuratorTools(new CurationContext(snapshot, List.of(), List.of()), settings);
    }

    /**
     * 调用工具并提取成功回执。
     *
     * @param tools 本轮整理工具
     * @param name 工具名称
     * @param args 工具参数
     * @return 该页的实际输出
     */
    private static String successful(TaskCuratorTools tools, String name, ObjectNode args) {
        ToolResult result = tools.execute(new ToolCallBlock("lookup", name, args));
        assertEquals(ToolResult.Status.SUCCESS, result.status(), result.output());
        return result.output();
    }
}
