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
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.Scope;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 通过正式服务和真实 Docker Worker 验收最小文件写入链路。
 * 测试覆盖 JSON 配置读取、HTTP 创建 Session/Task、创建与条件覆盖文件、工具回执和 run 终态。
 */
class LocalServiceAcceptanceTest {

    /** 验收使用的执行镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** 解析 HTTP 响应使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 在 JUnit 回收临时数据库前释放已经停放的容器。
     * @throws Exception 按登记清理 Docker 资源失败
     */
    @org.junit.jupiter.api.AfterEach
    void cleanupRetainedEnvironments() throws Exception {
        com.jadecode.acceptance.RegisteredResourceCleanup.cleanIfPresent(folder.resolve("state/jadecodeii.db"));
        com.jadecode.acceptance.RegisteredResourceCleanup
                .cleanIfPresent(folder.resolve("verification-state/jadecodeii.db"));
    }

    /**
     * 确认本机 Docker 和验收镜像可用。
     *
     * @throws Exception Docker 检查失败
     */
    @BeforeAll
    static void requireDockerImage() throws Exception {
        Process check = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(check.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, check.exitValue(), "缺少执行镜像 " + IMAGE + "，先运行 scripts/build-sandbox-image.sh");
    }

    /**
     * 通过 HTTP 驱动 Executor 创建、读取和按旧内容覆盖文件，并检查运行终态与历史。
     *
     * @throws Exception 启动、HTTP 请求或轮询失败
     */
    @Test
    void writesAndOverwritesFileThroughFormalService() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path scriptFile = folder.resolve("script.json");
        Files.writeString(scriptFile, script().toPrettyString(), StandardCharsets.UTF_8);
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(scriptFile),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        Path configFile = folder.resolve("service.json");
        LocalServiceConfig.write(configFile, settings);
        Settings loaded = LocalServiceConfig.load(configFile);
        assertEquals(settings.stateDirectory(), loaded.stateDirectory());
        assertEquals(settings.workspaces(), loaded.workspaces());

        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(loaded);
            HttpClient client = HTTP;
            JsonNode created = json(send(client, address, "POST", "/sessions",
                    """
                            {"workspace":%s,"newTask":{"goal":"验证文件写入","constraints":[]}}
                            """.formatted(JSON.writeValueAsString(workspace.toString())), 201));
            String sessionId = created.get("sessionId").asText();
            assertEquals("task-1", created.get("taskId").asText());

            JsonNode accepted = json(send(client, address, "POST", "/sessions/" + sessionId + "/messages",
                    """
                            {"requestId":"request-1","body":"创建 notes.txt 并写入 hello，然后整文件覆盖为 world。"}
                            """, 202));
            String runId = accepted.get("runId").asText();
            awaitCompleted(client, address, runId);
            assertEquals("world\n", Files.readString(workspace.resolve("notes.txt")));

            JsonNode history = json(send(client, address, "GET", "/sessions/" + sessionId + "/history", null, 200));
            assertTrue(history.get("turns").size() >= 3, "应保存三次 Executor 模型请求");
            int successfulWrites = 0;
            for (JsonNode turn : history.get("turns")) {
                for (JsonNode result : turn.get("results")) {
                    if (result.get("result").get("status").asText().equals("SUCCESS")
                            && result.get("result").get("output").asText().contains("notes.txt")) {
                        successfulWrites++;
                    }
                }
            }
            assertEquals(2, successfulWrites, "两次写入都应有成功 Worker 回执");
            assertTrue(json(send(client, address, "GET", "/runs/" + runId + "/verification-reports", null, 200))
                    .isEmpty());
            JsonNode run = json(send(client, address, "GET", "/runs/" + runId, null, 200));
            assertEquals("COMPLETED", run.get("status").asText());
        }
    }

    /**
     * 以同一组固定回复核对普通消息直接完成及显式目标进入独立验收，并检查 Task 发布和实际模型计额。
     *
     * @param explicitGoal 是否在用户消息前加上目标命令
     * @throws Exception 启动、HTTP、轮询或审计数据库查询失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void verifiesOnlyExplicitGoalsAndPublishesTaskCoverage(boolean explicitGoal) throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path scriptFile = folder.resolve("verification-script.json");
        Files.writeString(scriptFile, verificationScript().toPrettyString(), StandardCharsets.UTF_8);
        Path configFile = Files.writeString(folder.resolve("service.json"), """
                {
                  "stateDirectory": "verification-state",
                  "model": {"type": "scripted", "scriptFile": "verification-script.json"},
                  "execution": {
                    "executorReplyLimit": 8,
                    "verifierReplyLimit": 8,
                    "inputWindowTokens": 4000,
                    "maxOutputTokens": {"executor": 6144, "verifier": 4096}
                  },
                  "taskMaintenance": {
                    "extractionInputWindowTokens": 30000,
                    "extractionToolResultExcerptChars": 12000,
                    "extractionExistingTopicBudgetTokens": 5000,
                    "extractionMaxSummaryItems": 20,
                    "curationInputWindowTokens": 10000,
                    "curationTurnLimit": 2,
                    "curationToolCallLimit": 2,
                    "curationReadChars": 24000,
                    "curationMaxEdits": 1
                  }
                }
                """, StandardCharsets.UTF_8);
        Settings settings = LocalServiceConfig.load(configFile);
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode session = json(send(HTTP, address, "POST", "/sessions",
                    """
                            {"workspace":%s,"newTask":{"goal":"验收文件","constraints":[]}}
                            """.formatted(JSON.writeValueAsString(workspace.toString())), 201));
            String sessionId = session.get("sessionId").asText();
            String message = (explicitGoal ? "/goal " : "") + "创建 app.txt，文件内容为 ok 加换行。";
            JsonNode accepted = json(send(HTTP, address, "POST", "/sessions/" + sessionId + "/messages",
                    JSON.createObjectNode().put("requestId", "request-1").put("body", message).toString(), 202));
            String runId = accepted.get("runId").asText();
            awaitCompleted(HTTP, address, runId);
            JsonNode reports = json(send(HTTP, address, "GET", "/runs/" + runId + "/verification-reports",
                    null, 200));
            assertEquals(explicitGoal ? 1 : 0, reports.size());
            assertEquals("ok\n", Files.readString(workspace.resolve("app.txt")));
            JsonNode task = awaitTaskVersion(address, 2);
            assertTrue(task.get("coveredHistory").size() > 0);
            JsonNode history = json(send(HTTP, address, "GET", "/sessions/" + sessionId + "/snapshot",
                    null, 200)).path("history");
            JsonNode wait = history.path("taskWaits").get(0);
            assertEquals(runId, wait.path("runId").asText());
            assertEquals(1, wait.path("turnNumber").asInt());
            assertEquals("SKIPPED", wait.path("outcome").asText());
            assertEquals(0, wait.path("waitedMs").asLong());
            if (explicitGoal) {
                assertTrue(reports.get(0).get("report").get("passed").asBoolean());
                assertTrue(reports.get(0).get("report").get("summary").asText().contains("app.txt"));
                JsonNode submission = history.path("verificationRequests").get(0);
                JsonNode result = history.path("verificationResults").get(0);
                assertEquals(runId, submission.path("runId").asText());
                assertEquals(reports.get(0).path("report").path("verificationId").asText(),
                        submission.path("verificationId").asText());
                assertEquals(submission.path("verificationId").asText(), result.path("verificationId").asText());
                assertTrue(result.path("passed").asBoolean());
                assertFalse(result.path("superseded").asBoolean());
                assertEquals("reply-run-1-t2", submission.path("executorFinalReplyId").asText());
                assertEquals(accepted.path("messageId").asText(), submission.path("goalMessageId").asText());
            } else {
                assertTrue(history.path("verificationRequests").isEmpty());
                assertTrue(history.path("verificationResults").isEmpty());
            }
        }
        try (SqliteDatabase database = SqliteDatabase.open(settings.databaseFile())) {
            assertEquals(8, database.executionStore().findRun("run-1").orElseThrow().executorReplyLimit());
            assertEquals(6144, database.executionStore().readTurnProgress("mr-run-1-t1")
                    .orElseThrow().request().input().options().maxOutputTokens());
            if (explicitGoal) {
                assertEquals(8, database.verificationStore().findByReply("reply-run-1-t2")
                        .orElseThrow().replyLimit());
                assertEquals(4096, database.executionStore().readTurnProgress("vr-verification-reply-run-1-t2-t1")
                        .orElseThrow().request().input().options().maxOutputTokens());
            }
        }
        assertModelAttempts(settings.databaseFile(), explicitGoal);
    }

    /**
     * 逐条检查固定回复的登记、实际用途、业务关联、使用状态和尝试序号。
     *
     * @param databaseFile 本场验收使用的 SQLite 文件
     * @param explicitGoal 本场是否发送显式目标
     * @throws Exception 无法读取模型尝试记录
     */
    private static void assertModelAttempts(Path databaseFile, boolean explicitGoal) throws Exception {
        Map<String, String> expected = new HashMap<>(Map.of(
                "mr-run-1-t1", "EXECUTOR",
                "mr-run-1-t2", "EXECUTOR",
                "task-rollout-1", "ROLLOUT",
                "curation-t1", "CURATOR",
                "curation-t2", "CURATOR"));
        if (explicitGoal) {
            expected.put("vr-verification-reply-run-1-t2-t1", "VERIFIER");
            expected.put("vr-verification-reply-run-1-t2-t2", "VERIFIER");
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                var query = connection.prepareStatement("""
                        SELECT a.request_id, a.purpose, a.attempt_no, u.status, a.rollout_request_id,
                               coalesce(a.executor_turn_id, a.verifier_turn_id, a.curator_turn_id) AS turn_id,
                               c.turn_no AS curator_turn
                        FROM model_attempts a
                        LEFT JOIN model_attempt_usage u USING(attempt_id)
                        LEFT JOIN curator_turns c ON c.id = a.curator_turn_id
                        """);
                var rows = query.executeQuery()) {
            while (rows.next()) {
                String request = rows.getString("request_id");
                String purpose = rows.getString("purpose");
                assertEquals(1, rows.getInt("attempt_no"), request);
                assertEquals("OK", rows.getString("status"), request);
                String auditKey;
                if (purpose.equals("ROLLOUT")) {
                    // 提炼尝试使用独立的逻辑请求 ID，原材料由 rollout 外键定位。
                    assertTrue(request.startsWith("aux-"), request);
                    auditKey = "task-" + rows.getString("rollout_request_id");
                } else {
                    assertEquals(request, rows.getString("turn_id"));
                    auditKey = purpose.equals("CURATOR") ? "curation-t" + rows.getInt("curator_turn") : request;
                }
                assertEquals(expected.remove(auditKey), purpose, request);
            }
        }
        assertTrue(expected.isEmpty(), expected.toString());
    }

    /**
     * 从只有已登记 rollout 的数据库启动服务，核对自动发布的覆盖区间和实际提炼次数。
     *
     * @param summarySaved 关库前是否已经保存同一请求的提炼摘要
     * @throws Exception 服务启动、状态查询或数据库审计失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void startupPublishesIdleTaskRollout(boolean summarySaved) throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Path scriptFile = Files.writeString(folder.resolve("script.json"), script().toPrettyString());
        Settings settings = new Settings(folder.resolve("state"), 0, new ScriptedModel(scriptFile),
                ExecutionSettings.defaults(), TaskMaintenanceConfig.defaults(), IMAGE, Map.of());
        HistoryRange range;
        try (SqliteDatabase database = SqliteDatabase.open(settings.databaseFile())) {
            var session = TaskSessions.create(database, workspace);
            var executions = database.executionStore();
            var receipt = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1", "保留回滚约束", 8);
            executions.recordAbortIntent(receipt.runId(), "结束本次执行");
            executions.commitAbortedRun(receipt.runId());
            assertTrue(executions.listRecoverableRuns().isEmpty());
            var tasks = database.taskStore();
            range = new HistoryRange(session.id(), 0, tasks.readRolloutState(session.id()).latestEvidenceSequence());
            var request = tasks.registerRolloutGroups(session.id(), List.of(range), 1, 200).getFirst();
            if (summarySaved) {
                tasks.saveRolloutSummary(request.id(), List.of(new MemoryFact("回滚约束", Scope.shared(), "保留回滚约束",
                        List.of(range.throughEvidenceSequence()))));
            }
            assertTrue(tasks.readUnfinishedCuration(session.taskId()).isEmpty());
        }
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            assertEquals(2, awaitTaskVersion(address, 2).get("version").asInt());
        }
        try (SqliteDatabase database = SqliteDatabase.open(settings.databaseFile())) {
            var tasks = database.taskStore();
            assertEquals(List.of(range), tasks.findLatest("task-1").orElseThrow().coveredHistory());
            assertTrue(tasks.readPendingMaintenance("task-1").requests().isEmpty());
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile());
                var query = connection.prepareStatement("SELECT COUNT(*) FROM model_attempts WHERE purpose='ROLLOUT'");
                var rows = query.executeQuery()) {
            assertTrue(rows.next());
            assertEquals(summarySaved ? 0 : 1, rows.getInt(1));
        }
    }

    /**
     * 通过服务 JSON 调整两项预留比例，核对 Executor 发生输入超限时报告的实际窗口。
     *
     * @throws Exception 启动、HTTP 请求或轮询失败
     */
    @Test
    void configuredReserveAndMarginChangeTheExecutorWindow() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Files.writeString(folder.resolve("script.json"), script().toPrettyString(), StandardCharsets.UTF_8);
        Path config = Files.writeString(folder.resolve("service.json"), """
                {
                  "stateDirectory": "state",
                  "model": {"type": "scripted", "scriptFile": "script.json"},
                  "execution": {"outputReservePercent": 97, "estimationMarginPercent": 2},
                  "taskMaintenance": {"contextWaitSeconds": 0}
                }
                """, StandardCharsets.UTF_8);
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(LocalServiceConfig.load(config));
            JsonNode session = json(send(HTTP, address, "POST", "/sessions", """
                    {"workspace":%s,"newTask":{"goal":"验证输入预算","constraints":[]}}
                    """.formatted(JSON.writeValueAsString(workspace.toString())), 201));
            ObjectNode message = JSON.createObjectNode().put("requestId", "long-input").put("body", "数".repeat(44_000));
            JsonNode accepted = json(send(HTTP, address, "POST", "/sessions/" + session.get("sessionId").asText()
                    + "/messages", message.toString(), 202));
            JsonNode run = awaitTerminal(HTTP, address, accepted.get("runId").asText());
            assertEquals("ABORTED", run.path("status").asText());
            assertTrue(run.path("reason").asText().contains("窗口 10485 tokens"), run.toString());
        }
    }

    /**
     * 构造成功回复。
     *
     * @param blocks 有序内容块
     * @return 回复对象
     */
    private static ObjectNode reply(ArrayNode blocks) {
        ObjectNode reply = JSON.createObjectNode();
        reply.set("content", blocks);
        reply.put("inputTokens", 12);
        reply.put("stopReason", "end_turn");
        return reply;
    }

    /**
     * 构造一次成功尝试。
     *
     * @param blocks 内容块
     * @return 尝试对象
     */
    private static ObjectNode attempt(ArrayNode blocks) {
        ObjectNode attempt = JSON.createObjectNode();
        attempt.set("reply", reply(blocks));
        return attempt;
    }

    /**
     * 构造文本块。
     *
     * @param text 正文
     * @return 文本块
     */
    private static ObjectNode text(String text) {
        return JSON.createObjectNode().put("type", "text").put("text", text);
    }

    /**
     * 构造工具调用块。
     *
     * @param providerCallId 供应商调用 ID
     * @param name 工具名
     * @param arguments 参数
     * @return 工具调用块
     */
    private static ObjectNode tool(String providerCallId, String name, ObjectNode arguments) {
        ObjectNode block = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", providerCallId).put("name", name);
        block.set("arguments", arguments);
        return block;
    }

    /**
     * 构造一次写文件调用尝试。
     *
     * @param providerCallId 供应商调用 ID
     * @param path 文件路径
     * @param content 新内容
     * @return 尝试对象
     */
    private static ObjectNode writeAttempt(String providerCallId, String path, String content) {
        ObjectNode arguments = JSON.createObjectNode().put("path", path).put("content", content);
        ArrayNode blocks = JSON.createArrayNode();
        blocks.add(tool(providerCallId, "write_file", arguments));
        return attempt(blocks);
    }

    /**
     * 构造提交验收、Verifier 报告和 Task 覆盖发布脚本。
     *
     * @return 脚本根对象
     */
    private static ObjectNode verificationScript() {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");

        requests.set("mr-run-1-t1", JSON.createArrayNode()
                .add(writeAttempt("provider-create", "app.txt", "ok\n")));
        ArrayNode completed = JSON.createArrayNode();
        completed.addObject().put("type", "text").put("text", "app.txt 已创建");
        requests.set("mr-run-1-t2", JSON.createArrayNode().add(attempt(completed)));
        ArrayNode verifierRead = JSON.createArrayNode();
        verifierRead.add(tool("provider-verifier-read", "read_file",
                JSON.createObjectNode().put("path", "app.txt")));
        requests.set("vr-verification-reply-run-1-t2-t1", JSON.createArrayNode()
                .add(attempt(verifierRead)));
        ArrayNode verifierReport = JSON.createArrayNode();
        ObjectNode report = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", "provider-verifier-report").put("name", "submit_verification_report");
        ObjectNode reportArguments = JSON.createObjectNode().put("passed", true)
                .put("summary", "app.txt 已读取且内容正确");
        reportArguments.putArray("evidence").add("read_file 返回 ok");
        report.set("arguments", reportArguments);
        verifierReport.add(report);
        requests.set("vr-verification-reply-run-1-t2-t2", JSON.createArrayNode()
                .add(attempt(verifierReport)));
        addTaskMaintenance(requests, root);
        return root;
    }

    /**
     * 添加长 Task 摘要和 Curator 提交。材料读入后需要超过执行输入上限的整理窗口。
     *
     * @param requests 普通请求对象
     * @param root 脚本根对象
     */
    private static void addTaskMaintenance(ObjectNode requests, ObjectNode root) {
        ArrayNode extraction = JSON.createArrayNode();
        ObjectNode record = JSON.createObjectNode().put("type", "toolCall").put("providerCallId", "provider-task")
                .put("name", "record_task_memory");
        ObjectNode extractionArguments = JSON.createObjectNode();
        ObjectNode material = extractionArguments.putArray("items").addObject()
                .put("topic", "长验收材料").put("scope", "shared").put("text", "验收材料".repeat(5000));
        material.putArray("evidenceSequences").add(1);
        record.set("arguments", extractionArguments);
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
                .put("providerCallId", "provider-submit-memory").put("name", "submit_task_memory");
        ObjectNode submitArguments = JSON.createObjectNode().put("baselineVersion", 1);
        submitArguments.putArray("reviewedMaterials").add("rollout:rollout-1");
        submitArguments.put("draftRevision", 0);
        submitCall.set("arguments", submitArguments);
        submitContent.add(submitCall);
        submit.set("attempts", JSON.createArrayNode().add(attempt(submitContent)));
    }

    /**
     * 轮询 Task 最新版本。
     *
     * @param address 服务地址
     * @param minimum 最小版本
     * @return Task 快照
     * @throws Exception 请求或等待失败
     */
    private static JsonNode awaitTaskVersion(URI address, long minimum) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode task = json(send(HTTP, address, "GET", "/tasks/task-1", null, 200));
            if (task.get("version").asLong() >= minimum) {
                return task;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 Task 版本超时");
    }

    /**
     * 构造固定脚本。
     *
     * @return 脚本根对象
     */
    private static ObjectNode script() {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode requests = root.putObject("requests");
        requests.set("mr-run-1-t1", JSON.createArrayNode()
                .add(writeAttempt("provider-create", "notes.txt", "hello\n")));
        requests.set("mr-run-1-t2", JSON.createArrayNode()
                .add(writeAttempt("provider-overwrite", "notes.txt", "world\n")));
        ArrayNode finalBlocks = JSON.createArrayNode().add(text("文件已创建并覆盖。"));
        requests.set("mr-run-1-t3", JSON.createArrayNode().add(attempt(finalBlocks)));
        ArrayNode extractionBlocks = JSON.createArrayNode();
        ObjectNode extraction = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", "provider-task").put("name", "record_task_memory");
        extraction.set("arguments", JSON.createObjectNode().set("items", JSON.createArrayNode()));
        extractionBlocks.add(extraction);
        requests.set("task-rollout-1", JSON.createArrayNode().add(attempt(extractionBlocks)));
        ArrayNode curator = root.putArray("curator");
        ObjectNode read = curator.addObject().put("taskId", "task-1").put("turn", 1);
        ArrayNode readBlocks = JSON.createArrayNode();
        ObjectNode readCall = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", "provider-read-material").put("name", "read_material");
        readCall.set("arguments", JSON.createObjectNode().put("materialId", "rollout:rollout-1"));
        readBlocks.add(readCall);
        read.set("attempts", JSON.createArrayNode().add(attempt(readBlocks)));
        ObjectNode submit = curator.addObject().put("taskId", "task-1").put("turn", 2);
        ArrayNode submitBlocks = JSON.createArrayNode();
        ObjectNode submitCall = JSON.createObjectNode().put("type", "toolCall")
                .put("providerCallId", "provider-submit-memory").put("name", "submit_task_memory");
        ObjectNode submitArguments = JSON.createObjectNode().put("baselineVersion", 1);
        submitArguments.putArray("reviewedMaterials").add("rollout:rollout-1");
        submitArguments.put("draftRevision", 0);
        submitCall.set("arguments", submitArguments);
        submitBlocks.add(submitCall);
        submit.set("attempts", JSON.createArrayNode().add(attempt(submitBlocks)));
        return root;
    }

    /**
     * 发送 HTTP 请求并要求状态码。
     *
     * @param client HTTP 客户端
     * @param address 服务地址
     * @param method 方法
     * @param path 路径
     * @param body 请求正文，读取时为空
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> send(HttpClient client, URI address, String method, String path, String body,
            int expectedStatus) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path))
                .timeout(Duration.ofSeconds(30));
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, response.statusCode(), response.body());
        return response;
    }

    /**
     * 解析响应 JSON。
     *
     * @param response HTTP 响应
     * @return JSON 节点
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    /**
     * 轮询 run 并验证其进入完成终态。
     *
     * @param client HTTP 客户端
     * @param address 服务地址
     * @param runId run ID
     * @throws Exception 请求或等待失败
     */
    private static void awaitCompleted(HttpClient client, URI address, String runId) throws Exception {
        JsonNode run = awaitTerminal(client, address, runId);
        assertEquals("COMPLETED", run.path("status").asText(), run.toString());
    }

    /**
     * 轮询直至 run 进入完成或中止终态。
     *
     * @param client HTTP 客户端
     * @param address 服务地址
     * @param runId run ID
     * @return 终态 run 的 HTTP 响应体
     * @throws Exception 请求或等待失败
     */
    private static JsonNode awaitTerminal(HttpClient client, URI address, String runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(client, address, "GET", "/runs/" + runId, null, 200));
            String status = run.get("status").asText();
            if (status.equals("COMPLETED") || status.equals("ABORTED")) {
                return run;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待 run 完成超时: " + runId);
    }
}
