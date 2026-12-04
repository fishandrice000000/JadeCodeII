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
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 首版确定性故障注入基线。每个用例使用真实服务进程、SQLite、Docker 和 Worker，
 * 在可观察的提交或执行边界退出进程，再核对持久断点、容器状态和重启后的恢复结果。
 */
class FirstReleaseFaultBaselineTest {

    /** 验收执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** HTTP 响应解析器。 */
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
     * 两个 Session 在同一 Task 内访问不同子目录，核对物理容器、独立主环境、回收和撤销。
     * @throws Exception 服务、数据库或 Docker 核对失败
     */
    @Test
    void externalWorktreePoolAcrossSessions() throws Exception {
        Path ws = workspace("main");
        Path repo = workspace("platform");
        Path contracts = Files.createDirectories(repo.resolve("contracts"));
        Path sdk = Files.createDirectories(repo.resolve("sdk"));
        Files.setPosixFilePermissions(contracts, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        Files.writeString(contracts.resolve("api"), "contracts-marker");
        Files.writeString(sdk.resolve("api"), "sdk-marker");
        assertEquals(0, new ProcessBuilder("git", "init", "-q", repo.toString()).start().waitFor());
        var script = baseScript();
        var turns = requests(script);
        turns.putArray("mr-run-1-t1").add(shellAttempt("main", "echo installed >/opt/task14-tool", null));
        turns.putArray("mr-run-1-t2").add(toolAttempt("contracts", "read_file", JSON.createObjectNode()
                .put("workdir", contracts.toString()).put("path", "api")));
        turns.putArray("mr-run-1-t3").add(shellAttempt("resume", "cat /opt/task14-tool > main-receipt", null));
        turns.putArray("mr-run-1-t4").add(text("完成"));
        for (int n = 2; n <= 5; n++) {
            turns.putArray("mr-run-" + n + "-t1").add(toolAttempt("sdk", "grep", JSON.createObjectNode()
                    .put("workdir", sdk.toString()).put("pattern", "sdk-marker")));
            turns.putArray("mr-run-" + n + "-t2").add(text("完成"));
        }
        var settings = settings("pool", ws, writeScript(script, "pool"));
        Path db = settings.databaseFile();
        String physical = "SELECT docker_id FROM executor_environment_uses u JOIN sandbox_registrations s ON s.id=u.registration_id WHERE s.external_tool_call_id=?";
        String output = "SELECT output FROM agent_tool_results WHERE tool_call_id=?";
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String first = createNewTaskSession(uri, ws);
            String second = createExistingTaskSession(uri, ws, "task-1");
            setMode(uri, first, "YOLO");
            String r1 = submit(uri, first, "one", "查协议");
            var pending = awaitApproval(uri, r1);
            assertEquals(contracts.toString(), pending.path("directory").path("requested").asText());
            assertEquals(repo.toString(), pending.path("directory").path("worktree").asText());
            String grant = pending.get("toolCallId").asText();
            String decision = "/tool-calls/" + grant + "/decision";
            send(uri, "POST", decision, "{\"decision\":\"APPROVED\",\"directoryChoice\":\"WORKTREE_TASK\"}", 200);
            awaitStatus(uri, r1, "COMPLETED");
            assertEquals("installed", Files.readString(ws.resolve("main-receipt")).strip());
            assertTrue(scalarString(db, output, grant).contains("contracts-marker"));
            String id = scalarString(db, physical, grant);
            String inspect = externalInspect(id);
            assertEquals(id + " false " + repo + " false", inspect);
            awaitStatus(uri, submit(uri, second, "two", "查 SDK"), "COMPLETED");
            String secondCall = "call-run-2-t1-b0";
            assertTrue(scalarString(db, output, secondCall).contains("sdk-marker"));
            assertEquals(id, scalarString(db, physical, secondCall));
            assertEquals(2,
                    scalarInt(db, "SELECT max(generation) FROM executor_environment_uses WHERE docker_id=?", id));
            // 用相同的生产回收入口将闲置期限缩短为零。
            try (var database = com.jadecode.harness.storage.SqliteDatabase.open(db)) {
                new com.jadecode.harness.tool.SessionSandbox(new com.jadecode.harness.tool.DockerSandbox(),
                        new com.jadecode.harness.storage.ExecutorEnvironmentStore(database), Duration.ZERO, 0,
                        com.jadecode.harness.FaultHook.NONE).collectIdle();
            }
            assertNotEquals(0, new ProcessBuilder("docker", "container", "inspect", id).start().waitFor());
            awaitStatus(uri, submit(uri, second, "three", "再次查 SDK"), "COMPLETED");
            assertNotEquals(id, scalarString(db, physical, "call-run-3-t1-b0"));
            assertEquals("sdk-marker", Files.readString(sdk.resolve("api")));
            String grants = "/tasks/task-1/directory-grants";
            assertEquals(grant, json(send(uri, "GET", grants, null, 200)).get(0).get("id").asText());
            String other = createNewTaskSession(uri, ws);
            String otherRun = submit(uri, other, "four", "其他 Task 查 SDK");
            String otherCall = awaitApproval(uri, otherRun).get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + otherCall + "/decision",
                    "{\"decision\":\"APPROVED\",\"directoryChoice\":\"WORKTREE_TASK\"}", 200);
            awaitStatus(uri, otherRun, "COMPLETED");
            assertNotEquals(scalarString(db, physical, "call-run-3-t1-b0"), scalarString(db, physical, otherCall));
            send(uri, "DELETE", grants + "/" + grant, null, 204);
            assertEquals(0, json(send(uri, "GET", grants, null, 200)).size());
            String finalRun = submit(uri, second, "five", "撤销后再查");
            String last = awaitApproval(uri, finalRun).get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + last + "/decision", "{\"decision\":\"DENIED\"}", 200);
            awaitStatus(uri, finalRun, "COMPLETED");
            assertEquals(0, attempts(db, last));
        }
    }

    /** 外部目录与联网由同一审批展示且分别生效，下一次联网须重新审批。
     * @throws Exception 服务、网络拓扑或数据库核对失败
     */
    @Test
    void externalNetworkRemainsCallScoped() throws Exception {
        Path ws = workspace("app");
        Path dir = workspace("dependency");
        var script = baseScript();
        var turns = requests(script);
        var online = JSON.createObjectNode().put("workdir", dir.toString()).put("command",
                "test -n \"$HTTPS_PROXY\" && echo via-proxy");
        online.putArray("networkTargets").add("repo.invalid");
        turns.putArray("mr-run-1-t1").add(toolAttempt("online", "shell", online));
        turns.putArray("mr-run-1-t2")
                .add(toolAttempt("offline", "shell", JSON.createObjectNode().put("workdir", dir.toString())
                        .put("command", "test \"$(ls /sys/class/net)\" = lo && echo offline")));
        turns.putArray("mr-run-1-t3").add(toolAttempt("online-again", "shell", online));
        turns.putArray("mr-run-1-t4").add(text("完成"));
        var settings = settings("ext-network", ws, writeScript(script, "ext-network"));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String session = createNewTaskSession(uri, ws);
            setMode(uri, session, "YOLO");
            String run = submit(uri, session, "network", "在外部目录运行联网和离线工具");
            var pending = awaitApproval(uri, run);
            assertEquals("repo.invalid", pending.path("networkTargets").get(0).asText());
            assertEquals(dir.toString(), pending.path("directory").path("requested").asText());
            String first = pending.path("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + first + "/decision",
                    "{\"decision\":\"APPROVED\",\"directoryChoice\":\"DIRECTORY_TASK\"}", 200);
            var next = awaitApproval(uri, run);
            assertEquals(first, next.path("directory").path("grantId").asText());
            assertEquals("repo.invalid", next.path("networkTargets").get(0).asText());
            String last = next.path("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + last + "/decision", "{\"decision\":\"DENIED\"}", 200);
            awaitStatus(uri, run, "COMPLETED");
            Path db = settings.databaseFile();
            String output = "SELECT output FROM agent_tool_results WHERE tool_call_id=?";
            assertTrue(scalarString(db, output, first).contains("via-proxy"));
            assertTrue(scalarString(db, output, "call-run-1-t2-b0").contains("offline"));
            assertEquals(0, attempts(db, last));
            assertEquals(1, scalarInt(db,
                    "SELECT count(DISTINCT docker_id) FROM executor_environment_uses WHERE pool_key LIKE 'external:%'",
                    null));
        }
    }

    /** 同名宿主目录被替换时，旧审批和已保存的 Task 授权均不能覆盖新目录。
     * @throws Exception 目录替换、审批或回执核对失败
     */
    @Test
    void externalDirectoryIdentitySurvivesOnlyItsOriginalDirectory() throws Exception {
        Path ws = workspace("main");
        Path dir = workspace("reference");
        Files.writeString(dir.resolve("value"), "initial");
        var script = baseScript();
        var turns = requests(script);
        for (int n = 1; n <= 3; n++) {
            turns.putArray("mr-run-" + n + "-t1").add(toolAttempt("read", "read_file", JSON.createObjectNode()
                    .put("workdir", dir.toString()).put("path", "value")));
            turns.putArray("mr-run-" + n + "-t2").add(text("完成"));
        }
        var settings = settings("identity", ws, writeScript(script, "identity"));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String session = createNewTaskSession(uri, ws);
            String first = submit(uri, session, "1", "读取目录");
            var pending = awaitApproval(uri, first);
            assertTrue(pending.path("directory").path("worktree").isNull()
                    || pending.path("directory").path("worktree").isMissingNode());
            String decision = "/tool-calls/" + pending.get("toolCallId").asText() + "/decision";
            Files.move(dir, dir.resolveSibling("saved-1"));
            Files.createDirectory(dir);
            Files.writeString(dir.resolve("value"), "replacement");
            send(uri, "POST", decision, "{\"decision\":\"APPROVED\"}", 409);
            send(uri, "POST", decision, "{\"decision\":\"DENIED\"}", 200);
            awaitStatus(uri, first, "COMPLETED");
            String second = submit(uri, session, "2", "批准新目录");
            String call = awaitApproval(uri, second).get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + call + "/decision",
                    "{\"decision\":\"APPROVED\",\"directoryChoice\":\"DIRECTORY_TASK\"}", 200);
            awaitStatus(uri, second, "COMPLETED");
            assertTrue(scalarString(settings.databaseFile(),
                    "SELECT output FROM agent_tool_results WHERE tool_call_id=?", call).contains("replacement"));
            Files.move(dir, dir.resolveSibling("saved-2"));
            Files.createDirectory(dir);
            String third = submit(uri, session, "3", "重新核对");
            var again = awaitApproval(uri, third);
            assertTrue(again.path("directory").path("grantId").asText("").isEmpty());
            send(uri, "POST", "/tool-calls/" + again.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"DENIED\"}", 200);
            awaitStatus(uri, third, "COMPLETED");
            assertEquals(0, attempts(settings.databaseFile(), again.get("toolCallId").asText()));
        }
    }

    /** 核对 Docker 自己报告的物理身份、进程状态与实际只读挂载。
     * @param id 物理容器 ID
     * @return 容器 ID、运行状态、宿主源和可写标记
     * @throws Exception Docker 无法查验容器
     */
    private static String externalInspect(String id) throws Exception {
        var inspect = new ProcessBuilder("docker", "inspect", "--format",
                "{{.Id}} {{.State.Running}} {{range .Mounts}}{{if eq .Destination \"/workspace\"}}{{.Source}} {{.RW}}{{end}}{{end}}",
                id).start();
        String receipt = new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, inspect.waitFor());
        return receipt;
    }

    /** 默认只授权单次子目录，只读性、兄弟目录隔离和后续 Shell 审批由真实服务执行。
     * @throws Exception 服务或容器边界检查失败
     */
    @Test
    void externalDirectoryApprovalAndRevocation() throws Exception {
        Path ws = workspace("primary");
        Path repo = workspace("external");
        Path dir = Files.createDirectories(repo.resolve("contracts"));
        Files.writeString(Files.createDirectories(repo.resolve("sdk")).resolve("private"), "private");
        assertEquals(0, new ProcessBuilder("git", "init", "-q", repo.toString()).start().waitFor());
        var script = baseScript();
        String command = "test ! -e ../sdk/private && ! touch changed && echo readonly-ok";
        String waitForRevocation = "touch /tmp/started; sleep 90";
        var narrow = JSON.createObjectNode().put("workdir", dir.toString()).put("command", command);
        var turns = requests(script);
        turns.putArray("mr-run-1-t1").add(toolAttempt("narrow", "shell", narrow));
        turns.putArray("mr-run-1-t2").add(toolAttempt("again", "shell", narrow));
        turns.putArray("mr-run-1-t3")
                .add(toolAttempt("wait", "shell", JSON.createObjectNode().put("workdir", dir.toString())
                        .put("command", waitForRevocation).put("timeoutSeconds", 100)));
        turns.putArray("mr-run-1-t4").add(text("结束"));
        var settings = settings("revoke", ws, writeScript(script, "revoke"), List.of(command, waitForRevocation));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String session = createNewTaskSession(uri, ws);
            String run = submit(uri, session, "revoke", "查看只读目录");
            String first = awaitApproval(uri, run).get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + first + "/decision", "{\"decision\":\"APPROVED\"}", 200);
            String grant = awaitApproval(uri, run).get("toolCallId").asText();
            assertNotEquals(first, grant);
            var db = settings.databaseFile();
            assertTrue(scalarString(db, "SELECT output FROM agent_tool_results WHERE tool_call_id=?", first)
                    .contains("readonly-ok"));
            assertFalse(Files.exists(dir.resolve("changed")));
            send(uri, "POST", "/tool-calls/" + grant + "/decision",
                    "{\"decision\":\"APPROVED\",\"directoryChoice\":\"DIRECTORY_TASK\"}", 200);
            var pending = awaitApproval(uri, run);
            assertEquals(grant, pending.path("directory").path("grantId").asText());
            String ongoing = pending.get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + ongoing + "/decision", "{\"decision\":\"APPROVED\"}", 200);
            awaitAttempt(db, ongoing);
            String id = scalarString(db, "SELECT docker_id FROM executor_environment_uses WHERE phase='ACTIVE'", null);
            awaitExternalWorker(id);
            send(uri, "DELETE", "/tasks/task-1/directory-grants/" + grant, null, 204);
            assertEquals(id + " false " + dir + " false", externalInspect(id));
            awaitStatus(uri, run, "COMPLETED");
            assertEquals("OUTCOME_UNKNOWN", result(db, ongoing).orElseThrow().status());
        }
    }

    /** 等候外部 Shell 已在独立临时文件系统内启动的信号。
     * @param id 物理容器
     * @throws Exception 十秒内没有观察到进程标记
     */
    private static void awaitExternalWorker(String id) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (new ProcessBuilder("docker", "exec", id, "test", "-e", "/tmp/started").start().waitFor() == 0)
                return;
            Thread.sleep(80);
        }
        throw new AssertionError("外部 Shell 未启动");
    }

    /** 在外部 Shell 实际运行时强制终止 Java，在同一 Run 恢复后核对旧进程和下一代。
     * @throws Exception 进程退出、恢复或 Docker 核对失败
     */
    @Test
    void externalShellCrashStopsGenerationBeforeReuse() throws Exception {
        Path ws = workspace("host");
        Path dir = workspace("reference");
        var script = baseScript();
        var turns = requests(script);
        turns.putArray("mr-run-1-t1")
                .add(toolAttempt("long", "shell", JSON.createObjectNode().put("workdir", dir.toString())
                        .put("command", "touch /tmp/started; sleep 90").put("timeoutSeconds", 100)));
        turns.putArray("mr-run-1-t2")
                .add(toolAttempt("after", "shell", JSON.createObjectNode().put("workdir", dir.toString())
                        .put("command", "test ! -e /tmp/started && echo fresh-generation")));
        turns.putArray("mr-run-1-t3").add(text("完成"));
        var settings = settings("ext-crash", ws, writeScript(script, "ext-crash"));
        Path db = settings.databaseFile();
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String session = createNewTaskSession(uri, ws);
            setMode(uri, session, "YOLO");
            String run = submit(uri, session, "kill", "运行外部调用");
            String first = awaitApproval(uri, run).get("toolCallId").asText();
            send(uri, "POST", "/tool-calls/" + first + "/decision",
                    "{\"decision\":\"APPROVED\",\"directoryChoice\":\"DIRECTORY_TASK\"}", 200);
            awaitAttempt(db, first);
            String id = scalarString(db, "SELECT docker_id FROM executor_environment_uses WHERE phase='ACTIVE'", null);
            awaitExternalWorker(id);
            fixture.killService();
            assertEquals(id + " true " + dir + " false", externalInspect(id));
            awaitStatus(fixture.start(settings), run, "COMPLETED");
            assertEquals("OUTCOME_UNKNOWN", result(db, first).orElseThrow().status());
            assertEquals(1, attempts(db, first));
            assertEquals(2,
                    scalarInt(db, "SELECT max(generation) FROM executor_environment_uses WHERE docker_id=?", id));
            assertTrue(
                    scalarString(db, "SELECT output FROM agent_tool_results WHERE tool_call_id=?", "call-run-1-t2-b0")
                            .contains("fresh-generation"));
            assertEquals(id + " false " + dir + " false", externalInspect(id));
        }
    }

    /**
     * 在联网授权交接的四个位置终止 Java 服务，验证调用只执行一次且重启后只能离线派发。
     * @param point 终止位置
     * @throws Exception 进程、数据库或 Docker 核对失败
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = CrashPoint.class, names = { "BEFORE_EXECUTOR_NETWORK_OPEN",
            "BEFORE_EXECUTOR_NETWORK_RESULT", "AFTER_EXECUTOR_NETWORK_RESULT", "BEFORE_EXECUTOR_NETWORK_PARK_COMMIT" })
    void restoresNetworkGeneration(CrashPoint point) throws Exception {
        Path workspace = workspace("net");
        var root = baseScript();
        var args = JSON.createObjectNode().put("command", "echo tick >>count; echo installed >/opt/spec13-marker")
                .put("timeoutSeconds", 30);
        args.putArray("networkTargets").add("repo.invalid");
        requests(root).set("mr-run-1-t1", JSON.createArrayNode().add(toolAttempt("online", "shell", args)));
        requests(root).set("mr-run-1-t2", JSON.createArrayNode().add(shellAttempt("offline",
                "test \"$(ls /sys/class/net)\" = lo && cat /opt/spec13-marker > receipt", null)));
        requests(root).set("mr-run-1-t3", JSON.createArrayNode().add(text("完成")));
        var settings = settings("network", workspace, writeScript(root, "network"));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String session = createNewTaskSession(address, workspace);
            setMode(address, session, "YOLO");
            String run = submit(address, session, "network", "准备环境");
            String call = awaitApproval(address, run).get("toolCallId").asText();
            fixture.armCrash(point);
            send(address, "POST", "/tool-calls/" + call + "/decision", "{\"decision\":\"APPROVED\"}", 200);
            assertEquals(point, fixture.awaitCrash(Duration.ofSeconds(45)).point());
            address = fixture.start(settings);
            awaitStatus(address, run, "COMPLETED");
            assertEquals("tick\n", Files.readString(workspace.resolve("count")));
            assertEquals("installed\n", Files.readString(workspace.resolve("receipt")));
            assertEquals(point == CrashPoint.BEFORE_EXECUTOR_NETWORK_RESULT ? "OUTCOME_UNKNOWN" : "SUCCESS",
                    result(settings.databaseFile(), call).orElseThrow().status());
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT count(*) FROM agent_tool_attempts WHERE tool_call_id=?", call));
        }
    }

    /**
     * 在联网代次已登记而 Worker 尚未派发时退出，原截止时间之后的恢复只记录未执行。
     * @throws Exception 真实进程、数据库或副作用检查失败
     */
    @Test
    void expiredApprovalDoesNotDispatchOnRecovery() throws Exception {
        Path ws = workspace("expiry");
        var root = baseScript();
        var arguments = JSON.createObjectNode().put("command", "touch unexpected").put("timeoutSeconds", 3);
        arguments.putArray("networkTargets").add("repo.invalid");
        requests(root).set("mr-run-1-t1", JSON.createArrayNode().add(toolAttempt("online", "shell", arguments)));
        requests(root).set("mr-run-1-t2", JSON.createArrayNode().add(text("完成")));
        var settings = settings("expiry", ws, writeScript(root, "expiry"));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI uri = fixture.start(settings);
            String session = createNewTaskSession(uri, ws);
            String run = submit(uri, session, "expiry", "运行一次联网工具");
            String call = awaitApproval(uri, run).get("toolCallId").asText();
            fixture.armCrash(CrashPoint.BEFORE_EXECUTOR_NETWORK_OPEN);
            send(uri, "POST", "/tool-calls/" + call + "/decision", "{\"decision\":\"APPROVED\"}", 200);
            fixture.awaitCrash(Duration.ofSeconds(15));
            long end = Long.parseLong(scalarString(settings.databaseFile(),
                    "SELECT deadline FROM executor_environment_uses JOIN sandbox_registrations ON id=registration_id WHERE network_tool_call_id=?",
                    call));
            Thread.sleep(Math.max(0, end - System.currentTimeMillis()) + 100);
            awaitStatus(fixture.start(settings), run, "COMPLETED");
            assertEquals("NOT_EXECUTED", result(settings.databaseFile(), call).orElseThrow().status());
            assertEquals(0, attempts(settings.databaseFile(), call));
            assertFalse(Files.exists(ws.resolve("unexpected")));
        }
    }

    /**
     * 验收使用独立镜像和副本，返修与同会话下一 Run 能接回原容器，显式重置只回收可写层。
     * @throws Exception 服务调用、磁盘或数据库断言失败
     */
    @Test
    void reusesExecutorForRepairAndNextRun() throws Exception {
        Path ws = workspace("repair");
        var root = baseScript();
        var requests = requests(root);
        requests.set("mr-run-1-t1", JSON.createArrayNode()
                .add(shellAttempt("prepare", "echo tool >/opt/session-tool; echo candidate >product", null)));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(text("请验收")));
        String verify = "test ! -e /opt/session-tool && test -f product && echo separate >verifier-only && echo inspected";
        requests.set("vr-verification-reply-run-1-t2-t1",
                JSON.createArrayNode().add(shellAttempt("verify", verify, null)));
        var rejected = JSON.createObjectNode().put("passed", false).put("summary", "需要修订");
        rejected.putArray("evidence").add("已检查候选产物");
        requests.set("vr-verification-reply-run-1-t2-t2",
                JSON.createArrayNode().add(toolAttempt("reject", "submit_verification_report", rejected)));
        requests.set("mr-run-1-t3", JSON.createArrayNode()
                .add(shellAttempt("repair", "test ! -e verifier-only && cat /opt/session-tool >repaired", null)));
        requests.set("mr-run-1-t4", JSON.createArrayNode().add(text("已返修")));
        requests.set("vr-verification-reply-run-1-t4-t1", JSON.createArrayNode().add(reportAttempt()));
        requests.set("mr-run-2-t1", JSON.createArrayNode().add(shellAttempt("reuse",
                "touch new-generation; while test ! -f proceed; do sleep 0.1; done; cat /opt/session-tool >next-run",
                null)));
        requests.set("mr-run-2-t2", JSON.createArrayNode().add(text("已使用")));
        requests.set("mr-run-3-t1", JSON.createArrayNode()
                .add(shellAttempt("isolated", "test ! -e /opt/session-tool && echo isolated >separate-session", null)));
        requests.set("mr-run-3-t2", JSON.createArrayNode().add(text("完成")));
        Settings settings = settings("handoff", ws, writeScript(root, "handoff"), List.of(verify));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String session = createNewTaskSession(address, ws);
            setMode(address, session, "YOLO");
            String run = submit(address, session, "one", "/goal 修订 product");
            awaitStatus(address, run, "COMPLETED");
            assertEquals("tool\n", Files.readString(ws.resolve("repaired")));
            assertFalse(Files.exists(ws.resolve("verifier-only")));
            assertTrue(
                    scalarString(settings.databaseFile(), "SELECT output FROM agent_tool_results WHERE tool_call_id=?",
                            "vcall-verification-reply-run-1-t2-t1-b0").contains("inspected"));
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT count(*) FROM executor_environment_uses u JOIN sandbox_registrations s ON s.id=u.registration_id "
                            + "JOIN executor_runs r ON s.executor_run_id=r.id WHERE r.id=? AND u.phase='PARKED' AND u.parked_at=r.finished_at",
                    run));
            String next = submit(address, session, "two", "继续");
            awaitFile(ws.resolve("new-generation"), Duration.ofSeconds(15));
            // 模拟旧代停止与销毁被延迟到下一 Run 已取得容器之后。
            try (var db = com.jadecode.harness.storage.SqliteDatabase.open(settings.databaseFile())) {
                var late = new com.jadecode.harness.tool.SessionSandbox(new com.jadecode.harness.tool.DockerSandbox(),
                        new com.jadecode.harness.storage.ExecutorEnvironmentStore(db), Duration.ofHours(1), 1024,
                        com.jadecode.harness.FaultHook.NONE);
                var old = db.executionStore().listSandboxEnvironments(run).getFirst().registration();
                late.release(old);
                late.remove(old);
            }
            Files.writeString(ws.resolve("proceed"), "ok");
            awaitStatus(address, next, "COMPLETED");
            assertEquals("tool\n", Files.readString(ws.resolve("next-run")));
            String other = createNewTaskSession(address, ws);
            setMode(address, other, "YOLO");
            awaitStatus(address, submit(address, other, "three", "另一个会话"), "COMPLETED");
            assertTrue(Files.exists(ws.resolve("separate-session")));
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT count(DISTINCT docker_id) FROM executor_environment_uses WHERE session_id=?", session));
            assertEquals(3, scalarInt(settings.databaseFile(),
                    "SELECT MAX(generation) FROM executor_environment_uses WHERE session_id=?", session));
            send(address, "DELETE", "/sessions/" + session + "/sandbox", null, 204);
            assertEquals(0, scalarInt(settings.databaseFile(),
                    "SELECT COUNT(*) FROM executor_environment_uses WHERE session_id=? AND phase!='RETIRED'", session));
            assertTrue(Files.exists(ws.resolve("product")));
        }
    }

    /**
     * 工作进程已建立允许的连接时杀死 Java 服务，独立观察代理到期以及隧道读端收到 EOF。
     * @throws Exception 网络夹具、进程或回执核对失败
     */
    @Test
    void activeTunnelExpiresWithoutHarness() throws Exception {
        Path ws = workspace("deadline");
        String name = "jcii-deadline-" + java.util.UUID.randomUUID();
        String command = """
                bash -c '
                addr=${HTTPS_PROXY#http://}
                for i in {1..100}; do
                    if exec 3<>/dev/tcp/${addr%:*}/8080; then
                        printf "CONNECT repo-fixture:8080 HTTP/1.1\\r\\n\\r\\n" >&3
                        read -r line <&3
                        if [[ "$line" == *"200 Connection"* ]]; then
                            (while read -r line; do :; done; date +%s%3N > tunnel-closed) <&3 >/dev/null 2>&1 &
                            touch connected
                            exit 0
                        fi
                        exec 3>&-
                    fi
                    sleep 0.1
                done
                exit 1'
                """;
        var root = baseScript();
        var args = JSON.createObjectNode().put("command", command).put("timeoutSeconds", 12);
        args.putArray("networkTargets").add("repo-fixture:8080");
        requests(root).set("mr-run-1-t1", JSON.createArrayNode().add(toolAttempt("tunnel", "shell", args)));
        requests(root).set("mr-run-1-t2", JSON.createArrayNode().add(text("完成")));
        var settings = settings("deadline", ws, writeScript(root, "deadline"));
        try (var fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String session = createNewTaskSession(address, ws);
            String run = submit(address, session, "tunnel", "使用受控连接");
            String call = awaitApproval(address, run).get("toolCallId").asText();
            fixture.armCrash(CrashPoint.AFTER_EXECUTOR_NETWORK_RESULT);
            send(address, "POST", "/tool-calls/" + call + "/decision", "{\"decision\":\"APPROVED\"}", 200);
            String net = null;
            long until = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (System.nanoTime() < until) {
                try (var db = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                        var q = db.prepareStatement(
                                "SELECT container_name FROM sandbox_registrations WHERE network_tool_call_id=?")) {
                    q.setString(1, call);
                    try (var rows = q.executeQuery()) {
                        if (rows.next()) {
                            net = rows.getString(1);
                            if (new ProcessBuilder("docker", "network", "inspect", net + "-egress")
                                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0)
                                break;
                        }
                    }
                }
                Thread.sleep(50);
            }
            org.junit.jupiter.api.Assertions.assertNotNull(net);
            var server = new ProcessBuilder("docker", "run", "-d", "--rm", "--network", net + "-egress",
                    "--network-alias", "repo-fixture", "--name", name,
                    "--entrypoint", "/usr/local/bin/jadecode-worker", IMAGE, "-proxy", "-allow", "unused").start();
            assertEquals(0, server.waitFor());
            fixture.awaitCrash(Duration.ofSeconds(15));
            assertTrue(Files.exists(ws.resolve("connected")));
            long deadline = Long.parseLong(scalarString(settings.databaseFile(),
                    "SELECT deadline FROM executor_environment_uses u JOIN sandbox_registrations s ON u.registration_id=s.id WHERE s.network_tool_call_id=?",
                    call));
            awaitFile(ws.resolve("tunnel-closed"), Duration.ofSeconds(16));
            long eof = Long.parseLong(Files.readString(ws.resolve("tunnel-closed")).strip());
            assertTrue(eof >= deadline - 100 && eof < deadline + 1500, "隧道关闭时刻偏差 " + (eof - deadline));
            assertFalse(dockerRunning(net + "-proxy"));
            new ProcessBuilder("docker", "rm", "-f", name).start().waitFor();
            awaitStatus(fixture.start(settings), run, "COMPLETED");
        } finally {
            new ProcessBuilder("docker", "rm", "-f", name).start().waitFor();
        }
    }

    /**
     * 模型回复与工具引用提交前退出，保留该次调用的用量。重启后关联最终采用的另一次尝试。
     *
     * @throws Exception 启动、崩溃或恢复失败
     */
    @Test
    void modelReplyCommitRollsBackAndRetries() throws Exception {
        Path workspace = workspace("model-reply");
        ObjectNode root = baseScript();
        ObjectNode requests = requests(root);

        requests.set("mr-run-1-t1", JSON.createArrayNode()
                .add(writeAttempt("provider-write-1", "notes.txt", "hello\n"))
                .add(writeAttempt("provider-write-2", "notes.txt", "hello\n")));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(text("完成")));
        Settings settings = settings("model-reply", workspace, writeScript(root, "model-reply"));
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createNewTaskSession(address, workspace);
            fixture.armCrash(CrashPoint.BEFORE_MODEL_REPLY_COMMIT);
            String runId = submit(address, sessionId, "request-1", "写文件");
            FirstReleaseFixture.CrashHit hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals(CrashPoint.BEFORE_MODEL_REPLY_COMMIT, hit.point());
            assertEquals("mr-run-1-t1", hit.subjectId());
            assertEquals("RUNNING", runStatus(settings.databaseFile(), runId));
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT attempt_count FROM executor_turns WHERE id = ?", "mr-run-1-t1"));
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT count(*) FROM model_attempts a JOIN model_attempt_usage u USING(attempt_id)"
                            + " WHERE a.request_id = ? AND a.attempt_no = 1 AND u.status = 'OK'",
                    "mr-run-1-t1"));
            assertEquals(0, scalarInt(settings.databaseFile(),
                    "SELECT COUNT(*) FROM model_replies WHERE executor_turn_id = ?", "mr-run-1-t1"));
            assertEquals(0, scalarInt(settings.databaseFile(),
                    "SELECT COUNT(*) FROM agent_tool_calls WHERE model_reply_id = ?", "reply-run-1-t1"));
            assertFalse(Files.exists(workspace.resolve("notes.txt")));

            URI restarted = fixture.start(settings);
            awaitStatus(restarted, runId, "COMPLETED");
            assertEquals("hello\n", Files.readString(workspace.resolve("notes.txt")));
            assertEquals(2, scalarInt(settings.databaseFile(),
                    "SELECT attempt_count FROM executor_turns WHERE id = ?", "mr-run-1-t1"));
            assertEquals(1, scalarInt(settings.databaseFile(),
                    "SELECT COUNT(*) FROM model_replies WHERE executor_turn_id = ?", "mr-run-1-t1"));
            assertEquals(2, scalarInt(settings.databaseFile(),
                    "SELECT count(*) FROM model_attempts a JOIN model_attempt_usage u USING(attempt_id)"
                            + " WHERE a.request_id = ? AND u.status = 'OK'",
                    "mr-run-1-t1"));
            assertEquals(2, scalarInt(settings.databaseFile(),
                    "SELECT a.attempt_no FROM model_replies m JOIN model_attempts a USING(attempt_id)"
                            + " WHERE m.executor_turn_id = ?",
                    "mr-run-1-t1"));
            assertEquals(1, attempts(settings.databaseFile(), "call-run-1-t1-b0"));
        }
    }

    /**
     * 中止意图提交后、旧工具停止前退出；重启先收尾中止，再启动同 Workspace 的排队项。
     *
     * @throws Exception 启动、崩溃或恢复失败
     */
    @Test
    void abortIntentIsSettledBeforeQueuedRunStarts() throws Exception {
        Path workspace = workspace("abort");
        ObjectNode root = baseScript();
        ObjectNode requests = requests(root);

        requests.set("mr-run-1-t1", JSON.createArrayNode().add(shellAttempt(
                "provider-shell-1", "sleep 30", null)));

        requests.set("mr-run-2-t1", JSON.createArrayNode().add(text("排队完成")));
        Settings settings = settings("abort", workspace, writeScript(root, "abort"));
        String runId;
        String queuedRun;
        String container;
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createNewTaskSession(address, workspace);
            setMode(address, sessionId, "YOLO");
            runId = submit(address, sessionId, "request-1", "执行长命令");
            awaitAttempt(settings.databaseFile(), "call-run-1-t1-b0");
            String secondSession = createExistingTaskSession(address, workspace, "task-1");
            queuedRun = submit(address, secondSession, "request-2", "排队消息");
            awaitStatus(address, queuedRun, "QUEUED");
            container = containerName(settings.databaseFile(), runId);
            assertTrue(dockerRunning(container));

            fixture.armCrash(CrashPoint.AFTER_ABORT_INTENT_COMMIT_BEFORE_TOOL_STOP);
            try {
                send(address, "POST", "/runs/" + runId + "/abort", "{\"reason\":\"用户取消\"}", 202);
            } catch (java.io.IOException expected) {
                // 中止意图提交后进程立即退出，HTTP 回执可能来不及写出
            }
            FirstReleaseFixture.CrashHit hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals(CrashPoint.AFTER_ABORT_INTENT_COMMIT_BEFORE_TOOL_STOP, hit.point());
            assertEquals(runId, hit.subjectId());
            assertEquals("RUNNING", runStatus(settings.databaseFile(), runId));
            assertTrue(abortIntent(settings.databaseFile(), runId).isPresent());
            assertTrue(dockerRunning(container));

            URI restarted = fixture.start(settings);
            awaitStatus(restarted, runId, "ABORTED");
            awaitStatus(restarted, queuedRun, "COMPLETED");
            assertFalse(dockerRunning(container), "中止收尾应停止旧容器");
            assertEquals("用户取消", runReason(settings.databaseFile(), runId).orElseThrow());
        }
    }

    /**
     * 工具超时后停止整个旧 Sandbox，延迟子进程没有写入；下一调用按原定义重建环境。
     *
     * @throws Exception 启动、执行或恢复失败
     */
    @Test
    void timedOutToolStopsOldSandboxAndNextCallRebuildsEnvironment() throws Exception {
        Path workspace = workspace("timeout");
        ObjectNode root = baseScript();
        ObjectNode requests = requests(root);

        requests.set("mr-run-1-t1", JSON.createArrayNode().add(shellAttempt("provider-timeout",
                "(echo started > started.txt; sleep 5; echo late > late.txt) & sleep 10", 3)));
        requests.set("mr-run-1-t2", JSON.createArrayNode()
                .add(writeAttempt("provider-after", "after.txt", "after\n")));
        requests.set("mr-run-1-t3", JSON.createArrayNode().add(text("超时后重建完成")));
        Settings settings = settings("timeout", workspace, writeScript(root, "timeout"));
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createNewTaskSession(address, workspace);
            setMode(address, sessionId, "YOLO");
            String runId = submit(address, sessionId, "request-1", "执行超时命令");
            awaitFile(workspace.resolve("started.txt"), Duration.ofSeconds(10));
            awaitStatus(address, runId, "COMPLETED");
            // 跨过原定延迟写入时点，确认旧容器的后台子进程没有继续产生副作用。
            Thread.sleep(4_000);
            assertFalse(Files.exists(workspace.resolve("late.txt")), "超时子进程不应继续写入");
            assertEquals("after\n", Files.readString(workspace.resolve("after.txt")));
            assertEquals("OUTCOME_UNKNOWN", result(settings.databaseFile(), "call-run-1-t1-b0")
                    .orElseThrow().status());
            assertEquals("SUCCESS", result(settings.databaseFile(), "call-run-1-t2-b0")
                    .orElseThrow().status());
            String firstContainer = scalarString(settings.databaseFile(),
                    "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? "
                            + "AND network_tool_call_id IS NULL ORDER BY rowid LIMIT 1",
                    runId);
            String secondContainer = scalarString(settings.databaseFile(),
                    "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? "
                            + "AND network_tool_call_id IS NULL ORDER BY rowid DESC LIMIT 1",
                    runId);
            String firstImage = scalarString(settings.databaseFile(),
                    "SELECT image_identity FROM sandbox_registrations WHERE container_name = ?", firstContainer);
            String secondImage = scalarString(settings.databaseFile(),
                    "SELECT image_identity FROM sandbox_registrations WHERE container_name = ?", secondContainer);
            assertNotEquals(firstContainer, secondContainer);
            assertEquals(firstImage, secondImage);
            assertFalse(dockerRunning(firstContainer), "旧容器应停止");
            assertFalse(dockerRunning(secondContainer), "完成时应清理新容器");
        }
    }

    /**
     * 在草稿提交前后和正式发布中退出服务，核对恢复后模型收到的来源提醒、逐条修订和唯一的发布版本。
     *
     * @param point 本次进程退出的精确边界
     * @throws Exception 启动、崩溃、恢复或读取数据库失败
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = CrashPoint.class, names = {
            "BEFORE_CURATOR_DRAFT_COMMIT", "AFTER_CURATOR_DRAFT_COMMIT", "BEFORE_TASK_PUBLICATION_COMMIT" })
    void resumesDraftOrAcceptedSubmissionExactlyOnce(CrashPoint point) throws Exception {
        Path workspace = workspace("task");
        ObjectNode root = baseScript();
        ObjectNode requests = requests(root);
        requests.set("mr-run-1-t1", JSON.createArrayNode().add(text("第一次完成")));
        String material = "rollout:rollout-1";
        ObjectNode fact = JSON.createObjectNode().put("topic", "规则").put("scope", "shared").put("text", "保存原始依据");
        fact.putArray("evidenceSequences").add(1);
        requests.set("task-rollout-1", JSON.createArrayNode().add(toolAttempt("record", "record_task_memory",
                JSON.createObjectNode().set("items", JSON.createArrayNode().add(fact)))));
        ArrayNode turns = root.putArray("curator");
        ObjectNode edit = fact.deepCopy().put("kind", "add").put("readWhen", "核对时读");
        edit.putArray("sourceMaterials").add(material);
        ObjectNode longItem = edit.deepCopy().put("topic", "回滚").put("text", "😀".repeat(1500) + "X");
        ObjectNode missingSource = longItem.deepCopy();
        missingSource.remove("sourceMaterials");
        ObjectNode submit = JSON.createObjectNode().put("baselineVersion", 1).put("draftRevision", 2);
        submit.putArray("reviewedMaterials").add(material);
        List<ArrayNode> batches = List.of(
                JSON.createArrayNode()
                        .add(tool("read", "read_material", JSON.createObjectNode().put("materialId", material))),
                JSON.createArrayNode().add(tool("first", "edit_task_memory", missingSource))
                        .add(tool("second", "edit_task_memory", edit))
                        .add(tool("search", "search_task_memory", JSON.createObjectNode().put("query", "X$"))),
                JSON.createArrayNode().add(tool("early", "submit_task_memory", submit)),
                JSON.createArrayNode()
                        .add(tool("fix-source", "edit_task_memory", longItem.deepCopy().put("kind", "update"))),
                JSON.createArrayNode()
                        .add(tool("over-limit", "submit_task_memory", submit.deepCopy().put("draftRevision", 3))),
                JSON.createArrayNode()
                        .add(tool("fix", "edit_task_memory",
                                longItem.deepCopy().put("kind", "update").put("text", "事务全部回滚"))),
                JSON.createArrayNode()
                        .add(tool("accept", "submit_task_memory", submit.deepCopy().put("draftRevision", 4))));
        for (ArrayNode batch : batches) {
            int turn = turns.size() + 1;
            turns.addObject().put("taskId", "task-1").put("turn", turn).putArray("attempts").add(attempt(batch));
        }
        Settings settings = settings("task", workspace, writeScript(root, "task"));
        Path db = settings.databaseFile();
        boolean pending = point == CrashPoint.BEFORE_TASK_PUBLICATION_COMMIT;
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String session = createNewTaskSession(address, workspace);
            fixture.armCrash(point);
            submit(address, session, "draft-request", "保存原始依据");
            var hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals(point, hit.point());
            int revision = pending ? 4 : point == CrashPoint.AFTER_CURATOR_DRAFT_COMMIT ? 1 : 0;
            ObjectNode stopped = JSON.createObjectNode().put("point", point.name()).put("subjectId", hit.subjectId())
                    .put("pid", hit.pid()).put("exitCode", hit.exitCode())
                    .put("runId", scalarString(db, "SELECT id FROM curator_runs", null))
                    .put("draftRevision", scalarInt(db, "SELECT draft_revision FROM curator_runs", null));
            assertEquals(revision, stopped.required("draftRevision").intValue());
            String edits = "SELECT count(*) FROM agent_tool_calls c JOIN agent_tool_results r ON r.tool_call_id=c.id "
                    + "WHERE c.tool_name='edit_task_memory' AND r.status='SUCCESS'";
            stopped.put("editReceipts", scalarInt(db, edits, null)).put("publishedVersion", taskVersion(db, "task-1"))
                    .put("pendingSubmissions", scalarInt(db,
                            "SELECT count(*) FROM curator_runs WHERE publication_status='PENDING'", null));
            assertEquals(revision, stopped.required("editReceipts").intValue());
            assertEquals(pending ? 1 : 0, stopped.required("pendingSubmissions").intValue());
            assertEquals(1, stopped.required("publishedVersion").intValue());
            String output = "SELECT r.output FROM agent_tool_results r JOIN agent_tool_calls c ON r.tool_call_id=c.id WHERE c.provider_call_id=?";
            if (revision > 0) {
                stopped.put("firstEditReceipt", scalarString(db, output, "first"));
            }
            Files.writeString(db.resolveSibling("draft-crash-receipt.json"), stopped.toPrettyString());
            assertEquals("[]", scalarString(db, "SELECT memory FROM task_versions WHERE version=1", null));
            assertEquals(0, scalarInt(db, "SELECT completed FROM task_rollout_requests WHERE id=?", "rollout-1"));

            URI restarted = fixture.start(settings);
            awaitTaskVersion(restarted, "task-1", 2);
            assertEquals(4, scalarInt(db, "SELECT draft_revision FROM curator_runs", null));
            assertEquals(4, scalarInt(db, edits, null));
            assertEquals(1, scalarInt(db,
                    "SELECT count(*) FROM curator_runs WHERE published_version=2 AND publication_status='PUBLISHED'",
                    null));
            assertEquals(1, scalarInt(db,
                    "SELECT count(*) FROM curator_run_replay_entries WHERE record_kind='submission'", null));
            assertEquals(1, scalarInt(db,
                    "SELECT count(*) FROM curator_run_replay_entries WHERE record_kind='publication'", null));
            assertEquals(2,
                    scalarInt(db, "SELECT completed_version FROM task_rollout_requests WHERE id=?", "rollout-1"));
            assertEquals(2, scalarInt(db, "SELECT count(*) FROM task_versions WHERE task_id=?", "task-1"));
            JsonNode memory = JSON.readTree(scalarString(db, "SELECT memory FROM task_versions WHERE version=2", null));
            assertEquals(2, memory.size());
            assertEquals("事务全部回滚", memory.get(0).required("text").textValue());
            String warning = scalarString(db, output, "first");
            assertTrue(warning.contains("回滚 正文 1501"), warning);
            assertTrue(warning.contains("#1") && warning.contains(material) && warning.contains("sourceMaterials"),
                    warning);
            if (revision > 0) {
                assertEquals(stopped.required("firstEditReceipt").textValue(), warning);
            }
            String visible = """
                    SELECT json_extract(b.value,'$.content') FROM curator_turns t,
                      json_each(t.input_snapshot,'$.messages') m, json_each(m.value,'$.content') b
                    WHERE t.turn_no=3 AND json_extract(b.value,'$.type')='tool_result'
                      AND json_extract(b.value,'$.providerCallId')=?
                    """;
            assertEquals(warning, scalarString(db, visible, "first"));
            assertEquals("草稿已保存，draftRevision=2，shared / 规则 — 核对时读", scalarString(db, visible, "second"));
            assertTrue(scalarString(db, output, "early").contains("sourceMaterials=[]"));
            assertTrue(scalarString(db, output, "over-limit").contains("回滚 正文 1501"));
            assertTrue(scalarString(db, output, "search").contains("- [回滚] 核对时读"));
            assertEquals(7, scalarInt(db, "SELECT count(*) FROM model_attempts WHERE purpose='CURATOR'", null));
        }
    }

    /**
     * Verifier 工具已有启动记录、结果未提交时退出；重启复用原验收、副本和额度继续。
     *
     * @throws Exception 启动、崩溃或恢复失败
     */
    @Test
    void verifierToolBreakpointResumesSameCopyAndQuota() throws Exception {
        Path workspace = workspace("verifier");
        ObjectNode root = baseScript();
        ObjectNode requests = requests(root);

        requests.set("mr-run-1-t1", JSON.createArrayNode()
                .add(writeAttempt("provider-app", "app.txt", "ok\n")));
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(text("app.txt 已完成")));
        requests.set("vr-verification-reply-run-1-t2-t1", JSON.createArrayNode()
                .add(toolAttempt("provider-verifier-read", "read_file",
                        JSON.createObjectNode().put("path", "app.txt"))));
        requests.set("vr-verification-reply-run-1-t2-t2", JSON.createArrayNode()
                .add(shellAttempt("provider-verifier-build", "echo verified > VERIFY_ARTIFACT.txt", null)));
        requests.set("vr-verification-reply-run-1-t2-t3", JSON.createArrayNode()
                .add(shellAttempt("provider-verifier-hold", "echo hold", null)));
        requests.set("vr-verification-reply-run-1-t2-t4", JSON.createArrayNode()
                .add(reportAttempt()));
        addTaskMaintenance(requests, root);
        Settings settings = settings("verifier", workspace, writeScript(root, "verifier"),
                List.of("echo verified > VERIFY_ARTIFACT.txt"));
        String verificationId;
        String copyPath;
        try (ProcessFirstReleaseFixture fixture = new ProcessFirstReleaseFixture()) {
            URI address = fixture.start(settings);
            String sessionId = createNewTaskSession(address, workspace);
            fixture.armCrash(CrashPoint.AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT);
            String runId = submit(address, sessionId, "request-1", "/goal app.txt 包含 ok 和换行");
            FirstReleaseFixture.CrashHit hit = fixture.awaitCrash(Duration.ofSeconds(90));
            assertEquals(CrashPoint.AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT, hit.point());
            verificationId = scalarString(settings.databaseFile(),
                    "SELECT id FROM verifier_runs WHERE executor_run_id = ?", runId);
            copyPath = scalarString(settings.databaseFile(),
                    "SELECT copy_path FROM verifier_runs WHERE id = ?", verificationId);
            assertTrue(Files.isDirectory(Path.of(copyPath)));
            String callId = scalarString(settings.databaseFile(),
                    "SELECT tool_call_id FROM agent_tool_attempts WHERE tool_call_id LIKE 'vcall-%' LIMIT 1", null);
            assertEquals(1, attempts(settings.databaseFile(), callId));
            assertFalse(result(settings.databaseFile(), callId).isPresent());
            String oldContainer = scalarString(settings.databaseFile(),
                    "SELECT container_name FROM sandbox_registrations WHERE verifier_run_id = ? "
                            + "AND network_tool_call_id IS NULL ORDER BY rowid LIMIT 1",
                    verificationId);
            assertTrue(dockerRunning(oldContainer));
            int quota = scalarInt(settings.databaseFile(),
                    "SELECT reply_limit FROM verifier_runs WHERE id = ?", verificationId);

            URI restarted = fixture.start(settings);
            Path copy = Path.of(copyPath);
            awaitFile(copy.resolve("VERIFY_ARTIFACT.txt"), Duration.ofSeconds(60));
            assertFalse(Files.exists(workspace.resolve("VERIFY_ARTIFACT.txt")),
                    "验收产物应只出现在副本");
            JsonNode approval = awaitApproval(restarted, runId);
            assertEquals("vcall-verification-reply-run-1-t2-t3-b0", approval.get("toolCallId").asText());
            assertEquals(quota, scalarInt(settings.databaseFile(),
                    "SELECT reply_limit FROM verifier_runs WHERE id = ?", verificationId));
            assertFalse(dockerRunning(oldContainer), "重启后旧 Verifier 容器应停止");
            send(restarted, "POST", "/tool-calls/" + approval.get("toolCallId").asText() + "/decision",
                    "{\"decision\":\"APPROVED\"}", 200);
            awaitStatus(restarted, runId, "COMPLETED");
            assertEquals(verificationId, scalarString(settings.databaseFile(),
                    "SELECT id FROM verifier_runs WHERE executor_run_id = ?", runId));
            assertEquals(copyPath, scalarString(settings.databaseFile(),
                    "SELECT copy_path FROM verifier_runs WHERE id = ?", verificationId));
            assertEquals(2, attempts(settings.databaseFile(), callId));
            assertEquals("SUCCESS", result(settings.databaseFile(), callId).orElseThrow().status());
            JsonNode reports = json(send(restarted, "GET", "/runs/" + runId + "/verification-reports",
                    null, 200));
            assertEquals(1, reports.size());
            assertTrue(reports.get(0).get("report").get("passed").asBoolean());
        }
    }

    /**
     * 等待文件出现。
     *
     * @param file 目标文件
     * @param timeout 等待上限
     * @throws Exception 等待失败
     */
    private static void awaitFile(Path file, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(file)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待文件超时: " + file);
    }

    /**
     * 轮询待审批项。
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
     * 创建测试 Workspace。
     *
     * @param name 目录名
     * @return 实际路径
     * @throws Exception 创建失败
     */
    private Path workspace(String name) throws Exception {
        return Files.createDirectories(folder.resolve(name)).toRealPath();
    }

    /**
     * 构造服务设置。
     *
     * @param name 状态目录名
     * @param workspace Workspace
     * @param script 脚本
     * @return 设置
     */
    private Settings settings(String name, Path workspace, Path script) {
        return settings(name, workspace, script, List.of());
    }

    /**
     * 构造带 Workspace 预授权命令的服务设置。
     *
     * @param name 状态目录名
     * @param workspace Workspace
     * @param script 脚本
     * @param preapproved 预授权命令
     * @return 设置
     */
    private Settings settings(String name, Path workspace, Path script, List<String> preapproved) {
        return new Settings(folder.resolve("state-" + name), 0, new ScriptedModel(script),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), preapproved)));
    }

    /**
     * 写出脚本。
     *
     * @param root 脚本根对象
     * @param name 文件名
     * @return 脚本路径
     * @throws Exception 写入失败
     */
    private Path writeScript(ObjectNode root, String name) throws Exception {
        Path script = folder.resolve(name + "-script.json");
        Files.writeString(script, root.toPrettyString(), StandardCharsets.UTF_8);
        return script;
    }

    /**
     * 创建带新 Task 的 Session。
     *
     * @param address 服务地址
     * @param workspace Workspace
     * @return Session ID
     * @throws Exception 请求失败
     */
    private static String createNewTaskSession(URI address, Path workspace) throws Exception {
        JsonNode created = json(send(address, "POST", "/sessions",
                "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                        + ",\"newTask\":{\"goal\":\"故障基线\",\"constraints\":[]}}",
                201));
        return created.get("sessionId").asText();
    }

    /**
     * 创建绑定已有 Task 的 Session。
     *
     * @param address 服务地址
     * @param workspace Workspace
     * @param taskId Task ID
     * @return Session ID
     * @throws Exception 请求失败
     */
    private static String createExistingTaskSession(URI address, Path workspace, String taskId) throws Exception {
        JsonNode created = json(send(address, "POST", "/sessions",
                "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                        + ",\"existingTaskId\":" + JSON.writeValueAsString(taskId) + "}",
                201));
        return created.get("sessionId").asText();
    }

    /**
     * 提交用户消息。
     *
     * @param address 服务地址
     * @param sessionId Session ID
     * @param requestId 请求 ID
     * @param body 正文
     * @return run ID
     * @throws Exception 请求失败
     */
    private static String submit(URI address, String sessionId, String requestId, String body) throws Exception {
        JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                "{\"requestId\":" + JSON.writeValueAsString(requestId) + ",\"body\":"
                        + JSON.writeValueAsString(body) + "}",
                202));
        return accepted.get("runId").asText();
    }

    /**
     * 切换 Session 模式。
     *
     * @param address 服务地址
     * @param sessionId Session ID
     * @param mode 模式
     * @throws Exception 请求失败
     */
    private static void setMode(URI address, String sessionId, String mode) throws Exception {
        send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"" + mode + "\"}", 200);
    }

    /**
     * 轮询 run 状态。
     *
     * @param address 服务地址
     * @param runId run ID
     * @throws Exception 请求或等待失败
     */
    private static void awaitStatus(URI address, String runId, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            if (expected.equals(run.get("status").asText())) {
                return;
            }
            if ("ABORTED".equals(run.get("status").asText()) && !expected.equals("ABORTED")) {
                throw new AssertionError("run 中止: " + run.get("reason"));
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 状态超时: " + runId);
    }

    /**
     * 轮询 Task 版本。
     *
     * @param address 服务地址
     * @param taskId Task ID
     * @param minimum 最小版本
     * @throws Exception 请求或等待失败
     */
    private static void awaitTaskVersion(URI address, String taskId, long minimum) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode task = json(send(address, "GET", "/tasks/" + taskId, null, 200));
            if (task.get("version").asLong() >= minimum) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 Task 版本超时");
    }

    /**
     * 发送请求但不校验状态码。
     *
     * @param address 服务地址
     * @param method 方法
     * @param path 路径
     * @param body 正文
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> rawSend(URI address, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path))
                .timeout(Duration.ofSeconds(30));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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
            builder.method(method, HttpRequest.BodyPublishers.noBody());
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
     * 等待调用出现启动记录。
     *
     * @param database SQLite 文件
     * @param callId 调用 ID
     * @throws Exception 查询或等待失败
     */
    private static void awaitAttempt(Path database, String callId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (attempts(database, callId) > 0) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待工具启动记录超时");
    }

    /**
     * 查询整数标量。
     *
     * @param database SQLite 文件
     * @param sql SQL
     * @param parameter 可选参数
     * @return 整数
     * @throws Exception 查询失败
     */
    private static int scalarInt(Path database, String sql, String parameter) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(sql)) {
            if (parameter != null) {
                query.setString(1, parameter);
            }
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 查询字符串标量。
     *
     * @param database SQLite 文件
     * @param sql SQL
     * @param parameter 可选参数
     * @return 字符串
     * @throws Exception 查询失败
     */
    private static String scalarString(Path database, String sql, String parameter) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(sql)) {
            if (parameter != null) {
                query.setString(1, parameter);
            }
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next(), "缺少查询结果");
                return rows.getString(1);
            }
        }
    }

    /**
     * 查询 run 状态。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 状态
     * @throws Exception 查询失败
     */
    private static String runStatus(Path database, String runId) throws Exception {
        return scalarString(database, "SELECT status FROM executor_runs WHERE id = ?", runId);
    }

    /**
     * 查询 run 原因。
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
     * 查询中止意图。
     *
     * @param database SQLite 文件
     * @param runId run ID
     * @return 中止意图
     * @throws Exception 查询失败
     */
    private static Optional<String> abortIntent(Path database, String runId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection
                        .prepareStatement("SELECT abort_intent FROM executor_runs WHERE id = ?")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return Optional.ofNullable(rows.getString(1));
            }
        }
    }

    /**
     * 查询启动记录数。
     *
     * @param database SQLite 文件
     * @param callId 调用 ID
     * @return 启动记录数
     * @throws Exception 查询失败
     */
    private static int attempts(Path database, String callId) throws Exception {
        return scalarInt(database, "SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?", callId);
    }

    /**
     * 查询最终结果。
     *
     * @param database SQLite 文件
     * @param callId 调用 ID
     * @return 结果
     * @throws Exception 查询失败
     */
    private static Optional<ResultRow> result(Path database, String callId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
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
        return scalarString(database,
                "SELECT container_name FROM sandbox_registrations WHERE executor_run_id = ? "
                        + "AND network_tool_call_id IS NULL ORDER BY rowid LIMIT 1",
                runId);
    }

    /**
     * 查询 Task 当前版本。
     *
     * @param database SQLite 文件
     * @param taskId Task ID
     * @return 版本
     * @throws Exception 查询失败
     */
    private static long taskVersion(Path database, String taskId) throws Exception {
        return scalarInt(database, "SELECT current_version FROM tasks WHERE id = ?", taskId);
    }

    /**
     * 检查 Docker 容器运行状态。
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
     * 构造脚本根。
     *
     * @return 根对象
     */
    private static ObjectNode baseScript() {
        ObjectNode root = JSON.createObjectNode();
        root.putObject("requests");
        return root;
    }

    /**
     * 读取脚本请求对象。
     *
     * @param root 根对象
     * @return 请求对象
     */
    private static ObjectNode requests(ObjectNode root) {
        return (ObjectNode) root.get("requests");
    }

    /**
     * 构造成功回复尝试。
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
     * 构造结构化写入尝试。
     *
     * @param providerId 供应商 ID
     * @param path 路径
     * @param content 内容
     * @return 尝试
     */
    private static ObjectNode writeAttempt(String providerId, String path, String content) {
        ObjectNode arguments = JSON.createObjectNode().put("path", path).put("content", content);
        return attempt(JSON.createArrayNode().add(tool(providerId, "write_file", arguments)));
    }

    /**
     * 构造 Shell 尝试。
     *
     * @param providerId 供应商 ID
     * @param command 命令
     * @param timeoutSeconds 显式限时，空值表示省略
     * @return 尝试
     */
    private static ObjectNode shellAttempt(String providerId, String command, Integer timeoutSeconds) {
        ObjectNode arguments = JSON.createObjectNode().put("command", command);
        if (timeoutSeconds != null) {
            arguments.put("timeoutSeconds", timeoutSeconds);
        }
        return attempt(JSON.createArrayNode().add(tool(providerId, "shell", arguments)));
    }

    /**
     * 构造工具调用尝试。
     *
     * @param providerId 供应商 ID
     * @param name 工具名
     * @param arguments 参数
     * @return 尝试
     */
    private static ObjectNode toolAttempt(String providerId, String name, ObjectNode arguments) {
        return attempt(JSON.createArrayNode().add(tool(providerId, name, arguments)));
    }

    /**
     * 构造 Verifier 报告尝试。
     *
     * @return 尝试
     */
    private static ObjectNode reportAttempt() {
        ObjectNode arguments = JSON.createObjectNode().put("passed", true).put("summary", "验收通过");
        arguments.putArray("evidence").add("read_file 成功");
        return attempt(JSON.createArrayNode().add(tool("provider-report",
                "submit_verification_report", arguments)));
    }

    /**
     * 构造工具调用块。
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
     * 添加空 Task 摘要和 Curator 覆盖提交。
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
        submitArguments.put("draftRevision", 0);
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
