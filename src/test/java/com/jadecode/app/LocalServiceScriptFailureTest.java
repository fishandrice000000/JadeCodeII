package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 正式服务脚本漏配验收：失败位置可从 run 原因读到，释放 Workspace 后排队项自动启动。
 */
class LocalServiceScriptFailureTest {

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
    static void requireDocker() throws Exception {
        Process check = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(check.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, check.exitValue(), "缺少执行镜像 " + IMAGE);
    }

    /**
     * 清理测试登记的容器。
     */
    @AfterEach
    void cleanup() {
        Path database = folder.resolve("state/jadecodeii.db");
        if (!Files.isRegularFile(database)) {
            return;
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT container_name FROM sandbox_registrations")) {
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    command("docker", "rm", "-f", rows.getString(1));
                    command("docker", "rm", "-f", rows.getString(1) + "-proxy");
                }
            }
        } catch (Exception ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 第一个 run 在第二次请求命中漏配后中止，队列中的第二个 run 自动完成。
     *
     * @throws Exception 服务、HTTP、数据库或 Docker 操作失败
     */
    @Test
    void missingScriptRequestAbortsRunAndStartsQueuedRun() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = writeScript();
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        String runId;
        String queuedRun;
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode first = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"脚本漏配\",\"constraints\":[]}}",
                    201));
            String firstSession = first.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + firstSession + "/mode", "{\"mode\":\"YOLO\"}", 200);
            runId = submit(address, firstSession, "request-1");
            awaitAttempt(settings.databaseFile(), "call-run-1-t1-b0");

            JsonNode second = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"existingTaskId\":\"task-1\"}",
                    201));
            String secondSession = second.get("sessionId").asText();
            queuedRun = submit(address, secondSession, "request-2");
            awaitStatus(address, queuedRun, "QUEUED");

            awaitStatus(address, runId, "ABORTED");
            String reason = runReason(settings.databaseFile(), runId).orElse("");
            assertTrue(reason.contains("mr-run-1-t2"), reason);
            assertTrue(reason.contains("turn=2"), reason);
            assertTrue(reason.contains("attempt=1"), reason);
            awaitStatus(address, queuedRun, "COMPLETED");
        }
    }

    /**
     * 写出缺少第二个 Executor 请求的脚本。
     *
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("delivery-run-1-t1", JSON.createArrayNode().add(decision("provider-d1")));
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(shell("provider-shell", "sleep 5")));
        requests.set("delivery-run-2-t1", JSON.createArrayNode().add(decision("provider-d2")));
        requests.set("mr-run-2-t1", JSON.createArrayNode().add(text("队列完成")));
        Path script = folder.resolve("missing-request-script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 等待工具启动记录。
     *
     * @param database SQLite 文件
     * @param callId 调用 ID
     * @throws Exception 查询或等待失败
     */
    private static void awaitAttempt(Path database, String callId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (scalarInt(database, "SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?", callId) > 0) {
                return;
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
     * @param expected 状态
     * @throws Exception 请求或等待失败
     */
    private static void awaitStatus(URI address, String runId, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            if (expected.equals(run.get("status").asText())) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 状态超时: " + runId);
    }

    /**
     * 读取 run 原因。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 原因
     * @throws Exception 查询失败
     */
    private static Optional<String> runReason(Path database, String runId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection
                        .prepareStatement("SELECT status_reason FROM executor_runs WHERE id = ?")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return Optional.ofNullable(rows.getString(1));
            }
        }
    }

    /**
     * 查询整数。
     *
     * @param database SQLite 文件
     * @param sql SQL
     * @param parameter 参数
     * @return 整数
     * @throws Exception 查询失败
     */
    private static int scalarInt(Path database, String sql, String parameter) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 提交消息。
     *
     * @param address 服务地址
     * @param sessionId Session ID
     * @param requestId 请求 ID
     * @return run ID
     * @throws Exception 请求失败
     */
    private static String submit(URI address, String sessionId, String requestId) throws Exception {
        JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                "{\"requestId\":" + JSON.writeValueAsString(requestId)
                        + ",\"body\":\"执行脚本漏配测试。\"}",
                202));
        return accepted.get("runId").asText();
    }

    /**
     * 构造交付判定尝试。
     *
     * @param providerId 供应商 ID
     * @return 尝试
     */
    private static ObjectNode decision(String providerId) {
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", providerId)
                .put("name", "record_delivery_decision");
        block.set("arguments", JSON.createObjectNode().put("requiresDelivery", false).put("reason", "脚本测试"));
        return attempt(block);
    }

    /**
     * 构造 Shell 尝试。
     *
     * @param providerId 供应商 ID
     * @param command 命令
     * @return 尝试
     */
    private static ObjectNode shell(String providerId, String command) {
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", providerId)
                .put("name", "shell");
        block.set("arguments", JSON.createObjectNode().put("command", command));
        return attempt(block);
    }

    /**
     * 构造文本尝试。
     *
     * @param text 文本
     * @return 尝试
     */
    private static ObjectNode text(String text) {
        return attempt(JSON.createObjectNode().put("type", "text").put("text", text));
    }

    /**
     * 构造成功尝试。
     *
     * @param block 内容块
     * @return 尝试
     */
    private static ObjectNode attempt(ObjectNode block) {
        ArrayNode content = JSON.createArrayNode().add(block);
        ObjectNode attempt = JSON.createObjectNode();
        ObjectNode reply = attempt.putObject("reply");
        reply.set("content", content);
        reply.put("inputTokens", 12);
        reply.put("stopReason", "end_turn");
        return attempt;
    }

    /**
     * 发送并校验状态码。
     *
     * @param address 地址
     * @param method 方法
     * @param path 路径
     * @param body 正文
     * @param status 状态码
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> send(URI address, String method, String path, String body, int status)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path)).timeout(Duration.ofSeconds(30));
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
     * 解析 JSON。
     *
     * @param response 响应
     * @return JSON
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    /**
     * 执行清理命令并忽略失败。
     *
     * @param arguments 命令参数
     */
    private static void command(String... arguments) {
        try {
            Process process = new ProcessBuilder(arguments).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.waitFor(30, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
