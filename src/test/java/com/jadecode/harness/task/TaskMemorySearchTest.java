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
import org.junit.jupiter.api.Test;

/** 在两个真实主题构造的冻结基线上复核正则搜索、目录截断和精读行为。 */
class TaskMemorySearchTest {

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
        String old = successful(before, TaskToolNames.SEARCH_TASK_MEMORY, query);
        assertEquals(3, old.lines().filter(line -> line.startsWith("- [")).count());
        assertFalse(old.contains("还没有对应测试类"));
        String current = successful(after, TaskToolNames.SEARCH_TASK_MEMORY, query);
        assertEquals(2, current.lines().filter(line -> line.startsWith("- [")).count());
        assertTrue(current.contains("\n/project\n"));
        assertTrue(current.contains("\nshared\n"));
        String detail = successful(after, TaskToolNames.READ_TASK_MEMORY, JsonNodeFactory.instance.objectNode()
                .put("version", 38).put("scope", "shared").put("topic", shared.topic()));
        assertTrue(detail.contains("只校验，不修改数据库"));
        assertTrue(after.presentedMaterials().isEmpty());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("other-version",
                TaskToolNames.SEARCH_TASK_MEMORY, query.deepCopy().put("version", 36))).status());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("bad-scope",
                TaskToolNames.SEARCH_TASK_MEMORY, query.deepCopy().put("scope", "workspace"))).status());
        assertEquals(ToolResult.Status.FAILURE, after.execute(new ToolCallBlock("bad-cursor",
                TaskToolNames.SEARCH_TASK_MEMORY, JsonNodeFactory.instance.objectNode().put("cursor", "bnVsbA")))
                .status());
    }

    /**
     * 超长的未知工作区和主题仍返回能放入角色页额度的错误定位。
     */
    @Test
    void boundsDiagnosticsForMissingScopesAndTopics() {
        TaskCuratorTools tools = curator(36, List.of(), 80);
        String longText = "😀".repeat(100);
        ObjectNode search = JsonNodeFactory.instance.objectNode().put("scope", longText).put("query", "x");
        ToolResult scopeFailure = tools.execute(new ToolCallBlock("scope", TaskToolNames.SEARCH_TASK_MEMORY, search));
        assertEquals(ToolResult.Status.FAILURE, scopeFailure.status());
        assertTrue(scopeFailure.output().startsWith("scope"));
        assertTrue(scopeFailure.output().length() <= 80);
        ObjectNode read = JsonNodeFactory.instance.objectNode().put("version", 36).put("scope", "shared").put("topic",
                longText);
        ToolResult topicFailure = tools.execute(new ToolCallBlock("topic", TaskToolNames.READ_TASK_MEMORY, read));
        assertEquals(ToolResult.Status.FAILURE, topicFailure.status());
        assertTrue(topicFailure.output().contains("topic"));
        assertTrue(topicFailure.output().length() <= 80);
    }

    /** 相同主题跨作用域分别返回，正文多行与多字段的重复命中在条目内合并。 */
    @Test
    void matchesRipgrepSyntaxAndReturnsOnlyRoutes() {
        MemoryItem local = new MemoryItem("feature", Scope.of(Path.of("/w")), "读取规则", "前言\nBUG-42\nBUG-42",
                List.of(1L));
        MemoryItem shared = new MemoryItem("feature", Scope.shared(), "BUG-24", "BUG-24", List.of(2L));
        var tools = curator(5, List.of(local, shared), 0);
        String output = successful(tools, TaskToolNames.SEARCH_TASK_MEMORY, JsonNodeFactory.instance.objectNode()
                .put("query", "(?i)^(bug|fix)-[0-9]{2}$"));
        assertEquals(List.of("/w", "- [feature] 读取规则", "shared", "- [feature] BUG-24"),
                output.lines().skip(1).toList());
        assertFalse(output.contains("BUG-42"));
        assertTrue(successful(tools, TaskToolNames.SEARCH_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode().put("query", " ")).contains("无匹配"));
        for (String invalid : List.of("", "(", "(?=BUG)", "(x)\\1")) {
            var call = new ToolCallBlock("invalid", TaskToolNames.SEARCH_TASK_MEMORY,
                    JsonNodeFactory.instance.objectNode().put("query", invalid));
            assertEquals(ToolResult.Status.FAILURE, tools.execute(call).status());
        }
        assertTrue(successful(tools, TaskToolNames.SEARCH_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode().put("query", "^absent$")).contains("无匹配"));
    }

    /** 超过五十个命中也可一次返回，截断时保留完整行并给出准确的已显示数。 */
    @Test
    void fitsAllHitsOrCountsCompleteRowsWithinReceipt() {
        List<MemoryItem> memory = new ArrayList<>();
        for (int index = 0; index < 82; index++) {
            memory.add(new MemoryItem("topic-" + index, Scope.shared(), "读取时机😀", "私有正文", List.of(4L)));
        }
        ObjectNode args = JsonNodeFactory.instance.objectNode().put("query", "私有正文");
        String full = successful(curator(36, memory, 0), TaskToolNames.SEARCH_TASK_MEMORY, args);
        assertEquals(82, full.lines().filter(line -> line.startsWith("- [")).count());
        assertEquals(full, successful(curator(36, memory, full.length()), TaskToolNames.SEARCH_TASK_MEMORY, args));
        String partial = successful(curator(36, memory, 480), TaskToolNames.SEARCH_TASK_MEMORY, args);
        var rows = partial.lines().filter(line -> line.startsWith("- [")).toList();
        assertTrue(partial.length() <= 480);
        assertTrue(!rows.isEmpty() && rows.size() < 82);
        assertTrue(rows.stream().allMatch(line -> line.endsWith("] 读取时机😀")));
        assertTrue(partial.contains("共命中 82 条，已显示 " + rows.size() + " 条。"));
        assertFalse(partial.contains("cursor"));
        String notice = "结果已截断，共命中 82 条，已显示 0 条。可缩小搜索表达式或限定 scope。";
        assertEquals(notice, successful(curator(36, memory, notice.length()), TaskToolNames.SEARCH_TASK_MEMORY, args));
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
