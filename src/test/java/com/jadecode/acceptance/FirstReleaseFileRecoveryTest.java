package com.jadecode.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.ExecutionSettings;
import com.jadecode.app.LocalService.ScriptedModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.TaskMaintenanceConfig;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验收文件写入后、Tool Result 提交前的进程崩溃恢复。
 * 使用正式服务装配、真实 SQLite、Docker 和 Worker，并核对重启前后的工具启动记录、结果来源和容器状态。
 */
class FirstReleaseFileRecoveryTest {

    /** 验收执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** HTTP 响应解析器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 确认 Docker 与验收镜像可用。
     *
     * @throws Exception Docker 检查失败
     */
    @BeforeAll
    static void requireDockerImage() throws Exception {
        Process check = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(check.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, check.exitValue(), "缺少执行镜像 " + IMAGE);
    }

    /**
     * 文件已经写入、结果未提交时退出；重启后核对文件、启动记录、容器和核对结果。
     *
     * @throws Exception 启动、HTTP、数据库或 Docker 检查失败
     */
    @Test
    void writeBeforeResultCommitIsReconciledAfterRestart() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = writeScript(false);
        Settings settings = settings(workspace, script);
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            JsonNode session = createSession(address, workspace);
            String sessionId = session.get("sessionId").asText();
            fixture.armCrash(CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT);
            String runId = submit(address, sessionId, "写 notes.txt");

            FirstReleaseFixture.CrashHit hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals(CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT, hit.point());
            assertEquals("call-run-1-t1-b0", hit.subjectId());
            assertEquals("hello\n", Files.readString(workspace.resolve("notes.txt")));
            assertEquals(1, attempts(settings.databaseFile(), "call-run-1-t1-b0"));
            assertFalse(result(settings.databaseFile(), "call-run-1-t1-b0").isPresent());
            String container = containerName(settings.databaseFile(), runId);
            assertTrue(dockerRunning(container), "崩溃后旧容器应仍存在");

            URI restarted = fixture.start(settings);
            awaitStatus(restarted, runId, "COMPLETED");
            assertEquals("hello\n", Files.readString(workspace.resolve("notes.txt")));
            assertEquals(1, attempts(settings.databaseFile(), "call-run-1-t1-b0"));
            ResultRow recovered = result(settings.databaseFile(), "call-run-1-t1-b0").orElseThrow();
            assertEquals("SUCCESS", recovered.status());
            assertEquals("RECONCILIATION", recovered.source());
            assertTrue(recovered.evidence() != null && !recovered.evidence().isBlank());
            assertFalse(dockerRunning(container), "恢复时应停止并清理旧容器");
        }
    }

    /**
     * 在编辑准备提交和实际写盘后分别退出，按已登记的目标摘要判断结果。
     *
     * @throws Exception 启动、HTTP 或数据库检查失败
     */
    @Test
    void editRecoveryUsesTheCommittedIntentWithoutRepeatingReplacement() throws Exception {
        for (boolean written : List.of(false, true)) {
            Path testRoot = Files.createDirectories(folder.resolve("edit-" + written));
            Path workspace = Files.createDirectory(testRoot.resolve("workspace")).toRealPath();
            Files.writeString(workspace.resolve("notes.txt"), "before\n");
            ObjectNode root = JSON.createObjectNode();
            ObjectNode requests = root.putObject("requests");
            requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision(false)));
            ObjectNode args = JSON.createObjectNode().put("path", "notes.txt");
            args.putArray("edits").addObject().put("oldText", "before").put("newText", "after");
            requests.set("mr-run-1-t1", JSON.createArrayNode()
                    .add(attempt(JSON.createArrayNode().add(tool("provider-edit", "edit_file", args)))));
            requests.set("mr-run-1-t2", JSON.createArrayNode().add(textReply("完成")));
            addTaskMaintenance(requests, root);
            Path script = testRoot.resolve("script.json");
            Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
            Settings settings = new Settings(testRoot.resolve("state"), 0, new ScriptedModel(script),
                    ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                    Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
            try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
                URI address = fixture.start(settings);
                String sessionId = createSession(address, workspace).get("sessionId").asText();
                CrashPoint point = written ? CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT
                        : CrashPoint.AFTER_FILE_EDIT_INTENT_BEFORE_WRITE;
                fixture.armCrash(point);
                String runId = submit(address, sessionId, "编辑 notes.txt");
                String callId = "call-run-1-t1-b0";
                assertEquals(point, fixture.awaitCrash(Duration.ofSeconds(90)).point());
                assertTrue(result(settings.databaseFile(), callId).isEmpty());
                try (var connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                        var query = connection.prepareStatement(
                                "SELECT path, original_sha256, result_sha256 FROM file_edit_intents WHERE tool_call_id=?")) {
                    query.setString(1, callId);
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals("notes.txt", rows.getString(1));
                        assertEquals(64, rows.getString(2).length());
                        assertNotEquals(rows.getString(2), rows.getString(3));
                    }
                }
                String expected = written ? "after\n" : "before\n";
                assertEquals(expected, Files.readString(workspace.resolve("notes.txt")));

                URI restarted = fixture.start(settings);
                awaitStatus(restarted, runId, "COMPLETED");
                ResultRow recovered = result(settings.databaseFile(), callId).orElseThrow();
                assertEquals(written ? "SUCCESS" : "OUTCOME_UNKNOWN", recovered.status());
                assertEquals(written ? "RECONCILIATION" : "HARNESS", recovered.source());
                assertEquals(1, attempts(settings.databaseFile(), callId));
                assertEquals(expected, Files.readString(workspace.resolve("notes.txt")));
            }
        }
    }

    /**
     * 从正式服务读取大文件的一页，直接核对模型输入快照与 SQLite 中保存的页。
     *
     * @throws Exception 启动、HTTP 或数据库检查失败
     */
    @Test
    void storesExactlyTheFilePageDeliveredToTheModel() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        StringBuilder source = new StringBuilder();
        for (int line = 1; line <= 115; line++) {
            source.append("line-").append(line).append('\n');
        }
        source.append("q".repeat(2_100_000));
        Files.writeString(workspace.resolve("notes.txt"), source);
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision(false)));
        ArrayNode blocks = JSON.createArrayNode().add(tool("provider-read", "read_file",
                JSON.createObjectNode().put("path", "notes.txt")));
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(attempt(blocks)));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(textReply("已读")));
        addTaskMaintenance(requests, root);
        Path script = folder.resolve("script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        Settings settings = settings(workspace, script);
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createSession(address, workspace).get("sessionId").asText();
            String runId = submit(address, sessionId, "读取前一百行");
            awaitStatus(address, runId, "COMPLETED");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                    var query = connection.prepareStatement("""
                            SELECT r.status, r.output, t.input_snapshot
                            FROM agent_tool_results r
                            JOIN executor_turns t ON t.id='mr-run-1-t2'
                            WHERE r.tool_call_id='call-run-1-t1-b0'
                            """);
                    var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("SUCCESS", rows.getString(1));
                String output = rows.getString(2);
                assertTrue(output.contains("line-100\n"));
                assertFalse(output.contains("line-101\n"));
                assertTrue(output.contains("\"offset\":101"));
                assertTrue(output.length() < 2000);
                JsonNode snapshot = JSON.readTree(rows.getString(3));
                assertTrue(snapshot.findValues("content").stream()
                        .flatMap(content -> java.util.stream.StreamSupport.stream(content.spliterator(), false))
                        .anyMatch(block -> block.path("content").asText().endsWith(output)));
                assertEquals(List.of("read_file", "grep", "write_file", "edit_file", "shell", "read_log",
                        "compact_context", "memory_note", "read_task_memory", "submit_verification"),
                        snapshot.path("tools").findValuesAsText("name"));
            }
        }
    }

    /**
     * 以固定模型经正式服务核对失败正文的持久化，以及长 Shell 首屏对输出尾部的保留。
     *
     * @throws Exception 启动服务、执行 Worker 或查询 SQLite 失败
     */
    @Test
    void boundsReadFailuresBeforeCommitAndKeepsShellOutputTails() throws Exception {
        int budget = 240;
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        String longLine = "前".repeat(500) + "END_OF_OUTPUT";
        Files.writeString(workspace.resolve("sample.txt"), longLine);
        String badPath = "/" + "x".repeat(500);
        String badField = "😀".repeat(250);
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision(false)));
        ArrayNode blocks = JSON.createArrayNode()
                .add(tool("provider-file", "read_file", JSON.createObjectNode().put("path", badPath)))
                .add(tool("provider-log", "read_log", JSON.createObjectNode().put("logId", "z".repeat(500))))
                .add(tool("provider-task", "read_task_memory", JSON.createObjectNode().put(badField, "x")))
                .add(tool("provider-grep", "grep", JSON.createObjectNode().put("pattern", "x").put("path", badPath)))
                .add(tool("provider-rejected", "read_file",
                        JSON.createObjectNode().put("path", "sample.txt").put(badField, "x")))
                .add(tool("provider-shell", "shell", JSON.createObjectNode().put("command", "cat sample.txt; exit 7")))
                .add(tool("provider-shell-mixed", "shell", JSON.createObjectNode()
                        .put("command", "cat sample.txt; echo STDERR_LINE >&2; exit 8")));
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(attempt(blocks)));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(textReply("核对完成")));
        addTaskMaintenance(requests, root);
        Path script = folder.resolve("script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        Path config = folder.resolve("service.json");
        LocalServiceConfig.write(config, settings(workspace, script));
        ObjectNode configJson = (ObjectNode) JSON.readTree(Files.readString(config));
        ((ObjectNode) configJson.get("execution")).put("toolResultExcerptChars", budget);
        Files.writeString(config, configJson.toString());
        Settings settings = LocalServiceConfig.load(config);
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createSession(address, workspace).get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            awaitStatus(address, submit(address, sessionId, "执行固定工具回执回归"), "COMPLETED");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                    PreparedStatement query = connection.prepareStatement("""
                            SELECT c.id, c.provider_call_id, r.status, r.source, r.output, r.exit_code, t.input_snapshot
                            FROM agent_tool_calls c
                            JOIN agent_tool_results r ON r.tool_call_id=c.id
                            JOIN executor_turns t ON t.id='mr-run-1-t2'
                            WHERE c.model_reply_id='reply-run-1-t1'
                            ORDER BY c.block_index
                            """);
                    ResultSet rows = query.executeQuery()) {
                for (int index = 0; index < blocks.size(); index++) {
                    assertTrue(rows.next(), "缺少第 " + index + " 条工具结果");
                    String providerId = blocks.get(index).path("providerCallId").asText();
                    assertEquals(providerId, rows.getString("provider_call_id"));
                    String output = rows.getString("output");
                    String body = toolBody(JSON.readTree(rows.getString("input_snapshot")), providerId);
                    assertTrue(body.length() <= budget, providerId);
                    if (index < 5) {
                        assertEquals("FAILURE", rows.getString("status"), providerId);
                        assertEquals(index == 0 || index == 3 ? "WORKER" : "HARNESS", rows.getString("source"),
                                providerId);
                        assertEquals(output, body, providerId);
                        assertTrue(output.endsWith("（回执片段已截断）"), providerId);
                        assertTrue(output.codePoints().noneMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF), providerId);
                    } else {
                        boolean mixed = index == 6;
                        int exitCode = mixed ? 8 : 7;
                        assertEquals("SUCCESS", rows.getString("status"));
                        assertEquals(exitCode, rows.getInt("exit_code"));
                        assertTrue(output.contains(longLine), "完整原始日志应持久化");
                        assertEquals(mixed, output.contains("--- stderr ---"), "仅非空通道带标题");
                        assertTrue(body.contains("退出码 " + exitCode));
                        assertTrue(body.contains("END_OF_OUTPUT"));
                        assertEquals(mixed, body.contains("STDERR_LINE"));
                        assertTrue(body.contains("read_log({\"logId\":\"" + rows.getString("id") + "\""));
                    }
                }
                assertFalse(rows.next());
            }
        }
    }

    /**
     * 从已保存的模型输入取得指定调用的正文，跳过 Harness 状态行。
     *
     * @param snapshot 下一次请求的模型输入快照
     * @param providerId 供应商调用 ID
     * @return 模型实际收到的工具结果正文
     */
    private static String toolBody(JsonNode snapshot, String providerId) {
        for (JsonNode message : snapshot.path("messages")) {
            for (JsonNode block : message.path("content")) {
                if (block.path("type").asText().equals("tool_result")
                        && block.path("providerCallId").asText().equals(providerId)) {
                    String content = block.path("content").asText();
                    assertTrue(content.startsWith("状态: "));
                    return content.substring(content.indexOf('\n') + 1);
                }
            }
        }
        throw new AssertionError("缺少模型可见回执: " + providerId);
    }

    /**
     * 文件内容被外部改变后无法核对，应提交 OUTCOME_UNKNOWN 和同批剩余调用的 NOT_EXECUTED。
     *
     * @throws Exception 启动、HTTP、数据库或 Docker 检查失败
     */
    @Test
    void unconfirmableWriteMarksUnknownBatchAndLeavesTailUnstarted() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = writeScript(true);
        Settings settings = settings(workspace, script);
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            JsonNode session = createSession(address, workspace);
            String sessionId = session.get("sessionId").asText();
            fixture.armCrash(CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT);
            String runId = submit(address, sessionId, "写两个文件");

            FirstReleaseFixture.CrashHit hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals("call-run-1-t1-b0", hit.subjectId());
            String container = containerName(settings.databaseFile(), runId);
            tamperThroughContainer(container, "notes.txt", "tampered\n");
            assertEquals(0, attempts(settings.databaseFile(), "call-run-1-t1-b1"));

            URI restarted = fixture.start(settings);
            awaitStatus(restarted, runId, "COMPLETED");
            ResultRow first = result(settings.databaseFile(), "call-run-1-t1-b0").orElseThrow();
            ResultRow second = result(settings.databaseFile(), "call-run-1-t1-b1").orElseThrow();
            assertEquals("OUTCOME_UNKNOWN", first.status());
            assertEquals("HARNESS", first.source());
            assertEquals("NOT_EXECUTED", second.status());
            assertEquals(0, attempts(settings.databaseFile(), "call-run-1-t1-b1"));
            assertNotEquals(first.status(), second.status());
        }
    }

    /**
     * 生成写入崩溃脚本。可选同一回复中的第二个写入调用。
     *
     * @param twoCalls 是否在第一批中包含第二个写入
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript(boolean twoCalls) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision(false)));
        ArrayNode first = JSON.createArrayNode();
        ObjectNode write = tool("provider-write", "write_file",
                JSON.createObjectNode().put("path", "notes.txt").put("content", "hello\n"));
        first.add(write);
        if (twoCalls) {
            ObjectNode second = tool("provider-write-2", "write_file",
                    JSON.createObjectNode().put("path", "second.txt").put("content", "second\n"));
            first.add(second);
        }
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(attempt(first)));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(textReply("完成")));
        addTaskMaintenance(requests, root);
        Path script = folder.resolve("script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 构造服务设置。
     *
     * @param workspace Workspace
     * @param script 脚本
     * @return 服务设置
     */
    private Settings settings(Path workspace, Path script) {
        return new Settings(folder.resolve("state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
    }

    /**
     * 通过 HTTP 创建新 Task 和 Session。
     *
     * @param address 服务地址
     * @param workspace Workspace
     * @return 创建响应
     * @throws Exception 请求失败
     */
    private static JsonNode createSession(URI address, Path workspace) throws Exception {
        String body = "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                + ",\"newTask\":{\"goal\":\"验收写入恢复\",\"constraints\":[]}}";
        return json(send(address, "POST", "/sessions", body, 201));
    }

    /**
     * 提交消息并返回 run ID。
     *
     * @param address 服务地址
     * @param sessionId Session ID
     * @param text 消息正文
     * @return run ID
     * @throws Exception 请求失败
     */
    private static String submit(URI address, String sessionId, String text) throws Exception {
        String body = "{\"requestId\":\"request-1\",\"body\":" + JSON.writeValueAsString(text) + "}";
        return json(send(address, "POST", "/sessions/" + sessionId + "/messages", body, 202))
                .get("runId").asText();
    }

    /**
     * 轮询 run 状态。
     *
     * @param address 服务地址
     * @param runId run ID
     * @param expected 期望状态
     * @throws Exception 请求或等待失败
     */
    private static void awaitStatus(URI address, String runId, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            if (expected.equals(run.get("status").asText())) {
                return;
            }
            if ("ABORTED".equals(run.get("status").asText())) {
                throw new AssertionError("run 中止: " + run.get("reason"));
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 状态超时: " + runId);
    }

    /**
     * 发送 HTTP 请求。
     *
     * @param address 服务地址
     * @param method 方法
     * @param path 路径
     * @param body 正文
     * @param status 期望状态码
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> send(URI address, String method, String path, String body, int status)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path))
                .timeout(Duration.ofSeconds(30));
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = HttpClient.newHttpClient().send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response;
    }

    /**
     * 解析 HTTP JSON 响应。
     *
     * @param response 响应
     * @return JSON
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    /**
     * 查询一次调用的启动记录数。
     *
     * @param database SQLite 文件
     * @param toolCallId 调用 ID
     * @return 启动记录数
     * @throws Exception 查询失败
     */
    private static int attempts(Path database, String toolCallId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            query.setString(1, toolCallId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 查询最终结果。
     *
     * @param database SQLite 文件
     * @param toolCallId 调用 ID
     * @return 结果，尚未提交时为空
     * @throws Exception 查询失败
     */
    private static java.util.Optional<ResultRow> result(Path database, String toolCallId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT status, source, evidence FROM agent_tool_results WHERE tool_call_id = ?")) {
            query.setString(1, toolCallId);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? java.util.Optional.of(new ResultRow(rows.getString(1), rows.getString(2),
                        rows.getString(3))) : java.util.Optional.empty();
            }
        }
    }

    /**
     * 查询 run 登记的默认容器名。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 容器名
     * @throws Exception 查询失败
     */
    private static String containerName(Path database, String runId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? "
                                + "AND network_tool_call_id IS NULL ORDER BY rowid LIMIT 1")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next(), "缺少默认容器登记");
                return rows.getString(1);
            }
        }
    }

    /**
     * 检查 Docker 容器仍在运行。
     *
     * @param container 容器名
     * @return 容器存在且运行时为 true
     * @throws Exception 检查失败
     */
    private static boolean dockerRunning(String container) throws Exception {
        Process process = new ProcessBuilder("docker", "inspect", "--format", "{{.State.Running}}", container)
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        process.waitFor(30, TimeUnit.SECONDS);
        return process.exitValue() == 0 && output.equals("true");
    }

    /**
     * 在旧容器内改写文件。Worker 以容器用户写入，宿主测试用户通常无权重写。
     *
     * @param container 正在运行的旧容器
     * @param path 工作目录内路径
     * @param content 新内容
     * @throws Exception 执行失败
     */
    private static void tamperThroughContainer(String container, String path, String content) throws Exception {
        Process process = new ProcessBuilder("docker", "exec", "-i", container, "sh", "-c",
                "cat > /workspace/" + path).start();
        try (var output = process.getOutputStream()) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "容器内改写超时");
        assertEquals(0, process.exitValue(), "容器内改写失败");
    }

    /**
     * 构造文本回复尝试。
     *
     * @param text 文本
     * @return 尝试
     */
    private static ObjectNode textReply(String text) {
        ArrayNode content = JSON.createArrayNode().add(JSON.createObjectNode().put("type", "text").put("text", text));
        return attempt(content);
    }

    /**
     * 构造带内容块的尝试。
     *
     * @param content 内容块数组
     * @return 尝试
     */
    private static ObjectNode attempt(ArrayNode content) {
        ObjectNode attempt = JSON.createObjectNode();
        ObjectNode reply = attempt.putObject("reply");
        reply.set("content", content);
        reply.put("inputTokens", 12);
        reply.put("stopReason", "end_turn");
        return attempt;
    }

    /**
     * 构造工具调用块。
     *
     * @param providerId 供应商调用 ID
     * @param name 工具名
     * @param arguments 参数
     * @return 内容块
     */
    private static ObjectNode tool(String providerId, String name, ObjectNode arguments) {
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", providerId)
                .put("name", name);
        block.set("arguments", arguments);
        return block;
    }

    /**
     * 构造交付判定尝试。
     *
     * @param required 是否要求交付
     * @return 尝试
     */
    private static ObjectNode decision(boolean required) {
        ArrayNode content = JSON.createArrayNode();
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-decision")
                .put("name", "record_delivery_decision");
        block.set("arguments", JSON.createObjectNode().put("requiresDelivery", required).put("reason", "固定判定"));
        content.add(block);
        return attempt(content);
    }

    /**
     * 添加空 Task 摘要和 Curator 提交，避免终态维护产生漏配噪声。
     *
     * @param requests 普通请求对象
     * @param root 脚本根对象
     */
    private static void addTaskMaintenance(ObjectNode requests, ObjectNode root) {
        ArrayNode extraction = JSON.createArrayNode();
        ObjectNode record = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-task")
                .put("name", "record_task_memory");
        record.set("arguments", JSON.createObjectNode().set("items", JSON.createArrayNode()));
        extraction.add(record);
        requests.set("task-rollout-1", JSON.createArrayNode().add(attempt(extraction)));
        ArrayNode curator = root.putArray("curator");
        ObjectNode read = curator.addObject().put("taskId", "task-1").put("turn", 1);
        ArrayNode readContent = JSON.createArrayNode();
        ObjectNode readCall = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-read")
                .put("name", "read_material");
        readCall.set("arguments", JSON.createObjectNode().put("materialId", "rollout:rollout-1"));
        readContent.add(readCall);
        read.set("attempts", JSON.createArrayNode().add(attempt(readContent)));
        ObjectNode submit = curator.addObject().put("taskId", "task-1").put("turn", 2);
        ArrayNode submitContent = JSON.createArrayNode();
        ObjectNode submitCall = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-submit")
                .put("name", "submit_task_memory");
        ObjectNode submitArguments = JSON.createObjectNode().put("baselineVersion", 1);
        submitArguments.putArray("reviewedMaterials").add("rollout:rollout-1");
        submitArguments.putArray("changes");
        submitCall.set("arguments", submitArguments);
        submitContent.add(submitCall);
        submit.set("attempts", JSON.createArrayNode().add(attempt(submitContent)));
    }

    /**
     * 保存查询到的 Tool Result 摘要。
     *
     * @param status 状态
     * @param source 来源
     * @param evidence 核对依据
     */
    private record ResultRow(String status, String source, String evidence) {
    }
}
