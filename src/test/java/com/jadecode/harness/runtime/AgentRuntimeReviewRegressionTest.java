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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.LinearContextAssembler;
import com.jadecode.harness.fixture.RecordingSandbox;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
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
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteToolAuthorizationStore;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationCoordinator;
import com.jadecode.harness.verifier.VerificationCoordinator.CompletionDecision;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Phaser;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * 验证运行推进和恢复期间的消息追加、审批唤醒、终态检查与环境停止确认。
 * 重启后沿用原环境及已用重放次数，已终结的 Run 不再进入执行循环。
 */
class AgentRuntimeReviewRegressionTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /**
     * 最终回复已提交、run 尚未完成时收到追加消息，续接应在原 run 组装下一次请求而不是重复交出旧回复。
     */
    @Test
    void appendedMessageAfterCommittedFinalReplyAssemblesNextRequest() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(
                "mr-run-1-t2", List.of(textReply("补充要求已处理。"))), 8, Runnable::run)) {
            Session session = fixture.createSession("workspace");
            MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                    "先给一个答复。", 8));
            String runId = first.runId();
            assertEquals(StartResult.STARTED, fixture.store.tryStartRun(runId));
            // 已提交纯文本回复，随后收到同 run 的追加消息
            fixture.commitTextReply(runId, "mr-run-1-t1", "reply-run-1-t1", "第一次答复。",
                    List.of(first.messageId()));
            receipt(fixture.store.acceptUserMessage(session.id(), "request-2", "还有一件事。", 8));
            Execution execution = new Execution(session.id(), runId, Optional.empty(),
                    folder.resolve("workspace"), 8, folder.resolve("workspace"),
                    fixture.settings.executor());
            // 续接组装下一次请求，而不是把旧回复再次当成最终答复
            assertEquals(StopReason.FINAL_REPLY, fixture.loop.run(execution, update -> {
            }));
            assertTrue(fixture.adapter.attempted().contains("mr-run-1-t2"));
            assertEquals(2, fixture.store.countCommittedExecutorReplies(runId));
            assertTrue(fixture.store.readPendingExecutorMessages(runId).isEmpty());
        }
    }

    /**
     * 重启恢复从同一状态续接时 run 能推进到完成，不会反复交出同一条旧回复。
     */
    @Test
    void restartWithPendingMessageCompletesInsteadOfRepeatedlyRescheduling() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "先给一个答复。", 8));
            runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(first.messageId()), Optional.empty(), Optional.empty());

            ModelAttemptFixture.saveReply(database,
                    new StoredModelReply("reply-run-1-t1", "mr-run-1-t1", textMessage("第一次答复。"),
                            List.of()),
                    Optional.empty());
            receipt(store.acceptUserMessage(session.id(), "request-2", "还有一件事。", 8));
        }
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("补充要求已处理。"))), 8,
                Runnable::run, file)) {
            fixture.runtime.recoverAfterRestart();
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runId));
            assertEquals(2, fixture.store.countCommittedExecutorReplies(runId));
            assertEquals(1, fixture.adapter.attempted().stream().filter("mr-run-1-t2"::equals).count());
            assertTrue(fixture.store.readPendingExecutorMessages(runId).isEmpty());
            assertEquals(Optional.empty(), Optional.ofNullable(sessionId).filter(id -> false));
        }
    }

    /**
     * 审批决定在推进任务尚未退出时提交，任务交回控制权后必须补跑一次并消费该决定。
     *
     * @throws Exception 审批、推进或等待异步任务退出失败
     */
    @Test
    void decisionCommittedWhileTaskRunningIsNotLost() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        TrackedExecutor tasks = new TrackedExecutor(pool);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            List<Integer> invocations = new CopyOnWriteArrayList<>();
            ModelAdapter unusedAdapter = (request, attempt, onUpdate) -> textReply("未使用");
            try (Fixture fixture = new Fixture(Map.of(), 8, tasks, folder.resolve("store.db"), unusedAdapter,
                    (execution, onUpdate) -> {
                        invocations.add(1);
                        if (invocations.size() == 1) {
                            entered.countDown();
                            try {
                                release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            return StopReason.WAITING_FOR_APPROVAL;
                        }
                        return StopReason.FINAL_REPLY;
                    })) {
                try {
                    Session session = fixture.createSession("workspace");
                    MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                            "执行清理。", 8));
                    String runId = first.runId();
                    assertEquals(StartResult.STARTED, fixture.store.tryStartRun(runId));
                    fixture.commitSingleCallReply(runId, "mr-run-1-t1", "reply-run-1-t1", "call-run-1-t1-b0",
                            shellCall("provider-shell"), List.of(first.messageId()));
                    fixture.authorizations.requestApproval("call-run-1-t1-b0", List.of());
                    // 推进任务进入循环后，审批决定在任务退出前提交
                    fixture.runtime.recoverAfterRestart();
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    fixture.runtime.decideToolCall("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
                    release.countDown();
                    await(() -> fixture.statusOf(runId) == Run.Status.COMPLETED);
                    // 旧任务退出后补跑一次，唤醒没有被丢弃
                    assertEquals(2, invocations.size());
                } finally {
                    release.countDown();
                    tasks.awaitQuiescent();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 恢复任务与审批决定唤醒同一个 Run。首个任务提交终态后，已登记的补跑不再进入 Loop，
     * 也不改变已提交的执行进度和会话回放。
     *
     * @param terminal 首个任务提交的完成或中止终态
     * @throws Exception 恢复、推进或关闭测试资源时失败
     */
    @ParameterizedTest
    @EnumSource(value = Run.Status.class, names = { "COMPLETED", "ABORTED" })
    void staleWakeAfterTerminalRunSkipsLoop(Run.Status terminal) throws Exception {
        ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("已处理。"))), 8,
                tasks::addLast)) {
            Session session = fixture.createSession("workspace");
            MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                    "处理临时目录。", 8));
            String runId = first.runId();
            String callId = "call-run-1-t1-b0";
            assertEquals(StartResult.STARTED, fixture.store.tryStartRun(runId));
            fixture.commitSingleCallReply(runId, "mr-run-1-t1", "reply-run-1-t1", callId,
                    shellCall("provider-shell"), List.of(first.messageId()));
            fixture.authorizations.requestApproval(callId, List.of());

            fixture.runtime.recoverAfterRestart();
            fixture.runtime.decideToolCall(callId, Decision.DENIED, Choice.DIRECTORY_ONCE);
            if (terminal == Run.Status.ABORTED) {
                assertEquals(Optional.of("用户取消"), fixture.runtime.requestAbort(runId, "用户取消"));
            }
            assertEquals(1, tasks.size());
            tasks.removeFirst().run();
            assertEquals(terminal, fixture.statusOf(runId));
            assertEquals(1, fixture.loopInvocations.get());

            var history = fixture.database.historyReader();
            var committed = history.readSnapshot(session.id()).orElseThrow();
            var progress = fixture.store.findRun(runId).orElseThrow();
            assertEquals(1, tasks.size());
            tasks.removeFirst().run();

            assertEquals(1, fixture.loopInvocations.get());
            assertEquals(progress, fixture.store.findRun(runId).orElseThrow());
            assertEquals(committed, history.readSnapshot(session.id()).orElseThrow());
            assertTrue(history.readUpdatesAfter(committed.cursor()).isEmpty());
            assertTrue(tasks.isEmpty());
        }
    }

    /**
     * 联网临时环境停止确认失败时，批次不得推进下一项，run 保持进行中并记录失败原因。
     */
    @Test
    void unconfirmedNetworkedStopBlocksNextCall() throws Exception {
        Path workspace = folder.resolve("workspace");
        ToolCallBlock networked = shellCallWithTargets("provider-net", "curl https://repo.example/v1",
                List.of("repo.example:443"));
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("已处理。"))), 8,
                Runnable::run, Map.of(workspace, List.of()))) {
            Session session = fixture.createSession("workspace");
            MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                    "下载后读取。", 8));
            String runId = first.runId();
            assertEquals(StartResult.STARTED, fixture.store.tryStartRun(runId));
            // 预先登记联网授权请求并批准，联网环境执行成功但停止确认持续失败
            fixture.commitTwoCallReply(runId, "mr-run-1-t1", "reply-run-1-t1", networked, readCall("provider-read"),
                    List.of(first.messageId()));
            fixture.authorizations.requestApproval("call-run-1-t1-b0", List.of("repo.example:443"));
            fixture.authorizations.saveDecision("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            fixture.sandbox.failStops(50);
            Execution execution = new Execution(session.id(), runId, Optional.empty(), workspace, 8, workspace,
                    fixture.settings.executor());
            assertEquals(StopReason.WAITING_FOR_SANDBOX_STOP, fixture.loop.run(execution, update -> {
            }));
            // 同批下一项没有启动记录，run 仍进行中且等待原因带具体失败原因
            assertEquals(0, fixture.store.readToolProgress("reply-run-1-t1").get(1).attempts().size());
            assertEquals(Run.Status.RUNNING, fixture.store.findRun(runId).orElseThrow().run().status());
            String reason = fixture.store.findRun(runId).orElseThrow().run().reason().orElseThrow();
            assertTrue(reason.contains("等待 Sandbox 停止确认"));
            assertTrue(reason.contains("Docker 不可达"));
            // Docker 恢复后再次推进：先确认遗留联网环境停止，再执行下一项
            fixture.sandbox.failStops(0);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop.run(execution, update -> {
            }));
            List<String> events = fixture.sandbox.events();
            int networkedStop = indexOfContaining(events, "stop:", "-net-call-run-1-t1-b0");
            int nextExecute = indexOfPrefix(events, "execute:call-run-1-t1-b1");
            assertTrue(networkedStop >= 0, events.toString());
            assertTrue(nextExecute > networkedStop, events.toString());
        }
    }

    /**
     * 正常完成前必须确认默认环境停止并清理，停止发生后才提交完成终态。
     */
    @Test
    void defaultSandboxStopsBeforeRunCompletes() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read")))), 8, Runnable::run)) {
            List<Run.Status> statusAtStop = new CopyOnWriteArrayList<>();
            Session session = fixture.createSession("workspace");
            MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                    "读取文件。", 8));
            String runId = first.runId();
            fixture.sandbox.observeStop(registration -> statusAtStop
                    .add(fixture.store.findRun(runId).orElseThrow().run().status()));
            fixture.runtime.submitMessage(session.id(), "request-2", "继续。");
            await(() -> fixture.statusOf(runId) == Run.Status.COMPLETED);
            assertEquals(List.of(Run.Status.RUNNING), statusAtStop);
            assertTrue(fixture.sandbox.events().stream().anyMatch(event -> event.startsWith("remove:")));
            // 完成后 Workspace 写入资格已释放
            assertTrue(fixture.store.readExecutionOccupancy(runId).orElseThrow().workspaceHolderRunId()
                    .isEmpty());
        }
    }

    /**
     * 停止操作超时后不响应中断时，不得开始第二次尝试，等待原因记录该具体情形。
     */
    @Test
    void stopAttemptsNeverOverlapAfterTimeout() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read")))), 8, Runnable::run)) {
            Session session = fixture.createSession("workspace");
            MessageReceipt first = receipt(fixture.store.acceptUserMessage(session.id(), "request-1",
                    "读取文件。", 8));
            String runId = first.runId();
            assertEquals(StartResult.STARTED, fixture.store.tryStartRun(runId));
            // 执行阶段成功，完成前的停止操作忽略中断并挂起
            fixture.sandbox.hangStops();
            Execution execution = new Execution(session.id(), runId, Optional.empty(),
                    folder.resolve("workspace"), 8, folder.resolve("workspace"),
                    fixture.settings.executor());
            long start = System.nanoTime();
            assertEquals(StopReason.WAITING_FOR_SANDBOX_STOP, fixture.loop.run(execution, update -> {
            }));
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();
            // 只发起一次停止，并且等待了该操作的实际退出时限
            assertEquals(1, fixture.sandbox.maxStopConcurrency());
            assertEquals(1, fixture.sandbox.events().stream()
                    .filter(event -> event.startsWith("stop:")).count());
            assertTrue(elapsedMillis >= 900, "应等待停止操作的实际退出时限，实际 " + elapsedMillis + " 毫秒");
            String reason = fixture.store.findRun(runId).orElseThrow().run().reason().orElseThrow();
            assertTrue(reason.contains("停止操作超时且未退出") || reason.contains("未在时限内退出"), reason);
            fixture.sandbox.releaseHangingStops();
        }
    }

    /**
     * 重启恢复沿用原登记环境的镜像重建默认环境，不采用当前设置中的新镜像。
     */
    @Test
    void restartRebuildsDefaultEnvironmentFromRegisteredDefinition() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "读取文件。", 8));
            runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(first.messageId()), Optional.empty(), Optional.empty());
            String replyId = "reply-run-1-t1";
            ToolCall read = new ToolCall("call-run-1-t1-b0", replyId, 0);
            ModelAttemptFixture.saveReply(database,
                    new StoredModelReply(replyId, "mr-run-1-t1", textMessageWith(readCall("p-read")),
                            List.of(read)),
                    Optional.empty());
            // 旧实例登记的环境使用 old-image，启动记录已提交但结果缺失
            store.saveSandboxRegistration(new Sandbox.Environment(new Registration("sb-old", runId, "execution-old",
                    "jadecodeii-sb-old", "old-image", Optional.empty()), folder.resolve("workspace"), List.of(),
                    List.of(), Optional.empty()));
            store.recordToolAttempt(
                    new ToolAttempt(read.id(), Optional.of("sb-old"), 1, Instant.parse("2026-01-01T00:00:00Z")));
        }
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("已读取。"))), 8,
                Runnable::run, file)) {
            // 当前设置为 test-image，恢复必须沿用原登记的 old-image
            Execution execution = new Execution(sessionId, runId, Optional.empty(), folder.resolve("workspace"),
                    8, folder.resolve("workspace"), fixture.settings.executor());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop.run(execution, update -> {
            }));
            assertTrue(fixture.sandbox.events().stream().anyMatch(event -> event.endsWith(":old-image")),
                    fixture.sandbox.events().toString());
            assertTrue(fixture.sandbox.events().stream().noneMatch(event -> event.endsWith(":test-image")));
        }
    }

    /**
     * 同一调用已有两次启动记录时恢复不再重放，按未知结果与批次尾部未执行项收尾。
     */
    @Test
    void restartDoesNotExceedAutomaticReplayBudget() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "读取文件。", 8));
            runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(first.messageId()), Optional.empty(), Optional.empty());
            String replyId = "reply-run-1-t1";
            ToolCall read = new ToolCall("call-run-1-t1-b0", replyId, 0);
            ToolCall second = new ToolCall("call-run-1-t1-b1", replyId, 1);
            ModelAttemptFixture.saveReply(database, new StoredModelReply(replyId, "mr-run-1-t1",
                    textMessageWith(readCall("p-first"), readCall("p-second")), List.of(read, second)),
                    Optional.empty());
            store.saveSandboxRegistration(new Sandbox.Environment(new Registration("sb-old", runId, "execution-old",
                    "jadecodeii-sb-old", "test-image", Optional.empty()), folder.resolve("workspace"), List.of(),
                    List.of(), Optional.empty()));
            // 两次启动记录都已提交，自动重放额度已经用完
            store.recordToolAttempt(
                    new ToolAttempt(read.id(), Optional.of("sb-old"), 1, Instant.parse("2026-01-01T00:00:00Z")));
            store.recordToolAttempt(
                    new ToolAttempt(read.id(), Optional.of("sb-old"), 2, Instant.parse("2026-01-01T00:00:01Z")));
        }
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("已处理。"))), 8,
                Runnable::run, file)) {
            Execution execution = new Execution(sessionId, runId, Optional.empty(), folder.resolve("workspace"),
                    8, folder.resolve("workspace"), fixture.settings.executor());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop.run(execution, update -> {
            }));
            List<ToolProgress> progress = fixture.store.readToolProgress("reply-run-1-t1");
            assertEquals(2, progress.getFirst().attempts().size());
            assertEquals(ToolResult.Status.OUTCOME_UNKNOWN, progress.getFirst().result().orElseThrow().status());
            assertEquals(ToolResult.Status.NOT_EXECUTED, progress.get(1).result().orElseThrow().status());
            assertTrue(fixture.sandbox.events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
        }
    }

    /**
     * 排队中的 run 可以取消：直接提交中止终态，同一 Session 的下一条消息创建新 run。
     */
    @Test
    void queuedRunAbortsDirectlyAndNextMessageStartsNewRun() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(
                "mr-run-2-t1", List.of(textReply("新 run 已处理。"))), 8, Runnable::run)) {
            Session holder = fixture.createSession("workspace");
            MessageReceipt holding = receipt(fixture.store.acceptUserMessage(holder.id(), "request-a",
                    "删除临时目录。", 8));
            // 占用方停在授权等待，保持 Workspace 写入资格
            assertEquals(StartResult.STARTED, fixture.store.tryStartRun(holding.runId()));
            fixture.commitSingleCallReply(holding.runId(), "mr-run-1-t1", "reply-run-1-t1", "call-run-1-t1-b0",
                    shellCall("provider-shell"), List.of(holding.messageId()));
            fixture.authorizations.requestApproval("call-run-1-t1-b0", List.of());
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.loop.run(new Execution(holder.id(),
                    holding.runId(), Optional.empty(), folder.resolve("workspace"), 8,
                    folder.resolve("workspace"), fixture.settings.executor()),
                    update -> {
                    }));
            // 同一 Workspace 的候选保持排队，取消后直接进入中止终态
            Session newcomer = fixture.createSession("workspace");
            String queued = receipt(fixture.store.acceptUserMessage(newcomer.id(), "request-b", "接着处理。", 8))
                    .runId();
            assertEquals(Run.Status.QUEUED, fixture.statusOf(queued));
            assertTrue(fixture.runtime.requestAbort(queued, "用户取消").isPresent());
            assertEquals(Run.Status.ABORTED, fixture.statusOf(queued));
            assertEquals(Optional.of("用户取消"), fixture.store.findRun(queued).orElseThrow().run().reason());
            // 下一条消息创建新 run，不与已中止的排队项合并
            String next = receipt(fixture.runtime.submitMessage(newcomer.id(), "request-c", "重新开始。")).runId();
            assertNotEquals(queued, next);
            assertEquals(Run.Status.QUEUED, fixture.statusOf(next));
        }
    }

    /**
     * 重启时已登记中止意图的排队 run 由恢复流程直接收尾，下一条消息创建新 run 并正常完成。
     */
    @Test
    void restartCompletesQueuedAbortIntent() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String queuedRunId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session newcomer = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = newcomer.id();
            MessageReceipt queued = receipt(store.acceptUserMessage(newcomer.id(), "request-b", "接着处理。", 8));
            queuedRunId = queued.runId();
            assertTrue(store.recordAbortIntent(queuedRunId, "重启前的取消").isPresent());
            assertEquals(Run.Status.QUEUED, store.findRun(queuedRunId).orElseThrow().run().status());
        }
        try (Fixture fixture = new Fixture(Map.of("mr-run-2-t1", List.of(textReply("新 run 已处理。"))), 8,
                Runnable::run, file)) {
            fixture.runtime.recoverAfterRestart();
            assertEquals(Run.Status.ABORTED, fixture.statusOf(queuedRunId));
            String next = receipt(fixture.runtime.submitMessage(sessionId, "request-c", "重新开始。")).runId();
            assertNotEquals(queuedRunId, next);
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(next));
        }
    }

    /**
     * 同一 Sandbox 同时只允许一次停止操作：上一次超时后仍未退出时，再次进入不发起新的停止。
     */
    @Test
    void repeatedStopConfirmationKeepsSingleOperation() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(), 8, Runnable::run)) {
            Sandbox.Registration registration = new Sandbox.Registration("sb-hang", "run-x", "exec-x",
                    "jadecodeii-sb-hang", "test-image", Optional.empty());
            fixture.sandbox.hangStops();
            EnvironmentStopper stopper = new EnvironmentStopper(fixture.sandbox, Duration.ofMillis(200),
                    List.of(Duration.ofMillis(10)), wait -> {
                    });
            try {
                // 第一次：超时后请求中断，操作仍挂起，本轮无法确认
                EnvironmentStopper.Confirmation first = stopper.stopConfirmed(registration);
                assertFalse(first.confirmed());
                assertTrue(first.detail().contains("超时且未退出"), first.detail());
                // 第二次：原操作仍在运行，不得再发起一次停止
                EnvironmentStopper.Confirmation second = stopper.stopConfirmed(registration);
                assertFalse(second.confirmed());
                assertTrue(second.detail().contains("仍在运行"), second.detail());
                assertEquals(1, fixture.sandbox.stopCount("jadecodeii-sb-hang"));
                assertEquals(1, fixture.sandbox.maxStopConcurrency());
                // 原操作退出后再次进入即确认成功，沿用其成功结果
                fixture.sandbox.releaseHangingStops();
                await(() -> fixture.sandbox.stopOperationsInFlight() == 0);
                // 停止操作线程还会执行清理并退出，留出短暂时间让占位句柄结算
                Thread.sleep(20);
                EnvironmentStopper.Confirmation third = stopper.stopConfirmed(registration);
                assertTrue(third.confirmed(), third.detail());
                assertEquals(1, fixture.sandbox.stopCount("jadecodeii-sb-hang"));
            } finally {
                fixture.sandbox.releaseHangingStops();
                stopper.close();
            }
        }
    }

    /**
     * 完成条件检查抛出异常时仍释放调度槽，随后的取消请求能够调度收尾任务并提交中止终态。
     *
     * @throws Exception 取消、推进或等待异步任务退出失败
     */
    @Test
    void completionCheckFailureStillReleasesSchedulingSlot() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        TrackedExecutor tasks = new TrackedExecutor(pool);
        try {
            CountDownLatch checked = new CountDownLatch(1);
            AtomicInteger checks = new AtomicInteger();
            VerificationCoordinator failingOnce = new VerificationCoordinator() {

                @Override
                public CompletionDecision checkCompletion(String runId) {
                    checks.incrementAndGet();
                    checked.countDown();
                    throw new IllegalStateException("完成条件检查失败");
                }

                @Override
                public void cleanupEnded(String runId) {
                    // 没有验收副本
                }

                @Override
                public void recoverCleanup() {
                    // 没有验收副本
                }
            };
            try (Fixture fixture = new Fixture(Map.of("mr-run-1-t1", List.of(textReply("已完成。"))), 8, tasks,
                    failingOnce)) {
                try {
                    Session session = fixture.createSession("workspace");
                    String runId = receipt(fixture.runtime.submitMessage(session.id(), "request-1", "处理文件。"))
                            .runId();
                    assertTrue(checked.await(10, TimeUnit.SECONDS));
                    // 任务因检查异常交回控制权，调度槽已释放：取消请求能够调度收尾任务
                    assertTrue(fixture.runtime.requestAbort(runId, "用户取消").isPresent());
                    await(() -> fixture.statusOf(runId) == Run.Status.ABORTED);
                    assertEquals(1, checks.get());
                } finally {
                    tasks.awaitQuiescent();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 首次登记后容器尚未创建就崩溃时，重建仍按该登记的定义使用原镜像。
     */
    @Test
    void registeredDefinitionDrivesRebuildEvenWithoutContainer() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "读取文件。", 8));
            runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(first.messageId()), Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-run-1-t1", "mr-run-1-t1",
                    textMessageWith(readCall("p-read")),
                    List.of(new ToolCall("call-run-1-t1-b0", "reply-run-1-t1", 0))), Optional.empty());
            // 登记已提交、容器尚未创建，随后进程崩溃
            store.saveSandboxRegistration(new Sandbox.Environment(
                    new Registration("sb-registered", runId, "execution-old",
                            "jadecodeii-sb-registered", "old-image", Optional.empty()),
                    folder.resolve("workspace"),
                    List.of(), List.of(), Optional.empty()));
        }
        try (Fixture fixture = new Fixture(Map.of("mr-run-1-t2", List.of(textReply("已读取。"))), 8,
                Runnable::run, file)) {
            Execution execution = new Execution(sessionId, runId, Optional.empty(), folder.resolve("workspace"),
                    8, folder.resolve("workspace"), fixture.settings.executor());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop.run(execution, update -> {
            }));
            assertTrue(fixture.sandbox.events().stream().anyMatch(event -> event.endsWith(":old-image")),
                    fixture.sandbox.events().toString());
            assertTrue(fixture.sandbox.events().stream().noneMatch(event -> event.endsWith(":test-image")));
        }
    }

    /**
     * 原登记镜像在本地缺失时，中止原因显示实际尝试使用的原镜像标识。
     */
    @Test
    void missingOriginalImageIsReportedInAbortReason() throws Exception {
        Path file = folder.resolve("store.db");
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "读取文件。", 8));
            runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(first.messageId()), Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-run-1-t1", "mr-run-1-t1",
                    textMessageWith(readCall("p-read")),
                    List.of(new ToolCall("call-run-1-t1-b0", "reply-run-1-t1", 0))), Optional.empty());
            store.saveSandboxRegistration(new Sandbox.Environment(
                    new Registration("sb-registered", runId, "execution-old",
                            "jadecodeii-sb-registered", "old-image", Optional.empty()),
                    folder.resolve("workspace"),
                    List.of(), List.of(), Optional.empty()));
        }
        try (Fixture fixture = new Fixture(Map.of(), 8, Runnable::run, file)) {
            fixture.sandbox.reportImageMissing();
            Execution execution = new Execution(sessionId, runId, Optional.empty(), folder.resolve("workspace"),
                    8, folder.resolve("workspace"), fixture.settings.executor());
            assertEquals(StopReason.ABORTED, fixture.loop.run(execution, update -> {
            }));
            String reason = fixture.store.findRun(runId).orElseThrow().run().reason().orElseThrow();
            assertTrue(reason.contains("缺少 Sandbox 镜像: old-image"), reason);
            assertTrue(!reason.contains("test-image"), reason);
        }
    }

    /**
     * 取消在途 run 且停止确认持续失败时，只按约定尝试一轮停止（首次加五次重试），
     * run 保留进行中状态与 Workspace 执行资格，等重启或后续事件再试。
     */
    @Test
    void canceledRunRunsSingleStopRetryRoundAndKeepsWorkspace() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch blocking = new CountDownLatch(1);
            ModelAdapter blockingAdapter = (request, attempt, onUpdate) -> {
                entered.countDown();
                blocking.await();
                return textReply("不应到达");
            };
            try (Fixture fixture = new Fixture(Map.of(), 8, pool, folder.resolve("store.db"), blockingAdapter, null,
                    Map.of(), new ConstantCoordinator(), 5)) {
                Session session = fixture.createSession("workspace");
                String runId = receipt(fixture.runtime.submitMessage(session.id(), "request-1", "读取文件。"))
                        .runId();
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                // 在途执行期间登记一个环境，模拟工具正在该环境中运行
                fixture.store.saveSandboxRegistration(new Sandbox.Environment(new Registration("sb-old", runId,
                        "execution-old", "jadecodeii-sb-old", "test-image", Optional.empty()),
                        folder.resolve("workspace"), List.of(), List.of(), Optional.empty()));
                fixture.sandbox.failStops(500);
                assertTrue(fixture.runtime.requestAbort(runId, "用户取消").isPresent());
                // 单线程执行器上连续两次静默等待：第一次确保推进任务退出，
                // 第二次确保它在退出时可能安排的收尾任务也已结束
                awaitExecutorQuiescent(pool);
                assertEquals(6, fixture.sandbox.stopCount("jadecodeii-sb-old"));
                assertEquals(Optional.of(runId),
                        fixture.store.readExecutionOccupancy(runId).orElseThrow().workspaceHolderRunId());
                assertEquals(Run.Status.RUNNING, fixture.statusOf(runId));
                assertTrue(fixture.store.findRun(runId).orElseThrow().run().reason().orElseThrow()
                        .contains("等待 Sandbox 停止确认"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 两个线程同时对同一登记确认停止时，占位检查与发起操作在同一临界区内完成，
     * 底层只出现一次停止操作。
     */
    @Test
    void concurrentStopConfirmationStartsSingleOperation() throws Exception {
        try (Fixture fixture = new Fixture(Map.of(), 8, Runnable::run)) {
            Sandbox.Registration registration = new Sandbox.Registration("sb-shared", "run-y", "exec-y",
                    "jadecodeii-sb-shared", "test-image", Optional.empty());
            fixture.sandbox.hangStops();
            EnvironmentStopper stopper = new EnvironmentStopper(fixture.sandbox, Duration.ofMillis(300),
                    List.of(Duration.ofMillis(1)), wait -> {
                    });
            ExecutorService callers = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<java.util.concurrent.Future<EnvironmentStopper.Confirmation>> results = new java.util.ArrayList<>();
                for (int index = 0; index < 2; index++) {
                    results.add(callers.submit(() -> {
                        start.await();
                        return stopper.stopConfirmed(registration);
                    }));
                }
                start.countDown();
                for (var result : results) {
                    assertFalse(result.get(30, TimeUnit.SECONDS).confirmed());
                }
                // 两个调用方都未确认，但底层只发起一次停止操作
                assertEquals(1, fixture.sandbox.stopCount("jadecodeii-sb-shared"));
                assertEquals(1, fixture.sandbox.maxStopConcurrency());
            } finally {
                fixture.sandbox.releaseHangingStops();
                callers.shutdownNow();
                stopper.close();
            }
        }
    }

    /**
     * 构造一条带调用块的完整回复。
     *
     * @param blocks 按内容块顺序排列的调用块
     * @return 助手角色的完整回复
     */
    private static Success replyWithCalls(ToolCallBlock... blocks) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造一条纯文本完整回复。
     *
     * @param text 回复正文
     * @return 助手角色的文本回复
     */
    private static Success textReply(String text) {
        return new Success(textMessage(text), TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造一条纯文本助手消息。
     *
     * @param text 回复正文
     * @return 助手消息
     */
    private static Message textMessage(String text) {
        return new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty());
    }

    /**
     * 构造一条带指定调用块的助手消息。
     *
     * @param blocks 按内容块顺序排列的调用块
     * @return 助手消息
     */
    private static Message textMessageWith(ToolCallBlock... blocks) {
        return new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty());
    }

    /**
     * 构造 read_file 调用块。
     *
     * @param providerId 供应商调用 ID
     * @return 读取 notes.txt 的调用块
     */
    private static ToolCallBlock readCall(String providerId) {
        return new ToolCallBlock(providerId, "read_file",
                JsonNodeFactory.instance.objectNode().put("path", "notes.txt"));
    }

    /**
     * 构造离线 shell 调用块。
     *
     * @param providerId 供应商调用 ID
     * @return 清理命令的调用块
     */
    private static ToolCallBlock shellCall(String providerId) {
        return new ToolCallBlock(providerId, "shell",
                JsonNodeFactory.instance.objectNode().put("command", "rm -rf /tmp/scratch"));
    }

    /**
     * 构造带联网目标的 shell 调用块。
     *
     * @param providerId 供应商调用 ID
     * @param command 命令正文
     * @param targets 申请的联网目标
     * @return 联网 Shell 调用块
     */
    private static ToolCallBlock shellCallWithTargets(String providerId, String command, List<String> targets) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("command", command);
        var nodes = JsonNodeFactory.instance.arrayNode();
        targets.forEach(nodes::add);
        arguments.set("networkTargets", nodes);
        return new ToolCallBlock(providerId, "shell", arguments);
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
     * 在单线程执行器上连续提交两个空任务并等待完成，确认队列中的所有任务都已结束。
     * 第一个空任务覆盖当前在途任务，第二个覆盖该任务在退出时可能追加的收尾任务。
     *
     * @param pool 待静默的单线程执行器
     * @throws Exception 等待任务完成时失败
     */
    private static void awaitExecutorQuiescent(ExecutorService pool) throws Exception {
        for (int round = 0; round < 2; round++) {
            pool.submit(() -> {
            }).get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * 查找第一项同时带指定前缀与片段的停止事件下标。
     *
     * @param events 事件列表
     * @param prefix 事件前缀
     * @param fragment 事件中须包含的片段
     * @return 匹配事件的下标，没有匹配时为一
     */
    private static int indexOfContaining(List<String> events, String prefix, String fragment) {
        for (int index = 0; index < events.size(); index++) {
            String event = events.get(index);
            if (event.startsWith(prefix) && event.contains(fragment)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 查找第一项带指定前缀的事件下标。
     *
     * @param events 事件列表
     * @param prefix 事件前缀
     * @return 匹配事件的下标，没有匹配时为一
     */
    private static int indexOfPrefix(List<String> events, String prefix) {
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).startsWith(prefix)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 构造保存输入快照所需的最小模型输入。
     *
     * @return 含供应商路由与系统指令的输入
     */
    private static ModelInput fixtureInput() {
        return new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "在当前 Workspace 内处理用户请求。", List.of(), List.of());
    }

    /**
     * 在限时内等待一个条件成立。
     *
     * @param condition 待成立的条件
     */
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待条件超时");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断", interrupted);
            }
        }
    }

    /**
     * 记录请求位置并按脚本交付结果的适配器。
     */
    private static final class RecordingAdapter implements ModelAdapter {

        /** 按请求位置交付结果的脚本适配器。 */
        private final ScriptedModelAdapter delegate;

        /** 实际发起过的请求 ID。 */
        private final List<String> attempted = new CopyOnWriteArrayList<>();

        private RecordingAdapter(Map<String, List<AttemptResult>> results) {
            delegate = new ScriptedModelAdapter(results, textReply("已完成。"));
        }

        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber,
                java.util.function.Consumer<StreamUpdate> onUpdate) {
            attempted.add(request.id());
            return delegate.complete(request, attemptNumber, onUpdate);
        }

        private List<String> attempted() {
            return attempted;
        }
    }

    /**
     * 判断完成条件的固定替身。
     */
    private record ConstantCoordinator() implements VerificationCoordinator {

        @Override
        public CompletionDecision checkCompletion(String runId) {
            return CompletionDecision.READY;
        }

        @Override
        public void cleanupEnded(String runId) {
            // 没有验收副本
        }

        @Override
        public void recoverCleanup() {
            // 没有验收副本
        }
    }

    /** 供测试替换执行循环行为的推进实现。 */
    @FunctionalInterface
    private interface LoopBehavior {

        /**
         * 按给定执行描述推进一次并交出停止原因。
         *
         * @param execution 本次推进使用的执行描述
         * @param onUpdate 接收实时片段的回调
         * @return 本次推进的停止原因
         * @throws InterruptedException 推进期间被中断
         */
        StopReason run(Execution execution, java.util.function.Consumer<AgentLoop.ModelUpdate> onUpdate)
                throws InterruptedException;
    }

    /**
     * 建立回归验收所需的存储、替身、循环与 Runtime。关闭时释放资源。
     */
    private final class Fixture implements AutoCloseable {

        /** 测试使用的数据库文件。 */
        private final Path file;

        /** 真实 SQLite 数据库。 */
        private final SqliteDatabase database;

        /** 执行存储。 */
        private final SqliteExecutionStore store;

        /** 授权存储。 */
        private final SqliteToolAuthorizationStore authorizations;

        /** 可控 Sandbox 替身。 */
        private final RecordingSandbox sandbox;

        /** 停止确认器。 */
        private final EnvironmentStopper stopper;

        /** 记录请求的脚本适配器。 */
        private final RecordingAdapter adapter;

        /** Runtime 设置。 */
        private final AgentRuntimeSettings settings;

        /** 待验证的执行循环。 */
        private final AgentLoop loop;

        /** Runtime 实际进入执行循环的次数。 */
        private final AtomicInteger loopInvocations = new AtomicInteger();

        /** 待验证的 Runtime。 */
        private final StandardAgentRuntime runtime;

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit,
                java.util.concurrent.Executor executor) {
            this(script, replyLimit, executor, folder.resolve("store.db"));
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file) {
            this(script, replyLimit, executor, file, Map.of());
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Map<Path, List<String>> preapproved) {
            this(script, replyLimit, executor, folder.resolve("store.db"), preapproved);
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file, Map<Path, List<String>> preapproved) {
            this(script, replyLimit, executor, file, new RecordingAdapter(script), null, preapproved);
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file, ModelAdapter adapter, LoopBehavior behavior) {
            this(script, replyLimit, executor, file, adapter, behavior, Map.of());
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file, ModelAdapter adapter, LoopBehavior behavior, Map<Path, List<String>> preapproved) {
            this(script, replyLimit, executor, file, adapter, behavior, preapproved, new ConstantCoordinator());
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                VerificationCoordinator coordinator) {
            this(script, replyLimit, executor, folder.resolve("store.db"), new RecordingAdapter(script), null, Map.of(),
                    coordinator);
        }

        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file, ModelAdapter adapter, LoopBehavior behavior, Map<Path, List<String>> preapproved,
                VerificationCoordinator coordinator) {
            this(script, replyLimit, executor, file, adapter, behavior, preapproved, coordinator, 1);
        }

        /**
         * 用真实 SQLite、固定角色设置及可选循环替身装配 Runtime。
         *
         * @param script 调用方传入的固定脚本，由适配器承载
         * @param replyLimit 新 Run 的 Executor 回复额度
         * @param executor 推进 Run 的执行器
         * @param file SQLite 文件
         * @param adapter 模型适配器
         * @param behavior 循环替身，缺省时使用真实循环
         * @param preapproved 按 Workspace 索引的预授权命令
         * @param coordinator 验收协调器
         * @param stopRetryWaits 停止确认失败后允许等待重试的次数
         */
        private Fixture(Map<String, List<AttemptResult>> script, int replyLimit, java.util.concurrent.Executor executor,
                Path file, ModelAdapter adapter, LoopBehavior behavior, Map<Path, List<String>> preapproved,
                VerificationCoordinator coordinator, int stopRetryWaits) {
            this.file = file;
            this.adapter = adapter instanceof RecordingAdapter recording ? recording : new RecordingAdapter(Map.of());
            database = SqliteDatabase.open(file);
            store = database.executionStore();
            authorizations = database.toolAuthorizationStore();
            sandbox = new RecordingSandbox();
            stopper = new EnvironmentStopper(sandbox, Duration.ofMillis(1000),
                    java.util.Collections.nCopies(stopRetryWaits, Duration.ofMillis(1)), wait -> {
                    });
            StandardCodingTools tools = new StandardCodingTools(3600);
            ExecutionModelOptions modelOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "test-database");
            var limits = new Limits(100000, 80000, 4000);
            settings = new AgentRuntimeSettings(replyLimit, 2,
                    new RoleSettings("在当前 Workspace 内处理用户请求。", limits, modelOptions,
                            TestCatalogs.executor(tools.definitions())),
                    new RoleSettings("独立 Verifier。", limits, modelOptions,
                            TestCatalogs.verifier(tools.definitions())),
                    "test-image", Map.of(), Duration.ofSeconds(30));
            SandboxToolExecutor sandboxTools = new SandboxToolExecutor(store, authorizations, sandbox,
                    new CodingToolAuthorizationPolicy(tools, preapproved), tools, tools, stopper,
                    settings::workspaceExecution, settings.toolTimeout(), FaultHook.NONE);
            StandardAgentLoop standard = new StandardAgentLoop(store,
                    new ModelCalls(adapter, database.modelAttemptStore()),
                    new LinearContextAssembler(database.historyReader()), unusedCompactor(),
                    new HarnessContextTools(database.historyReader()), sandboxTools, stopper,
                    settings.modelRetryLimit(),
                    database.verificationStore(), TaskTestSupport.maintainer(),
                    TaskTestSupport.tools(database), Duration.ZERO);
            loop = behavior == null ? standard : behavior::run;
            runtime = new StandardAgentRuntime(store, authorizations, (execution, onUpdate) -> {
                loopInvocations.incrementAndGet();
                return loop.run(execution, onUpdate);
            }, stopper, coordinator,
                    database.verificationStore(), settings, TaskTestSupport.maintainer(), executor, FaultHook.NONE);
        }

        /**
         * 创建使用指定工作目录的会话。
         *
         * @param workspaceName 工作目录名
         * @return 已提交的会话
         */
        private Session createSession(String workspaceName) {
            Path workspace = folder.resolve(workspaceName);
            try {
                Files.createDirectories(workspace);
            } catch (IOException failure) {
                throw new IllegalStateException("测试无法创建工作目录", failure);
            }
            return TaskSessions.create(database, workspace);
        }

        /**
         * 直接提交一条纯文本回复，模拟最终答复已保存但 run 尚未完成。
         *
         * @param runId 目标 run ID
         * @param requestId 模型请求 ID
         * @param replyId 模型回复 ID
         * @param text 回复正文
         * @param includedMessageIds 本次纳入的消息 ID
         */
        private void commitTextReply(String runId, String requestId, String replyId, String text,
                List<String> includedMessageIds) {
            store.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, fixtureInput()),
                    includedMessageIds, Optional.empty(), Optional.empty());

            ModelAttemptFixture.saveReply(database,
                    new StoredModelReply(replyId, requestId, textMessage(text), List.of()),
                    Optional.empty());
        }

        /**
         * 直接提交一条带单次调用的完整回复，模拟批次已定位但调用尚未开始。
         *
         * @param runId 目标 run ID
         * @param requestId 模型请求 ID
         * @param replyId 模型回复 ID
         * @param toolCallId 调用的持久 ID
         * @param block 调用块
         * @param includedMessageIds 本次纳入的消息 ID
         */
        private void commitSingleCallReply(String runId, String requestId, String replyId, String toolCallId,
                ToolCallBlock block, List<String> includedMessageIds) {
            store.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, fixtureInput()),
                    includedMessageIds, Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply(replyId, requestId, textMessageWith(block),
                    List.of(new ToolCall(toolCallId, replyId, 0))), Optional.empty());
        }

        /**
         * 直接提交一条带两次调用的完整回复，调用 ID 按块下标生成。
         *
         * @param runId 目标 run ID
         * @param requestId 模型请求 ID
         * @param replyId 模型回复 ID
         * @param first 第一个调用块
         * @param second 第二个调用块
         * @param includedMessageIds 本次纳入的消息 ID
         */
        private void commitTwoCallReply(String runId, String requestId, String replyId, ToolCallBlock first,
                ToolCallBlock second, List<String> includedMessageIds) {
            store.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, fixtureInput()),
                    includedMessageIds, Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(
                    database, new StoredModelReply(replyId, requestId, textMessageWith(first, second),
                            List.of(new ToolCall("call-run-1-t1-b0", replyId, 0),
                                    new ToolCall("call-run-1-t1-b1", replyId, 1))),
                    Optional.empty());
        }

        /**
         * 读取 run 当前状态。
         *
         * @param runId run ID
         * @return 当前运行状态
         */
        private Run.Status statusOf(String runId) {
            return store.findRun(runId).orElseThrow().run().status();
        }

        @Override
        public void close() {
            stopper.close();
            database.close();
        }
    }

    /**
     * 跟踪已提交但尚未退出的 Runtime 任务，保留线程池原本的并发调度。
     */
    private static final class TrackedExecutor implements Executor {

        /** 实际执行 Runtime 任务的线程池。 */
        private final ExecutorService delegate;

        /** 等待方占一个参与者，每个排队或运行中的任务各占一个参与者。 */
        private final Phaser tasks = new Phaser(1);

        /**
         * 包装测试原有的执行器。
         *
         * @param delegate 负责调度和执行任务的实际执行器
         */
        private TrackedExecutor(ExecutorService delegate) {
            this.delegate = delegate;
        }

        /**
         * 提交前登记任务，任务退出后注销。父任务仍在登记时，其发出的补跑与收尾任务也会登记。
         *
         * @param command Runtime 提交的推进或收尾任务
         * @throws RejectedExecutionException 底层线程池拒绝提交
         */
        @Override
        public void execute(Runnable command) {
            tasks.register();
            try {
                delegate.execute(() -> {
                    try {
                        command.run();
                    } finally {
                        tasks.arriveAndDeregister();
                    }
                });
            } catch (RejectedExecutionException failure) {
                tasks.arriveAndDeregister();
                throw failure;
            }
        }

        /**
         * 等待最后一个已登记的任务退出。等待期间允许在途任务继续提交收尾任务。
         *
         * @throws InterruptedException 等待线程被中断
         * @throws TimeoutException 任务未在十秒内全部退出
         */
        private void awaitQuiescent() throws InterruptedException, TimeoutException {
            tasks.awaitAdvanceInterruptibly(tasks.arrive(), 10, TimeUnit.SECONDS);
        }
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
