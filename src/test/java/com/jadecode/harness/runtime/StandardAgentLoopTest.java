package com.jadecode.harness.runtime;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.LinearContextAssembler;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用固定脚本模型与真实 SQLite 验证执行循环的模型请求推进：
 * 输入快照与消息关联、尝试登记与重试、额度检查、中断传播和最终答复边界。
 */
class StandardAgentLoopTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 占位 Sandbox，模型请求推进不应触碰环境操作。 */
    private final Sandbox unusedSandbox = new Sandbox() {

        @Override
        public CreationResult create(Environment environment) {
            throw new AssertionError("模型请求推进不创建环境");
        }

        @Override
        public Optional<Observation> find(String containerName) {
            throw new AssertionError("模型请求推进不查询环境");
        }

        @Override
        public WorkerResult execute(Registration registration, String toolCallId, ToolCallBlock block,
                java.time.Duration timeout, int excerptChars,
                Optional<com.jadecode.harness.tool.FileEditIntentStore.Intent> edit) {
            throw new AssertionError("模型请求推进不执行工具");
        }

        @Override
        public void stop(Registration registration) {
            throw new AssertionError("模型请求推进不停止环境");
        }

        @Override
        public void remove(Registration registration) {
            throw new AssertionError("模型请求推进不清理环境");
        }
    };

    /**
     * 组装新请求并提交一条纯文本回复，断言输入包含系统指令、用户正文和实时片段身份。
     */
    @Test
    void assemblesRequestCommitsReplyAndStopsAtFinalReply() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of("mr-run-1-t1",
                List.of(textReply("已创建文件。"))), textReply("默认回复")))) {
            StartedRun started = fixture.startRun("创建 notes.txt。", 8);
            List<ModelUpdate> updates = new CopyOnWriteArrayList<>();
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), updates::add));
            // 输入快照与消息关联已提交，回复计入额度
            var progress = fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow();
            assertEquals(1, progress.attemptCount());
            assertTrue(progress.reply().isPresent());
            assertEquals(1, fixture.store().countCommittedExecutorReplies(started.runId()));
            ModelInput input = progress.request().input();
            assertEquals("在当前 Workspace 内处理用户请求。", input.systemInstructions());
            assertEquals(List.of("创建 notes.txt。"), input.messages().stream()
                    .filter(message -> message.role() == Message.Role.USER).flatMap(message -> message.content()
                            .stream())
                    .filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                    .map(TextBlock::text).toList());
            // 消息记录了实际纳入的模型请求
            var message = fixture.database().historyReader().readHistory(started.sessionId()).orElseThrow()
                    .messages().getFirst().value();
            assertEquals("mr-run-1-t1", message.includedModelRequestId().orElseThrow());
            // 实时片段按请求与尝试身份转发
            assertEquals(1, updates.size());
            assertEquals("mr-run-1-t1", updates.getFirst().modelRequestId());
            assertEquals(1, updates.getFirst().attemptNumber());
        }
    }

    /**
     * 可重试错误沿用原输入再次尝试，尝试次数跨请求累计，成功后只保存一份回复。
     */
    @Test
    void retryableFailuresReuseSnapshotAndAccumulateAttempts() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of("mr-run-1-t1",
                List.of(new Failure(FailureKind.REQUEST_FAILED, true, "临时故障", Optional.empty()), textReply("恢复后完成。"))),
                textReply("默认回复")))) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            List<ModelUpdate> updates = new CopyOnWriteArrayList<>();
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), updates::add));
            var progress = fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow();
            assertEquals(2, progress.attemptCount());
            assertEquals("恢复后完成。", ((TextBlock) progress.reply().orElseThrow().message().content().getFirst())
                    .text());
            // 两次尝试共用同一份输入快照，片段只随成功的尝试交付并携带其尝试序号
            assertEquals(List.of(2), updates.stream().map(ModelUpdate::attemptNumber).toList());
            assertEquals(1, fixture.store().countCommittedExecutorReplies(started.runId()));
        }
    }

    /**
     * 重试耗尽时中止 run 并保留已累计的尝试记录，资格随终态释放。
     */
    @Test
    void retryExhaustionAbortsRunWithCommittedAttempts() throws Exception {
        List<ModelRequest> attempted = new CopyOnWriteArrayList<>();
        try (RuntimeFixture fixture = new RuntimeFixture((request, attempt, onUpdate) -> {
            attempted.add(request);
            return new Failure(FailureKind.STREAM_INTERRUPTED, true, "断流", Optional.empty());
        })) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            assertEquals(StopReason.ABORTED, fixture.loop().run(started.execution(), update -> {
            }));
            Run aborted = fixture.store().findRun(started.runId()).orElseThrow().run();
            assertEquals(Run.Status.ABORTED, aborted.status());
            assertTrue(aborted.reason().orElseThrow().contains("重试耗尽"));
            assertEquals(2, fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow()
                    .attemptCount());
            assertEquals(2, attempted.size());
            // 中止终态释放 Workspace 写入资格
            assertTrue(fixture.store().readExecutionOccupancy(started.runId()).orElseThrow()
                    .workspaceHolderRunId().isEmpty());
        }
    }

    /**
     * 重启后发现请求尝试已耗尽时不再次发起调用，直接记录原因并中止。
     */
    @Test
    void restartedRequestAbortsWhenAttemptsAlreadyExhausted() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of(),
                new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("不应到达")), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty())))) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            // 预先保存请求并累计两次尝试，模拟重启前已耗尽
            String requestId = "mr-run-1-t1";
            fixture.store().saveExecutorTurn(new ModelRequest(requestId, started.runId(), Optional.empty(),
                    1, fixtureInput()), List.of(started.messageId()), Optional.empty(), Optional.empty());
            ModelAttemptFixture.start(fixture.database(), requestId);
            ModelAttemptFixture.start(fixture.database(), requestId);
            List<String> attempted = new CopyOnWriteArrayList<>();
            ModelAdapter recording = (request, attempt, onUpdate) -> {
                attempted.add(request.id());
                return textReply("不应到达");
            };
            StandardAgentLoop loop = new StandardAgentLoop(fixture.store(),
                    fixture.database().toolAuthorizationStore(),
                    new ModelCalls(recording, fixture.database().modelAttemptStore()), fixture.assembler(),
                    unusedCompactor(),
                    new HarnessContextTools(fixture.database().historyReader()),
                    unusedSandbox,
                    (block, mode, workspace) -> new ToolAuthorizationPolicy.Execute(), fixture.tools(),
                    fixture.tools(), fixture.stopper(), fixture.settings(), fixture.database().verificationStore(),
                    TaskTestSupport.maintainer(),
                    TaskTestSupport.tools(fixture.database()), TaskTestSupport.DEFAULT_SETTINGS, FaultHook.NONE);
            assertEquals(StopReason.ABORTED, loop.run(started.execution(), update -> {
            }));
            assertTrue(attempted.isEmpty());
            assertEquals(Run.Status.ABORTED, fixture.store().findRun(started.runId()).orElseThrow().run().status());
        }
    }

    /**
     * 不可重试错误在首次失败后立即中止并记录原因。
     */
    @Test
    void nonRetryableFailureAbortsImmediately() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of("mr-run-1-t1",
                List.of(new Failure(FailureKind.INVALID_RESPONSE, false, "协议结构错误", Optional.empty()))),
                textReply("默认")))) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            assertEquals(StopReason.ABORTED, fixture.loop().run(started.execution(), update -> {
            }));
            Run aborted = fixture.store().findRun(started.runId()).orElseThrow().run();
            assertTrue(aborted.reason().orElseThrow().contains("模型请求失败"));
            assertEquals(1, fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow()
                    .attemptCount());
        }
    }

    /**
     * 已收尾的工具批次之后需要新请求时才检查额度：额度用尽即中止，未用尽则继续下一轮。
     */
    @Test
    void quotaExhaustionAbortsOnlyWhenNewReplyNeeded() throws Exception {
        List<String> attempted = new CopyOnWriteArrayList<>();
        ModelAdapter recording = (request, attempt, onUpdate) -> {
            attempted.add(request.id());
            return textReply("完成。");
        };
        try (RuntimeFixture fixture = new RuntimeFixture(recording)) {
            // 额度随首条回复用尽的 run：批次收尾后需要新请求时在发起前中止
            StartedRun exhausted = fixture.startRun("处理文件。", 1);
            settleSingleCallBatch(fixture, exhausted);
            assertEquals(StopReason.ABORTED, fixture.loop().run(exhausted.execution(), update -> {
            }));
            assertTrue(attempted.isEmpty());
            assertTrue(fixture.store().findRun(exhausted.runId()).orElseThrow().run().reason().orElseThrow()
                    .contains("额度已用尽"));
            // 额度未用尽的 run：从已收尾批次继续组装第二个请求并提交最终答复
            StartedRun within = fixture.startRun("继续处理。", 2);
            settleSingleCallBatch(fixture, within);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(within.execution(), update -> {
            }));
            assertEquals(List.of("mr-" + within.runId() + "-t2"), attempted);
        }
    }

    /**
     * 已登记的中止意图优先于模型推进，循环直接完成中止流程。
     */
    @Test
    void abortIntentIsCompletedBeforeAdvancing() throws Exception {
        List<String> attempted = new CopyOnWriteArrayList<>();
        try (RuntimeFixture fixture = new RuntimeFixture((request, attempt, onUpdate) -> {
            attempted.add(request.id());
            return textReply("不应到达");
        })) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            assertTrue(fixture.store().recordAbortIntent(started.runId(), "用户取消").isPresent());
            assertEquals(StopReason.ABORTED, fixture.loop().run(started.execution(), update -> {
            }));
            assertTrue(attempted.isEmpty());
            Run aborted = fixture.store().findRun(started.runId()).orElseThrow().run();
            assertEquals(Run.Status.ABORTED, aborted.status());
            assertEquals(Optional.of("用户取消"), aborted.reason());
        }
    }

    /**
     * 尝试期间被中断时不提交部分回复，run 保持进行中供恢复重试。
     */
    @Test
    void interruptedAttemptPropagatesWithoutPartialCommit() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture((request, attempt, onUpdate) -> {
            throw new InterruptedException("测试中断");
        })) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            assertThrows(InterruptedException.class, () -> fixture.loop().run(started.execution(), update -> {
            }));
            var progress = fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow();
            assertEquals(1, progress.attemptCount());
            assertTrue(progress.reply().isEmpty());
            assertEquals(Run.Status.RUNNING, fixture.store().findRun(started.runId()).orElseThrow().run().status());
        }
    }

    /**
     * 中断后重开数据库时，重试沿用完整输入及旧额度，同一 Run 的下一轮才使用新额度。
     *
     * @throws Exception 受理、模型推进或读取数据库失败
     */
    @Test
    void retryUsesSavedOutputLimitAfterRestartAndNextTurnUsesCurrentLimit() throws Exception {
        StartedRun started;
        ModelRequest savedRequest;
        try (RuntimeFixture first = new RuntimeFixture((request, attempt, onUpdate) -> {
            assertEquals(32_768, request.input().options().maxOutputTokens());
            assertEquals(1, attempt);
            throw new InterruptedException("测试中断");
        }, 32_768)) {
            started = first.startRun("处理文件。", 8);
            assertThrows(InterruptedException.class, () -> first.loop().run(started.execution(), update -> {
            }));
            savedRequest = first.store().readLatestExecutorTurn(started.runId()).orElseThrow().request();
        }

        List<ModelRequest> sent = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        try (RuntimeFixture restarted = new RuntimeFixture((request, attempt, onUpdate) -> {
            sent.add(request);
            attempts.add(attempt);
            if (request.turnNumber() == 1) {
                // 此工具不在目录中，Loop 会交回失败结果并生成同一个 Run 的下一份请求。
                return new Success(new Message(Message.Role.ASSISTANT,
                        List.of(new ToolCallBlock("test-call", "unavailable_tool",
                                JsonNodeFactory.instance.objectNode())),
                        Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
            }
            return textReply("已处理。");
        }, 16_384)) {
            Execution execution = new Execution(started.sessionId(), started.runId(), Optional.empty(),
                    started.workspace(), started.execution().replyLimit(), started.workspace(),
                    restarted.settings().executor());
            assertEquals(StopReason.FINAL_REPLY, restarted.loop().run(execution, update -> {
            }));
            assertEquals(2, sent.size());
            assertEquals(savedRequest, sent.get(0));
            assertEquals(32_768, sent.get(0).input().options().maxOutputTokens());
            assertEquals(16_384, sent.get(1).input().options().maxOutputTokens());
            assertEquals(List.of(2, 1), attempts);
            assertEquals(sent.get(1),
                    restarted.store().readLatestExecutorTurn(started.runId()).orElseThrow().request());
        }
    }

    /**
     * 重启后已有无调用的完整回复时直接按最终答复返回，不再发起模型调用。
     */
    @Test
    void resumedReplyWithoutToolsCompletesWithFinalReply() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of(),
                textReply("不应到达")))) {
            StartedRun started = fixture.startRun("处理文件。", 8);
            String requestId = "mr-run-1-t1";
            fixture.store().saveExecutorTurn(new ModelRequest(requestId, started.runId(), Optional.empty(),
                    1, fixtureInput()), List.of(started.messageId()), Optional.empty(), Optional.empty());

            ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply("reply-run-1-t1", requestId,
                    new Message(Message.Role.ASSISTANT, List.of(new TextBlock("此前完成。")), Optional.empty()),
                    List.of()), Optional.empty());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            assertEquals(1, fixture.store().countCommittedExecutorReplies(started.runId()));
        }
    }

    /**
     * 到达模型请求边界时按会话顺序纳入待处理消息，消息记录实际纳入位置。
     */
    @Test
    void pendingMessagesAreIncludedAtRequestBoundary() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(script(Map.of("mr-run-1-t1",
                List.of(textReply("已处理两份要求。"))), textReply("默认")))) {
            StartedRun started = fixture.startRun("第一份要求。", 8);
            receipt(fixture.store().acceptUserMessage(started.sessionId(), "request-2", "第二份要求。", 8));
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            ModelInput input = fixture.store().readLatestExecutorTurn(started.runId()).orElseThrow()
                    .request().input();
            assertEquals(List.of("第一份要求。", "第二份要求。"), input.messages().stream()
                    .flatMap(message -> message.content().stream()).filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).map(TextBlock::text).toList());
            var messages = fixture.database().historyReader().readHistory(started.sessionId()).orElseThrow()
                    .messages();
            assertTrue(messages.stream().allMatch(
                    message -> message.value().includedModelRequestId().orElseThrow().equals("mr-run-1-t1")));
            assertTrue(fixture.store().readPendingExecutorMessages(started.runId()).isEmpty());
        }
    }

    /**
     * 构造一个固定脚本适配器。
     *
     * @param results 每个请求按尝试序号排列的结果
     * @param fallback 请求未登记或序号超出时使用的结果
     * @return 按请求位置交付结果的适配器
     */
    private static ScriptedModelAdapter script(Map<String, List<AttemptResult>> results, AttemptResult fallback) {
        return new ScriptedModelAdapter(results, fallback);
    }

    /**
     * 构造一条纯文本完整回复。
     *
     * @param text 回复正文
     * @return 助手角色的文本回复
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 读取受理回执中的稳定回执部分。
     *
     * @param acceptance 受理结果
     * @return 首次受理的稳定回执
     */
    private static MessageReceipt receipt(ExecutionStore.MessageAcceptance acceptance) {
        return assertInstanceOf(MessageReceipt.class, acceptance);
    }

    /**
     * 预先提交一条已收尾的单调用批次，供额度断点测试定位。
     *
     * @param fixture 测试使用的存储与循环设施
     * @param started 已启动的 run 及其身份
     */
    private static void settleSingleCallBatch(RuntimeFixture fixture, StartedRun started) {
        String requestId = "mr-" + started.runId() + "-t1";
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, started.runId(), Optional.empty(), 1,
                fixtureInput()), List.of(started.messageId()), Optional.empty(), Optional.empty());
        String replyId = "reply-" + started.runId() + "-t1";
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("path", "notes.txt");
        ToolCallBlock block = new ToolCallBlock("provider-read", "read_file", arguments);
        ToolCall call = new ToolCall("call-" + started.runId() + "-t1-b0", replyId, 0);
        ModelAttemptFixture.saveReply(fixture.database(),
                new StoredModelReply(replyId, requestId, new Message(Message.Role.ASSISTANT,
                        List.of(block), Optional.empty()), List.of(call)),
                Optional.empty());
        fixture.store().saveToolResult(new ToolResult(call.id(), ToolResult.Status.SUCCESS, "读取完成。",
                ToolResult.Source.WORKER, Optional.empty()));
    }

    /**
     * 构造保存输入快照所需的最小模型输入。
     *
     * @return 含供应商路由与系统指令的输入
     */
    private static ModelInput fixtureInput() {
        return new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "在当前 Workspace 内处理用户请求。",
                List.of(), List.of());
    }

    /**
     * 保存一次测试建立的存储、组装替身与循环。
     * 关闭时释放数据库连接。
     */
    private final class RuntimeFixture implements AutoCloseable {

        /** 测试使用的真实 SQLite 数据库。 */
        private final SqliteDatabase database;

        /** 测试使用的执行存储。 */
        private final SqliteExecutionStore store;

        /** 线性上下文组装替身。 */
        private final LinearContextAssembler assembler;

        /** 待验证的执行循环。 */
        private final StandardAgentLoop loop;

        /** 循环使用的本地设置。 */
        private final AgentRuntimeSettings settings;

        /** 立即重试的停止确认器，模型请求推进不应触碰环境。 */
        private final EnvironmentStopper stopper;

        /** 提供恢复策略占位，模型请求推进不应触碰工具。 */
        private final StandardCodingTools tools = new StandardCodingTools(3600);

        /**
         * 为指定适配器建立测试设施。
         *
         * @param adapter 测试使用的模型适配器
         */
        private RuntimeFixture(ModelAdapter adapter) {
            this(adapter, 64);
        }

        /**
         * 用指定输出上限和适配器打开测试数据库并装配 Loop。
         *
         * @param adapter 测试使用的模型适配器
         * @param executorOutput Executor 当前配置的单请求输出上限
         */
        private RuntimeFixture(ModelAdapter adapter, int executorOutput) {
            database = SqliteDatabase.open(folder.resolve("store.db"));
            store = database.executionStore();
            assembler = new LinearContextAssembler(database.historyReader());
            ExecutionModelOptions executorOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), executorOutput,
                            Optional.empty()),
                    database.databaseId());
            ExecutionModelOptions verifierOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    database.databaseId());
            var limits = new Limits(100000, 80000, 4000);
            settings = new AgentRuntimeSettings(8, 2,
                    new RoleSettings("在当前 Workspace 内处理用户请求。", limits, executorOptions,
                            TestCatalogs.executor(List.of())),
                    new RoleSettings("独立 Verifier。", limits, verifierOptions,
                            TestCatalogs.verifier(List.of())),
                    "test-image", Map.of(), Duration.ofSeconds(30), 10);
            stopper = new EnvironmentStopper(unusedSandbox, Duration.ofSeconds(5), List.of(Duration.ofMillis(1)),
                    wait -> {
                    });
            loop = new StandardAgentLoop(store, database.toolAuthorizationStore(),
                    new ModelCalls(adapter, database.modelAttemptStore()), assembler,
                    unusedCompactor(),
                    new HarnessContextTools(database.historyReader()), unusedSandbox,
                    (block, mode, workspace) -> new ToolAuthorizationPolicy.Execute(), tools, tools, stopper,
                    settings, database.verificationStore(), TaskTestSupport.maintainer(),
                    TaskTestSupport.tools(database),
                    TaskTestSupport.DEFAULT_SETTINGS, FaultHook.NONE);
        }

        @Override
        public void close() {
            stopper.close();
            database.close();
        }

        /**
         * 创建会话、受理首条消息并启动 run。
         *
         * @param body 用户消息正文
         * @param replyLimit 本次执行使用的回复额度
         * @return 已启动的 run 及其身份
         */
        private StartedRun startRun(String body, int replyLimit) {
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), "request-1", body, 8));
            String runId = receipt.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            Execution execution = new Execution(session.id(), runId, Optional.empty(),
                    folder.resolve("workspace"), replyLimit, folder.resolve("workspace"),
                    settings.executor());
            return new StartedRun(session.id(), runId, receipt.messageId(), folder.resolve("workspace"), execution);
        }

        private SqliteDatabase database() {
            return database;
        }

        private SqliteExecutionStore store() {
            return store;
        }

        private LinearContextAssembler assembler() {
            return assembler;
        }

        private StandardAgentLoop loop() {
            return loop;
        }

        private AgentRuntimeSettings settings() {
            return settings;
        }

        private StandardCodingTools tools() {
            return tools;
        }

        private EnvironmentStopper stopper() {
            return stopper;
        }
    }

    /**
     * 保存一次测试启动的 run 身份。
     *
     * @param sessionId 会话 ID
     * @param runId run ID
     * @param messageId 首条消息 ID
     * @param workspace 会话使用的 Workspace
     * @param execution 本次推进使用的执行描述
     */
    private record StartedRun(String sessionId, String runId, String messageId, Path workspace,
            Execution execution) {
    }

    /**
     * 提供不应被触发的压缩器，模型请求推进的既有验收不涉及压缩。
     *
     * @return 被调用时直接失败的压缩器
     */
    private static ContextCompactor unusedCompactor() {
        return (execution, maxAttempts) -> {
            throw new AssertionError("模型请求推进不应触发上下文压缩");
        };
    }
}
