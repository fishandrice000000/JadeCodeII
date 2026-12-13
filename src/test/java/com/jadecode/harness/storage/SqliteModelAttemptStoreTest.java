package com.jadecode.harness.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelAttemptStore.Start;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.RunGoal;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.HistoryReader.MeasuredInput;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.task.CuratorRunStore.ReadProgress;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

/** 用真实 SQLite 和可控的模型调用验证审计事务与回复归属。 */
class SqliteModelAttemptStoreTest {

    /** 每个测试独立的目录。 */
    @TempDir
    Path folder;

    /** 供正常结束用例提交的固定响应。 */
    private static final Success REPLY = new Success(
            new Message(Message.Role.ASSISTANT, List.of(new TextBlock("已完成。")), Optional.empty()),
            new TokenUsage(Optional.of(20L), Optional.of(80L), Optional.of(0L), Optional.of(3L)),
            Optional.of("end_turn"));

    /**
     * 登记事务回滚时不发送。临时错误重试后，模型收到已成功登记的第 1 次调用。
     *
     * @throws Exception 模型调用或数据库访问失败
     */
    @Test
    void beginsAtomicallyBeforeSending() throws Exception {
        try (SqliteDatabase db = SqliteDatabase.open(folder.resolve("audit.sqlite"))) {
            ModelRequest request = firstTurn(db);
            var invoked = new AtomicInteger();
            var calls = new ModelCalls((fixed, number, onUpdate) -> {
                invoked.incrementAndGet();
                assertEquals(1, number);
                assertEquals(1, scalar(db, "SELECT count(*) FROM model_attempts"));
                return REPLY;
            }, db.modelAttemptStore());
            db.armCommitInterceptor(() -> {
                throw new IllegalStateException("模拟开始记录永久写入失败");
            });
            assertThrows(IllegalStateException.class,
                    () -> calls.completeTurn(request, Purpose.EXECUTOR, (number, update) -> {
                    }));
            assertEquals(0, invoked.get());
            assertEquals(0, scalar(db, "SELECT count(*) FROM model_attempts"));
            assertEquals(0, scalar(db, "SELECT attempt_count FROM executor_turns"));

            db.armCommitInterceptor(SqliteModelAttemptStoreTest::busy);
            var completed = calls.completeTurn(request, Purpose.EXECUTOR, (number, update) -> {
            });
            assertEquals(REPLY, completed.result());
            assertEquals(1, invoked.get());
            assertEquals(1, scalar(db, "SELECT attempt_count FROM executor_turns"));
            assertEquals(1, scalar(db, "SELECT count(*) FROM model_attempt_usage WHERE cache_write_tokens = 0"));
        }
    }

    /**
     * 失败尝试保留独立状态，成功回复可在其用量快照写入失败后提交。
     *
     * @throws Exception 模型调用或数据库访问失败
     */
    @Test
    void failedEndWritePreservesReplyAndAttemptLineage() throws Exception {
        try (SqliteDatabase db = SqliteDatabase.open(folder.resolve("audit.sqlite"))) {
            ModelRequest request = firstTurn(db);
            var calls = new ModelCalls((fixed, number, onUpdate) -> {
                if (number == 1) {
                    db.armCommitInterceptor(SqliteModelAttemptStoreTest::busy);
                    return new Failure(FailureKind.STREAM_INTERRUPTED, true, "流中断", Optional.empty());
                }
                db.armCommitInterceptor(() -> {
                    throw new IllegalStateException("模拟结束快照永久写入失败");
                });
                return REPLY;
            }, db.modelAttemptStore());
            assertInstanceOf(Failure.class, calls.completeTurn(
                    request, Purpose.EXECUTOR, (number, update) -> {
                    }).result());
            var adopted = calls.completeTurn(request, Purpose.EXECUTOR, (number, update) -> {
            });
            var reply = new StoredModelReply("reply-1", request.id(), REPLY.reply(), List.of());
            db.executionStore().saveModelReply(reply, adopted.attemptId(), REPLY.inputTokens());
            assertEquals(2, scalar(db, "SELECT count(*) FROM model_attempts"));
            assertEquals(1, scalar(db, """
                    SELECT count(*) FROM model_attempt_usage WHERE status = 'STREAM_INTERRUPTED'
                        AND input_tokens IS NULL AND cache_read_tokens IS NULL AND cache_write_tokens IS NULL
                        AND output_tokens IS NULL
                    """));
            assertEquals(2, scalar(db, """
                    SELECT a.attempt_no FROM model_replies r JOIN model_attempts a USING(attempt_id)
                    LEFT JOIN model_attempt_usage u USING(attempt_id) WHERE u.attempt_id IS NULL
                    """));
        }
    }

    /** 原样重放开始与结束记录只写一次，终态内容或回复所属 Turn 冲突时拒绝提交。 */
    @Test
    void recordsAreIdempotentAndReplyCannotReferenceAnotherTurn() throws Exception {
        try (SqliteDatabase db = SqliteDatabase.open(folder.resolve("audit.sqlite"))) {
            ModelRequest request = firstTurn(db);
            var attempts = db.modelAttemptStore();
            Instant timestamp = Instant.ofEpochMilli(1234);
            var start = new Start("attempt", request.id(), Purpose.EXECUTOR, request, 0, Optional.empty(), timestamp);
            assertEquals(1, attempts.start(start));
            assertEquals(1, attempts.start(start));
            attempts.finish(start.attemptId(), timestamp, "OK", REPLY.usage());
            attempts.finish(start.attemptId(), timestamp, "OK", REPLY.usage());
            assertThrows(IllegalStateException.class,
                    () -> attempts.finish(start.attemptId(), timestamp, "HTTP_429", TokenUsage.UNKNOWN));
            var second = new ModelRequest("turn-2", request.runId(), Optional.empty(), 2, request.input());
            var store = db.executionStore();
            store.saveExecutorTurn(second, List.of(), Optional.empty(), Optional.empty());
            var reply = new StoredModelReply("other-reply", second.id(), REPLY.reply(), List.of());
            assertThrows(StorageException.class,
                    () -> store.saveModelReply(reply, start.attemptId(), REPLY.inputTokens()));
            assertEquals(0, scalar(db, "SELECT count(*) FROM model_replies"));
            assertEquals(1, scalar(db, "SELECT count(*) FROM model_attempt_usage WHERE status = 'OK'"));
        }
    }

    /**
     * 辅助调用缺少业务标识时拒绝登记，模型适配器收不到该请求。
     *
     * @param purpose 需要 rollout 请求或压缩端点的辅助用途
     */
    @ParameterizedTest
    @EnumSource(value = Purpose.class, names = { "ROLLOUT", "COMPACTION" })
    void auxiliaryAttemptRequiresRelatedId(Purpose purpose) {
        try (SqliteDatabase db = SqliteDatabase.open(folder.resolve("audit.sqlite"))) {
            ModelRequest request = firstTurn(db);
            var calls = new ModelCalls((fixed, number, onUpdate) -> {
                throw new AssertionError("无业务标识的辅助请求已发送");
            }, db.modelAttemptStore());
            assertThrows(IllegalArgumentException.class, () -> new Start("attempt", "aux", purpose, request, 1,
                    Optional.empty(), Instant.now()));
            assertThrows(IllegalArgumentException.class,
                    () -> calls.completeAuxiliary(request, purpose, "aux", "", 1));
            assertThrows(IllegalArgumentException.class,
                    () -> calls.completeAuxiliary(request, purpose, "aux", " \t", 1));
            assertEquals(0, scalar(db, "SELECT count(*) FROM model_attempts"));
        }
    }

    /** 新版结构拒绝旧用途以及与用途不符的关联，正式 Turn、摘要来源 Run 和 rollout 请求仍受外键约束。 */
    @Test
    void schemaRejectsRetiredPurposeAndInvalidAttemptLinks() {
        try (SqliteDatabase db = SqliteDatabase.open(folder.resolve("audit.sqlite"))) {
            ModelRequest request = firstTurn(db);
            db.modelAttemptStore().start(new Start("attempt", request.id(), Purpose.EXECUTOR, request, 0,
                    Optional.empty(), Instant.now()));
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_CHECK, """
                    INSERT INTO model_attempts(attempt_id, request_id, attempt_no, purpose, provider, model, started_at)
                    VALUES('retired', 'retired', 1, 'DELIVERY', 'scripted', 'scripted-model', 0)
                    """);
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_CHECK,
                    "UPDATE model_attempts SET request_id = 'another-request'");
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_CHECK, """
                    UPDATE model_attempts SET executor_run_id = (SELECT executor_run_id FROM executor_turns)
                    """);
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_CHECK,
                    "UPDATE model_attempts SET purpose = 'COMPACTION'");
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_FOREIGNKEY, """
                    UPDATE model_attempts SET executor_turn_id = 'missing-turn', request_id = 'missing-turn'
                    """);
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_FOREIGNKEY, """
                    UPDATE model_attempts SET purpose = 'COMPACTION', executor_run_id = 'missing-run'
                    """);
            assertRejectedUpdate(db, SQLiteErrorCode.SQLITE_CONSTRAINT_FOREIGNKEY, """
                    UPDATE model_attempts SET purpose = 'ROLLOUT', executor_turn_id = NULL,
                        rollout_request_id = 'missing-rollout'
                    """);
            assertEquals(1, scalar(db, "SELECT count(*) FROM model_attempts WHERE purpose = 'EXECUTOR'"));
        }
    }

    /**
     * 三类正式 Turn 的回复提交失败后，重开仍只有原输入和来源尝试。重新提交后，回复、证据和对应回放一致。
     *
     * @param purpose 保存该回复的正式用途
     */
    @ParameterizedTest
    @EnumSource(value = Purpose.class, names = { "EXECUTOR", "VERIFIER", "CURATOR" })
    void turnReplyKeepsAttemptUsageAndReplayAcrossReopen(Purpose purpose) {
        Path file = folder.resolve("turn-reply.sqlite");
        String attemptId = "source-attempt";
        var options = new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 128, Optional.of("low"));
        var input = new ModelInput(options, "保存的系统输入", List.of(), List.of());
        Session session;
        ModelRequest request;
        StoredModelReply reply;
        long position;
        try (SqliteDatabase db = SqliteDatabase.open(file)) {
            session = TaskSessions.create(db, folder.resolve("workspace"));
            request = saveTurnForRole(db, session, input, purpose);
            Instant time = Instant.ofEpochMilli(1234);
            var attempts = db.modelAttemptStore();
            assertThrows(IllegalArgumentException.class, () -> new Start(attemptId, request.id(), purpose, request, 0,
                    Optional.of("auxiliary-target"), time));
            assertEquals(1, attempts.start(new Start(attemptId, request.id(), purpose, request, 0,
                    Optional.empty(), time)));
            attempts.finish(attemptId, time, "OK", REPLY.usage());
            var arguments = JsonNodeFactory.instance.objectNode().put("path", "notes.txt");
            var message = new Message(Message.Role.ASSISTANT, List.of(new TextBlock("读取文件"),
                    new ToolCallBlock("provider-call", "read_file", arguments)), Optional.empty());
            reply = new StoredModelReply("reply-under-test", request.id(), message,
                    List.of(new ToolCall("persisted-call", "reply-under-test", 1)));
            position = purpose == Purpose.CURATOR
                    ? db.curatorRunStore().readReplayAfter(request.runId(), 0).getLast().commitPosition()
                    : db.historyReader().readSnapshot(session.id()).orElseThrow().cursor().commitPosition();
            db.armCommitInterceptor(() -> {
                throw new IllegalStateException("模拟模型回复提交失败");
            });
            assertThrows(IllegalStateException.class, () -> saveRoleReply(db, request, purpose, reply, attemptId));
        }
        ModelTurn committed;
        try (SqliteDatabase db = SqliteDatabase.open(file)) {
            assertEquals(new MeasuredInput(input, Optional.empty()),
                    db.historyReader().readMeasuredInput(request.id()).orElseThrow());
            assertThrows(NoSuchElementException.class, () -> db.executionStore().readToolProgress(reply.id()));
            assertEquals(0, scalar(db, "SELECT count(*) FROM agent_tool_calls WHERE id = 'persisted-call'"));
            assertEquals(1, scalar(db, """
                    SELECT count(*) FROM model_attempts a JOIN model_attempt_usage u USING (attempt_id)
                    WHERE a.attempt_id = 'source-attempt' AND a.attempt_no = 1 AND u.status = 'OK'
                        AND a.request_id = coalesce(a.executor_turn_id, a.verifier_turn_id, a.curator_turn_id)
                        AND a.executor_run_id IS NULL AND a.rollout_request_id IS NULL
                    """));
            assertTrue(readReplyReplay(db, session, request, purpose, position).isEmpty());
            saveRoleReply(db, request, purpose, reply, attemptId);
            List<ModelTurn> replay = readReplyReplay(db, session, request, purpose, position);
            assertEquals(1, replay.size());
            committed = replay.getFirst();
            assertEquals(request.verificationId(), committed.verificationId());
            assertEquals(reply, committed.reply().orElseThrow().value());
            assertTrue(committed.reply().orElseThrow().sequence() > 0);
        }
        try (SqliteDatabase db = SqliteDatabase.open(file)) {
            assertEquals(List.of(committed), readReplyReplay(db, session, request, purpose, position));
            assertEquals(new MeasuredInput(input, REPLY.inputTokens()),
                    db.historyReader().readMeasuredInput(request.id()).orElseThrow());
            assertEquals(reply.toolCalls(), db.executionStore().readToolProgress(reply.id())
                    .stream().map(ToolProgress::call).toList());
            assertEquals(reply, db.read(source -> ModelReplySql.findReply(source.jdbc(), request.id())
                    .orElseThrow().reply()));
            assertEquals(committed.reply().orElseThrow().sequence(), scalar(db, """
                    SELECT evidence_sequence FROM model_replies WHERE id = 'reply-under-test'
                        AND attempt_id = 'source-attempt' AND input_tokens = 100
                    """));
        }
    }

    /**
     * 按真实业务入口登记待回复的 Turn。验收前先提交 Executor 的完工回复并受理候选。
     *
     * @param db 测试数据库
     * @param session 为测试创建的会话和 Task
     * @param input 固定输入
     * @param purpose 待回复 Turn 的用途
     * @return 已提交的目标请求
     */
    private ModelRequest saveTurnForRole(SqliteDatabase db, Session session, ModelInput input, Purpose purpose) {
        if (purpose == Purpose.CURATOR) {
            var base = db.taskStore().findLatest(session.taskId()).orElseThrow();
            var curator = db.curatorRunStore();
            var context = new CurationContext(base, List.of(), List.of());
            var settings = new CurationSettings(4, 2, 10_000, 0, 512, 4, "整理材料", input.options());
            String runId = curator.open(context, settings).runId();
            var request = new ModelRequest("turn-under-test", runId, Optional.empty(), 1, input);
            curator.saveCuratorTurn(request, ReadProgress.empty());
            return request;
        }
        var store = db.executionStore();
        String goal = "核对内容";
        String body = purpose == Purpose.VERIFIER ? "/goal " + goal : "核对内容";
        MessageReceipt receipt = assertInstanceOf(MessageReceipt.class,
                store.acceptUserMessage(session.id(), "start", body, 8));
        assertEquals(ExecutionStore.StartResult.STARTED, store.tryStartRun(receipt.runId()));
        if (purpose == Purpose.EXECUTOR) {
            var request = new ModelRequest("turn-under-test", receipt.runId(), Optional.empty(), 1, input);
            store.saveExecutorTurn(request, List.of(receipt.messageId()), Optional.empty(), Optional.empty());
            return request;
        }
        String runId = receipt.runId();
        var finalRequest = new ModelRequest("executor-final-turn", runId, Optional.empty(), 1, input);
        store.saveExecutorTurn(finalRequest, List.of(receipt.messageId()),
                Optional.of(new RunGoal(receipt.messageId(), 1, goal)), Optional.empty());
        ModelAttemptFixture.saveReply(db, new StoredModelReply("executor-final-reply", finalRequest.id(),
                REPLY.reply(), List.of()), REPLY.inputTokens());
        String verificationId = "verification";
        var candidate = new VerificationRun(verificationId, runId, "executor-final-reply", receipt.messageId(), goal,
                "0".repeat(64), new Copy("verifier-copy", folder.resolve("copy")), 4);
        var verification = db.verificationStore();
        assertEquals(Optional.of(candidate), verification.beginPreparation(candidate));
        assertTrue(verification.acceptPrepared(verificationId));
        var request = new ModelRequest("turn-under-test", runId, Optional.of(verificationId), 1, input);
        store.saveVerifierTurn(request);
        return request;
    }

    /**
     * 在该角色原有的事务入口保存待验收的回复和来源尝试。
     *
     * @param db 测试数据库
     * @param request 该回复的固定输入
     * @param purpose 正式模型尝试的用途
     * @param reply 完整回复
     * @param attemptId 已登记的来源尝试
     */
    private static void saveRoleReply(SqliteDatabase db, ModelRequest request, Purpose purpose, StoredModelReply reply,
            String attemptId) {
        if (purpose == Purpose.CURATOR) {
            db.curatorRunStore().saveModelReply(request.runId(), reply, attemptId, REPLY.inputTokens());
        } else {
            db.executionStore().saveModelReply(reply, attemptId, REPLY.inputTokens());
        }
    }

    /**
     * 读取回复提交前的游标后新增的 Turn，Curator 使用整理轮自身的回放位置。
     *
     * @param db 测试数据库
     * @param session 该测试创建的会话
     * @param request 该回复的固定输入
     * @param purpose 正式模型尝试的用途
     * @param position 回复提交前的排他游标
     * @return 新增的模型 Turn 回放
     */
    private static List<ModelTurn> readReplyReplay(SqliteDatabase db, Session session, ModelRequest request,
            Purpose purpose, long position) {
        if (purpose == Purpose.CURATOR) {
            return db.curatorRunStore().readReplayAfter(request.runId(), position).stream()
                    .filter(entry -> entry.recordKind().equals(CommitLogJson.MODEL_TURN_KIND))
                    .map(entry -> CommitLogJson.readTurnView(entry.recordJson()).turn()).toList();
        }
        return db.historyReader().readUpdatesAfter(new ReplayCursor(session.id(), position)).stream()
                .flatMap(update -> update.changes().turns().stream()).toList();
    }

    /**
     * 保存一次进行中的测试 Run 和首个 Turn。
     *
     * @param db 测试数据库
     * @return 正式的固定输入
     */
    private ModelRequest firstTurn(SqliteDatabase db) {
        var session = TaskSessions.create(db, folder.resolve("workspace"));
        var store = db.executionStore();
        MessageReceipt receipt = assertInstanceOf(MessageReceipt.class,
                store.acceptUserMessage(session.id(), "message-1", "测试模型用量", 8));
        store.tryStartRun(receipt.runId());
        var options = new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 128, Optional.empty());
        var request = new ModelRequest("turn-1", receipt.runId(), Optional.empty(), 1,
                new ModelInput(options, "测试", List.of(), List.of()));
        store.saveExecutorTurn(request, List.of(receipt.messageId()), Optional.empty(), Optional.empty());
        return request;
    }

    /**
     * 查询一条审计计数或关联序号。
     *
     * @param db 测试数据库
     * @param sql 返回一个整数的查询
     * @return 查询结果的第一列
     */
    private static int scalar(SqliteDatabase db, String sql) {
        return db.read(source -> {
            try (var statement = source.jdbc().createStatement(); var rows = statement.executeQuery(sql)) {
                rows.next();
                return rows.getInt(1);
            }
        });
    }

    /**
     * 执行一条非法审计写入并核对 SQLite 拒绝它的具体约束。
     *
     * @param db 已启用外键检查的测试数据库
     * @param expected 预期触发的 SQLite 约束错误
     * @param sql 待拒绝的写入语句
     */
    private static void assertRejectedUpdate(SqliteDatabase db, SQLiteErrorCode expected, String sql) {
        StorageException failure = assertThrows(StorageException.class, () -> db.write(source -> {
            try (var statement = source.jdbc().createStatement()) {
                return statement.executeUpdate(sql);
            }
        }));
        assertEquals(expected, assertInstanceOf(SQLiteException.class, failure.getCause()).getResultCode());
    }

    /** 在事务提交前触发一次可重试的 SQLite 写入错误。 */
    private static void busy() {
        throw new StorageException("SQLite 暂时忙", new SQLException("忙", "", SQLiteErrorCode.SQLITE_BUSY.code));
    }
}
