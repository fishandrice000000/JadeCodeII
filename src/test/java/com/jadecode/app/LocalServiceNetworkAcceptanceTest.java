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
import com.jadecode.harness.tool.Sandbox.CacheMount;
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
 * 正式服务受控联网验收：普通 Sandbox 断网，联网调用只为登记目标建立代理隧道，
 * 未登记目标得到 403，工具结束后临时容器与网络清理。
 */
class LocalServiceNetworkAcceptanceTest {

    /** 执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** HTTP JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /** 测试创建的受控目标容器，结束后清理。 */
    private final List<String> targets = new ArrayList<>();

    /**
     * 确认 Docker、代理镜像与 openssl 可用。
     *
     * @throws Exception 环境检查失败
     */
    @BeforeAll
    static void requireDockerImages() throws Exception {
        for (String image : List.of(IMAGE, "jadecodeii-gatekeeper:dev")) {
            Process process = new ProcessBuilder("docker", "image", "inspect", image).start();
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
            assertEquals(0, process.exitValue(), "缺少镜像 " + image);
        }
        Process openssl = new ProcessBuilder("openssl", "version").start();
        assertTrue(openssl.waitFor(30, TimeUnit.SECONDS), "openssl 不可用");
        assertEquals(0, openssl.exitValue(), "本机缺少 openssl");
    }

    /**
     * 清理受控目标容器，并核实本次登记的工作容器和网络都已移除。
     * @throws Exception 资源清理失败
     */
    @AfterEach
    void cleanupTargets() throws Exception {
        for (String target : targets) {
            try {
                Process process = new ProcessBuilder("docker", "rm", "-f", target)
                        .redirectErrorStream(true).start();
                process.waitFor(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                Thread.currentThread().interrupt();
            }
        }
        targets.clear();
        com.jadecode.acceptance.RegisteredResourceCleanup.cleanIfPresent(folder.resolve("state/jadecodeii.db"));
    }

    /**
     * 通过正式服务验证断网、逐次联网审批、代理短别名和临时资源清理。
     *
     * @throws Exception 服务、HTTP、Docker 或等待失败
     */
    @Test
    void approvedNetworkCallReachesOnlyRegisteredTarget() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        String targetA = "jcii-net-a-" + UUID.randomUUID().toString().substring(0, 8);
        String targetB = "jcii-net-b-" + UUID.randomUUID().toString().substring(0, 8);
        Path certificates = generateCertificates(targetA, targetB);
        Path script = writeScript(targetA, targetB);
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE,
                        List.of(new CacheMount(certificates, "/certs")), List.of())));
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode session = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"联网范围验收\",\"constraints\":[]}}",
                    201));
            String sessionId = session.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            String runId = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                    "{\"requestId\":\"network-request\",\"body\":\"验证普通与联网工具。\"}", 202))
                    .get("runId").asText();

            JsonNode pending = awaitApproval(address, runId);
            assertEquals("call-run-1-t2-b0", pending.get("toolCallId").asText());
            assertEquals(targetA, pending.get("networkTargets").get(0).asText());
            send(address, "POST", "/tool-calls/" + pending.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"APPROVED\"}", 200);

            String container = awaitNetworkSandbox(settings.databaseFile(), runId, "call-run-1-t2-b0");
            startTarget(targetA, targetA, container + "-egress", "#!/bin/sh\n# TARGET-A-OK\necho codegen-ok",
                    certificates);
            startTarget(targetB, targetB, container + "-egress", "TARGET-B-OK", certificates);
            Process inspect = new ProcessBuilder("docker", "inspect", "--format",
                    "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", targetA).start();
            String targetIp = new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, inspect.waitFor());
            assertFalse(targetIp.isEmpty());
            Files.writeString(workspace.resolve("target-ip"), targetIp);
            JsonNode second = awaitApproval(address, runId);
            assertEquals(targetB, second.get("networkTargets").get(0).asText());
            send(address, "POST", "/tool-calls/" + second.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"APPROVED\"}", 200);
            String secondNetwork = awaitNetworkSandbox(settings.databaseFile(), runId,
                    second.get("toolCallId").asText());
            startTarget(targetB + "-again", targetB, secondNetwork + "-egress", "TARGET-B-OK", certificates);
            JsonNode denied = awaitApproval(address, runId);
            send(address, "POST", "/tool-calls/" + denied.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"DENIED\"}", 200);
            awaitCompleted(address, runId);
            assertFalse(Files.exists(workspace.resolve("unapproved")));
            assertEquals("partial", Files.readString(workspace.resolve("partial")).strip());

            JsonNode history = json(send(address, "GET", "/sessions/" + sessionId + "/history", null, 200));
            String offline = resultsFor(history, "mr-run-1-t1");
            String networked = resultsFor(history, "mr-run-1-t2");
            assertFalse(offline.contains("TARGET-A-OK"), offline);
            assertTrue(networked.contains("TARGET-A-OK"), networked);
            assertTrue(networked.contains("403"), networked);
            assertFalse(networked.contains("TARGET-B-OK"), networked);
            assertTrue(resultsFor(history, "mr-run-1-t4").contains("403"));
            assertTrue(resultsFor(history, "mr-run-1-t4").contains("TARGET-B-OK"));
            assertTrue(networked.contains("wrong-port-denied"), networked);
            assertTrue(Files.exists(workspace.resolve("direct-blocked")));
            assertEquals("codegen-ok", Files.readString(workspace.resolve("receipt")).strip());

            try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                    var q = db.createStatement();
                    var rows = q.executeQuery(
                            "SELECT count(DISTINCT docker_id),max(generation) FROM executor_environment_uses")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals(5, rows.getInt(2));
            }
            try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                    var q = db.createStatement();
                    var rows = q.executeQuery("SELECT exit_code FROM agent_tool_results WHERE tool_call_id='call-run-1-t6-b0'")) {
                assertTrue(rows.next());
                assertEquals(7, rows.getInt(1));
            }
            assertFalse(dockerExists("container", container + "-proxy"), "代理应已清理");
            assertFalse(dockerExists("network", container + "-net"), "内部网络应已清理");
            assertFalse(dockerExists("network", container + "-egress"), "出口网络应已清理");
            send(address, "DELETE", "/sessions/" + sessionId + "/sandbox", null, 204);
        }
    }

    /**
     * 轮询待审批的联网调用。
     *
     * @param address 服务地址
     * @param runId run ID
     * @return 待审批响应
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
        throw new AssertionError("等待联网审批超时");
    }

    /**
     * 等待联网调用登记出 Runtime 生成的容器名。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @param callId 调用 ID
     * @return 容器名
     * @throws Exception 查询或等待失败
     */
    private static String awaitNetworkSandbox(Path database, String runId, String callId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                    PreparedStatement query = connection.prepareStatement(
                            "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? AND network_tool_call_id = ?")) {
                query.setString(1, runId);
                query.setString(2, callId);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next() && dockerExists("network", rows.getString(1) + "-egress")) {
                        return rows.getString(1);
                    }
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待联网 Sandbox 登记超时");
    }

    /**
     * 轮询 run 完成。
     *
     * @param address 服务地址
     * @param runId run ID
     * @throws Exception 请求或等待失败
     */
    private static void awaitCompleted(URI address, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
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
        throw new AssertionError("等待联网 run 完成超时");
    }

    /**
     * 汇总历史中的所有工具结果正文。
     *
     * @param history History JSON
     * @return 连接后的正文
     */
    private static String resultsFor(JsonNode history, String requestId) {
        StringBuilder text = new StringBuilder();
        for (JsonNode turn : history.get("turns")) {
            if (!requestId.equals(turn.get("requestId").asText())) {
                continue;
            }
            for (JsonNode result : turn.get("results")) {
                text.append(result.get("result").get("output").asText()).append('\n');
            }
        }
        return text.toString();
    }

    /**
     * 生成同时覆盖两个测试目标的证书。
     *
     * @param targetA 目标 A
     * @param targetB 目标 B
     * @return 证书目录
     * @throws Exception 生成失败
     */
    private Path generateCertificates(String targetA, String targetB) throws Exception {
        Path directory = Files.createDirectories(folder.resolve("certificates"));
        Process process = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-keyout", directory.resolve("server.key").toString(),
                "-out", directory.resolve("server.pem").toString(),
                "-subj", "/CN=" + targetA,
                "-addext", "subjectAltName=DNS:" + targetA + ",DNS:" + targetB).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "openssl 超时");
        assertEquals(0, process.exitValue(), "openssl 生成证书失败");
        return directory;
    }

    /**
     * 在 Runtime 的出口网络上启动受控 TLS 目标。
     *
     * @param name 目标容器名
     * @param alias 本次证书覆盖的目标主机名
     * @param egressNetwork 出口网络
     * @param marker 返回正文
     * @param certificates 证书目录
     * @throws Exception 启动失败
     */
    private void startTarget(String name, String alias, String egressNetwork, String marker, Path certificates)
            throws Exception {
        // 目标容器只存活一小段时间，避免测试目标仍接入 egress 网络时阻塞服务的网络清理。
        Process create = new ProcessBuilder("docker", "create", "--name", name, "--network", egressNetwork,
                "--network-alias", alias,
                "-v", certificates.toAbsolutePath() + ":/certs:ro", "--entrypoint", "/bin/sh", IMAGE, "-c",
                "exec timeout 8s /usr/local/bin/jadecode-worker -tlsserve \"$1\" /certs/server.pem /certs/server.key",
                "target", marker)
                .redirectErrorStream(true).start();
        assertTrue(create.waitFor(60, TimeUnit.SECONDS), "目标创建超时");
        assertEquals(0, create.exitValue(), "目标创建失败");
        targets.add(name);
        Process start = new ProcessBuilder("docker", "start", name).start();
        assertTrue(start.waitFor(60, TimeUnit.SECONDS), "目标启动超时");
        assertEquals(0, start.exitValue(), "目标启动失败");
    }

    /**
     * 写出联网验收脚本。
     *
     * @param targetA 获准目标主机名
     * @param targetB 未获准目标主机名
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript(String targetA, String targetB) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");

        requests.set("mr-run-1-t1", JSON.createArrayNode().add(shellAttempt("provider-offline",
                "mkdir -p /opt/spec13; echo prepared >/opt/spec13/prior; (while test ! -f online; do sleep 0.1; done; touch stale-offline) </dev/null >/dev/null 2>&1 & curl -sSf --max-time 5 https://"
                        + targetA + "/hello || true",
                List.of())));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(shellAttempt("provider-network",
                "test -s /opt/spec13/prior || exit 2; touch online; for i in $(seq 1 60); do "
                        + "curl --cacert /certs/server.pem -sSf -o /opt/spec13/codegen --max-time 10 https://" + targetA
                        + "/hello "
                        + "&& break; sleep 1; done; cat /opt/spec13/codegen; "
                        + "curl --cacert /certs/server.pem -sS --max-time 10 https://"
                        + targetB + "/hello || true; "
                        + "if curl --max-time 2 -sS https://" + targetA
                        + ":444/hello 2>&1 | grep -q 403; then echo wrong-port-denied; fi; "
                        + "for i in $(seq 1 40); do test -s target-ip && break; sleep 0.1; done; "
                        + "if test -s target-ip && ! curl -ksSf --noproxy '*' --max-time 2 https://$(cat target-ip)/; then touch direct-blocked; fi; "
                        + "chmod +x /opt/spec13/codegen; "
                        + "(while test ! -f offline; do sleep 0.1; done; touch stale-online) </dev/null >/dev/null 2>&1 &",
                List.of(targetA))));
        requests.set("mr-run-1-t3", JSON.createArrayNode().add(shellAttempt("offline-use",
                "touch offline; sleep 0.4; test ! -e stale-online && test ! -e stale-offline && test \"$(ls /sys/class/net)\" = lo && /opt/spec13/codegen >receipt",
                List.of())));
        requests.set("mr-run-1-t4",
                JSON.createArrayNode()
                        .add(shellAttempt("different-scope", "curl -sS https://" + targetA
                                + "/hello; for i in $(seq 1 30); do curl -sSf --cacert /certs/server.pem https://"
                                + targetB + "/hello && break; sleep 1; done", List.of(targetB))));
        requests.set("mr-run-1-t5", JSON.createArrayNode().add(shellAttempt("denied", "touch unapproved", List.of(targetA))));
        requests.set("mr-run-1-t6", JSON.createArrayNode().add(shellAttempt("partial", "echo partial >partial; exit 7", List.of())));
        requests.set("mr-run-1-t7", JSON.createArrayNode().add(textAttempt("联网验收完成")));
        Path script = folder.resolve("network-script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 构造 Shell 尝试。
     *
     * @param providerId 供应商 ID
     * @param command 命令
     * @param networkTargets 联网目标
     * @return 尝试
     */
    private static ObjectNode shellAttempt(String providerId, String command, List<String> networkTargets) {
        ObjectNode arguments = JSON.createObjectNode().put("command", command);
        ArrayNode targetsNode = arguments.putArray("networkTargets");
        networkTargets.forEach(targetsNode::add);
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", providerId).put("name", "shell");
        block.set("arguments", arguments);
        return attempt(JSON.createArrayNode().add(block));
    }

    /**
     * 构造文本尝试。
     *
     * @param text 文本
     * @return 尝试
     */
    private static ObjectNode textAttempt(String text) {
        return attempt(JSON.createArrayNode().add(JSON.createObjectNode().put("type", "text").put("text", text)));
    }

    /**
     * 构造成功尝试。
     *
     * @param content 内容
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
     * 发送并要求状态码。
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
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 解析响应。
     *
     * @param response 响应
     * @return JSON
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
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
}
