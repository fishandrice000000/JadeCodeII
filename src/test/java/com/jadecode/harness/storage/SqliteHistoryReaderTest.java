package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.CompletionResult;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.TaskWaitTrigger;
import com.jadecode.harness.task.TaskMaintainer.WaitOutcome;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对历史读取、证据区间、快照游标和回放补读。
 * 场景覆盖跨会话证据序号、中止 run 的未纳入消息和游标越界处理。
 */
class SqliteHistoryReaderTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 提供固定模型输入、回复与消息正文的共享执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /**
     * 核对完整历史按 run、消息序号和请求位置组织，证据序号跨会话可比较。
     */
    @Test
    void historyOrganizesRunsMessagesAndTurnsWithEvidence() {
        try (Story story = writeStory(folder.resolve("workspace"), folder.resolve("store.db"))) {
            SqliteHistoryReader reader = story.reader();
            SessionHistory history = reader.readHistory(story.sessionId()).orElseThrow();
            // run 的状态与阶段
            assertEquals(1, history.runs().size());
            Run completed = history.runs().getFirst();
            assertEquals(story.runId(), completed.id());
            assertEquals(Run.Status.COMPLETED, completed.status());
            assertEquals(Optional.of(Run.Phase.WORK), completed.phase());
            // 消息按受理序号排列，携带原证据序号与实际纳入位置
            assertEquals(List.of(1L, 5L), history.messages().stream().map(Evidence::sequence).toList());
            assertEquals(List.of(story.firstMessage().messageId(), story.appendedMessage().messageId()),
                    history.messages().stream().map(entry -> entry.value().id()).toList());
            assertEquals(Optional.of("model-request-1"),
                    history.messages().getFirst().value().includedModelRequestId());
            assertEquals(Optional.of("model-request-2"), history.messages().get(1).value().includedModelRequestId());
            // turn 按请求位置排列，回复与工具结果按原批次配对
            assertEquals(2, history.turns().size());
            ModelTurn firstTurn = history.turns().getFirst();
            assertEquals("model-request-1", firstTurn.requestId());
            assertEquals(2L, firstTurn.reply().orElseThrow().sequence());
            assertEquals(StorageStory.reply("model-reply-1", "model-request-1", scenario),
                    firstTurn.reply().orElseThrow().value());
            assertEquals(List.of("tool-call-a1", "tool-call-a2"),
                    firstTurn.results().stream().map(entry -> entry.value().toolCallId()).toList());
            assertEquals(List.of(3L, 4L), firstTurn.results().stream().map(Evidence::sequence).toList());
            ModelTurn secondTurn = history.turns().get(1);
            assertEquals("model-request-2", secondTurn.requestId());
            assertEquals(6L, secondTurn.reply().orElseThrow().sequence());
            assertTrue(secondTurn.results().isEmpty());
            // 完整 Tool Result 可按调用 ID 读取
            assertEquals(ToolResult.Status.SUCCESS, reader.readToolResult("tool-call-a1").orElseThrow().status());
            assertTrue(reader.readToolResult("tool-call-missing").isEmpty());
            // 第二个会话的 run 已中止，未纳入的消息保留原归属且序号跨会话递增
            SessionHistory second = reader.readHistory(story.secondSessionId()).orElseThrow();
            assertEquals(Run.Status.ABORTED, second.runs().getFirst().status());
            assertEquals(Optional.of("用户取消"), second.runs().getFirst().reason());
            assertTrue(second.turns().isEmpty());
            assertEquals(Optional.empty(), second.messages().getFirst().value().includedModelRequestId());
            assertTrue(second.messages().getFirst().sequence() > secondTurn.reply().orElseThrow().sequence());
            // 未知会话返回空
            assertTrue(reader.readHistory("session-missing").isEmpty());
            assertTrue(reader.readSnapshot("session-missing").isEmpty());
        }
    }

    /**
     * 同一 turn 的两次等待在快照和游标补读中分别保留，无需已有模型请求。
     */
    @Test
    void replaysEachTaskWaitOnceAroundSnapshotCursor() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("waits.db"))) {
            SqliteExecutionStore store = database.executionStore();
            SqliteHistoryReader reader = database.historyReader();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            String runId = receipt(store.acceptUserMessage(session.id(), "req-1", "读取文件。", 8)).runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            TaskContextWait first = new TaskContextWait("wait-1", runId, 1, TaskWaitTrigger.INITIAL_CONTEXT_LOAD,
                    session.taskId(), 60000, 19, WaitOutcome.ROUND_FINISHED, 1L, 1L);
            store.recordTaskContextWait(first);
            HistorySnapshot snapshot = reader.readSnapshot(session.id()).orElseThrow();
            assertEquals(List.of(first), snapshot.timelineEvents().taskWaits());
            TaskContextWait second = new TaskContextWait("wait-2", runId, 1, TaskWaitTrigger.AFTER_COMPACTION,
                    session.taskId(), 60000, 60000, WaitOutcome.TIMED_OUT, 1L, 1L);
            store.recordTaskContextWait(second);
            List<CommittedUpdate> updates = reader.readUpdatesAfter(snapshot.cursor());
            assertEquals(1, updates.size());
            assertEquals(List.of(second), updates.getFirst().changes().taskWaits());
            assertTrue(updates.getFirst().changes().turns().isEmpty());
            assertEquals(List.of(first, second), reader.readSnapshot(session.id()).orElseThrow()
                    .timelineEvents().taskWaits());
        }
    }

    /**
     * 核对证据区间按上下界切片，完整回复与结果可以分开出现，无证据区间返回空历史。
     */
    @Test
    void historyRangeSlicesEvidenceByBoundaries() {
        try (Story story = writeStory(folder.resolve("workspace"), folder.resolve("store.db"))) {
            SqliteHistoryReader reader = story.reader();
            String session = story.sessionId();
            // 首个 turn 的证据区间：消息、回复与全部工具结果
            SessionHistory first = reader.readHistoryRange(session, 0, 4).orElseThrow();
            assertEquals(1, first.runs().size());
            assertEquals(List.of(story.firstMessage().messageId()),
                    first.messages().stream().map(entry -> entry.value().id()).toList());
            assertEquals(1, first.turns().size());
            assertTrue(first.turns().getFirst().reply().isPresent());
            assertEquals(2, first.turns().getFirst().results().size());
            // 边界切在完整工具批次之后：只覆盖追加消息与第二个 turn
            SessionHistory middle = reader.readHistoryRange(session, 4, 6).orElseThrow();
            assertEquals(List.of(story.appendedMessage().messageId()),
                    middle.messages().stream().map(entry -> entry.value().id()).toList());
            assertEquals(1, middle.turns().size());
            assertEquals("model-request-2", middle.turns().getFirst().requestId());
            assertTrue(middle.turns().getFirst().reply().isPresent());
            assertTrue(middle.turns().getFirst().results().isEmpty());
            // 只包含一条工具结果的区间返回没有回复的部分 turn
            SessionHistory partial = reader.readHistoryRange(session, 2, 3).orElseThrow();
            assertTrue(partial.messages().isEmpty());
            assertEquals(1, partial.turns().size());
            assertTrue(partial.turns().getFirst().reply().isEmpty());
            assertEquals(List.of("tool-call-a1"), partial.turns().getFirst().results().stream()
                    .map(entry -> entry.value().toolCallId()).toList());
            // 区间内无证据时返回空历史
            SessionHistory empty = reader.readHistoryRange(session, 10, 20).orElseThrow();
            assertTrue(empty.runs().isEmpty());
            assertTrue(empty.messages().isEmpty());
            assertTrue(empty.turns().isEmpty());
            // 无效区间与未知会话
            assertThrows(IllegalArgumentException.class, () -> reader.readHistoryRange(session, 5, 4));
            assertThrows(IllegalArgumentException.class, () -> reader.readHistoryRange(session, -1, 3));
            assertTrue(reader.readHistoryRange("session-missing", 0, 10).isEmpty());
        }
    }

    /**
     * 核对快照游标定位当前提交位置，补读按位置返回各次提交当时的记录视图。
     */
    @Test
    void snapshotAndReplayDeliverCommittedUpdatesByPosition() {
        try (Story story = writeStory(folder.resolve("workspace"), folder.resolve("store.db"))) {
            SqliteHistoryReader reader = story.reader();
            // 快照在同一读取位置提供完整历史、最近 run 和游标
            HistorySnapshot snapshot = reader.readSnapshot(story.sessionId()).orElseThrow();
            RunTimelineEvents timeline = snapshot.timelineEvents();
            assertEquals(reader.readHistory(story.sessionId()).orElseThrow(),
                    new SessionHistory(timeline.runs(), timeline.messages(), timeline.turns()));
            assertEquals(story.runId(), snapshot.latestRun().orElseThrow().id());
            assertEquals(Run.Status.COMPLETED, snapshot.latestRun().orElseThrow().status());
            assertEquals(10, snapshot.cursor().commitPosition());
            // 当前位置之后没有新的已提交更新
            assertTrue(reader.readUpdatesAfter(snapshot.cursor()).isEmpty());
            // 从头补读全部更新，位置递增且数量与提交一致
            List<CommittedUpdate> updates = reader.readUpdatesAfter(new ReplayCursor(story.sessionId(), 0));
            assertEquals(10, updates.size());
            assertEquals(1, updates.getFirst().cursor().commitPosition());
            assertEquals(10, updates.getLast().cursor().commitPosition());
            // 受理提交同时带出排队 run 与首条消息
            CommittedUpdate accepted = updates.getFirst();
            assertEquals(1, accepted.changes().runs().size());
            assertEquals(Run.Status.QUEUED, accepted.changes().runs().getFirst().status());
            assertEquals(List.of(story.firstMessage().messageId()),
                    accepted.changes().messages().stream().map(entry -> entry.value().id()).toList());
            // 回复提交时该 turn 尚无工具结果，结果提交按批次先后补齐
            CommittedUpdate reply = updates.get(3);
            assertEquals(1, reply.changes().turns().size());
            assertEquals(2L, reply.changes().turns().getFirst().reply().orElseThrow().sequence());
            assertTrue(reply.changes().turns().getFirst().results().isEmpty());
            CommittedUpdate writeResult = updates.get(4);
            assertEquals(List.of("tool-call-a1"), writeResult.changes().turns().getFirst().results().stream()
                    .map(entry -> entry.value().toolCallId()).toList());
            assertTrue(writeResult.changes().turns().getFirst().reply().isEmpty());
            CommittedUpdate readResult = updates.get(5);
            assertEquals(List.of("tool-call-a2"), readResult.changes().turns().getFirst().results().stream()
                    .map(entry -> entry.value().toolCallId()).toList());
            // 消息纳入请求时的更新沿用原证据序号，并带出新 turn
            CommittedUpdate inclusion = updates.get(7);
            assertEquals(5L, inclusion.changes().messages().getFirst().sequence());
            assertEquals(Optional.of("model-request-2"),
                    inclusion.changes().messages().getFirst().value().includedModelRequestId());
            assertEquals(1, inclusion.changes().turns().size());
            assertTrue(inclusion.changes().turns().getFirst().reply().isEmpty());
            // 终态提交更新 run
            CommittedUpdate completion = updates.getLast();
            assertEquals(Run.Status.COMPLETED, completion.changes().runs().getFirst().status());
            // 游标越界、负位置和未知会话
            assertThrows(IllegalArgumentException.class,
                    () -> reader.readUpdatesAfter(new ReplayCursor(story.sessionId(), 11)));
            assertThrows(IllegalArgumentException.class,
                    () -> reader.readUpdatesAfter(new ReplayCursor(story.sessionId(), -1)));
            assertThrows(NoSuchElementException.class,
                    () -> reader.readUpdatesAfter(new ReplayCursor("session-missing", 0)));
            // 第二个会话的快照与补读覆盖中止终态
            HistorySnapshot second = reader.readSnapshot(story.secondSessionId()).orElseThrow();
            assertEquals(3, second.cursor().commitPosition());
            assertEquals(Run.Status.ABORTED, second.latestRun().orElseThrow().status());
            List<CommittedUpdate> secondUpdates = reader
                    .readUpdatesAfter(new ReplayCursor(story.secondSessionId(), 0));
            assertEquals(3, secondUpdates.size());
            assertEquals(Run.Status.ABORTED, secondUpdates.getLast().changes().runs().getFirst().status());
        }
    }

    /**
     * 核对 Verifier 的断点可恢复，增量回放携带验收身份，证据提炼范围保持独立。
     */
    @Test
    void replaysVerifierTurnsWithVerificationIdentity() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            SqliteHistoryReader reader = database.historyReader();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "/goal 实现并验收。", 8));
            String runId = first.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            ModelRequest executor = StorageStory.request("executor-request", runId, scenario);
            store.saveExecutorTurn(executor, List.of(first.messageId()), store.readRunGoal(runId), Optional.empty());
            StorageStory.acceptVerification(database, runId, executor.id(), folder.resolve("copy"));
            HistorySnapshot beforeVerification = reader.readSnapshot(session.id()).orElseThrow();
            long lastExecutorEvidence = beforeVerification.timelineEvents().turns().getLast().reply()
                    .orElseThrow().sequence();

            ModelRequest verifier = new ModelRequest("verifier-request", runId, Optional.of("verification-1"), 1,
                    executor.input());
            store.saveVerifierTurn(verifier);
            String attemptId = ModelAttemptFixture.start(database, verifier.id());
            assertEquals(1, store.readTurnProgress(verifier.id()).orElseThrow().attemptCount());
            StoredModelReply reply = StorageStory.reply("verifier-reply", verifier.id(), scenario);
            store.saveModelReply(reply, attemptId, Optional.empty());
            store.saveSandboxRegistration(StorageStory.environment("verifier-sandbox", runId, folder.resolve("copy")));
            String firstCallId = reply.toolCalls().getFirst().id();
            store.recordToolAttempt(
                    new ToolAttempt(firstCallId, Optional.of("verifier-sandbox"), 1,
                            Instant.parse("2026-01-01T00:00:00Z")));
            ToolResult success = new ToolResult(firstCallId, ToolResult.Status.SUCCESS, "已验证。",
                    ToolResult.Source.WORKER, Optional.empty());
            store.saveToolResult(success);
            String lastCallId = reply.toolCalls().getLast().id();
            store.recordToolAttempt(
                    new ToolAttempt(lastCallId, Optional.of("verifier-sandbox"), 1,
                            Instant.parse("2026-01-01T00:00:01Z")));
            ToolResult unknown = new ToolResult(lastCallId, ToolResult.Status.OUTCOME_UNKNOWN, "结果待核对。",
                    ToolResult.Source.HARNESS, Optional.empty());
            store.saveUnknownToolBatch(unknown, List.of());

            assertEquals(Optional.of(reply), store.readTurnProgress(verifier.id()).orElseThrow().reply());
            assertEquals(Optional.of(success), store.readToolProgress(reply.id()).getFirst().result());
            assertEquals(Optional.of(unknown), store.readToolProgress(reply.id()).getLast().result());
            assertEquals(beforeVerification.timelineEvents(), reader.readSnapshot(session.id()).orElseThrow()
                    .timelineEvents());
            List<ModelTurn> replayed = reader.readUpdatesAfter(beforeVerification.cursor()).stream()
                    .flatMap(update -> update.changes().turns().stream()).toList();
            assertEquals(4, replayed.size());
            assertTrue(replayed.stream().allMatch(turn -> turn.verificationId().equals(Optional.of("verification-1"))));
            assertEquals(Optional.of(reply), replayed.get(1).reply().map(Evidence::value));
            assertEquals(new SessionHistory(List.of(), List.of(), List.of()),
                    reader.readHistoryRange(session.id(), lastExecutorEvidence, Long.MAX_VALUE).orElseThrow());
        }
    }

    /**
     * 在两个会话上写出完整执行故事：A 完成 run，B 在同一 Workspace 上中止。
     *
     * @param workspace 两个会话共用的 Workspace 目录
     * @param file 数据库文件位置
     * @return 持有数据库与全部持久 ID 的执行故事
     */
    private Story writeStory(Path workspace, Path file) {
        SqliteDatabase database = SqliteDatabase.open(file);
        SqliteExecutionStore store = database.executionStore();
        SqliteHistoryReader reader = database.historyReader();
        // 会话 A：受理、启动、两轮模型请求与工具批次后完成
        Session sessionA = TaskSessions.create(database, workspace);
        MessageReceipt first = receipt(store.acceptUserMessage(sessionA.id(), "request-1",
                scenario.active().firstMessage().body(), 16));
        String runA = first.runId();
        assertEquals(StartResult.STARTED, store.tryStartRun(runA));
        store.saveExecutorTurn(StorageStory.request("model-request-1", runA, scenario),
                List.of(first.messageId()), Optional.empty(), Optional.empty());

        ModelAttemptFixture.saveReply(database, StorageStory.reply("model-reply-1", "model-request-1", scenario),
                Optional.empty());
        store.saveSandboxRegistration(StorageStory.environment("sandbox-1", runA, workspace));
        store.recordToolAttempt(
                new ToolAttempt("tool-call-a1", Optional.of("sandbox-1"), 1, Instant.parse("2026-01-01T00:00:00Z")));
        store.saveToolResult(
                new ToolResult("tool-call-a1", ToolResult.Status.SUCCESS, "写入完成。", ToolResult.Source.WORKER,
                        Optional.empty()));
        store.recordToolAttempt(
                new ToolAttempt("tool-call-a2", Optional.of("sandbox-1"), 1, Instant.parse("2026-01-01T00:00:01Z")));
        store.saveToolResult(
                new ToolResult("tool-call-a2", ToolResult.Status.SUCCESS, "读取到 hello。", ToolResult.Source.WORKER,
                        Optional.empty()));
        MessageReceipt appended = receipt(store.acceptUserMessage(sessionA.id(), "request-2",
                scenario.appendedMessage().body(), 16));
        store.saveExecutorTurn(
                new ModelRequest("model-request-2", runA, Optional.empty(), 2,
                        scenario.modelProgress().request().input()),
                List.of(appended.messageId()), Optional.empty(), Optional.empty());

        Message textOnly = new Message(Message.Role.ASSISTANT, List.of(new TextBlock("写入完成，内容已核对。")),
                Optional.empty());
        ModelAttemptFixture.saveReply(database,
                new StoredModelReply("model-reply-2", "model-request-2", textOnly, List.of()),
                Optional.empty());
        assertEquals(CompletionResult.COMPLETED, store.tryCompleteRun(runA));
        // 会话 B：同一 Workspace 上受理、启动后中止，消息未纳入任何请求
        Session sessionB = TaskSessions.create(database, workspace);
        MessageReceipt queued = receipt(store.acceptUserMessage(sessionB.id(), "request-b1",
                scenario.queued().firstMessage().body(), 8));
        String runB = queued.runId();
        assertEquals(StartResult.STARTED, store.tryStartRun(runB));
        store.recordAbortIntent(runB, "用户取消");
        store.commitAbortedRun(runB);
        return new Story(database, store, reader, sessionA.id(), sessionB.id(), runA, runB, first, appended,
                queued);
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

    /**
     * 持有执行故事的数据库句柄与全部持久 ID。
     *
     * @param database 故事使用的数据库
     * @param store 故事使用的执行存储
     * @param reader 故事使用的历史读取器
     * @param sessionId 会话 A 的 ID
     * @param secondSessionId 会话 B 的 ID
     * @param runId 会话 A 的 run ID
     * @param secondRunId 会话 B 的 run ID
     * @param firstMessage 会话 A 的首条消息回执
     * @param appendedMessage 会话 A 的追加消息回执
     * @param queuedMessage 会话 B 的首条消息回执
     */
    private record Story(SqliteDatabase database, SqliteExecutionStore store, SqliteHistoryReader reader,
            String sessionId, String secondSessionId, String runId, String secondRunId, MessageReceipt firstMessage,
            MessageReceipt appendedMessage, MessageReceipt queuedMessage) implements AutoCloseable {

        /**
         * 关闭故事持有的数据库连接。
         */
        @Override
        public void close() {
            database.close();
        }
    }
}
