package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.CompletionResult;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.RequestConflict;
import com.jadecode.harness.storage.ExecutionStore.RunGoal;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对执行存储的受理、排队、资格、中止和断点契约。
 * 场景与断言对应 SPEC 01 独立验收表的各行。
 */
class SqliteExecutionStoreTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 提供固定模型输入、回复和未知结果批次的共享执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /**
     * 核对同 ID 重放返回原回执、同 ID 异正文返回冲突，空闲会话只有一个未结束 run。
     */
    @Test
    void acceptUserMessageDeduplicatesConflictsAndFollowsUnfinishedRuns() {
        Path workspace = folder.resolve("workspace");
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "第一份正文", 8));
            assertEquals(Run.Status.QUEUED, store.findRun(first.runId()).orElseThrow().run().status());
            assertEquals(8, store.findRun(first.runId()).orElseThrow().executorReplyLimit());
            assertEquals(first, receipt(store.acceptUserMessage(session.id(), "request-1", "第一份正文", 8)));
            assertInstanceOf(RequestConflict.class,
                    store.acceptUserMessage(session.id(), "request-1", "另一份正文", 8));
            MessageReceipt appended = receipt(store.acceptUserMessage(session.id(), "request-2", "追加要求", 8));
            assertEquals(first.runId(), appended.runId());
            // 新建 run 需要正数回复额度，追加到未结束 run 时不校验
            Session idle = TaskSessions.create(database, folder.resolve("workspace-2"));
            assertThrows(IllegalArgumentException.class,
                    () -> store.acceptUserMessage(idle.id(), "request-idle", "正文", 0));
            // 未知会话与未知 run 的行为
            assertThrows(NoSuchElementException.class,
                    () -> store.acceptUserMessage("session-missing", "request-9", "正文", 8));
            assertTrue(store.findSession("session-missing").isEmpty());
            assertTrue(store.findRun("run-missing").isEmpty());
            assertTrue(store.readExecutionOccupancy("run-missing").isEmpty());
            assertThrows(NoSuchElementException.class, () -> store.tryStartRun("run-missing"));
            // 会话列表按 ID 升序排列
            assertEquals(List.of(session.id(), idle.id()), store.listSessions().stream().map(Session::id).toList());
        }
    }

    /**
     * 核对目标命令的多行原文、重复请求、版本和输入绑定。读取消息后并发提交的新版本只进入下一次输入。
     */
    @Test
    void bindsEachExecutorTurnToItsVisibleGoal() {
        Path file = folder.resolve("store.db");
        String runId;
        RunGoal firstGoal;
        RunGoal secondGoal;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            String sessionId = TaskSessions.create(database, folder.resolve("workspace")).id();
            assertThrows(IllegalArgumentException.class, () -> store.acceptUserMessage(sessionId, "empty", "/goal", 8));
            assertThrows(IllegalArgumentException.class,
                    () -> store.acceptUserMessage(sessionId, "empty", "/goal \n ", 8));
            assertTrue(store.listQueuedRuns().isEmpty());
            MessageReceipt plain = receipt(store.acceptUserMessage(sessionId, "plain", "/goalkeeper 普通消息", 8));
            runId = plain.runId();
            assertTrue(store.readRunGoal(runId).isEmpty());
            String body = "  校验 CLI\n保留尾部换行\n";
            String command = "/goal\r\n" + body;
            MessageReceipt first = receipt(store.acceptUserMessage(sessionId, "goal-one", command, 8));
            assertEquals(first, store.acceptUserMessage(sessionId, "goal-one", command, 8));
            assertInstanceOf(RequestConflict.class, store.acceptUserMessage(sessionId, "goal-one", "/goal 新版", 8));
            firstGoal = new RunGoal(first.messageId(), 1, body);
            assertEquals(Optional.of(firstGoal), store.readRunGoal(runId));
            List<String> firstBatch = store.readPendingExecutorMessages(runId).stream().map(SessionMessage::id)
                    .toList();
            assertEquals(List.of(plain.messageId(), first.messageId()), firstBatch);
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));

            MessageReceipt second = receipt(store.acceptUserMessage(sessionId, "goal-two", "/goal 新版", 8));
            secondGoal = new RunGoal(second.messageId(), 2, "新版");
            assertEquals(Optional.of(secondGoal), store.readRunGoal(runId));
            assertEquals(Optional.of(firstGoal), store.readExecutorInputGoal(runId, firstBatch));
            ModelRequest request = StorageStory.request("first", runId, scenario);
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(request, firstBatch,
                    Optional.of(secondGoal), Optional.empty()));
            store.saveExecutorTurn(request, firstBatch, Optional.of(firstGoal), Optional.empty());
            assertEquals(CompletionResult.USER_MESSAGES_PENDING, store.tryCompleteRun(runId));
            List<String> secondBatch = List.of(second.messageId());
            assertEquals(Optional.of(secondGoal), store.readExecutorInputGoal(runId, secondBatch));
            store.saveExecutorTurn(new ModelRequest("second", runId, Optional.empty(), 2, request.input()), secondBatch,
                    Optional.of(secondGoal), Optional.empty());
            assertEquals(Optional.of(secondGoal), store.readExecutorInputGoal(runId, List.of()));
            assertEquals(CompletionResult.GOAL_REQUIRES_VERIFICATION, store.tryCompleteRun(runId));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = reopened.executionStore();
            assertEquals(Optional.of(secondGoal), store.readRunGoal(runId));
            assertEquals(Optional.of(firstGoal), store.readExecutorTurnGoal("first"));
            assertEquals(Optional.of(secondGoal), store.readExecutorTurnGoal("second"));
        }
    }

    /**
     * 核对空闲会话上的并发受理只产生一个 run，消息序号连续且同 ID 并发重放返回同一回执。
     */
    @Test
    void concurrentAcceptanceSharesOneUnfinishedRun() throws Exception {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<MessageAcceptance>> submissions = new ArrayList<>();
                for (int index = 0; index < 8; index++) {
                    final int number = index;
                    submissions.add(pool.submit(
                            () -> store.acceptUserMessage(session.id(), "request-" + number, "正文 " + number, 8)));
                }
                submissions.add(pool.submit(() -> store.acceptUserMessage(session.id(), "request-3", "正文 3", 8)));
                Set<String> runIds = new HashSet<>();
                for (Future<MessageAcceptance> submission : submissions) {
                    MessageReceipt receipt = assertInstanceOf(MessageReceipt.class,
                            submission.get(10, TimeUnit.SECONDS));
                    runIds.add(receipt.runId());
                }
                assertEquals(1, runIds.size());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * 同一数据库重开后保留 OpenCode Go 会话身份，并阻止在有未结束 run 时切换模型来源。
     */
    @Test
    void persistsModelSourceAndNamespaceAcrossRestart() {
        Path file = folder.resolve("store.db");
        ModelInput.Options route = new ModelInput.Options("opencode-go", "deepseek-v4.1-flash", Optional.empty(), 64,
                Optional.empty());
        ModelInput.Options verifierRoute = new ModelInput.Options("opencode-go", "deepseek-v4.1-flash",
                Optional.empty(), 96, Optional.empty());
        String databaseId;
        String runId;
        ModelInput.Options executor;
        try (SqliteDatabase database = SqliteDatabase.open(file);
                SqliteDatabase unrelated = SqliteDatabase.open(folder.resolve("other.db"))) {
            database.bindModelSource("opencode-go:deepseek-v4.1-flash");
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            runId = receipt(database.executionStore().acceptUserMessage(session.id(), "request", "继续。", 8)).runId();
            databaseId = database.databaseId();
            ExecutionModelOptions executorOptions = new ExecutionModelOptions(route, databaseId);
            ExecutionModelOptions verifierOptions = new ExecutionModelOptions(verifierRoute, databaseId);
            executor = executorOptions.forRole(session.id(), Optional.empty());
            assertNotEquals(executor, new ExecutionModelOptions(route, unrelated.databaseId())
                    .forRole(session.id(), Optional.empty()));
            assertEquals(64, executor.maxOutputTokens());
            assertEquals(96, verifierOptions.forRole(session.id(), Optional.of("verification-1")).maxOutputTokens());
            assertNotEquals(executor.providerSessionId(),
                    verifierOptions.forRole(session.id(), Optional.of("verification-1")).providerSessionId());
            assertNotEquals(verifierOptions.forRole(session.id(), Optional.of("verification-1")),
                    verifierOptions.forRole(session.id(), Optional.of("verification-2")));
        }
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            assertEquals(databaseId, database.databaseId());
            assertEquals(executor, new ExecutionModelOptions(route, database.databaseId())
                    .forRole("session-1", Optional.empty()));
            database.bindModelSource("opencode-go:deepseek-v4.1-flash");
            assertThrows(IllegalStateException.class, () -> database.bindModelSource("deepseek-official"));
            SqliteExecutionStore store = database.executionStore();
            store.recordAbortIntent(runId, "结束再切换");
            store.commitAbortedRun(runId);
            database.bindModelSource("deepseek-official");
        }
    }

    /**
     * 在提交完整回复与 Tool Calls 的边界注入事务失败，核对重开数据库后整批记录同在或同不在。
     */
    @Test
    void modelReplyAndToolCallsCommitOrVanishTogether() {
        Path workspace = folder.resolve("workspace");
        Path file = folder.resolve("store.db");
        String requestId = "model-request-a1";
        String replyId = "model-reply-a1";
        String runId;
        AtomicBoolean armed = new AtomicBoolean(true);
        try (SqliteDatabase database = SqliteDatabase.open(file, (point, subjectId) -> {
            assertEquals(CrashPoint.BEFORE_MODEL_REPLY_COMMIT, point);
            assertEquals(requestId, subjectId);
            if (armed.getAndSet(false)) {
                throw new IllegalStateException("提交边界注入失败");
            }
        })) {
            SqliteExecutionStore store = database.executionStore();
            runId = runningRunWithCommittedRequest(database, store, workspace, requestId);
            StoredModelReply reply = StorageStory.reply(replyId, requestId, scenario);
            String attemptId = ModelAttemptFixture.start(database, requestId);
            assertThrows(IllegalStateException.class, () -> store.saveModelReply(reply, attemptId, Optional.empty()));
            // 回滚后回复与调用在当前连接上均不可见
            assertTrue(store.readTurnProgress(requestId).orElseThrow().reply().isEmpty());
            assertEquals(0, store.countCommittedExecutorReplies(runId));
            // 同一批次重试提交成功后整体可读，每个模型请求最多一条完整回复
            store.saveModelReply(reply, attemptId, Optional.empty());
            assertEquals(2, store.readToolProgress(replyId).size());
            assertEquals(1, store.countCommittedExecutorReplies(runId));
            StoredModelReply duplicate = StorageStory.reply("model-reply-duplicate", requestId, scenario);
            assertThrows(IllegalStateException.class,
                    () -> store.saveModelReply(duplicate, attemptId, Optional.empty()));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = reopened.executionStore();
            // 重新打开数据库后，提交成功的批次仍整体存在
            assertEquals(1, store.countCommittedExecutorReplies(runId));
            assertEquals(2, store.readToolProgress(replyId).size());
            assertTrue(store.readTurnProgress(requestId).orElseThrow().reply().isPresent());
        }
    }

    /**
     * 提交前故障回滚结果、尝试结局和回放记录。重试成功后，同一调用的后续提交返回明确冲突，
     * 已提交的结果、证据序号和回放游标保持原样。
     */
    @Test
    void toolResultWriteFailureRollsBackAndDuplicatePreservesCommittedEvidence() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            var store = database.executionStore();
            var history = database.historyReader();
            String sessionId = TaskSessions.create(database, folder.resolve("workspace")).id();
            MessageReceipt accepted = receipt(store.acceptUserMessage(sessionId, "request-1", "处理文件", 8));
            assertEquals(StartResult.STARTED, store.tryStartRun(accepted.runId()));
            ModelRequest request = StorageStory.request("request-tool", accepted.runId(), scenario);
            store.saveExecutorTurn(request, List.of(accepted.messageId()), Optional.empty(), Optional.empty());
            StoredModelReply reply = StorageStory.reply("reply-tool", request.id(), scenario);
            ModelAttemptFixture.saveReply(database, reply, Optional.empty());
            String callId = reply.toolCalls().getFirst().id();
            store.recordInProcessToolAttempt(callId);
            HistorySnapshot before = history.readSnapshot(sessionId).orElseThrow();
            ToolResult first = new ToolResult(callId, ToolResult.Status.FAILURE, "原调用失败。",
                    ToolResult.Source.HARNESS, Optional.empty());
            StorageException failure = new StorageException("提交前注入写入故障", new SQLException("提交被中断"));
            database.armCommitInterceptor(() -> {
                throw failure;
            });
            assertSame(failure, assertThrows(StorageException.class, () -> store.saveToolResult(first)));
            assertTrue(store.readToolProgress(reply.id()).getFirst().result().isEmpty());
            assertEquals(List.of(Optional.empty()), attemptOutcomes(database, callId));
            assertEquals(before, history.readSnapshot(sessionId).orElseThrow());
            assertTrue(history.readUpdatesAfter(before.cursor()).isEmpty());

            store.saveToolResult(first);
            HistorySnapshot committed = history.readSnapshot(sessionId).orElseThrow();
            List<Evidence<ToolResult>> results = committed.timelineEvents().turns().getLast().results();
            assertEquals(List.of(first), results.stream().map(Evidence::value).toList());
            assertEquals(List.of(Optional.of("FAILURE")), attemptOutcomes(database, callId));
            assertEquals(before.cursor().commitPosition() + 1, committed.cursor().commitPosition());
            ToolResult duplicate = new ToolResult(callId, ToolResult.Status.FAILURE, "不应覆盖的回执。",
                    ToolResult.Source.HARNESS, Optional.empty());
            assertThrows(StateConflictException.class, () -> store.saveToolResult(duplicate));
            assertEquals(Optional.of(first), store.readToolProgress(reply.id()).getFirst().result());
            assertEquals(committed, history.readSnapshot(sessionId).orElseThrow());
            assertTrue(history.readUpdatesAfter(committed.cursor()).isEmpty());
        }
    }

    /**
     * 在恢复批次登记回放后注入失败，核对重开后结果、尝试和撤权状态一起回滚，随后按单组提交。
     */
    @Test
    void unknownBatchCommitsAsOneGroupAndKeepsEarlierResultsReadable() {
        Path workspace = folder.resolve("workspace");
        Path file = folder.resolve("store.db");
        String firstReplyId = "model-reply-1";
        String secondReplyId = "model-reply-2";
        String registrationId = "network-use";
        ToolResult unknownWrite = scenario.unknownBatch().getFirst();
        ToolResult skippedRead = scenario.unknownBatch().get(1);
        ToolResult priorResult = new ToolResult("tool-call-1", ToolResult.Status.SUCCESS, "命令已完成。",
                ToolResult.Source.WORKER, Optional.empty(), OptionalInt.of(0));
        HistorySnapshot before;
        AtomicBoolean faultReached = new AtomicBoolean();
        try (SqliteDatabase database = SqliteDatabase.open(file, (point, subjectId) -> {
            if (point == CrashPoint.BEFORE_RECOVERED_TOOL_RESULT_COMMIT) {
                assertEquals(unknownWrite.toolCallId(), subjectId);
                faultReached.set(true);
                throw new IllegalStateException("恢复批次提交失败");
            }
        })) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt firstMessage = receipt(store.acceptUserMessage(session.id(), "request-1",
                    scenario.active().firstMessage().body(), 16));
            String runId = firstMessage.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            var arguments = JsonNodeFactory.instance.objectNode().put("command", "true");
            Message first = new Message(Message.Role.ASSISTANT,
                    List.of(new ToolCallBlock("provider-first", "shell", arguments)), Optional.empty());
            ToolCall firstCall = new ToolCall(priorResult.toolCallId(), firstReplyId, 0);
            store.saveExecutorTurn(new ModelRequest("model-request-1", runId, Optional.empty(), 1,
                    scenario.modelProgress().request().input()), List.of(firstMessage.messageId()), Optional.empty(),
                    Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply(firstReplyId, "model-request-1", first,
                    List.of(firstCall)), Optional.empty());
            store.saveSandboxRegistration(StorageStory.environment("sandbox-1", runId, workspace));
            store.recordToolAttempt(new ToolAttempt(firstCall.id(), Optional.of("sandbox-1"), 1,
                    Instant.parse("2026-01-01T00:00:00Z")));
            store.saveToolResult(priorResult);

            store.saveExecutorTurn(new ModelRequest("model-request-2", runId, Optional.empty(), 2,
                    scenario.modelProgress().request().input()), List.of(), Optional.empty(), Optional.empty());
            StoredModelReply secondReply = StorageStory.reply(secondReplyId, "model-request-2", scenario);
            ModelAttemptFixture.saveReply(database, secondReply, Optional.empty());
            assertEquals(secondReply.toolCalls().getFirst().id(), unknownWrite.toolCallId());
            List<String> targets = List.of("repo.example:443");
            var authorizations = database.toolAuthorizationStore();
            authorizations.requestApproval(unknownWrite.toolCallId(), targets);
            authorizations.saveDecision(unknownWrite.toolCallId(), Decision.APPROVED, Choice.DIRECTORY_ONCE);
            var registration = new Registration(registrationId, runId, "execution-id", "network-container",
                    "test-image", Optional.of(unknownWrite.toolCallId()));
            var environment = new Environment(registration, workspace, List.of(), targets, Optional.empty());
            store.saveSandboxRegistration(environment);
            var environments = new ExecutorEnvironmentStore(database);
            var use = environments.claim(environment, null, "test-image", 100, "main:" + session.id());
            environments.mark(use, "ACTIVE", "docker-id");
            store.recordToolAttempt(new ToolAttempt(unknownWrite.toolCallId(), Optional.of(registrationId), 1,
                    Instant.parse("2026-01-01T00:00:01Z")));
            before = database.historyReader().readSnapshot(session.id()).orElseThrow();
            assertThrows(IllegalStateException.class,
                    () -> store.saveUnknownToolBatch(unknownWrite, List.of(skippedRead)));
            assertTrue(faultReached.get());
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = reopened.executionStore();
            var reader = reopened.historyReader();
            assertEquals(before, reader.readSnapshot(before.cursor().sessionId()).orElseThrow());
            assertTrue(reader.readUpdatesAfter(before.cursor()).isEmpty());
            assertEquals(priorResult, store.readToolProgress(firstReplyId).getFirst().result().orElseThrow());
            List<ToolProgress> breakpoint = store.readToolProgress(secondReplyId);
            assertTrue(breakpoint.stream().allMatch(tool -> tool.result().isEmpty()));
            assertEquals(List.of(Optional.empty()), attemptOutcomes(reopened, unknownWrite.toolCallId()));
            assertTrue(breakpoint.getLast().attempts().isEmpty());
            assertEquals("ACTIVE", new ExecutorEnvironmentStore(reopened).find(registrationId).orElseThrow().phase());
            assertThrows(IllegalArgumentException.class, () -> store.saveToolResult(unknownWrite));
            assertThrows(IllegalStateException.class, () -> store.saveUnknownToolBatch(
                    new ToolResult(skippedRead.toolCallId(), ToolResult.Status.OUTCOME_UNKNOWN,
                            "没有启动记录。", ToolResult.Source.HARNESS, Optional.empty()),
                    List.of()));
            assertThrows(IllegalArgumentException.class, () -> store.saveUnknownToolBatch(unknownWrite, List.of()));
            store.saveUnknownToolBatch(unknownWrite, List.of(skippedRead));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            var store = reopened.executionStore();
            var reader = reopened.historyReader();
            assertEquals(priorResult, reader.readToolResult(priorResult.toolCallId()).orElseThrow());
            List<ToolProgress> settled = store.readToolProgress(secondReplyId);
            assertEquals(unknownWrite, settled.getFirst().result().orElseThrow());
            assertEquals(skippedRead, settled.getLast().result().orElseThrow());
            assertEquals(List.of(Optional.of("OUTCOME_UNKNOWN")), attemptOutcomes(reopened, unknownWrite.toolCallId()));
            assertTrue(settled.getLast().attempts().isEmpty());
            assertEquals("REVOKING", new ExecutorEnvironmentStore(reopened).find(registrationId).orElseThrow().phase());
            assertThrows(IllegalStateException.class, () -> store.recordInProcessToolAttempt(skippedRead.toolCallId()));

            var snapshot = reader.readSnapshot(before.cursor().sessionId()).orElseThrow();
            List<Evidence<ToolResult>> batch = snapshot.timelineEvents().turns().getLast().results();
            assertEquals(List.of(unknownWrite, skippedRead), batch.stream().map(Evidence::value).toList());
            assertTrue(batch.getFirst().sequence() < batch.getLast().sequence());
            var replay = reader.readUpdatesAfter(before.cursor());
            assertEquals(1, replay.size());
            assertEquals(snapshot.cursor(), replay.getFirst().cursor());
            assertEquals(before.cursor().commitPosition() + 1, snapshot.cursor().commitPosition());
            assertEquals(batch, replay.getFirst().changes().turns().getFirst().results());
            assertTrue(reader.readUpdatesAfter(snapshot.cursor()).isEmpty());
        }
    }

    /**
     * 读取同一调用各次尝试的持久结局，保留尚未结束时的空值。
     *
     * @param database 测试数据库
     * @param toolCallId 调用的持久 ID
     * @return 按尝试序号排列的结局
     */
    private static List<Optional<String>> attemptOutcomes(SqliteDatabase database, String toolCallId) {
        return database.read(db -> {
            try (var select = db.jdbc().prepareStatement("""
                    SELECT outcome FROM agent_tool_attempts WHERE tool_call_id = ? ORDER BY attempt_no
                    """)) {
                select.setString(1, toolCallId);
                try (var rows = select.executeQuery()) {
                    List<Optional<String>> outcomes = new ArrayList<>();
                    while (rows.next()) {
                        outcomes.add(Optional.ofNullable(rows.getString("outcome")));
                    }
                    return outcomes;
                }
            }
        });
    }

    /**
     * 保存输入快照、工具尝试和容器归属后重新打开数据库，核对原身份、原输入、尝试次数与镜像可用于恢复。
     */
    @Test
    void reopenedDatabaseRecoversBreakpointsAndEnvironment() {
        Path workspace = folder.resolve("workspace");
        Path file = folder.resolve("store.db");
        String requestId = "model-request-a1";
        String replyId = "model-reply-a1";
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            runId = runningRunWithCommittedRequest(database, store, workspace, requestId);

            ModelAttemptFixture.saveReply(database, StorageStory.reply(replyId, requestId, scenario), Optional.empty());
            store.saveSandboxRegistration(StorageStory.environment("sandbox-a1", runId, workspace));
            store.recordToolAttempt(
                    new ToolAttempt(scenario.toolProgress().getFirst().call().id(), Optional.of("sandbox-a1"), 1,
                            Instant.parse("2026-01-01T00:00:00Z")));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = reopened.executionStore();
            // 进行中的 run 连同受理时的额度一起可恢复
            List<RunProgress> recoverable = store.listRecoverableRuns();
            assertEquals(1, recoverable.size());
            assertEquals(runId, recoverable.getFirst().run().id());
            assertEquals(Run.Status.RUNNING, recoverable.getFirst().run().status());
            assertEquals(64, recoverable.getFirst().executorReplyLimit());
            assertTrue(recoverable.getFirst().abortIntentReason().isEmpty());
            // 固定输入、尝试次数与完整回复保持原值
            assertEquals(StorageStory.request(requestId, runId, scenario),
                    store.readTurnProgress(requestId).orElseThrow().request());
            assertEquals(1, store.readTurnProgress(requestId).orElseThrow().attemptCount());
            assertEquals(StorageStory.reply(replyId, requestId, scenario),
                    store.readTurnProgress(requestId).orElseThrow().reply().orElseThrow());
            assertEquals(StorageStory.reply(replyId, requestId, scenario),
                    store.readLatestExecutorTurn(runId).orElseThrow().reply().orElseThrow());
            // 工具断点保留启动记录与 Sandbox 归属
            ToolCall write = scenario.toolProgress().getFirst().call();
            ToolCall read = scenario.toolProgress().getLast().call();
            List<ToolProgress> progress = store.readToolProgress(replyId);
            assertEquals(List.of(write.id(), read.id()), progress.stream().map(call -> call.call().id()).toList());
            assertEquals(1, progress.getFirst().attempts().size());
            assertEquals("sandbox-a1", progress.getFirst().attempts().getFirst().sandboxId().orElseThrow());
            assertEquals(Instant.parse("2026-01-01T00:00:00Z"),
                    progress.getFirst().attempts().getFirst().startedAt());
            assertTrue(progress.getFirst().result().isEmpty());
            assertTrue(progress.getLast().attempts().isEmpty());
            Environment environment = store.listSandboxEnvironments(runId).getFirst();
            assertEquals("jadecodeii-sandbox-a1", environment.registration().containerName());
            assertEquals("test-image", environment.registration().imageIdentity());
            assertEquals(workspace.toAbsolutePath().normalize(), environment.workingDirectory());
            // 同一 Workspace 的第二个会话排队等待，资格释放后按受理顺序启动
            Session queuedSession = TaskSessions.create(reopened, workspace);
            MessageReceipt queuedReceipt = receipt(store.acceptUserMessage(queuedSession.id(), "request-b1",
                    scenario.queued().firstMessage().body(), 8));
            assertEquals(StartResult.RESOURCES_OCCUPIED, store.tryStartRun(queuedReceipt.runId()));
            store.recordAbortIntent(runId, "用户取消");
            store.commitAbortedRun(runId);
            assertEquals(StartResult.STARTED, store.tryStartRun(queuedReceipt.runId()));
        }
    }

    /**
     * 核对中止 run 遗留的用户追加消息带入新 run 首个模型请求，受理归属与实际纳入位置分别可查。
     */
    @Test
    void abortedAppendIsCarriedIntoTheNextRunWithOriginalReceipt() {
        Path workspace = folder.resolve("workspace");
        Path file = folder.resolve("store.db");
        String carriedRequestId = "request-append";
        String sessionId;
        String firstRunId;
        String carriedMessageId;
        ModelRequest secondRequest;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            sessionId = session.id();
            MessageReceipt first = receipt(store.acceptUserMessage(sessionId, "request-1",
                    scenario.active().firstMessage().body(), 32));
            firstRunId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(firstRunId));
            store.saveExecutorTurn(StorageStory.request("model-request-1", firstRunId, scenario),
                    List.of(first.messageId()), Optional.empty(), Optional.empty());
            // 模型请求发出后收到的追加消息留在原 run，run 中止后仍未纳入
            MessageReceipt carried = receipt(store.acceptUserMessage(sessionId, carriedRequestId,
                    scenario.appendedMessage().body(), 32));
            carriedMessageId = carried.messageId();
            assertEquals(firstRunId, carried.runId());
            store.recordAbortIntent(firstRunId, "用户取消");
            store.commitAbortedRun(firstRunId);
            // 同一会话的下一条消息开启新 run，首个请求一并带入遗留的追加消息
            MessageReceipt fresh = receipt(store.acceptUserMessage(sessionId, "request-2",
                    scenario.queued().firstMessage().body(), 32));
            String secondRunId = fresh.runId();
            assertNotEquals(firstRunId, secondRunId);
            List<SessionMessage> pending = store.readPendingExecutorMessages(secondRunId);
            assertEquals(List.of(carriedMessageId, fresh.messageId()),
                    pending.stream().map(SessionMessage::id).toList());
            assertEquals(firstRunId, pending.getFirst().originalRunId());
            assertEquals(SessionMessage.Source.USER, pending.getFirst().source());
            // 输入快照按纳入消息组装，受理与纳入关系随请求一起提交
            List<Message> inputMessages = pending.stream()
                    .map(message -> new Message(Message.Role.USER, List.of(new TextBlock(message.body())),
                            Optional.of(message.source())))
                    .toList();
            secondRequest = new ModelRequest("model-request-2", secondRunId, Optional.empty(), 1,
                    new ModelInput(scenario.modelProgress().request().input().options(), "处理用户的请求。",
                            inputMessages, List.of()));
            assertEquals(StartResult.STARTED, store.tryStartRun(secondRunId));
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(secondRequest,
                    List.of(fresh.messageId(), carriedMessageId), Optional.empty(), Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(secondRequest,
                    List.of(carriedMessageId, carriedMessageId), Optional.empty(), Optional.empty()));
            Session other = TaskSessions.create(database, folder.resolve("workspace-other"));
            MessageReceipt foreign = receipt(store.acceptUserMessage(other.id(), "request-foreign", "别处消息。", 8));
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(secondRequest,
                    List.of(carriedMessageId, foreign.messageId()), Optional.empty(), Optional.empty()));
            assertTrue(store.readTurnProgress("model-request-2").isEmpty());
            store.saveExecutorTurn(secondRequest, pending.stream().map(SessionMessage::id).toList(),
                    Optional.empty(), Optional.empty());
            assertTrue(store.readPendingExecutorMessages(secondRunId).isEmpty());
            assertEquals(secondRequest, store.readTurnProgress("model-request-2").orElseThrow().request());
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = reopened.executionStore();
            // 重新打开数据库后，重复提交仍按原回执定位原消息与原 run 归属
            MessageReceipt replayed = receipt(store.acceptUserMessage(sessionId, carriedRequestId,
                    scenario.appendedMessage().body(), 32));
            assertEquals(carriedMessageId, replayed.messageId());
            assertEquals(firstRunId, replayed.runId());
            assertEquals(secondRequest, store.readTurnProgress("model-request-2").orElseThrow().request());
        }
    }

    /**
     * 核对取消的排队 run 的首条消息不带入下一 run，真正的追加消息仍按 Q130 带入。
     */
    @Test
    void canceledQueuedRunKeepsItsFirstMessageOutOfTheNextRun() {
        Path workspace = folder.resolve("workspace");
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            // 排队 run 在启动前被取消，首条消息从未纳入任何请求
            MessageReceipt canceledFirst = receipt(store.acceptUserMessage(session.id(), "request-1",
                    "取消前的原始任务。", 16));
            String canceledRunId = canceledFirst.runId();
            MessageReceipt append = receipt(store.acceptUserMessage(session.id(), "request-2",
                    "排队中补充的要求。", 16));
            MessageReceipt canceledGoal = receipt(store.acceptUserMessage(session.id(), "canceled-goal",
                    "/goal 只验收旧 Run。", 16));
            assertEquals(canceledRunId, append.runId());
            store.recordAbortIntent(canceledRunId, "用户取消");
            store.commitAbortedRun(canceledRunId);
            // 同一会话的下一条消息开启新 run
            MessageReceipt fresh = receipt(store.acceptUserMessage(session.id(), "request-3",
                    "新的任务。", 16));
            String nextRunId = fresh.runId();
            assertNotEquals(canceledRunId, nextRunId);
            // 候选查询只带入取消 run 的追加消息，原首条消息保留原归属
            List<SessionMessage> pending = store.readPendingExecutorMessages(nextRunId);
            assertEquals(List.of(append.messageId(), fresh.messageId()),
                    pending.stream().map(SessionMessage::id).toList());
            assertEquals(canceledRunId, pending.getFirst().originalRunId());
            // 保存时的纳入校验同样拒绝取消 run 的首条消息
            ModelRequest request = StorageStory.request("model-request-next", nextRunId, scenario);
            assertEquals(StartResult.STARTED, store.tryStartRun(nextRunId));
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(request,
                    List.of(canceledFirst.messageId()), Optional.empty(), Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> store.saveExecutorTurn(request,
                    List.of(canceledGoal.messageId()), Optional.empty(), Optional.empty()));
            assertTrue(store.readTurnProgress("model-request-next").isEmpty());
            store.saveExecutorTurn(request, pending.stream().map(SessionMessage::id).toList(),
                    Optional.empty(), Optional.empty());
            assertTrue(store.readPendingExecutorMessages(nextRunId).isEmpty());
            assertTrue(store.readRunGoal(nextRunId).isEmpty());
            assertTrue(store.readExecutorTurnGoal(request.id()).isEmpty());
            assertEquals(CompletionResult.COMPLETED, store.tryCompleteRun(nextRunId));
        }
    }

    /**
     * 核对用户补充阻止完成、完成提交后新消息开启新 run，以及排队 run 的直接中止与幂等终态。
     */
    @Test
    void completionAndAbortCoordinateWithAcceptanceBoundaries() {
        Path workspace = folder.resolve("workspace");
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "整理工作目录。", 8));
            assertEquals(StartResult.STARTED, store.tryStartRun(first.runId()));
            // 先提交的用户补充留在原 run 处理
            MessageReceipt supplement = receipt(store.acceptUserMessage(session.id(), "request-2",
                    "顺带清理临时文件。", 8));
            assertEquals(first.runId(), supplement.runId());
            assertEquals(CompletionResult.USER_MESSAGES_PENDING, store.tryCompleteRun(first.runId()));
            store.saveExecutorTurn(StorageStory.request("model-request-1", first.runId(), scenario),
                    List.of(first.messageId(), supplement.messageId()), Optional.empty(), Optional.empty());
            assertEquals(CompletionResult.COMPLETED, store.tryCompleteRun(first.runId()));
            assertEquals(CompletionResult.COMPLETED, store.tryCompleteRun(first.runId()));
            // 完成提交后到达的用户消息开启新 run
            MessageReceipt fresh = receipt(store.acceptUserMessage(session.id(), "request-3", "开始新任务。", 8));
            assertNotEquals(first.runId(), fresh.runId());
            assertEquals(CompletionResult.NOT_RUNNING, store.tryCompleteRun(fresh.runId()));
            // 排队 run 可直接提交中止，重复提交返回原终态并保留首次原因
            assertEquals(Optional.of("用户取消"), store.recordAbortIntent(fresh.runId(), "用户取消"));
            assertEquals(Optional.of("用户取消"), store.recordAbortIntent(fresh.runId(), "再次取消"));
            Run aborted = store.commitAbortedRun(fresh.runId());
            assertEquals(Run.Status.ABORTED, aborted.status());
            assertEquals(Optional.of("用户取消"), aborted.reason());
            assertEquals(aborted, store.commitAbortedRun(fresh.runId()));
            assertTrue(store.recordAbortIntent(fresh.runId(), "终态后再中止").isEmpty());
            assertThrows(IllegalStateException.class, () -> store.commitAbortedRun(first.runId()));
            // 已登记中止意图的排队 run 不再是启动候选，由恢复流程处理
            Session waiting = TaskSessions.create(database, workspace);
            MessageReceipt waitingReceipt = receipt(
                    store.acceptUserMessage(waiting.id(), "request-4", "等待资格。", 8));
            assertTrue(store.recordAbortIntent(waitingReceipt.runId(), "等待中超时").isPresent());
            assertTrue(store.listQueuedRuns().isEmpty());
            List<RunProgress> recoverable = store.listRecoverableRuns();
            assertEquals(1, recoverable.size());
            assertEquals(waitingReceipt.runId(), recoverable.getFirst().run().id());
            assertEquals(Optional.of("等待中超时"), recoverable.getFirst().abortIntentReason());
        }
    }

    /**
     * 核对角色不匹配的请求被拒绝，用户补充只随 Executor 输入快照标记为已纳入。
     */
    @Test
    void leavesPendingMessagesForExecutorAfterSavingVerifierRequest() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            String sessionId = TaskSessions.create(database, folder.resolve("workspace")).id();
            MessageReceipt first = receipt(store.acceptUserMessage(sessionId, "request-1", "/goal 检查改动", 8));
            String runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            var goal = store.readRunGoal(runId);
            store.saveExecutorTurn(StorageStory.request("initial-request", runId, scenario), List.of(first.messageId()),
                    goal, Optional.empty());
            StorageStory.acceptVerification(database, runId, "initial-request", folder.resolve("copy"));
            String supplement = "附加一项交付要求。";
            MessageReceipt appended = receipt(store.acceptUserMessage(sessionId, "request-append", supplement, 8));
            ModelInput originalInput = scenario.modelProgress().request().input();
            ModelInput executorInput = new ModelInput(originalInput.options(), originalInput.systemInstructions(),
                    List.of(new Message(Message.Role.USER, List.of(new TextBlock(supplement)),
                            Optional.of(SessionMessage.Source.USER))),
                    originalInput.tools());
            ModelRequest executor = new ModelRequest("executor-request", runId, Optional.empty(), 2, executorInput);
            ModelRequest verifier = new ModelRequest("verifier-request", runId, Optional.of("verification-1"), 1,
                    originalInput);

            assertThrows(IllegalArgumentException.class,
                    () -> store.saveExecutorTurn(verifier, List.of(appended.messageId()), Optional.empty(),
                            Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> store.saveVerifierTurn(executor));
            assertTrue(store.readTurnProgress(executor.id()).isEmpty());
            assertTrue(store.readTurnProgress(verifier.id()).isEmpty());

            store.saveVerifierTurn(verifier);
            assertEquals(verifier, store.readTurnProgress(verifier.id()).orElseThrow().request());
            List<SessionMessage> pending = store.readPendingExecutorMessages(runId);
            assertEquals(List.of(appended.messageId()), pending.stream().map(SessionMessage::id).toList());
            assertTrue(pending.getFirst().includedModelRequestId().isEmpty());

            database.verificationStore().commitEnvironmentFailure("verification-1", "需要修复", List.of());
            List<String> included = store.readPendingExecutorMessages(runId).stream().map(SessionMessage::id).toList();
            store.saveExecutorTurn(executor, included, goal, Optional.empty());
            assertTrue(store.readPendingExecutorMessages(runId).isEmpty());
            assertEquals(Optional.of(executor.id()), database.historyReader().readHistory(sessionId).orElseThrow()
                    .messages().getLast().value().includedModelRequestId());
        }
    }

    /**
     * 核对排队候选按受理顺序启动，较早受理但资格未满足的候选不阻塞其他 Workspace。
     */
    @Test
    void queuedCandidatesStartByAcceptanceOrderAndEligibility() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            // 受理更早且满足全部资格的候选先行
            Session first = TaskSessions.create(database, folder.resolve("workspace-first"));
            MessageReceipt firstReceipt = receipt(
                    store.acceptUserMessage(first.id(), "request-first", "先到的任务。", 8));
            Session second = TaskSessions.create(database, folder.resolve("workspace-second"));
            MessageReceipt secondReceipt = receipt(
                    store.acceptUserMessage(second.id(), "request-second", "后到的任务。", 8));
            assertEquals(StartResult.EARLIER_ELIGIBLE_TURN, store.tryStartRun(secondReceipt.runId()));
            assertEquals(StartResult.STARTED, store.tryStartRun(firstReceipt.runId()));
            assertEquals(StartResult.STARTED, store.tryStartRun(secondReceipt.runId()));
            // 同一 Workspace 的写入资格串行占用，释放后按受理顺序启动
            Session early = TaskSessions.create(database, folder.resolve("workspace-shared"));
            MessageReceipt earlyReceipt = receipt(
                    store.acceptUserMessage(early.id(), "request-early", "先占用的任务。", 8));
            assertEquals(StartResult.STARTED, store.tryStartRun(earlyReceipt.runId()));
            Session late = TaskSessions.create(database, folder.resolve("workspace-shared"));
            MessageReceipt lateReceipt = receipt(
                    store.acceptUserMessage(late.id(), "request-late", "等待的任务。", 8));
            assertEquals(StartResult.RESOURCES_OCCUPIED, store.tryStartRun(lateReceipt.runId()));
            // 较早受理但资格未满足的候选继续排队，不阻塞其他 Workspace
            Session other = TaskSessions.create(database, folder.resolve("workspace-other"));
            MessageReceipt otherReceipt = receipt(
                    store.acceptUserMessage(other.id(), "request-other", "另一目录的任务。", 8));
            assertEquals(List.of(lateReceipt.runId(), otherReceipt.runId()),
                    store.listQueuedRuns().stream().map(Run::id).toList());
            assertEquals(StartResult.STARTED, store.tryStartRun(otherReceipt.runId()));
            // 资格释放后排队候选自动满足启动条件
            store.recordAbortIntent(earlyReceipt.runId(), "用户取消");
            store.commitAbortedRun(earlyReceipt.runId());
            assertEquals(StartResult.STARTED, store.tryStartRun(lateReceipt.runId()));
            assertTrue(store.listQueuedRuns().isEmpty());
        }
    }

    /**
     * 搭建一个已启动并保存首个模型请求的 run，返回该 run 的持久 ID。
     *
     * @param store 执行存储
     * @param workspace run 使用的 Workspace 目录
     * @param requestId 首个模型请求 ID
     * @return 已处于进行中状态的 run ID
     */
    private String runningRunWithCommittedRequest(SqliteDatabase database, SqliteExecutionStore store, Path workspace,
            String requestId) {
        Session session = TaskSessions.create(database, workspace);
        MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-a1",
                scenario.active().firstMessage().body(), 64));
        String runId = first.runId();
        assertEquals(StartResult.STARTED, store.tryStartRun(runId));
        store.saveExecutorTurn(StorageStory.request(requestId, runId, scenario), List.of(first.messageId()),
                Optional.empty(), Optional.empty());
        return runId;
    }

    /**
     * 断言受理结果是稳定回执并返回它。
     *
     * @param acceptance 受理用户消息返回的结果
     * @return 已受理的回执
     */
    private static MessageReceipt receipt(MessageAcceptance acceptance) {
        return assertInstanceOf(MessageReceipt.class, acceptance);
    }
}
