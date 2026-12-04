package com.jadecode.app.web.service;

import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.app.web.http.LocalWebServer;
import com.jadecode.harness.runtime.AgentRuntime;
import com.jadecode.harness.runtime.ToolAuthorizationStore;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 HTTP、真实 SQLite 和可控 Runtime 验证消息原文与重复取消契约。
 */
class SessionHttpContractTest {

    /** 每次测试独立的临时目录。 */
    @TempDir
    Path folder;

    /** HTTP 客户端。 */
    private final HttpClient client = HttpClient.newHttpClient();

    /** 测试数据库。 */
    private SqliteDatabase database;

    /** 本地 Web 服务。 */
    private LocalWebServer server;

    /** 服务地址。 */
    private URI base;

    /** 测试会话。 */
    private Session session;

    /** 解析响应 JSON。 */
    private final JsonMapper json = new JsonMapper();

    /**
     * 启动使用真实存储和可控 Runtime 的 HTTP 服务。
     *
     * @throws IOException 建库、创建目录或启动服务失败
     */
    @BeforeEach
    void start() throws IOException {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        database = SqliteDatabase.open(folder.resolve("store.db"));
        ExecutionStore store = database.executionStore();
        StandardSessionApi api = new StandardSessionApi(store, database.taskStore(),
                database.toolAuthorizationStore(), database.historyReader(), database.verificationStore(),
                new StubRuntime(store, database.toolAuthorizationStore()), sessionId -> true, reg -> {
                });
        session = api.createSession(workspace, new NewTask(new TaskDefinition("测试任务", java.util.List.of())));
        server = new LocalWebServer(api, noUpdates());
        base = server.start(0);
    }

    /**
     * 关闭服务和数据库。
     */
    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
        if (database != null) {
            database.close();
        }
    }

    /**
     * 消息正文按原样进入 SQLite，幂等比较使用未裁剪的原文。
     *
     * @throws Exception HTTP 请求或读取 History 失败
     */
    @Test
    void preservesMessageWhitespaceAndIdempotentReceipt() throws Exception {
        String body = "    return value\n\t// 保留缩进\n";
        HttpResponse<String> first = postMessage("request-1", body);
        assertEquals(202, first.statusCode());
        JsonNode receipt = json.readTree(first.body());
        String messageId = receipt.get("messageId").asText();

        var history = database.historyReader().readHistory(session.id()).orElseThrow();
        assertEquals(body, history.messages().getFirst().value().body());

        HttpResponse<String> replay = postMessage("request-1", body);
        assertEquals(202, replay.statusCode());
        assertEquals(messageId, json.readTree(replay.body()).get("messageId").asText());

        HttpResponse<String> changedWhitespace = postMessage("request-1", "return value\n\t// 保留缩进\n");
        assertEquals(409, changedWhitespace.statusCode());
        assertEquals("request_conflict", errorCode(changedWhitespace));

        HttpResponse<String> blank = postMessage("request-2", "   \n\t");
        assertEquals(400, blank.statusCode());
        assertEquals("invalid_input", errorCode(blank));
    }

    /**
     * 重复取消返回首次已提交原因，终结后的取消返回 409。
     *
     * @throws Exception HTTP 请求或提交终态失败
     */
    @Test
    void repeatedAbortReturnsFirstCommittedReason() throws Exception {
        HttpResponse<String> message = postMessage("request-1", "执行任务");
        assertEquals(202, message.statusCode());
        String runId = json.readTree(message.body()).get("runId").asText();

        HttpResponse<String> first = postAbort(runId, "first");
        assertEquals(202, first.statusCode());
        assertEquals("first", json.readTree(first.body()).get("reason").asText());

        HttpResponse<String> repeated = postAbort(runId, "second");
        assertEquals(202, repeated.statusCode());
        assertEquals("first", json.readTree(repeated.body()).get("reason").asText());

        database.executionStore().commitAbortedRun(runId);
        HttpResponse<String> terminal = postAbort(runId, "third");
        assertEquals(409, terminal.statusCode());
        assertEquals("run_terminal", errorCode(terminal));

        HttpResponse<String> missing = postAbort("run-missing", "missing");
        assertEquals(404, missing.statusCode());
    }

    /**
     * 发送用户消息请求。
     *
     * @param requestId 请求 ID
     * @param body 消息正文
     * @return HTTP 响应
     * @throws IOException 请求失败
     * @throws InterruptedException 等待响应时被中断
     */
    private HttpResponse<String> postMessage(String requestId, String body) throws IOException, InterruptedException {
        String payload = json.writeValueAsString(java.util.Map.of("requestId", requestId, "body", body));
        return client.send(HttpRequest.newBuilder(
                URI.create(base + "/sessions/" + session.id() + "/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 发送取消请求。
     *
     * @param runId run ID
     * @param reason 取消原因
     * @return HTTP 响应
     * @throws IOException 请求失败
     * @throws InterruptedException 等待响应时被中断
     */
    private HttpResponse<String> postAbort(String runId, String reason) throws IOException, InterruptedException {
        String payload = json.writeValueAsString(java.util.Map.of("reason", reason));
        return client.send(HttpRequest.newBuilder(URI.create(base + "/runs/" + runId + "/abort"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 读取错误代码。
     *
     * @param response HTTP 响应
     * @return 错误代码
     * @throws IOException JSON 解析失败
     */
    private String errorCode(HttpResponse<String> response) throws IOException {
        return json.readTree(response.body()).get("error").get("code").asText();
    }

    /**
     * 构造立即完成的空更新发布者。
     *
     * @return 空会话更新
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

    /** 把受理和取消委托给真实存储的 Runtime 替身。 */
    private static final class StubRuntime implements AgentRuntime {

        /** 真实执行存储。 */
        private final ExecutionStore store;

        /** 真实授权存储。 */
        private final ToolAuthorizationStore authorizations;

        /**
         * 创建 Runtime 替身。
         *
         * @param store 执行存储
         * @param authorizations 授权存储
         */
        StubRuntime(ExecutionStore store, ToolAuthorizationStore authorizations) {
            this.store = store;
            this.authorizations = authorizations;
        }

        @Override
        public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
            return store.acceptUserMessage(sessionId, requestId, body, 8);
        }

        @Override
        public Optional<String> requestAbort(String runId, String reason) {
            return store.recordAbortIntent(runId, reason);
        }

        @Override
        public ToolAuthorizationStore.Approval decideToolCall(String toolCallId, Decision decision,
                Choice directoryChoice) {
            return authorizations.saveDecision(toolCallId, decision, directoryChoice);
        }

        @Override
        public void recoverAfterRestart() {
        }
    }
}
