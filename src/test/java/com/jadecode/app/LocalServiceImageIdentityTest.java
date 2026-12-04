package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 正式服务的不可变镜像续接验收：标签改指后旧 run 沿用登记镜像，新 run 使用当前解析结果。
 */
class LocalServiceImageIdentityTest {

    /** 基础执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /** 本次测试创建的镜像标签。 */
    private final List<String> imageTags = new ArrayList<>();

    /** 本次测试使用的数据库，用于在失败时清理登记容器。 */
    private final List<Path> databases = new ArrayList<>();

    /**
     * 确认基础镜像可用。
     *
     * @throws Exception Docker 检查失败
     */
    @BeforeAll
    static void requireDockerImage() throws Exception {
        Process process = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, process.exitValue(), "缺少镜像 " + IMAGE);
    }

    /**
     * 删除数据库登记的容器、测试标签，避免污染后续用例。
     */
    @AfterEach
    void cleanup() {
        for (Path database : databases) {
            try {
                cleanupContainers(database);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 测试失败路径的清理尽力而为，后续断言负责报告原始问题。
            }
        }
        databases.clear();
        for (String tag : imageTags) {
            command("docker", "rmi", "-f", tag);
        }
        imageTags.clear();
    }

    /**
     * 旧 run 挂起在审批时标签改指镜像 B；重启批准后旧 run 使用登记镜像 A，新 run 使用 B。
     *
     * @throws Exception 服务、HTTP 或 Docker 操作失败
     */
    @Test
    void registeredImageSurvivesTagRetarget() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tagA = "jcii-image-a:" + suffix;
        String tagB = "jcii-image-b:" + suffix;
        command("docker", "tag", IMAGE, tagA);
        imageTags.add(tagA);
        imageTags.add(tagB);
        String imageA = imageId(tagA);
        String imageB = createDerivedImage(tagB, suffix);
        assertNotEquals(imageA, imageB, "派生镜像必须是不同于基础镜像的不可变 ID");

        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path script = writeScript();
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), tagA,
                Map.of(workspace, new WorkspaceExecution(tagA, List.of(), List.of())));
        databases.add(settings.databaseFile());
        String sessionId;
        String runId;
        String firstContainer;
        try (StandardLocalService first = new StandardLocalService()) {
            URI address = first.start(settings);
            JsonNode session = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"不可变镜像验收\",\"constraints\":[]}}",
                    201));
            sessionId = session.get("sessionId").asText();
            runId = submit(address, sessionId, "request-1");
            awaitApproval(address, runId);
            assertEquals(imageA, latestDefaultImage(settings.databaseFile(), runId));
            firstContainer = latestDefaultContainer(settings.databaseFile(), runId);
        }

        // 标签从 A 改指 B；旧 run 的登记仍保存 A 的不可变 ID。
        command("docker", "tag", tagB, tagA);
        try (StandardLocalService second = new StandardLocalService()) {
            URI address = second.start(settings);
            JsonNode pending = awaitApproval(address, runId);
            send(address, "POST", "/tool-calls/" + pending.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"APPROVED\"}", 200);
            String oldContainer = awaitDefaultContainer(settings.databaseFile(), runId, firstContainer);
            assertEquals(firstContainer, oldContainer);
            assertEquals(imageA, dockerImageOf(oldContainer));
            assertEquals(imageA, latestDefaultImage(settings.databaseFile(), runId));
            awaitCompleted(address, runId);

            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            String secondRun = submit(address, sessionId, "request-2");
            String newContainer = awaitDefaultContainer(settings.databaseFile(), secondRun, oldContainer);
            assertNotEquals(oldContainer, newContainer);
            assertEquals(imageB, dockerImageOf(newContainer));
            awaitCompleted(address, secondRun);
            assertEquals(imageB, latestDefaultImage(settings.databaseFile(), secondRun));
        }
        cleanupContainers(settings.databaseFile());
    }

    /**
     * 原 run 登记的镜像被删除后重启，批准原调用时 Executor 以实际缺失镜像 ID 中止。
     *
     * @throws Exception 服务、HTTP 或 Docker 操作失败
     */
    @Test
    void missingRegisteredImageAbortsExecutorWithOriginalId() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tagA = "jcii-missing-a:" + suffix;
        imageTags.add(tagA);
        String imageA = createDerivedImage(tagA, suffix);
        Path workspace = Files.createDirectories(folder.resolve("missing-workspace")).toRealPath();
        Path script = writeScript();
        Settings settings = new Settings(folder.resolve("missing-state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), tagA,
                Map.of(workspace, new WorkspaceExecution(tagA, List.of(), List.of())));
        databases.add(settings.databaseFile());
        String runId;
        String firstContainer;
        try (StandardLocalService first = new StandardLocalService()) {
            URI address = first.start(settings);
            JsonNode session = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"缺失镜像验收\",\"constraints\":[]}}",
                    201));
            String sessionId = session.get("sessionId").asText();
            runId = submit(address, sessionId, "request-missing");
            awaitApproval(address, runId);
            assertEquals(imageA, latestDefaultImage(settings.databaseFile(), runId));
            firstContainer = latestDefaultContainer(settings.databaseFile(), runId);
        }
        // 删除旧容器与只由本用例引用的镜像，标签配置改用仍存在的执行镜像。
        command("docker", "rm", "-f", firstContainer);
        command("docker", "rmi", "-f", tagA);
        imageTags.remove(tagA);
        Settings restarted = new Settings(folder.resolve("missing-state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        try (StandardLocalService second = new StandardLocalService()) {
            URI address = second.start(restarted);
            JsonNode pending = awaitApproval(address, runId);
            send(address, "POST", "/tool-calls/" + pending.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"APPROVED\"}", 200);
            awaitAborted(address, runId);
            String reason = runReason(restarted.databaseFile(), runId).orElse("");
            assertTrue(reason.contains(imageA), reason);
        }
        cleanupContainers(restarted.databaseFile());
    }

    /**
     * 从正式服务提交写入并重启，独立核对闲置期限、磁盘预算、容器丢失与归属冲突。
     * @param scenario 要验证的收尾条件
     * @throws Exception 服务调用或物理状态核对失败
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = { "idle", "budget", "missing", "foreign", "unavailable" })
    void retainsOnlyOwnedIdleContainers(String scenario) throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("retention")).toRealPath();
        ObjectNode root = JSON.createObjectNode();
        ObjectNode req = root.putObject("requests");
        req.set("mr-run-1-t1",
                JSON.createArrayNode().add(shell("prepare", "echo original > product && echo keep >/opt/retained")));
        req.set("mr-run-1-t2", JSON.createArrayNode().add(text("完成")));
        req.set("mr-run-2-t1",
                JSON.createArrayNode().add(shell("second", "test ! -f /opt/retained && cat product > new-layer")));
        req.set("mr-run-2-t2", JSON.createArrayNode().add(text("完成")));
        Path script = folder.resolve("retention.json");
        Files.writeString(script, root.toPrettyString());
        Settings settings = new Settings(folder.resolve("retention-state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(),
                TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        Path db = settings.databaseFile();
        databases.add(db);
        String session;
        String name;
        String firstRun;
        try (var first = new StandardLocalService()) {
            URI uri = first.start(settings);
            session = json(
                    send(uri, "POST", "/sessions",
                            "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                                    + ",\"newTask\":{\"goal\":\"停放\",\"constraints\":[]}}",
                            201))
                    .get("sessionId").asText();
            send(uri, "PUT", "/sessions/" + session + "/mode", "{\"mode\":\"YOLO\"}", 200);
            firstRun = submit(uri, session, "first");
            awaitCompleted(uri, firstRun);
            name = latestDefaultContainer(db, firstRun);
            assertEquals("false", dockerOutput("inspect", "--format", "{{.State.Running}}", name));
        }
        String key = switch (scenario) {
            case "idle" -> "jadecode.sandbox.idleSeconds";
            case "budget" -> "jadecode.sandbox.retainedBytes";
            default -> null;
        };
        String previous = key == null ? null : System.setProperty(key, "0");
        try {
            if (scenario.equals("missing") || scenario.equals("foreign"))
                command("docker", "rm", name);
            if (scenario.equals("foreign"))
                command("docker", "create", "--network", "none", "--name", name, IMAGE);
            try (var second = new StandardLocalService()) {
                URI uri;
                if (scenario.equals("unavailable")) {
                    Path cli = folder.resolve("docker-control");
                    Files.writeString(cli, "#!/bin/sh\nif [ \"$1\" = inspect ]; then echo 'docker temporarily unavailable' >&2; exit 1; fi\nexec docker \"$@\"\n");
                    assertTrue(cli.toFile().setExecutable(true));
                    uri = second.start(settings, java.util.function.UnaryOperator.identity(), (request, input) -> input,
                            new com.jadecode.harness.tool.DockerSandbox(cli.toString()));
                } else {
                    uri = second.start(settings);
                }
                if (scenario.equals("foreign") || scenario.equals("unavailable")) {
                    String expected = scenario.equals("foreign") ? "归属" : "temporarily unavailable";
                    String id = dockerOutput("inspect", "--format", "{{.Id}}", name);
                    String run = submit(uri, session, "second");
                    long limit = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                    while (System.nanoTime() < limit && !runReason(db, run).orElse("").contains(expected)) {
                        Thread.sleep(100);
                    }
                    assertTrue(runReason(db, run).orElse("").contains(expected));
                    assertEquals(id, dockerOutput("inspect", "--format", "{{.Id}}", name));
                    org.junit.jupiter.api.Assertions.assertFalse(Files.exists(workspace.resolve("new-layer")));
                } else if (scenario.equals("missing")) {
                    awaitCompleted(uri, submit(uri, session, "second"));
                    assertEquals("original", Files.readString(workspace.resolve("new-layer")).strip());
                } else {
                    long limit = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                    while (System.nanoTime() < limit && dockerExists("container", name))
                        Thread.sleep(100);
                    org.junit.jupiter.api.Assertions.assertFalse(dockerExists("container", name));
                }
                assertEquals("original", Files.readString(workspace.resolve("product")).strip());
                if (!scenario.equals("foreign") && !scenario.equals("unavailable")) {
                    // Docker 的删除回执先于 SQLite 的停放记录提交，分别等待这两个事实。
                    String query = "SELECT retirement_reason FROM executor_environment_uses u "
                            + "JOIN sandbox_registrations s ON s.id=u.registration_id WHERE executor_run_id=?";
                    String reason = scalar(db, query, firstRun);
                    long limit = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                    while (reason == null && System.nanoTime() < limit) {
                        Thread.sleep(50);
                        reason = scalar(db, query, firstRun);
                    }
                    org.junit.jupiter.api.Assertions.assertNotNull(reason, "缺少持久化回收原因");
                    assertTrue(reason.contains(switch (scenario) {
                        case "idle" -> "期限";
                        case "budget" -> "预算";
                        default -> "丢失";
                    }), reason);
                }
            }
        } finally {
            if (key != null) {
                if (previous == null)
                    System.clearProperty(key);
                else
                    System.setProperty(key, previous);
            }
            if (scenario.equals("foreign"))
                command("docker", "rm", name);
        }
    }

    /**
     * 轮询 run 中止。
     *
     * @param address 服务地址
     * @param runId run ID
     * @throws Exception 请求或等待失败
     */
    private static void awaitAborted(URI address, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            if ("ABORTED".equals(run.get("status").asText())) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 中止超时");
    }

    /**
     * 读取 run 中止原因。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 原因
     * @throws Exception 查询失败
     */
    private static java.util.Optional<String> runReason(Path database, String runId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection
                        .prepareStatement("SELECT status_reason FROM executor_runs WHERE id = ?")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return java.util.Optional.ofNullable(rows.getString(1));
            }
        }
    }

    /**
     * 从标准 Sandbox 镜像创建临时容器并提交带唯一标签的派生镜像。
     *
     * @param tag 目标镜像标签
     * @param suffix 本次测试的唯一后缀
     * @return 派生镜像的不可变 ID
     * @throws Exception Docker 操作失败
     */
    private static String createDerivedImage(String tag, String suffix) throws Exception {
        String source = "jcii-image-source-" + suffix;
        command("docker", "create", "--name", source, IMAGE, "sleep", "infinity");
        try {
            command("docker", "commit", "--change", "LABEL jadecodeii.test.image=" + suffix, source, tag);
        } finally {
            command("docker", "rm", "-f", source);
        }
        return imageId(tag);
    }

    /**
     * 写出镜像续接脚本：第一个 run 的先写入建立默认环境，再等待 Shell 审批；
     * 第二个 run 使用新标签解析出的镜像。
     *
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");

        requests.set("mr-run-1-t1", JSON.createArrayNode().add(write("provider-write", "first.txt")));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(shell("provider-shell", "sleep 5")));
        requests.set("mr-run-1-t3", JSON.createArrayNode().add(text("旧 run 完成")));

        requests.set("mr-run-2-t1", JSON.createArrayNode().add(shell("provider-shell-2", "sleep 5")));
        requests.set("mr-run-2-t2", JSON.createArrayNode().add(text("新 run 完成")));
        Path script = folder.resolve("image-script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 轮询审批请求。
     *
     * @param address 服务地址
     * @param runId run ID
     * @return 审批 JSON
     * @throws Exception 请求或等待失败
     */
    private static JsonNode awaitApproval(URI address, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = rawSend(address, "GET", "/runs/" + runId + "/approvals/pending", null);
            if (response.statusCode() == 200) {
                return JSON.readTree(response.body());
            }
            if (response.statusCode() != 204) {
                throw new AssertionError("审批查询失败: " + response.statusCode() + " " + response.body());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待审批超时");
    }

    /**
     * 轮询 run 完成。
     *
     * @param address 服务地址
     * @param runId run ID
     * @throws Exception 请求或等待失败
     */
    private static void awaitCompleted(URI address, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            if ("COMPLETED".equals(run.get("status").asText())) {
                return;
            }
            if ("ABORTED".equals(run.get("status").asText())) {
                throw new AssertionError("run 中止: " + run.get("reason"));
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 完成超时");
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
                        + ",\"body\":\"执行镜像续接测试。\"}",
                202));
        return accepted.get("runId").asText();
    }

    /**
     * 读取最新的默认环境镜像。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 镜像 ID
     * @throws Exception 查询失败
     */
    private static String latestDefaultImage(Path database, String runId) throws Exception {
        return scalar(database, "SELECT image_identity FROM sandbox_registrations WHERE executor_run_id = ? "
                + "AND network_tool_call_id IS NULL ORDER BY rowid DESC LIMIT 1", runId);
    }

    /**
     * 在 run 重新建立默认环境后读取其容器名。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @param previous 重启前的容器名
     * @return 新的容器名
     * @throws Exception 查询或等待失败
     */
    private static String awaitDefaultContainer(Path database, String runId, String previous) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                    PreparedStatement query = connection.prepareStatement(
                            "SELECT p.container_name,s.container_name FROM sandbox_registrations s JOIN executor_environment_uses u ON u.registration_id=s.id JOIN sandbox_registrations p ON p.id=u.physical_id WHERE s.executor_run_id=? AND s.network_tool_call_id IS NULL AND u.phase IN ('ACTIVE','PARKED') ORDER BY s.rowid DESC LIMIT 1")) {
                query.setString(1, runId);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        String container = rows.getString(1);
                        if (!rows.getString(2).equals(previous) && dockerExists("container", container)) {
                            return container;
                        }
                    }
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待恢复后的默认容器登记超时");
    }

    /**
     * 检查 Docker 资源是否存在。
     *
     * @param kind container 或 network
     * @param name 名称
     * @return 存在时为 true
     * @throws Exception 检查失败
     */
    private static boolean dockerExists(String kind, String name) throws Exception {
        Process process = new ProcessBuilder("docker", kind, "inspect", name)
                .redirectErrorStream(true).start();
        process.waitFor(30, TimeUnit.SECONDS);
        return process.exitValue() == 0;
    }

    /**
     * 读取最新的默认环境容器名。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 容器名
     * @throws Exception 查询失败
     */
    private static String latestDefaultContainer(Path database, String runId) throws Exception {
        return scalar(database, "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? "
                + "AND network_tool_call_id IS NULL ORDER BY rowid DESC LIMIT 1", runId);
    }

    /**
     * 查询字符串列。
     *
     * @param database SQLite 文件
     * @param sql SQL
     * @param parameter 参数
     * @return 列值
     * @throws Exception 查询失败
     */
    private static String scalar(Path database, String sql, String parameter) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    /**
     * 读取容器实际镜像 ID。
     *
     * @param container 容器名
     * @return 镜像 ID
     * @throws Exception 查询失败
     */
    private static String dockerImageOf(String container) throws Exception {
        return dockerOutput("inspect", "--format", "{{.Image}}", container);
    }

    /**
     * 读取镜像 ID。
     *
     * @param image 镜像标签
     * @return 镜像 ID
     * @throws Exception 查询失败
     */
    private static String imageId(String image) throws Exception {
        return dockerOutput("image", "inspect", "--format", "{{.Id}}", image);
    }

    /**
     * 清理数据库登记的容器。
     *
     * @param database SQLite 文件
     * @throws Exception 清理失败
     */
    private static void cleanupContainers(Path database) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT container_name FROM sandbox_registrations")) {
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String container = rows.getString(1);
                    command("docker", "rm", "-f", container);
                    command("docker", "rm", "-f", container + "-proxy");
                }
            }
        }
    }

    /**
     * 执行 docker 命令并返回标准输出。
     *
     * @param arguments 命令参数
     * @return 标准输出
     * @throws Exception 执行失败
     */
    private static String dockerOutput(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令超时");
        assertEquals(0, process.exitValue(), "docker 命令失败: " + output);
        return output;
    }

    /**
     * 执行命令并忽略失败。
     *
     * @param arguments 命令参数
     */
    private static void command(String... arguments) {
        try {
            Process process = new ProcessBuilder(arguments).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.waitFor(60, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 构造写文件尝试。
     *
     * @param providerId 供应商 ID
     * @param path 路径
     * @return 尝试
     */
    private static ObjectNode write(String providerId, String path) {
        ObjectNode arguments = JSON.createObjectNode().put("path", path).put("content", "ok\n");
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", providerId).put("name", "write_file");
        block.set("arguments", arguments);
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
        ObjectNode arguments = JSON.createObjectNode().put("command", command);
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", providerId).put("name", "shell");
        block.set("arguments", arguments);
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
     * 发送请求。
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
        HttpResponse<String> response = rawSend(address, method, path, body);
        assertEquals(status, response.statusCode(), response.body());
        return response;
    }

    /**
     * 发送请求，不校验状态码。
     *
     * @param address 地址
     * @param method 方法
     * @param path 路径
     * @param body 正文
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> rawSend(URI address, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path)).timeout(Duration.ofSeconds(30));
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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
}
