package com.jadecode.harness.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.model.ContentBlock.TextBlock;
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
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteErrorCode;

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

    /** 在事务提交前触发一次可重试的 SQLite 写入错误。 */
    private static void busy() {
        throw new StorageException("SQLite 暂时忙", new SQLException("忙", "", SQLiteErrorCode.SQLITE_BUSY.code));
    }
}
