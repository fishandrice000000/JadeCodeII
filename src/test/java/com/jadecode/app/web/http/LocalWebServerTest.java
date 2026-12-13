package com.jadecode.app.web.http;

import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.app.web.SessionApi;
import com.jadecode.app.web.SessionApi.DecisionResult;
import com.jadecode.app.web.SessionApi.PendingApproval;
import com.jadecode.app.web.SessionApi.SessionDetails;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.RequestConflict;
import com.jadecode.harness.storage.RunTimelineEvents;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.StateConflictException;
import com.jadecode.harness.storage.StorageException;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用受控 {@link SessionApi} 和 {@link SessionUpdates} 替身验证本地 HTTP 路由、状态码和 SSE 入口。
 * 场景覆盖 SPEC 08 的创建、查询、控制、冲突和本地访问边界。
 */
class LocalWebServerTest {

    /** 解析测试服务响应的 JSON 映射器。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 每次测试独立的临时目录。 */
    @TempDir
    Path folder;

    /** HTTP 客户端。 */
    private final HttpClient client = HttpClient.newHttpClient();

    /** 受控会话操作。 */
    private StubSessionApi api;

    /** 当前测试服务。 */
    private LocalWebServer server;

    /** 测试服务实际地址。 */
    private URI base;

    /**
     * 启动使用固定响应和空实时事件的测试服务。
     *
     * @throws IOException 启动失败
     */
    @BeforeEach
    void startServer() throws IOException {
        api = new StubSessionApi();
        server = new LocalWebServer(api, noUpdates());
        base = server.start(0);
    }

    /**
     * 关闭测试服务。
     */
    @AfterEach
    void stopServer() {
        server.close();
    }

    /**
     * 验证静态资源、未知路径、方法限制和非本地 Host。
     *
     * @throws Exception 请求失败
     */
    @Test
    void servesStaticAssetsAndRejectsUnknownRequests() throws Exception {
        HttpResponse<String> index = send("GET", "/", null, null);
        assertEquals(200, index.statusCode());
        assertTrue(index.body().contains("JadeCode II"));
        assertTrue(index.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"));

        HttpResponse<String> script = send("GET", "/app.js", null, null);
        assertEquals(200, script.statusCode());
        assertTrue(script.headers().firstValue("Content-Type").orElseThrow().contains("javascript"));

        HttpResponse<String> head = send("HEAD", "/styles.css", null, null);
        assertEquals(200, head.statusCode());
        assertEquals("", head.body());

        HttpResponse<String> missing = send("GET", "/missing", null, null);
        assertEquals(404, missing.statusCode());
        assertEquals("not_found", errorCode(missing));

        HttpResponse<String> wrongMethod = send("DELETE", "/", null, null);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("method_not_allowed", errorCode(wrongMethod));

        String raw = rawRequest("GET /sessions HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n");
        assertTrue(raw.startsWith("HTTP/1.1 403"));
    }

    /**
     * 验证 Session 创建、列表、详情和 Workspace 校验。
     *
     * @throws Exception 请求失败
     */
    @Test
    void createsAndReadsSessions() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Path real = workspace.toRealPath();
        api.createdSession = new Session("session-1", real, "task-1");
        api.sessions = List.of(api.createdSession);
        api.details = new SessionDetails(api.createdSession, Mode.NORMAL);

        String body = "{\"workspace\":\"" + real + "\",\"existingTaskId\":\"task-1\"}";
        HttpResponse<String> created = send("POST", "/sessions", body, "application/json");
        assertEquals(201, created.statusCode());
        assertEquals(real, api.recordedWorkspace);
        assertInstanceOf(ExistingTask.class, api.recordedTask);
        assertEquals("session-1", json(created).get("sessionId").asText());

        HttpResponse<String> list = send("GET", "/sessions", null, null);
        assertEquals(200, list.statusCode());
        assertEquals(1, json(list).size());

        HttpResponse<String> details = send("GET", "/sessions/session-1", null, null);
        assertEquals(200, details.statusCode());
        assertEquals("NORMAL", json(details).get("mode").asText());

        HttpResponse<String> relative = send("POST", "/sessions",
                "{\"workspace\":\"workspace\",\"existingTaskId\":\"task-1\"}", "application/json");
        assertEquals(400, relative.statusCode());
        assertEquals("invalid_workspace", errorCode(relative));

        HttpResponse<String> both = send("POST", "/sessions",
                "{\"workspace\":\"" + real + "\",\"existingTaskId\":\"task-1\",\"newTask\":{\"goal\":\"x\"}}",
                "application/json");
        assertEquals(400, both.statusCode());
        assertEquals("invalid_input", errorCode(both));
    }

    /**
     * 验证写请求来源、媒体类型和消息幂等回执。
     *
     * @throws Exception 请求失败
     */
    @Test
    void acceptsMessagesAndEnforcesWriteBoundaries() throws Exception {
        api.acceptance = new MessageReceipt("message-1", "run-1");
        HttpResponse<String> accepted = send("POST", "/sessions/session-1/messages",
                "{\"requestId\":\"request-1\",\"body\":\"修复测试\"}", "application/json");
        assertEquals(202, accepted.statusCode());
        assertEquals("message-1", json(accepted).get("messageId").asText());

        api.acceptance = new RequestConflict();
        HttpResponse<String> conflict = send("POST", "/sessions/session-1/messages",
                "{\"requestId\":\"request-1\",\"body\":\"另一份\"}", "application/json");
        assertEquals(409, conflict.statusCode());
        assertEquals("request_conflict", errorCode(conflict));

        HttpResponse<String> foreignOrigin = client.send(HttpRequest.newBuilder(
                URI.create(base + "/sessions/session-1/messages"))
                .header("Content-Type", "application/json")
                .header("Origin", "http://evil.example")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"requestId\":\"request-2\",\"body\":\"x\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, foreignOrigin.statusCode());
        assertEquals("forbidden_origin", errorCode(foreignOrigin));

        HttpResponse<String> plain = send("POST", "/sessions/session-1/messages",
                "{\"requestId\":\"request-3\",\"body\":\"x\"}", "text/plain");
        assertEquals(415, plain.statusCode());
        assertEquals("unsupported_media_type", errorCode(plain));

        HttpResponse<String> blank = send("POST", "/sessions/session-1/messages",
                "{\"requestId\":\"request-4\",\"body\":\" \"}", "application/json");
        assertEquals(400, blank.statusCode());
        assertEquals("invalid_input", errorCode(blank));
    }

    /**
     * 验证模式切换、取消和审批决定的状态映射。
     *
     * @throws Exception 请求失败
     */
    @Test
    void mapsModeAbortAndDecisionConflicts() throws Exception {
        api.modeSaved = false;
        HttpResponse<String> busy = send("PUT", "/sessions/session-1/mode", "{\"mode\":\"YOLO\"}",
                "application/json");
        assertEquals(409, busy.statusCode());
        assertEquals("session_busy", errorCode(busy));

        api.modeSaved = true;
        HttpResponse<String> mode = send("PUT", "/sessions/session-1/mode", "{\"mode\":\"YOLO\"}",
                "application/json");
        assertEquals(200, mode.statusCode());
        assertEquals("YOLO", json(mode).get("mode").asText());

        api.abortResult = Optional.empty();
        HttpResponse<String> terminal = send("POST", "/runs/run-1/abort", null, null);
        assertEquals(409, terminal.statusCode());
        assertEquals("run_terminal", errorCode(terminal));

        api.abortResult = Optional.of("用户取消");
        HttpResponse<String> aborted = send("POST", "/runs/run-1/abort", null, null);
        assertEquals(202, aborted.statusCode());
        assertEquals("用户取消", json(aborted).get("reason").asText());

        api.decisionFailure = new StateConflictException("已有不同决定");
        HttpResponse<String> decisionConflict = send("POST", "/tool-calls/call-1/decision",
                "{\"decision\":\"DENIED\"}", "application/json");
        assertEquals(409, decisionConflict.statusCode());
        assertEquals("decision_conflict", errorCode(decisionConflict));
    }

    /**
     * 验证 run、审批、报告、Task 和快照路由。
     *
     * @throws Exception 请求失败
     */
    @Test
    void servesRunApprovalReportAndTaskViews() throws Exception {
        Run run = new Run("run-1", "session-1", 1, 1, Run.Status.RUNNING,
                Optional.of(Run.Phase.WORK), Optional.empty());
        api.run = Optional.of(run);
        api.snapshot = Optional.of(new HistorySnapshot(
                new RunTimelineEvents(List.of(run), List.of(), List.of(), List.of(), List.of(), List.of()),
                Optional.of(run), new ReplayCursor("session-1", 10)));
        api.pending = Optional.of(new PendingApproval("call-1", "run-1", Optional.empty(),
                "shell", JsonNodeFactory.instance.objectNode().put("command", "make test"), List.of(), null));
        api.decision = new DecisionResult("call-1", "run-1", Optional.empty(), "shell", List.of(),
                Decision.APPROVED);
        api.reports = List.of(new Evidence<>(3, new VerificationReport("verification-1", false,
                "测试失败", List.of("make test 返回 1"))));
        api.summaries = List.of(new TaskSummary("task-1", "接入支付", 2));
        api.task = new TaskSnapshot("task-1", 2, 1, new TaskDefinition("接入支付", List.of("不改协议")),
                List.of(), List.of(new HistoryRange("session-1", 0, 10)));
        api.changes = List.of(new VersionChange(2, "用户更新共享目标与约束", List.of(), List.of(), List.of(),
                List.of(), true, true));

        HttpResponse<String> runResponse = send("GET", "/runs/run-1", null, null);
        assertEquals(200, runResponse.statusCode());
        assertEquals("RUNNING", json(runResponse).get("status").asText());

        HttpResponse<String> snapshot = send("GET", "/sessions/session-1/snapshot", null, null);
        assertEquals(200, snapshot.statusCode());
        assertEquals(10, json(snapshot).get("cursor").get("commitPosition").asLong());

        HttpResponse<String> approval = send("GET", "/runs/run-1/approvals/pending", null, null);
        assertEquals(200, approval.statusCode());
        assertEquals("shell", json(approval).get("toolName").asText());
        assertEquals("make test", json(approval).get("arguments").get("command").asText());

        api.pending = Optional.empty();
        assertEquals(204, send("GET", "/runs/run-1/approvals/pending", null, null).statusCode());

        HttpResponse<String> decision = send("POST", "/tool-calls/call-1/decision",
                "{\"decision\":\"APPROVED\"}", "application/json");
        assertEquals(200, decision.statusCode());
        assertEquals("APPROVED", json(decision).get("decision").asText());

        HttpResponse<String> reports = send("GET", "/runs/run-1/verification-reports", null, null);
        assertEquals(200, reports.statusCode());
        assertEquals("verification-1", json(reports).get(0).get("report").get("verificationId").asText());

        HttpResponse<String> tasks = send("GET", "/tasks", null, null);
        assertEquals(200, tasks.statusCode());
        assertEquals("接入支付", json(tasks).get(0).get("goal").asText());

        HttpResponse<String> task = send("GET", "/tasks/task-1", null, null);
        assertEquals(200, task.statusCode());
        assertEquals(2, json(task).get("version").asLong());

        HttpResponse<String> version = send("GET", "/tasks/task-1/versions/1", null, null);
        assertEquals(200, version.statusCode());

        HttpResponse<String> changes = send("GET", "/tasks/task-1/changes", null, null);
        assertEquals(200, changes.statusCode());

        HttpResponse<String> updated = send("PUT", "/tasks/task-1",
                "{\"goal\":\"接入支付\",\"constraints\":[\"不改协议\"]}", "application/json");
        assertEquals(200, updated.statusCode());

        api.task = null;
        assertEquals(404, send("GET", "/tasks/missing", null, null).statusCode());
        assertEquals(400, send("GET", "/tasks/task-1/versions/0", null, null).statusCode());
    }

    /**
     * 验证存储故障和未知状态异常返回 500，不被误报为冲突。
     *
     * @throws Exception 请求失败
     */
    @Test
    void mapsInfrastructureFailuresToInternalErrors() throws Exception {
        api.listFailure = new StorageException("数据库读取失败", new SQLException("boom"));
        HttpResponse<String> storage = send("GET", "/sessions", null, null);
        assertEquals(500, storage.statusCode());
        assertEquals("storage_failure", errorCode(storage));

        api.listFailure = null;
        api.historyFailure = new IllegalStateException("持久化数据损坏");
        HttpResponse<String> corrupt = send("GET", "/sessions/session-1/history", null, null);
        assertEquals(500, corrupt.statusCode());
        assertEquals("internal_error", errorCode(corrupt));

        api.historyFailure = null;
        api.missingDecision = true;
        HttpResponse<String> missing = send("POST", "/tool-calls/call-missing/decision",
                "{\"decision\":\"APPROVED\"}", "application/json");
        assertEquals(404, missing.statusCode());
        assertEquals("not_found", errorCode(missing));
    }

    /**
     * 验证 SSE 入口的游标要求和错误响应。
     *
     * @throws Exception 请求失败
     */
    @Test
    void requiresCursorForSseSubscription() throws Exception {
        HttpResponse<String> missing = send("GET", "/sessions/session-1/updates", null, null);
        assertEquals(400, missing.statusCode());
        assertEquals("invalid_cursor", errorCode(missing));

        HttpResponse<String> invalid = send("GET", "/sessions/session-1/updates?after=abc", null, null);
        assertEquals(400, invalid.statusCode());
        assertEquals("invalid_cursor", errorCode(invalid));

        HttpResponse<String> stream = send("GET", "/sessions/session-1/updates?after=10", null, null);
        assertEquals(200, stream.statusCode());
        assertTrue(stream.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
    }

    /**
     * 核对类型化请求对语法、未知字段和正文缺失的处理，以及可省略正文的取消请求。
     *
     * @throws Exception 请求失败
     */
    @Test
    void typedRequestsRejectInvalidJsonAndPreserveOptionalAbortBody() throws Exception {
        String path = "/sessions/session-1/messages";
        for (String body : List.of("{", "{\"requestId\":\"request-1\",\"body\":\"有效正文\",\"unknown\":true}")) {
            HttpResponse<String> invalid = send("POST", path, body, null);
            assertEquals(400, invalid.statusCode());
            assertEquals("invalid_input", errorCode(invalid));
            assertEquals("请求正文不是有效的 JSON", json(invalid).get("error").get("message").asText());
        }
        for (String body : List.of("", "null")) {
            HttpResponse<String> missing = send("POST", path, body, null);
            assertEquals(400, missing.statusCode());
            assertEquals("invalid_input", errorCode(missing));
            assertEquals("请求正文不能为空", json(missing).get("error").get("message").asText());
        }

        HttpResponse<String> emptyAbort = send("POST", "/runs/run-1/abort", "", null);
        assertEquals(202, emptyAbort.statusCode());
        assertEquals("用户取消", json(emptyAbort).get("reason").asText());
        HttpResponse<String> invalidAbort = send("POST", "/runs/run-1/abort", "{\"unknown\":true}", null);
        assertEquals(400, invalidAbort.statusCode());
        assertEquals("invalid_input", errorCode(invalidAbort));
    }

    /**
     * 发送一个测试请求。
     *
     * @param method HTTP 方法
     * @param path 请求路径
     * @param body 请求正文，无正文时为空
     * @param contentType Content-Type，空值时使用 application/json
     * @return HTTP 响应
     * @throws IOException 发送失败
     * @throws InterruptedException 等待响应时被中断
     */
    private HttpResponse<String> send(String method, String path, String body, String contentType)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path));
        if (body != null) {
            builder.header("Content-Type", contentType == null ? "application/json" : contentType);
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 解析响应 JSON。
     *
     * @param response HTTP 响应
     * @return JSON 根节点
     * @throws AssertionError 响应缺少正文或无法解析
     */
    private static JsonNode json(HttpResponse<String> response) {
        try {
            JsonNode node = JSON.readTree(response.body());
            assertNotNull(node, "HTTP 响应缺少 JSON 正文");
            return node;
        } catch (JsonProcessingException failure) {
            throw new AssertionError("HTTP 响应不是有效的 JSON", failure);
        }
    }

    /**
     * 读取错误响应代码。
     *
     * @param response HTTP 响应
     * @return 错误代码
     */
    private static String errorCode(HttpResponse<String> response) {
        return json(response).get("error").get("code").asText();
    }

    /**
     * 用原始 socket 发送带自定义 Host 的请求。
     *
     * @param request 完整 HTTP 请求文本
     * @return 响应文本
     * @throws IOException 连接失败
     */
    private String rawRequest(String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 构造一个立即完成的空更新发布者。
     *
     * @return 不发送事件的会话更新
     */
    private static SessionUpdates noUpdates() {
        return after -> subscriber -> {
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long count) {
                }

                @Override
                public void cancel() {
                }
            });
            subscriber.onComplete();
        };
    }

    /** 提供可配置响应和控制字段的会话操作替身。 */
    private static final class StubSessionApi implements SessionApi {
        /** {@inheritDoc} */
        @Override
        public List<ExternalWorkspaceStore.Grant> directoryGrants(String task) {
            return List.of();
        }

        /** {@inheritDoc} */
        @Override
        public void revokeDirectory(String task, String grant) {
        }

        /** 创建 Session 时返回的记录。 */
        private Session createdSession = new Session("session-1", Path.of("/work").toAbsolutePath(), "task-1");

        /** 会话列表。 */
        private List<Session> sessions = List.of();

        /** 会话详情。 */
        private SessionDetails details;

        /** Task 摘要。 */
        private List<TaskSummary> summaries = List.of();

        /** 消息受理结果。 */
        private MessageAcceptance acceptance = new MessageReceipt("message-1", "run-1");

        /** run 查询结果。 */
        private Optional<Run> run = Optional.empty();

        /** History 查询结果。 */
        private Optional<SessionHistory> history = Optional.empty();

        /** 快照查询结果。 */
        private Optional<HistorySnapshot> snapshot = Optional.empty();

        /** 验收报告。 */
        private List<Evidence<VerificationReport>> reports = List.of();

        /** 取消结果。 */
        private Optional<String> abortResult = Optional.of("用户取消");

        /** 待审批项。 */
        private Optional<PendingApproval> pending = Optional.empty();

        /** 审批决定结果。 */
        private DecisionResult decision;

        /** 模式是否保存成功。 */
        private boolean modeSaved = true;

        /** Task 最新快照。 */
        private TaskSnapshot task;

        /** Task 变更记录。 */
        private List<VersionChange> changes = List.of();

        /** 记录创建时的 Workspace。 */
        private Path recordedWorkspace;

        /** 记录创建时的 Task 来源。 */
        private BindingTarget recordedTask;

        /** 会话列表故障。 */
        private RuntimeException listFailure;

        /** History 故障。 */
        private RuntimeException historyFailure;

        /** 审批决定故障。 */
        private RuntimeException decisionFailure;

        /** 审批请求是否缺失。 */
        private boolean missingDecision;

        @Override
        public Session createSession(Path workspace, BindingTarget task) {
            recordedWorkspace = workspace;
            recordedTask = task;
            return createdSession;
        }

        @Override
        public List<Session> listSessions() {
            if (listFailure != null) {
                throw listFailure;
            }
            return sessions;
        }

        @Override
        public List<TaskSummary> listTasks() {
            return summaries;
        }

        @Override
        public Optional<SessionDetails> findSession(String sessionId) {
            return Optional.ofNullable(details);
        }

        @Override
        public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
            return acceptance;
        }

        @Override
        public Optional<Run> findRun(String runId) {
            return run;
        }

        @Override
        public Optional<SessionHistory> readHistory(String sessionId) {
            if (historyFailure != null) {
                throw historyFailure;
            }
            return history;
        }

        @Override
        public Optional<HistorySnapshot> readSnapshot(String sessionId) {
            if (historyFailure != null) {
                throw historyFailure;
            }
            return snapshot;
        }

        @Override
        public List<Evidence<VerificationReport>> readVerificationReports(String runId) {
            return reports;
        }

        @Override
        public Optional<String> requestAbort(String runId, String reason) {
            return abortResult;
        }

        @Override
        public Optional<PendingApproval> findPendingApproval(String runId) {
            return pending;
        }

        @Override
        public DecisionResult decideToolCall(String toolCallId, Decision decision, Choice directoryChoice) {
            if (missingDecision) {
                throw new NoSuchElementException(toolCallId);
            }
            if (decisionFailure != null) {
                throw decisionFailure;
            }
            return this.decision;
        }

        @Override
        public TaskSnapshot updateTaskDefinition(String taskId, TaskDefinition definition) {
            return task;
        }

        @Override
        public Optional<TaskSnapshot> findTask(String taskId) {
            return Optional.ofNullable(task);
        }

        @Override
        public Optional<TaskSnapshot> findTaskVersion(String taskId, long version) {
            return Optional.ofNullable(task);
        }

        @Override
        public List<VersionChange> readTaskChanges(String taskId) {
            return changes;
        }

        @Override
        public boolean resetSandbox(String sessionId) {
            return true;
        }

        @Override
        public boolean setSessionMode(String sessionId, Mode mode) {
            return modeSaved;
        }
    }
}
