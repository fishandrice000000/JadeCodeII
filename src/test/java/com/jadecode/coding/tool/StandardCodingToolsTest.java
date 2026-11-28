package com.jadecode.coding.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.coding.tool.CodingTools.ReadFile;
import com.jadecode.coding.tool.CodingTools.Grep;
import com.jadecode.harness.tool.LineReadWindow;
import com.jadecode.coding.tool.CodingTools.Shell;
import com.jadecode.coding.tool.CodingTools.WriteFile;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.ToolRecovery.RetryPolicy;
import com.jadecode.harness.tool.ToolResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Coding 工具集的宿主侧验收：定义、参数解析、恢复策略、摘要与单文件写入核对。 */
class StandardCodingToolsTest {

    /** 构造调用块使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 待验收的工具集实例。 */
    private final StandardCodingTools tools = new StandardCodingTools(3600);

    /** 宿主侧核对使用的临时工作目录。 */
    @TempDir
    Path folder;

    /**
     * 工具定义与 Worker 输入契约一致。
     */
    @Test
    void definitionsExposeTheWorkerContract() {
        List<String> names = tools.definitions().stream().map(ModelInput.ToolDefinition::name).toList();
        assertEquals(List.of("read_file", "grep", "write_file", "edit_file", "shell"), names);
        ObjectNode writeSchema = tools.definitions().get(2).inputSchema();
        assertEquals("object", writeSchema.path("type").asText());
        assertEquals("path", writeSchema.path("required").get(0).asText());
        assertEquals("content", writeSchema.path("required").get(1).asText());
        assertEquals(2, writeSchema.path("properties").size());
        ObjectNode shellSchema = tools.definitions().get(4).inputSchema();
        assertEquals("command", shellSchema.path("required").get(0).asText());
        assertEquals("array", shellSchema.path("properties").path("networkTargets").path("type").asText());
        assertEquals("string", shellSchema.path("properties").path("networkTargets").path("items")
                .path("type").asText());
    }

    /**
     * 参数解析按工具名分派，拒绝未声明字段或不满足约束的参数。
     */
    @Test
    void parsesArgumentsForEachTool() {
        assertEquals(new ReadFile("notes.txt", new LineReadWindow(1, 100, 0)), tools.parseArguments(block(
                "read_file", NODES.objectNode().put("path", "notes.txt"))));
        assertEquals(new Grep("x|y", Optional.of("src"), Optional.empty(), false, 0, 200),
                tools.parseArguments(block("grep", NODES.objectNode().put("pattern", "x|y").put("path", "src"))));
        assertEquals(new WriteFile("notes.txt", ""),
                tools.parseArguments(
                        block("write_file", NODES.objectNode().put("path", "notes.txt").put("content", ""))));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("read_file",
                NODES.objectNode().put("path", "a").put("length", 2))));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("edit_file",
                NODES.objectNode().put("path", "a").set("edits", NODES.arrayNode()))));
        assertEquals(new Shell("echo hi", List.of(), Optional.empty()), tools.parseArguments(block("shell",
                NODES.objectNode().put("command", "echo hi"))));
        assertEquals(new Shell("curl https://repo.example/v1", List.of("repo.example:443"), Optional.empty()),
                tools.parseArguments(block("shell", NODES.objectNode()
                        .put("command", "curl https://repo.example/v1")
                        .set("networkTargets", NODES.arrayNode().add("repo.example:443")))));
        assertEquals(new Shell("ls", List.of(), Optional.empty()),
                tools.parseArguments(block("shell", NODES.objectNode()
                        .put("command", "ls").set("networkTargets", NODES.arrayNode()))));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("shell", NODES.objectNode()
                .put("command", "ls").put("networkTargets", "repo.example"))));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("shell", NODES.objectNode()
                .put("command", "ls").set("networkTargets", NODES.arrayNode().add(3)))));
        assertThrows(IllegalArgumentException.class,
                () -> tools.parseArguments(block("shell", NODES.objectNode().put("command", "  "))));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("rm",
                NODES.objectNode())));
        assertThrows(IllegalArgumentException.class, () -> tools.parseArguments(block("read_file",
                NODES.objectNode().put("path", 3))));
    }

    /**
     * Shell 的 timeoutSeconds 在 1 到实例上限之间生效；省略字段与其他工具不使用显式时限。
     */
    @Test
    void parsesShellTimeoutWithinConfiguredBound() {
        StandardCodingTools bounded = new StandardCodingTools(600);
        ObjectNode timeoutSchema = bounded.definitions().get(4).inputSchema().path("properties")
                .path("timeoutSeconds").deepCopy();
        assertEquals("integer", timeoutSchema.path("type").asText());
        assertEquals(1, timeoutSchema.path("minimum").asInt());
        assertEquals(600, timeoutSchema.path("maximum").asInt());
        // 上下界均包含，省略字段表示沿用默认时限
        assertEquals(Optional.of(Duration.ofSeconds(600)), ((Shell) bounded.parseArguments(block("shell",
                NODES.objectNode().put("command", "mvn clean verify").put("timeoutSeconds", 600)))).timeout());
        assertEquals(Optional.of(Duration.ofSeconds(1)), ((Shell) bounded.parseArguments(block("shell",
                NODES.objectNode().put("command", "ls").put("timeoutSeconds", 1)))).timeout());
        assertEquals(Optional.empty(), ((Shell) bounded.parseArguments(block("shell",
                NODES.objectNode().put("command", "ls")))).timeout());
        // 显式时限只适用于 Shell
        assertEquals(Optional.of(Duration.ofSeconds(30)), bounded.explicitTimeout(block("shell",
                NODES.objectNode().put("command", "ls").put("timeoutSeconds", 30))));
        assertEquals(Optional.empty(), bounded.explicitTimeout(block("read_file",
                NODES.objectNode().put("path", "notes.txt"))));
        // null、字符串、小数、非正数与超过上限都返回参数错误，并带上允许范围
        for (JsonNode invalid : List.of(NODES.numberNode(0), NODES.numberNode(601), NODES.textNode("600"),
                NODES.numberNode(600.5), NODES.nullNode())) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> bounded.parseArguments(block("shell", NODES.objectNode().put("command", "ls")
                            .set("timeoutSeconds", invalid))));
            assertTrue(failure.getMessage().contains("1 到 600"), failure.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> new StandardCodingTools(0));
    }

    /**
     * 恢复策略：读取与搜索可安全重试，写入按声明内容核对，shell 只放行清单内单条只读命令。
     */
    @Test
    void retryPolicyFollowsTheStaticSafetyList() {
        assertEquals(RetryPolicy.SAFE_RETRY, tools.retryPolicy(block("read_file",
                NODES.objectNode().put("path", "notes.txt"))));
        assertEquals(RetryPolicy.SAFE_RETRY, tools.retryPolicy(block("grep",
                NODES.objectNode().put("pattern", "x"))));
        assertEquals(RetryPolicy.RECONCILE, tools.retryPolicy(block("write_file",
                NODES.objectNode().put("path", "a").put("content", "b"))));
        assertEquals(RetryPolicy.SAFE_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "ls -la /workspace"))));
        assertEquals(RetryPolicy.SAFE_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "cat notes.txt"))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("shell", NODES.objectNode()
                .put("command", "cat notes.txt").set("networkTargets", NODES.arrayNode().add("h:443")))));
        assertEquals(RetryPolicy.SAFE_RETRY, tools.retryPolicy(block("shell", NODES.objectNode()
                .put("command", "cat notes.txt").set("networkTargets", NODES.arrayNode()))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "cat notes.txt | grep x"))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "rm -rf /tmp/x"))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "echo hi; rm x"))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("shell",
                NODES.objectNode().put("command", "echo $(rm x)"))));
        assertEquals(RetryPolicy.NO_AUTO_RETRY, tools.retryPolicy(block("unknown",
                NODES.objectNode())));
    }

    /**
     * 宿主摘要与 Worker 的 SHA-256 一致，越界、符号链接与非常规目标按约定拒绝。
     */
    @Test
    void readFileDigestMatchesTheWorkerAlgorithm() throws IOException {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Files.writeString(workspace.resolve("notes.txt"), "hello\n");
        assertEquals("5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03",
                tools.readFileDigest(workspace, "notes.txt").orElseThrow());
        assertTrue(tools.readFileDigest(workspace, "missing.txt").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> tools.readFileDigest(workspace, "/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> tools.readFileDigest(workspace, "../escape.txt"));
        Files.createSymbolicLink(workspace.resolve("link"), workspace.resolve("notes.txt"));
        assertThrows(IOException.class, () -> tools.readFileDigest(workspace, "link"));
        assertThrows(IOException.class, () -> tools.readFileDigest(workspace, "."));
    }

    /**
     * 写入核对以原调用声明的新内容为准，其余工具无可核对效果。
     */
    @Test
    void reconcileConfirmsDeclaredContentOnly() throws IOException {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Files.writeString(workspace.resolve("notes.txt"), "world\n");
        ToolCallBlock write = block("write_file",
                NODES.objectNode().put("path", "notes.txt").put("content", "world\n"));
        ToolResult confirmed = tools.reconcile("tool-call-a1", write, workspace, Optional.empty()).orElseThrow();
        assertEquals("tool-call-a1", confirmed.toolCallId());
        assertEquals(ToolResult.Status.SUCCESS, confirmed.status());
        assertEquals(ToolResult.Source.RECONCILIATION, confirmed.source());
        assertTrue(confirmed.evidence().isPresent());
        ToolCallBlock changed = block("write_file",
                NODES.objectNode().put("path", "notes.txt").put("content", "other\n"));
        assertTrue(tools.reconcile("tool-call-a1", changed, workspace, Optional.empty()).isEmpty());
        ToolCallBlock absentTarget = block("write_file",
                NODES.objectNode().put("path", "missing.txt").put("content", "x"));
        assertTrue(tools.reconcile("tool-call-a1", absentTarget, workspace, Optional.empty()).isEmpty());
        ToolCallBlock read = block("read_file", NODES.objectNode().put("path", "notes.txt"));
        assertTrue(tools.reconcile("tool-call-a1", read, workspace, Optional.empty()).isEmpty());
    }

    /**
     * 构造一个原始调用块。
     *
     * @param name 工具名
     * @param arguments 参数对象
     * @return 原始调用块
     */
    private static ToolCallBlock block(String name, ObjectNode arguments) {
        return new ToolCallBlock("provider-call", name, arguments);
    }
}
