package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.LinearContextAssembler;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.fixture.RecordingSandbox;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite、固定模型脚本与可控 Sandbox 核对 Shell 显式限时：
 * 省略字段沿用默认值、显式值传给 Sandbox、非法值在授权与启动之前被拒绝、
 * 审批通过后保留显式值，以及恢复重放复用持久化的原限时。
 */
class StandardAgentLoopToolTimeoutTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 未显式声明时限时使用的默认等待时限。 */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /** 测试配置的 Shell 显式时限上限（秒）。 */
    private static final int MAX_SHELL_TIMEOUT_SECONDS = 600;

    /** 构造参数节点使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 同一测试内多次创建设施时使用的序号。 */
    private int fixtureSequence;

    /**
     * 省略 timeoutSeconds 时 Shell 与其他工具都使用运行配置的默认时限。
     */
    @Test
    void omittedTimeoutUsesDefaultForShellAndOtherTools() throws Exception {
        try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(
                        shellCall("provider-shell", "mvn clean verify", null),
                        new ToolCallBlock("provider-read", "read_file", args("{\"path\":\"notes.txt\"}")))),
                "mr-run-1-t2", List.of(textReply("完成。")))), List.of("mvn clean verify"))) {
            StartedRun run = fixture.startRun("运行构建并读取文件。");
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
            assertEquals(List.of(DEFAULT_TIMEOUT), fixture.sandbox.executionTimeouts("call-run-1-t1-b0"));
            assertEquals(List.of(DEFAULT_TIMEOUT), fixture.sandbox.executionTimeouts("call-run-1-t1-b1"));
        }
    }

    /**
     * 显式 timeoutSeconds 原样传给 Sandbox，上下界包含在允许范围内。
     */
    @Test
    void explicitTimeoutIsForwardedToSandbox() throws Exception {
        try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell", "mvn clean verify",
                        NODES.numberNode(MAX_SHELL_TIMEOUT_SECONDS)))),
                "mr-run-1-t2", List.of(textReply("完成。")))), List.of("mvn clean verify"))) {
            StartedRun run = fixture.startRun("运行构建。");
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
            assertEquals(List.of(Duration.ofSeconds(MAX_SHELL_TIMEOUT_SECONDS)),
                    fixture.sandbox.executionTimeouts("call-run-1-t1-b0"));
        }
    }

    /**
     * 非法 timeoutSeconds 在创建审批记录和启动记录之前被拒绝，并给出允许范围。
     */
    @Test
    void invalidTimeoutIsRejectedBeforeApprovalAndStart() throws Exception {
        List<JsonNode> invalid = List.of(NODES.numberNode(0), NODES.numberNode(MAX_SHELL_TIMEOUT_SECONDS + 1),
                NODES.textNode("600"), NODES.numberNode(600.5), NODES.nullNode());
        for (JsonNode value : invalid) {
            try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                    "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm -rf /tmp/x", value))),
                    "mr-run-1-t2", List.of(textReply("已修正。")))), List.of())) {
                StartedRun run = fixture.startRun("清理临时目录。");
                assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
                ToolResult rejected = fixture.store.readToolProgress("reply-run-1-t1").getFirst().result()
                        .orElseThrow();
                assertEquals(ToolResult.Status.FAILURE, rejected.status());
                assertTrue(rejected.output().contains("timeoutSeconds"), rejected.output());
                assertTrue(rejected.output().contains("1 到 " + MAX_SHELL_TIMEOUT_SECONDS), rejected.output());
                assertTrue(fixture.authorizations.findApproval("call-run-1-t1-b0").isEmpty());
                assertTrue(fixture.store.readToolProgress("reply-run-1-t1").getFirst().attempts().isEmpty());
                assertTrue(fixture.sandbox.events().stream().noneMatch(event -> event.startsWith("execute:")));
            }
        }
    }

    /**
     * 逐次授权通过的 Shell 调用保留显式声明的时限。
     */
    @Test
    void approvedShellKeepsExplicitTimeout() throws Exception {
        try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm -rf /tmp/x",
                        NODES.numberNode(120)))),
                "mr-run-1-t2", List.of(textReply("完成。")))), List.of())) {
            StartedRun run = fixture.startRun("清理临时目录。");
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.advance(run));
            assertTrue(fixture.sandbox.events().stream().noneMatch(event -> event.startsWith("execute:")));
            assertTrue(fixture.store.readToolProgress("reply-run-1-t1").getFirst().attempts().isEmpty());
            assertTrue(fixture.authorizations.findApproval("call-run-1-t1-b0").isPresent());

            fixture.authorizations.saveDecision("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
            assertEquals(List.of(Duration.ofSeconds(120)), fixture.sandbox.executionTimeouts("call-run-1-t1-b0"));
            assertEquals(1, fixture.store.readToolProgress("reply-run-1-t1").getFirst().attempts().size());
        }
    }

    /**
     * 已有启动记录的安全调用恢复重放时复用持久化调用块中的原限时，每次尝试独立计时。
     */
    @Test
    void replayReusesPersistedExplicitTimeout() throws Exception {
        try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                "mr-run-1-t2", List.of(textReply("完成。")))), List.of("cat notes.txt"))) {
            StartedRun run = fixture.startRun("读取文件。");
            String callId = seedStartedShell(fixture, run, 120);

            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
            assertEquals(List.of(Duration.ofSeconds(120)), fixture.sandbox.executionTimeouts(callId));
            assertEquals(2, fixture.store.readToolProgress("reply-" + run.runId() + "-t1").getFirst()
                    .attempts().size());
            assertTrue(fixture.store.readToolProgress("reply-" + run.runId() + "-t1").getFirst().result()
                    .isPresent());
        }
    }

    /**
     * 重启后下调 Shell 上限时，已启动过的安全调用仍按持久化原限时重放，不消耗额度失败。
     */
    @Test
    void replayUsesPersistedTimeoutWhenCurrentLimitIsLowered() throws Exception {
        try (TimeoutFixture fixture = new TimeoutFixture(script(Map.of(
                "mr-run-1-t2", List.of(textReply("完成。")))), List.of("cat notes.txt"), 600)) {
            StartedRun run = fixture.startRun("读取文件。");
            String callId = seedStartedShell(fixture, run, 120);
            fixture.reopen(60);

            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run));
            assertEquals(List.of(Duration.ofSeconds(120)), fixture.sandbox.executionTimeouts(callId));
            var progress = fixture.store.readToolProgress("reply-" + run.runId() + "-t1").getFirst();
            assertEquals(2, progress.attempts().size());
            assertEquals(ToolResult.Status.SUCCESS, progress.result().orElseThrow().status());
        }
    }

    /**
     * 写入一条已启动且缺少结果的 Shell 调用断点。
     *
     * @param fixture 测试设施
     * @param run 目标 run
     * @param timeoutSeconds 原调用显式声明的时限
     * @return 该调用的持久 ID
     */
    private static String seedStartedShell(TimeoutFixture fixture, StartedRun run, int timeoutSeconds) {
        String runId = run.runId();
        String callId = "call-" + runId + "-t1-b0";
        List<SessionMessage> pending = fixture.store.readPendingExecutorMessages(runId);
        fixture.store.saveExecutorTurn(new ModelRequest("mr-" + runId + "-t1", runId, Optional.empty(), 1,
                new ModelInput(fixture.settings.executor().modelOptions().base(), "固定输入", List.of(), List.of())),
                pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
        String replyId = "reply-" + runId + "-t1";
        ObjectNode arguments = args("{\"command\":\"cat notes.txt\",\"timeoutSeconds\":" + timeoutSeconds + "}");
        ModelAttemptFixture.saveReply(fixture.database, new StoredModelReply(replyId, "mr-" + runId + "-t1",
                new Message(Message.Role.ASSISTANT, List.of(
                        new ToolCallBlock("provider-shell", "shell", arguments)), Optional.empty()),
                List.of(new ToolCall(callId, replyId, 0))), Optional.empty());
        Sandbox.Registration registration = new Sandbox.Registration("sandbox-1", runId, "execution-1",
                "container-1", "test-image", Optional.empty());
        fixture.store.saveSandboxRegistration(new Sandbox.Environment(registration, fixture.workspace, List.of(),
                List.of(), Optional.empty()));
        fixture.store.recordToolAttempt(new ToolAttempt(callId, Optional.of("sandbox-1"), 1, Instant.now()));
        return callId;
    }

    // ------------------------------------------------------------------ fixture

    /**
     * 建立 Shell 限时验收所需的存储、替身与循环。每个实例使用独立的数据库和 Workspace。
     * {@link #reopen(int)} 可在同一数据库上按新的 Shell 上限重建执行实例。
     */
    private final class TimeoutFixture implements AutoCloseable {

        /** 测试使用的数据库文件。 */
        private final Path databaseFile;

        /** 本设施使用的 Workspace。 */
        private final Path workspace;

        /** 本设施使用的固定模型脚本。 */
        private final Map<String, List<AttemptResult>> script;

        /** 本 Workspace 预授权的离线 Shell 完整命令。 */
        private final List<String> preapprovedCommands;

        /** 当前数据库句柄。 */
        private SqliteDatabase database;

        /** 当前执行存储。 */
        private SqliteExecutionStore store;

        /** 当前逐次授权存储。 */
        private ToolAuthorizationStore authorizations;

        /** 当前记录执行时限的可控 Sandbox。 */
        private RecordingSandbox sandbox;

        /** 当前 Coding 工具集，同时提供参数解析、恢复策略与显式时限。 */
        private StandardCodingTools tools;

        /** 当前循环使用的本地设置。 */
        private AgentRuntimeSettings settings;

        /** 当前停止确认器。 */
        private EnvironmentStopper stopper;

        /** 当前执行循环。 */
        private StandardAgentLoop loop;

        /** 已受理消息的请求 ID 序号。 */
        private int requestSequence;

        /**
         * 使用默认 Shell 上限创建测试设施。
         *
         * @param script 按请求 ID 排列的固定模型结果
         * @param preapprovedCommands 本 Workspace 预授权的离线 Shell 完整命令
         * @throws IOException 无法创建工作目录
         */
        private TimeoutFixture(Map<String, List<AttemptResult>> script, List<String> preapprovedCommands)
                throws IOException {
            this(script, preapprovedCommands, MAX_SHELL_TIMEOUT_SECONDS);
        }

        /**
         * 创建测试设施。
         *
         * @param script 按请求 ID 排列的固定模型结果
         * @param preapprovedCommands 本 Workspace 预授权的离线 Shell 完整命令
         * @param maxShellTimeoutSeconds 本次工具集允许的 Shell 显式时限上限（秒）
         * @throws IOException 无法创建工作目录
         */
        private TimeoutFixture(Map<String, List<AttemptResult>> script, List<String> preapprovedCommands,
                int maxShellTimeoutSeconds) throws IOException {
            fixtureSequence += 1;
            workspace = folder.resolve("workspace-" + fixtureSequence);
            Files.createDirectories(workspace);
            databaseFile = folder.resolve("store-" + fixtureSequence + ".db");
            this.script = script;
            this.preapprovedCommands = preapprovedCommands;
            open(maxShellTimeoutSeconds);
        }

        /**
         * 在当前数据库上按新的 Shell 上限重建执行实例，模拟服务重启与配置调整。
         *
         * @param maxShellTimeoutSeconds 重启后工具集允许的 Shell 显式时限上限（秒）
         */
        private void reopen(int maxShellTimeoutSeconds) {
            stopper.close();
            database.close();
            open(maxShellTimeoutSeconds);
        }

        /**
         * 打开数据库并装配工具集、设置与执行循环。
         *
         * @param maxShellTimeoutSeconds 本次工具集允许的 Shell 显式时限上限（秒）
         */
        private void open(int maxShellTimeoutSeconds) {
            database = SqliteDatabase.open(databaseFile);
            store = database.executionStore();
            authorizations = database.toolAuthorizationStore();
            sandbox = new RecordingSandbox();
            stopper = new EnvironmentStopper(sandbox, Duration.ofSeconds(5), List.of(Duration.ofMillis(1)),
                    wait -> {
                    });
            tools = new StandardCodingTools(maxShellTimeoutSeconds);
            Map<Path, List<String>> preapproved = preapprovedCommands.isEmpty() ? Map.of()
                    : Map.of(workspace, preapprovedCommands);
            ExecutionModelOptions modelOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "test-database");
            var limits = new Limits(100000, 80000, 4000);
            settings = new AgentRuntimeSettings(8, 2,
                    new RoleSettings("在当前 Workspace 内处理用户请求。", limits, modelOptions,
                            TestCatalogs.executor(tools.definitions())),
                    new RoleSettings("独立 Verifier。", limits, modelOptions,
                            TestCatalogs.verifier(tools.definitions())),
                    "test-image", Map.of(), DEFAULT_TIMEOUT);
            ScriptedModelAdapter adapter = new ScriptedModelAdapter(script, textReply("默认回复"));
            SandboxToolExecutor sandboxTools = new SandboxToolExecutor(store, authorizations,
                    sandbox, new CodingToolAuthorizationPolicy(tools, preapproved), tools, tools, stopper,
                    settings::workspaceExecution, settings.toolTimeout(), FaultHook.NONE);
            loop = new StandardAgentLoop(store,
                    new ModelCalls(adapter, database.modelAttemptStore()),
                    new LinearContextAssembler(database.historyReader()), unusedCompactor(),
                    new HarnessContextTools(database.historyReader()), sandboxTools, stopper,
                    settings.modelRetryLimit(),
                    database.verificationStore(), TaskTestSupport.maintainer(), TaskTestSupport.tools(database),
                    Duration.ZERO);
        }

        /**
         * 创建会话、受理首条消息并启动 run。
         *
         * @param body 用户消息正文
         * @return 已启动的 run 及其执行描述
         */
        private StartedRun startRun(String body) {
            Session session = TaskSessions.create(database, workspace);
            requestSequence += 1;
            MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), "request-" + requestSequence,
                    body, 8));
            assertEquals(StartResult.STARTED, store.tryStartRun(receipt.runId()));
            return new StartedRun(receipt.runId(), new Execution(session.id(), receipt.runId(), Optional.empty(),
                    workspace, 8, workspace, settings.executor()));
        }

        /**
         * 推进 run 直到循环交出控制权。
         *
         * @param run 本次推进的 run
         * @return 循环停止的原因
         * @throws InterruptedException 模型、工具或环境操作被中断
         */
        private StopReason advance(StartedRun run) throws InterruptedException {
            return loop.run(run.execution(), update -> {
            });
        }

        /**
         * 关闭停止确认器与数据库。
         */
        @Override
        public void close() {
            stopper.close();
            database.close();
        }
    }

    /**
     * 保存一次测试启动的 run 身份。
     *
     * @param runId run ID
     * @param execution 本次推进使用的执行描述
     */
    private record StartedRun(String runId, Execution execution) {
    }

    /**
     * 构造不应被触发的压缩器，本类只验证工具限时。
     *
     * @return 被调用时直接失败的压缩器
     */
    private static ContextCompactor unusedCompactor() {
        return (execution, maxAttempts) -> {
            throw new AssertionError("工具限时验收不应触发上下文压缩");
        };
    }

    /**
     * 构造只有正文的助手回复。
     *
     * @param text 回复正文
     * @return 可提交的完整回复
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造含指定工具调用块的助手回复。
     *
     * @param blocks 按顺序排列的工具调用块
     * @return 可提交的完整回复
     */
    private static Success replyWithCalls(ToolCallBlock... blocks) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 返回按请求 ID 排列的固定脚本。
     *
     * @param results 固定模型结果
     * @return 同一份映射
     */
    private static Map<String, List<AttemptResult>> script(Map<String, List<AttemptResult>> results) {
        return results;
    }

    /**
     * 构造一条 Shell 调用块。
     *
     * @param providerId 供应商调用 ID
     * @param command 命令正文
     * @param timeoutSeconds 显式时限参数，为空表示省略该字段
     * @return Shell 调用块
     */
    private static ToolCallBlock shellCall(String providerId, String command, JsonNode timeoutSeconds) {
        ObjectNode arguments = NODES.objectNode().put("command", command);
        if (timeoutSeconds != null) {
            arguments.set("timeoutSeconds", timeoutSeconds);
        }
        return new ToolCallBlock(providerId, "shell", arguments);
    }

    /**
     * 解析测试中写出的 JSON 对象。
     *
     * @param json 完整 JSON 对象文本
     * @return 可用于构造工具调用参数的对象节点
     */
    private static ObjectNode args(String json) {
        try {
            return new JsonMapper().readValue(json, ObjectNode.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid fixture JSON object", invalid);
        }
    }

    /**
     * 提取受理回执，冲突结果直接失败。
     *
     * @param acceptance 受理结果
     * @return 稳定回执
     */
    private static MessageReceipt receipt(MessageAcceptance acceptance) {
        if (acceptance instanceof MessageReceipt receipt) {
            return receipt;
        }
        throw new AssertionError("消息受理冲突");
    }

}
