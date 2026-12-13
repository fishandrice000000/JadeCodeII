package com.jadecode.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.AnthropicModelAdapter.Auth;
import com.jadecode.harness.model.AnthropicModelAdapter.Endpoint;
import com.jadecode.harness.model.AnthropicStubServer.CapturedRequest;
import com.jadecode.harness.model.AnthropicStubServer.StubResponse;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAdapter.TextDelta;
import com.jadecode.harness.model.ModelAdapter.ToolArgumentsDelta;
import com.jadecode.harness.session.SessionMessage.Source;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 真实适配器的验收：用本地 SSE 桩服务验证两家 Provider 的协议转换、流式组装与错误映射。
 * 全部输入与输出为固定协议样例，不访问外部网络。
 */
class AnthropicModelAdapterTest {

    /** 构造流事件 JSON 的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 供请求组装复用的固定执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /** 本测试使用的桩服务，按测试独立启动。 */
    private AnthropicStubServer stub;

    /**
     * 停止当前测试的桩服务。
     */
    @AfterEach
    void stopStub() {
        if (stub != null) {
            stub.close();
        }
    }

    /**
     * 流式回复包含正文、思考与分片到达的工具调用时，片段按顺序展示，完整回复组装有序且可配对。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void assemblesOrderedReplyFromStreamedBlocks() throws Exception {
        stub = AnthropicStubServer.start();
        stub.enqueue(new StubResponse(200, "text/event-stream", streamedToolBatchScript()));
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        List<StreamUpdate> updates = new java.util.ArrayList<>();
        AttemptResult result = adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, updates::add);
        Success success = assertInstanceOf(Success.class, result);
        // 供应商报告的输入 token 总量与结束原因随完整回复保存
        assertEquals(Optional.of(12), success.inputTokens());
        assertEquals(new TokenUsage(Optional.of(12L), Optional.empty(), Optional.empty(), Optional.of(42L)),
                success.usage());
        assertEquals(Optional.of("tool_use"), success.stopReason());
        List<ContentBlock> blocks = success.reply().content();
        assertEquals(3, blocks.size());
        assertEquals(new TextBlock("写入完成。"), blocks.get(0));
        ThinkingBlock thinking = assertInstanceOf(ThinkingBlock.class, blocks.get(1));
        assertEquals("thinking", thinking.payload().path("type").asText());
        assertEquals("先核对再决定。", thinking.payload().path("thinking").asText());
        assertEquals("sig-1", thinking.payload().path("signature").asText());
        ToolCallBlock call = assertInstanceOf(ToolCallBlock.class, blocks.get(2));
        assertEquals("provider-write", call.providerCallId());
        assertEquals("write_file", call.name());
        assertEquals("notes.txt", call.arguments().path("path").asText());
        assertEquals("hello\n", call.arguments().path("content").asText());
        // 片段按收到顺序：正文、调用开始与两段参数分片
        assertEquals(List.of(new TextDelta("写入完成。"),
                new ToolArgumentsDelta("provider-write", "write_file", ""),
                new ToolArgumentsDelta("provider-write", "write_file", "{\"path\":\"notes"),
                new ToolArgumentsDelta("provider-write", "write_file", ".txt\",\"content\":\"hello\\n\"}")),
                updates);
    }

    /**
     * 多次 usage 是累计值，最后的更新覆盖旧值并保留未重报的明确零。
     *
     * @throws Exception 桩服务或完整响应读取失败
     */
    @Test
    void reportsLatestUsageForEachField() throws Exception {
        stub = AnthropicStubServer.start();
        String start = messageStart().replace("\"input_tokens\":12",
                "\"input_tokens\":12,\"cache_read_input_tokens\":20,\"cache_creation_input_tokens\":0");
        String delta = messageDelta("end_turn").replace("\"output_tokens\":42",
                "\"output_tokens\":21,\"input_tokens\":14,\"cache_read_input_tokens\":22");
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(start, textBlockStart(0, "完成。"),
                blockStop(0), delta, messageDelta("max_tokens"), messageStop())));
        var request = executorRequest("deepseek", "deepseek-flash", Optional.empty());
        Success response = assertInstanceOf(Success.class, deepSeekAdapter(stub).complete(request, 1, update -> {
        }));
        assertEquals(new TokenUsage(Optional.of(14L), Optional.of(22L), Optional.of(0L), Optional.of(42L)),
                response.usage());
        assertEquals(Optional.of(36), response.inputTokens());
        assertTrue(response.truncated());
    }

    /**
     * 供应商省略整个 usage 对象时，完整响应仍可交付，四项用量保留为空。
     *
     * @throws Exception 桩服务或完整响应读取失败
     */
    @Test
    void acceptsCompleteResponseWithoutUsage() throws Exception {
        stub = AnthropicStubServer.start();
        JsonMapper mapper = new JsonMapper();
        ObjectNode start = (ObjectNode) mapper.readTree(messageStart().split("\ndata: ", 2)[1]);
        ((ObjectNode) start.get("message")).remove("usage");
        ObjectNode delta = (ObjectNode) mapper.readTree(messageDelta("end_turn").split("\ndata: ", 2)[1]);
        delta.remove("usage");
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(dataLine(start), textBlockStart(0, "完成。"),
                blockStop(0), dataLine(delta), messageStop())));
        var request = executorRequest("deepseek", "deepseek-flash", Optional.empty());
        Success response = assertInstanceOf(Success.class, deepSeekAdapter(stub).complete(request, 1, update -> {
        }));
        assertEquals(TokenUsage.UNKNOWN, response.usage());
    }

    /**
     * 输出额度耗尽的回复仍可组装，但结束原因标记为 max_tokens，供调用方拒绝截断内容。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void reportsTruncatingStopReasonForPartialReply() throws Exception {
        stub = AnthropicStubServer.start();
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(messageStart(), textBlockStart(0, ""),
                textDelta(0, "半截摘要"), blockStop(0), messageDelta("max_tokens"), messageStop())));
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        AttemptResult result = adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                });
        Success success = assertInstanceOf(Success.class, result);
        assertEquals(Optional.of("max_tokens"), success.stopReason());
        assertEquals(new TextBlock("半截摘要"), success.reply().content().getFirst());
    }

    /**
     * 核对 DeepSeek 官方的模型 ID、认证、合并用户消息及工具定义。
     *
     * @throws Exception 桩服务启动或请求发送失败
     */
    @Test
    void sendsDeepSeekOfficialRequestWithMergedContent() throws Exception {
        stub = AnthropicStubServer.start();
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        stub.enqueue(new StubResponse(200, "text/event-stream", textOnlyScript("已收到。")));
        assertInstanceOf(Success.class,
                adapter.complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        CapturedRequest official = stub.awaitRequest();
        assertEquals("/v1/messages", official.path());
        assertEquals(Optional.of("official-key"), official.header("x-api-key"));
        assertTrue(official.header("authorization").isEmpty());
        assertTrue(official.header("x-opencode-session").isEmpty());
        assertTrue(official.header("x-opencode-client").isEmpty());
        JsonNode body = official.bodyJson();
        assertEquals("deepseek-flash", body.path("model").asText());
        assertEquals(64, body.path("max_tokens").asInt());
        assertEquals("在当前 Workspace 内处理用户请求。", body.path("system").asText());
        // 相邻用户消息合并为一条，同批工具结果位于追加文本之前
        assertEquals(2, body.path("messages").size());
        JsonNode assistant = body.path("messages").get(0);
        assertEquals("assistant", assistant.path("role").asText());
        assertEquals("thinking", assistant.path("content").get(0).path("type").asText());
        assertEquals("顺序执行写入与读取。", assistant.path("content").get(0).path("thinking").asText());
        assertTrue(assistant.path("content").get(0).path("signature").isMissingNode());
        assertEquals("tool_use", assistant.path("content").get(1).path("type").asText());
        assertEquals("provider-write", assistant.path("content").get(1).path("id").asText());
        assertEquals("write_file", assistant.path("content").get(1).path("name").asText());
        assertEquals("notes.txt", assistant.path("content").get(1).path("input").path("path").asText());
        JsonNode merged = body.path("messages").get(1);
        assertEquals("user", merged.path("role").asText());
        assertEquals(2, merged.path("content").size());
        assertEquals("tool_result", merged.path("content").get(0).path("type").asText());
        assertEquals("provider-write", merged.path("content").get(0).path("tool_use_id").asText());
        assertEquals("文件已创建。", merged.path("content").get(0).path("content").asText());
        assertEquals("text", merged.path("content").get(1).path("type").asText());
        assertEquals(scenario.appendedMessage().body(), merged.path("content").get(1).path("text").asText());
        // 工具定义保留完整 JSON Schema
        assertEquals(2, body.path("tools").size());
        JsonNode writeTool = body.path("tools").get(0);
        assertEquals("write_file", writeTool.path("name").asText());
        assertEquals("object", writeTool.path("input_schema").path("type").asText());
        assertEquals("path", writeTool.path("input_schema").path("required").get(0).asText());
    }

    /**
     * 核对 OpenCode Go 的认证、请求内容和分角色会话标识。限流交由调用方重试并复用原请求。
     *
     * @throws Exception 桩服务启动或请求发送失败
     */
    @Test
    void sendsOpenCodeGoRoleIdentityAndRetriesSavedRequest() throws Exception {
        stub = AnthropicStubServer.start();
        AnthropicModelAdapter adapter = openCodeGoAdapter(stub);
        ExecutionModelOptions executorOptions = new ExecutionModelOptions(
                new ModelInput.Options("opencode-go", "deepseek-v4.1-flash", Optional.empty(), 64, Optional.of("high")),
                "test-database");
        ExecutionModelOptions verifierOptions = new ExecutionModelOptions(
                new ModelInput.Options("opencode-go", "deepseek-v4.1-flash", Optional.empty(), 96, Optional.of("high")),
                "test-database");
        ModelRequest request = executorRequest(executorOptions.forRole("session-1", Optional.empty()));

        stub.enqueue(new StubResponse(429, "application/json", errorBody("rate_limit_error", "too many requests")));
        Failure limited = assertInstanceOf(Failure.class, adapter.complete(request, 1, update -> {
        }));
        assertEquals("HTTP_429", limited.auditStatus());
        assertTrue(limited.retryable());
        CapturedRequest first = stub.awaitRequest();
        assertFalse(stub.hasCapturedRequests(), "限流后 SDK 不自行重试");
        assertEquals("/v1/messages", first.path());
        assertTrue(first.header("x-api-key").isEmpty());
        assertEquals(Optional.of("Bearer go-key"), first.header("authorization"));
        assertEquals(Optional.of("jadecodeii-test-database-session-session-1"), first.header("x-opencode-session"));
        assertEquals(Optional.of("jadecodeii/0.1.0"), first.header("User-Agent"));
        assertEquals(Optional.of("jadecodeii"), first.header("x-opencode-client"));
        assertEquals("deepseek-v4.1-flash", first.bodyJson().path("model").asText());
        assertEquals(64, first.bodyJson().path("max_tokens").asInt());
        assertEquals("adaptive", first.bodyJson().path("thinking").path("type").asText());
        assertEquals("high", first.bodyJson().path("output_config").path("effort").asText());
        assertEquals("tool_result", first.bodyJson().path("messages").get(1).path("content").get(0).path("type")
                .asText());

        stub.enqueue(new StubResponse(200, "text/event-stream", textOnlyScript("已收到。")));
        Success retried = assertInstanceOf(Success.class, adapter.complete(request, 2, update -> {
        }));
        assertEquals(new TextBlock("已收到。"), retried.reply().content().getFirst());
        CapturedRequest retry = stub.awaitRequest();
        assertEquals(first.header("x-opencode-session"), retry.header("x-opencode-session"));
        assertEquals(first.bodyJson(), retry.bodyJson());

        Optional<String> verificationId = Optional.of("verification-2");
        ModelRequest verification = new ModelRequest("verification-request", request.runId(), verificationId, 1,
                new ModelInput(verifierOptions.forRole("session-1", verificationId), "独立检查交付。",
                        List.of(new Message(Message.Role.USER, List.of(new TextBlock("检查 notes.txt")),
                                Optional.of(Source.HARNESS))),
                        List.of()));
        stub.enqueue(new StubResponse(200, "text/event-stream", textOnlyScript("验收通过。")));
        assertInstanceOf(Success.class, adapter.complete(verification, 1, update -> {
        }));
        CapturedRequest verifier = stub.awaitRequest();
        assertEquals(Optional.of("jadecodeii-test-database-verification-verification-2"),
                verifier.header("x-opencode-session"));
        assertEquals(96, verifier.bodyJson().path("max_tokens").asInt());
        assertEquals("独立检查交付。", verifier.bodyJson().path("system").asText());
    }

    /**
     * 两个客户端都在发送前拒绝其他供应商的请求。OpenCode Go 同时拒绝缺少会话标识的请求。
     *
     * @throws Exception 桩服务启动失败
     */
    @Test
    void rejectsMismatchedProviderAndMissingSessionBeforeSending() throws Exception {
        stub = AnthropicStubServer.start();
        AnthropicModelAdapter official = deepSeekAdapter(stub);
        AnthropicModelAdapter go = openCodeGoAdapter(stub);
        assertThrows(IllegalArgumentException.class, () -> official.prepare(
                executorRequest("opencode-go", "deepseek-v4.1-flash", Optional.of("saved-session"))));
        assertThrows(IllegalArgumentException.class, () -> go.prepare(
                executorRequest("deepseek", "deepseek-flash", Optional.empty())));
        assertThrows(IllegalArgumentException.class, () -> go.prepare(
                executorRequest("opencode-go", "deepseek-v4.1-flash", Optional.empty())));
        assertFalse(stub.hasCapturedRequests());
    }

    /**
     * 通过实际发送的协议 JSON 核对 Task 追加保留旧消息的角色和有序内容块。
     * 新快照可合并进最后一条用户消息，跟在既有工具结果和文本之后。
     *
     * @throws Exception 桩服务启动、请求发送或回执读取失败
     */
    @Test
    void appendingTaskSnapshotPreservesPreviouslySentContentBlocks() throws Exception {
        stub = AnthropicStubServer.start();
        AnthropicModelAdapter adapter = openCodeGoAdapter(stub);
        ModelInput base = executorRequest("opencode-go", "deepseek-v4.1-flash", Optional.of("same-session")).input();
        String system = "固定 Executor 指令和 Task 快照使用规则。";
        Message firstTask = new Message(Message.Role.USER,
                List.of(new TextBlock("【Harness Task 自动快照】\nTask t 版本 1")), Optional.of(Source.HARNESS));
        List<Message> oldMessages = new ArrayList<>();
        oldMessages.add(firstTask);
        oldMessages.addAll(base.messages());
        List<Message> newMessages = new ArrayList<>(oldMessages);
        newMessages.add(new Message(Message.Role.USER,
                List.of(new TextBlock("【Harness Task 自动快照】\nTask t 版本 2")), Optional.of(Source.HARNESS)));
        newMessages.add(new Message(Message.Role.USER,
                List.of(new TextBlock("新的用户要求")), Optional.of(Source.USER)));

        ModelRequest earlier = new ModelRequest("old", "run-a", Optional.empty(), 1,
                new ModelInput(base.options(), system, oldMessages, base.tools()));
        ModelRequest later = new ModelRequest("new", "run-b", Optional.empty(), 1,
                new ModelInput(base.options(), system, newMessages, base.tools()));
        for (ModelRequest request : List.of(earlier, later)) {
            stub.enqueue(new StubResponse(200, "text/event-stream", textOnlyScript("已收到。")));
            assertInstanceOf(Success.class, adapter.complete(request, 1, update -> {
            }));
        }
        CapturedRequest oldRequest = stub.awaitRequest();
        CapturedRequest newRequest = stub.awaitRequest();
        assertEquals(oldRequest.header("x-opencode-session"), newRequest.header("x-opencode-session"));
        JsonNode before = oldRequest.bodyJson();
        JsonNode after = newRequest.bodyJson();
        for (String field : List.of("system", "tools", "model", "thinking", "output_config", "max_tokens")) {
            assertEquals(before.get(field), after.get(field));
        }
        JsonNode beforeMessages = before.path("messages");
        JsonNode afterMessages = after.path("messages");
        assertEquals(3, beforeMessages.size());
        assertEquals(3, afterMessages.size());
        assertEquals(beforeMessages.get(0), afterMessages.get(0));
        assertEquals(beforeMessages.get(1), afterMessages.get(1));
        assertEquals("thinking", afterMessages.get(1).path("content").get(0).path("type").asText());
        String toolId = afterMessages.get(1).path("content").get(1).path("id").asText();
        assertEquals("user", afterMessages.get(2).path("role").asText());
        JsonNode oldBlocks = beforeMessages.get(2).path("content");
        JsonNode newBlocks = afterMessages.get(2).path("content");
        assertEquals(oldBlocks.get(0), newBlocks.get(0));
        assertEquals(oldBlocks.get(1), newBlocks.get(1));
        assertEquals(toolId, newBlocks.get(0).path("tool_use_id").asText());
        assertTrue(newBlocks.get(2).path("text").asText().contains("版本 2"));
        assertEquals("新的用户要求", newBlocks.get(3).path("text").asText());
        assertEquals(4, newBlocks.size());
    }

    /**
     * 流在结束标记前断开时，返回可重试的缺少完成错误，完整回复为空。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void missingStopMarkYieldsMissingCompletion() throws Exception {
        stub = AnthropicStubServer.start();
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(messageStart(), textBlockStart(0, ""),
                textDelta(0, "部分回复。"), blockStop(0))));
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        Failure failure = assertInstanceOf(Failure.class, adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.MISSING_COMPLETION, failure.kind());
        assertTrue(failure.retryable());
    }

    /**
     * 工具参数片段未组装成完整 JSON 对象时，返回参数错误，完整回复为空。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void invalidToolArgumentsYieldTypedFailure() throws Exception {
        stub = AnthropicStubServer.start();
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(messageStart(),
                toolBlockStart(0, "provider-write", "write_file"), argumentsDelta(0, "{\"path\":\"notes"),
                blockStop(0), messageDelta("tool_use"), messageStop())));
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        Failure failure = assertInstanceOf(Failure.class, adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.INVALID_TOOL_ARGUMENTS, failure.kind());
        assertTrue(failure.retryable());
    }

    /**
     * 服务端拒绝请求时按 HTTP 状态映射重试性质，认证错误不可重试，限流可重试。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void serviceErrorsMapToRequestFailures() throws Exception {
        stub = AnthropicStubServer.start();
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        stub.enqueue(new StubResponse(401, "application/json", errorBody("authentication_error", "invalid key")));
        Failure rejected = assertInstanceOf(Failure.class, adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.REQUEST_FAILED, rejected.kind());
        assertEquals("HTTP_401", rejected.auditStatus());
        assertTrue(!rejected.retryable());
        stub.enqueue(new StubResponse(429, "application/json", errorBody("rate_limit_error", "too many requests")));
        Failure limited = assertInstanceOf(Failure.class, adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.REQUEST_FAILED, limited.kind());
        assertEquals("HTTP_429", limited.auditStatus());
        assertTrue(limited.retryable());
    }

    /**
     * 连接被拒绝时返回可重试的发送失败，未产生任何流片段。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void connectionRefusalYieldsRetryableRequestFailure() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        AnthropicModelAdapter refused = new AnthropicModelAdapter(new Endpoint("deepseek",
                "http://127.0.0.1:" + closedPort, "official-key", Auth.API_KEY));
        Failure failure = assertInstanceOf(Failure.class, refused
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.REQUEST_FAILED, failure.kind());
        assertTrue(failure.retryable());
    }

    /**
     * 流在内容块未闭合时宣称结束，返回协议错误。
     *
     * @throws Exception 本地端口操作或模型请求失败
     */
    @Test
    void unclosedBlockYieldsInvalidResponse() throws Exception {
        stub = AnthropicStubServer.start();
        stub.enqueue(new StubResponse(200, "text/event-stream", sse(messageStart(),
                toolBlockStart(0, "provider-write", "write_file"), messageDelta("tool_use"), messageStop())));
        AnthropicModelAdapter adapter = deepSeekAdapter(stub);
        Failure failure = assertInstanceOf(Failure.class, adapter
                .complete(executorRequest("deepseek", "deepseek-flash", Optional.empty()), 1, update -> {
                }));
        assertEquals(FailureKind.INVALID_RESPONSE, failure.kind());
        assertTrue(failure.retryable());
    }

    /**
     * 构造使用 x-api-key 认证的 DeepSeek 官方客户端。
     *
     * @param stub 接收请求的本地桩服务
     * @return 只接受 DeepSeek 官方路由的适配器
     */
    private static AnthropicModelAdapter deepSeekAdapter(AnthropicStubServer stub) {
        return new AnthropicModelAdapter(new Endpoint("deepseek", stub.baseUrl(), "official-key", Auth.API_KEY));
    }

    /**
     * 构造使用 Bearer 认证的 OpenCode Go 客户端。
     *
     * @param stub 接收请求的本地桩服务
     * @return 只接受 OpenCode Go 路由的适配器
     */
    private static AnthropicModelAdapter openCodeGoAdapter(AnthropicStubServer stub) {
        return new AnthropicModelAdapter(new Endpoint("opencode-go", stub.baseUrl(), "go-key", Auth.OPENCODE_GO));
    }

    /**
     * 按 Provider 路由构造一个 Executor 请求，历史含思考回复、工具结果与追加文本。
     *
     * @param provider 请求快照中的供应商标识
     * @param model 该供应商请求使用的模型 ID
     * @param providerSessionId 续接使用的供应商会话标识
     * @return 可直接发送的模型请求
     */
    private ModelRequest executorRequest(String provider, String model, Optional<String> providerSessionId) {
        return executorRequest(new ModelInput.Options(provider, model, providerSessionId, 64,
                Optional.of("high")));
    }

    /**
     * 将固定执行历史和工具定义装入使用给定选项的 Executor 请求。
     *
     * @param options 供应商路由、会话身份及输出设置
     * @return 带思考、工具结果和追加文本的请求
     */
    private ModelRequest executorRequest(ModelInput.Options options) {
        Message assistant = scenario.modelProgress().reply().orElseThrow().message();
        Message toolResults = new Message(Message.Role.USER,
                List.of(new ToolResultContent("provider-write", "文件已创建。")), Optional.empty());
        Message appended = new Message(Message.Role.USER,
                List.of(new TextBlock(scenario.appendedMessage().body())),
                Optional.of(scenario.appendedMessage().source()));
        ModelInput input = new ModelInput(options, "在当前 Workspace 内处理用户请求。",
                List.of(assistant, toolResults, appended), scenario.modelProgress().request().input().tools());
        return new ModelRequest("model-request-a1", "run-a", Optional.empty(), 1, input);
    }

    /**
     * 组装正文、思考与分片工具调用的固定流事件。
     *
     * @return 完整流事件的 SSE 文本
     */
    private static String streamedToolBatchScript() {
        return sse(messageStart(), textBlockStart(0, ""), textDelta(0, "写入完成。"), blockStop(0),
                thinkingBlockStart(1, "", "sig-1"), thinkingDelta(1, "先核对再决定。"), blockStop(1),
                toolBlockStart(2, "provider-write", "write_file"), argumentsDelta(2, "{\"path\":\"notes"),
                argumentsDelta(2, ".txt\",\"content\":\"hello\\n\"}"), blockStop(2), messageDelta("tool_use"),
                messageStop());
    }

    /**
     * 组装单条正文的固定流事件。
     *
     * @param text 完整正文
     * @return 完整流事件的 SSE 文本
     */
    private static String textOnlyScript(String text) {
        return sse(messageStart(), textBlockStart(0, ""), textDelta(0, text), blockStop(0),
                messageDelta("end_turn"), messageStop());
    }

    /**
     * 把若干 data 行组装为 SSE 响应体。
     *
     * @param events 各事件的 data 行
     * @return 按事件顺序排列的响应文本
     */
    private static String sse(String... events) {
        StringBuilder body = new StringBuilder();
        for (String event : events) {
            body.append(event).append("\n\n");
        }
        return body.toString();
    }

    /**
     * 构造 message_start 事件的 data 行。
     *
     * @return 事件文本
     */
    private static String messageStart() {
        ObjectNode message = NODES.objectNode();
        message.put("id", "msg-1");
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("model", "deepseek-flash");
        message.putArray("content");
        message.putNull("stop_reason");
        message.putNull("stop_sequence");
        ObjectNode usage = message.putObject("usage");
        usage.put("input_tokens", 12);
        usage.put("output_tokens", 1);
        ObjectNode root = NODES.objectNode();
        root.put("type", "message_start");
        root.set("message", message);
        return dataLine(root);
    }

    /**
     * 构造正文内容块开始事件的 data 行。
     *
     * @param index 内容块下标
     * @param initialText 块开始时携带的正文
     * @return 事件文本
     */
    private static String textBlockStart(int index, String initialText) {
        ObjectNode block = NODES.objectNode();
        block.put("type", "text");
        block.put("text", initialText);
        return blockStart(index, block);
    }

    /**
     * 构造正文片段事件的 data 行。
     *
     * @param index 内容块下标
     * @param text 新收到的正文片段
     * @return 事件文本
     */
    private static String textDelta(int index, String text) {
        ObjectNode delta = NODES.objectNode();
        delta.put("type", "text_delta");
        delta.put("text", text);
        return blockDelta(index, delta);
    }

    /**
     * 构造思考内容块开始事件的 data 行。
     *
     * @param index 内容块下标
     * @param thinking 块开始时的思考正文
     * @param signature 协议续接所需的签名
     * @return 事件文本
     */
    private static String thinkingBlockStart(int index, String thinking, String signature) {
        ObjectNode block = NODES.objectNode();
        block.put("type", "thinking");
        block.put("thinking", thinking);
        block.put("signature", signature);
        return blockStart(index, block);
    }

    /**
     * 构造思考片段事件的 data 行。
     *
     * @param index 内容块下标
     * @param thinking 新收到的思考片段
     * @return 事件文本
     */
    private static String thinkingDelta(int index, String thinking) {
        ObjectNode delta = NODES.objectNode();
        delta.put("type", "thinking_delta");
        delta.put("thinking", thinking);
        return blockDelta(index, delta);
    }

    /**
     * 构造工具调用内容块开始事件的 data 行。
     *
     * @param index 内容块下标
     * @param providerCallId 供应商调用 ID
     * @param toolName 工具名
     * @return 事件文本
     */
    private static String toolBlockStart(int index, String providerCallId, String toolName) {
        ObjectNode block = NODES.objectNode();
        block.put("type", "tool_use");
        block.put("id", providerCallId);
        block.put("name", toolName);
        block.putObject("input");
        return blockStart(index, block);
    }

    /**
     * 构造工具参数片段事件的 data 行。
     *
     * @param index 内容块下标
     * @param fragment 参数 JSON 片段，可以是未闭合的 JSON
     * @return 事件文本
     */
    private static String argumentsDelta(int index, String fragment) {
        ObjectNode delta = NODES.objectNode();
        delta.put("type", "input_json_delta");
        delta.put("partial_json", fragment);
        return blockDelta(index, delta);
    }

    /**
     * 构造内容块结束事件的 data 行。
     *
     * @param index 内容块下标
     * @return 事件文本
     */
    private static String blockStop(int index) {
        ObjectNode root = NODES.objectNode();
        root.put("type", "content_block_stop");
        root.put("index", index);
        return dataLine(root);
    }

    /**
     * 构造 message_delta 事件的 data 行。
     *
     * @param stopReason 结束原因
     * @return 事件文本
     */
    private static String messageDelta(String stopReason) {
        ObjectNode delta = NODES.objectNode();
        delta.put("stop_reason", stopReason);
        delta.putNull("stop_sequence");
        ObjectNode root = NODES.objectNode();
        root.put("type", "message_delta");
        root.set("delta", delta);
        ObjectNode usage = root.putObject("usage");
        usage.put("output_tokens", 42);
        return dataLine(root);
    }

    /**
     * 构造 message_stop 事件的 data 行。
     *
     * @return 事件文本
     */
    private static String messageStop() {
        ObjectNode root = NODES.objectNode();
        root.put("type", "message_stop");
        return dataLine(root);
    }

    /**
     * 构造内容块开始事件并输出为 data 行。
     *
     * @param index 内容块下标
     * @param block 内容块对象
     * @return 事件文本
     */
    private static String blockStart(int index, ObjectNode block) {
        ObjectNode root = NODES.objectNode();
        root.put("type", "content_block_start");
        root.put("index", index);
        root.set("content_block", block);
        return dataLine(root);
    }

    /**
     * 构造内容块片段事件并输出为 data 行。
     *
     * @param index 内容块下标
     * @param delta 片段对象
     * @return 事件文本
     */
    private static String blockDelta(int index, ObjectNode delta) {
        ObjectNode root = NODES.objectNode();
        root.put("type", "content_block_delta");
        root.put("index", index);
        root.set("delta", delta);
        return dataLine(root);
    }

    /**
     * 构造服务端错误的响应正文。
     *
     * @param type 错误类型标识
     * @param message 错误说明
     * @return 错误响应的 JSON 文本
     */
    private static String errorBody(String type, String message) {
        ObjectNode error = NODES.objectNode();
        error.put("type", type);
        error.put("message", message);
        ObjectNode root = NODES.objectNode();
        root.put("type", "error");
        root.set("error", error);
        return root.toString();
    }

    /**
     * 把事件对象输出为 SSE 的 event 与 data 行，事件名取自 JSON 的 type 字段。
     * 协议按 event 行分发事件，只发 data 行会被服务端语义丢弃。
     *
     * @param event 事件对象
     * @return 两行事件文本
     */
    private static String dataLine(ObjectNode event) {
        return "event: " + event.get("type").asText() + "\ndata: " + event;
    }
}
