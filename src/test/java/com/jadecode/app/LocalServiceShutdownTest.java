package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.LocalService.ScriptedModel;
import com.jadecode.app.LocalService.Settings;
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
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验收服务关闭顺序：停止接入、中断后台执行、关闭数据库，并保留在途 run 的持久断点供重启恢复。
 */
class LocalServiceShutdownTest {

    /** 执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 确认 Docker 与镜像可用。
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
     * 关闭时在途 run 保持进行中，数据库可在关闭后重新打开，重启按旧尝试断点恢复。
     *
     * @throws Exception 启动、HTTP、数据库或等待失败
     */
    @Test
    void closeWaitsForBackgroundExecutionAndLeavesRecoverableBreakpoint() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = writeScript();
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        String runId;
        String container;
        StandardLocalService first = new StandardLocalService();
        try {
            URI address = first.start(settings);
            JsonNode session = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"关闭恢复\",\"constraints\":[]}}",
                    201));
            String sessionId = session.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                    "{\"requestId\":\"request-1\",\"body\":\"执行长时间命令。\"}", 202));
            runId = accepted.get("runId").asText();
            awaitAttempt(settings.databaseFile(), "call-run-1-t1-b0");
            container = containerName(settings.databaseFile(), runId);
            assertTrue(dockerRunning(container), "关闭前旧容器应在运行");
        } finally {
            first.close();
        }
        assertTrue(Files.isRegularFile(settings.databaseFile()), "关闭后数据库仍应存在");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
            assertEquals("RUNNING", runStatus(connection, runId));
            assertEquals(1, attempts(connection, "call-run-1-t1-b0"));
            assertFalse(result(connection, "call-run-1-t1-b0").isPresent());
        }

        try (StandardLocalService second = new StandardLocalService()) {
            URI restarted = second.start(settings);
            awaitStatus(restarted, runId, "COMPLETED");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
                ResultRow result = result(connection, "call-run-1-t1-b0").orElseThrow();
                assertEquals("OUTCOME_UNKNOWN", result.status());
                assertEquals("HARNESS", result.source());
            }
            assertFalse(dockerRunning(container), "重启恢复后旧容器应被清理");
        }
    }

    /**
     * 构造关闭测试脚本。
     *
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision(false)));
        ArrayNode shell = JSON.createArrayNode();
        shell.add(tool("provider-shell", "shell", JSON.createObjectNode().put("command", "sleep 30")));
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(attempt(shell)));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(text("完成")));
        addTaskMaintenance(requests, root);
        Path script = folder.resolve("shutdown-script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 等待调用出现启动记录。
     *
     * @param database SQLite 文件
     * @param callId 调用 ID
     * @throws Exception 查询或等待失败
     */
    private static void awaitAttempt(Path database, String callId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database)) {
                if (attempts(connection, callId) > 0) {
                    return;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待工具启动记录超时");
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
        throw new AssertionError("等待 run 状态超时");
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
        HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response;
    }

    /**
     * 解析 JSON 响应。
     *
     * @param response 响应
     * @return JSON
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    /**
     * 查询 run 状态。
     *
     * @param connection 数据库连接
     * @param runId run ID
     * @return 状态
     * @throws Exception 查询失败
     */
    private static String runStatus(Connection connection, String runId) throws Exception {
        try (PreparedStatement query = connection.prepareStatement("SELECT status FROM executor_runs WHERE id = ?")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getString(1);
            }
        }
    }

    /**
     * 查询启动记录数。
     *
     * @param connection 数据库连接
     * @param callId 调用 ID
     * @return 启动记录数
     * @throws Exception 查询失败
     */
    private static int attempts(Connection connection, String callId) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            query.setString(1, callId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 查询结果。
     *
     * @param connection 数据库连接
     * @param callId 调用 ID
     * @return 结果
     * @throws Exception 查询失败
     */
    private static Optional<ResultRow> result(Connection connection, String callId) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT status, source FROM agent_tool_results WHERE tool_call_id = ?")) {
            query.setString(1, callId);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new ResultRow(rows.getString(1), rows.getString(2)))
                        : Optional.empty();
            }
        }
    }

    /**
     * 查询默认容器名。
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
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    /**
     * 检查容器运行状态。
     *
     * @param container 容器名
     * @return 存在且运行时为 true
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
     * 构造成功尝试。
     *
     * @param content 内容块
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
     * 构造文本尝试。
     *
     * @param value 文本
     * @return 尝试
     */
    private static ObjectNode text(String value) {
        return attempt(JSON.createArrayNode().add(JSON.createObjectNode().put("type", "text").put("text", value)));
    }

    /**
     * 构造工具块。
     *
     * @param providerId 供应商 ID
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
     * 构造交付判定。
     *
     * @param required 是否要求交付
     * @return 尝试
     */
    private static ObjectNode decision(boolean required) {
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-decision")
                .put("name", "record_delivery_decision");
        block.set("arguments", JSON.createObjectNode().put("requiresDelivery", required).put("reason", "固定判定"));
        return attempt(JSON.createArrayNode().add(block));
    }

    /**
     * 添加空 Task 摘要和 Curator 提交。
     *
     * @param requests 请求对象
     * @param root 根对象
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
        ObjectNode submitCall = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", "provider-submit").put("name", "submit_task_memory");
        ObjectNode submitArguments = JSON.createObjectNode().put("baselineVersion", 1);
        submitArguments.putArray("reviewedMaterials").add("rollout:rollout-1");
        submitArguments.putArray("changes");
        submitCall.set("arguments", submitArguments);
        submitContent.add(submitCall);
        submit.set("attempts", JSON.createArrayNode().add(attempt(submitContent)));
    }

    /**
     * 保存结果摘要。
     *
     * @param status 状态
     * @param source 来源
     */
    private record ResultRow(String status, String source) {
    }
}
