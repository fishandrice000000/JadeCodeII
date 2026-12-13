package com.jadecode.harness.storage;

import com.jadecode.harness.model.ModelAttemptStore;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.TokenUsage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.time.Instant;
import java.util.Objects;
import org.sqlite.SQLiteErrorCode;

/** 在两个短事务中保存模型尝试的开始记录和结束快照。 */
public final class SqliteModelAttemptStore implements ModelAttemptStore {

    /** 每次开始或结束写入遇到临时 SQLite 故障时，最多重试一次。 */
    private static final int WRITE_ATTEMPTS = 2;

    /** 与 Turn、回复及辅助流程共享的 SQLite 数据库。 */
    private final SqliteDatabase database;

    /**
     * 建立模型审计存储。
     *
     * @param database 保存执行事实的本地数据库
     */
    SqliteModelAttemptStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 登记一次发送。正式 Turn 的尝试计数与开始记录共同提交，写入重试复用同一个尝试 ID。
     *
     * @param start 本次调用的固定配置、身份和用途
     * @return 本次调用的已登记序号
     * @throws IllegalStateException Turn 无法继续，或写入无法完成
     */
    @Override
    public int start(Start start) {
        return writeWithRetry(db -> {
            Connection jdbc = db.jdbc();
            int existing = registeredNumber(jdbc, start);
            if (existing > 0) {
                return existing;
            }
            int number = start.purpose().usesTurn() ? incrementTurn(db, jdbc, start) : start.attemptNumber();
            insertStart(jdbc, start, number);
            return number;
        });
    }

    /**
     * 按开始记录的 Provider 和模型插入结束快照，已存在且内容相同视为提交成功。
     *
     * @param attemptId 已登记的尝试 ID
     * @param finishedAt 调用结束时间
     * @param status 完整响应使用 OK，异常响应使用具体错误
     * @param usage 完整回复报告的用量，异常回复各项均未知
     * @throws IllegalStateException 找不到对应的开始记录、结束快照有冲突或写入失败
     */
    @Override
    public void finish(String attemptId, Instant finishedAt, String status, TokenUsage usage) {
        writeWithRetry(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement insert = jdbc.prepareStatement("""
                    INSERT INTO model_attempt_usage(attempt_id, provider, model, input_tokens, cache_read_tokens,
                        cache_write_tokens, output_tokens, finished_at, status)
                    SELECT attempt_id, provider, model, ?, ?, ?, ?, ?, ? FROM model_attempts WHERE attempt_id = ?
                    ON CONFLICT(attempt_id) DO NOTHING
                    """)) {
                bindUsage(insert, attemptId, finishedAt, status, usage);
                if (insert.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement query = jdbc.prepareStatement("""
                    SELECT 1 FROM model_attempt_usage
                    WHERE input_tokens IS ? AND cache_read_tokens IS ? AND cache_write_tokens IS ?
                        AND output_tokens IS ? AND finished_at = ? AND status = ? AND attempt_id = ?
                    """)) {
                bindUsage(query, attemptId, finishedAt, status, usage);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("尝试未登记或结束快照冲突: " + attemptId);
                    }
                }
            }
            return null;
        });
    }

    /**
     * 检查本次开始登记是否已提交，避免重试写入时重复增加 Turn 的尝试计数。
     *
     * @param jdbc 事务连接
     * @param start 待登记的本次尝试
     * @return 已登记的序号，尚未登记时为零
     * @throws SQLException 查询失败
     * @throws IllegalStateException 已有尝试 ID 对应另一份记录
     */
    private static int registeredNumber(Connection jdbc, Start start) throws SQLException {
        var options = start.request().input().options();
        try (PreparedStatement query = jdbc.prepareStatement("""
                SELECT CASE WHEN request_id = ? AND purpose = ? AND provider = ? AND model = ? AND started_at = ?
                    THEN attempt_no ELSE 0 END FROM model_attempts WHERE attempt_id = ?
                """)) {
            query.setString(1, start.requestId());
            query.setString(2, start.purpose().name());
            query.setString(3, options.provider());
            query.setString(4, options.model());
            query.setLong(5, start.startedAt().toEpochMilli());
            query.setString(6, start.attemptId());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return 0;
                }
                int number = rows.getInt(1);
                if (number == 0 || (!start.purpose().usesTurn() && number != start.attemptNumber())) {
                    throw new IllegalStateException("尝试身份已登记: " + start.attemptId());
                }
                return number;
            }
        }
    }

    /**
     * 核对已保存的 Turn 和可继续执行的状态，并分配下一个持久尝试序号。
     *
     * @param db 当前数据库
     * @param jdbc 事务连接
     * @param start 正式 Turn 的待登记尝试
     * @return 递增后的 Turn 尝试计数
     * @throws SQLException 查询或递增失败
     * @throws IllegalStateException Turn 不匹配、已结束或 Executor Run 已登记中止意图
     */
    private static int incrementTurn(SqliteDatabase db, Connection jdbc, Start start) throws SQLException {
        ModelRequest request = start.request();
        String from;
        String ownerColumn;
        String ownerId;
        if (start.purpose() == Purpose.CURATOR) {
            from = "curator_turns";
            ownerColumn = "curator_run_id";
            ownerId = request.runId();
        } else {
            ModelRequest saved = db.requireSessionTurn(jdbc, start.requestId());
            if (!saved.runId().equals(request.runId()) || !saved.verificationId().equals(request.verificationId())
                    || (start.purpose() == Purpose.VERIFIER) != saved.verificationId().isPresent()) {
                throw new IllegalStateException("模型尝试与 Turn 归属不一致: " + request.id());
            }
            SqliteExecutionStore.requireRunningWithoutAbort(db.requireRunRow(jdbc, saved.runId()), "登记模型尝试");
            from = start.purpose() == Purpose.VERIFIER ? "verifier_turns" : "executor_turns";
            ownerColumn = start.purpose() == Purpose.VERIFIER ? "verifier_run_id" : "executor_run_id";
            ownerId = saved.verificationId().orElse(saved.runId());
        }
        if (ModelReplySql.findReply(jdbc, request.id()).isPresent()) {
            throw new IllegalStateException("模型请求已有已提交的完整回复: " + request.id());
        }
        try (PreparedStatement update = jdbc.prepareStatement(
                "UPDATE " + from + " SET attempt_count = attempt_count + 1 WHERE id = ? AND " + ownerColumn
                        + " = ? RETURNING attempt_count")) {
            update.setString(1, request.id());
            update.setString(2, ownerId);
            try (ResultSet rows = update.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("找不到模型尝试对应的 Turn: " + request.id());
                }
                return rows.getInt(1);
            }
        }
    }

    /**
     * 写入开始记录。压缩引用的是拟覆盖末尾的 Turn，交付判定记录即将准备的 Turn 序号。
     *
     * @param jdbc 事务连接
     * @param start 本次调用的身份和业务位置
     * @param number 已分配的尝试序号
     * @throws SQLException 开始记录写入失败
     */
    private static void insertStart(Connection jdbc, Start start, int number) throws SQLException {
        ModelRequest request = start.request();
        String executorTurn = null;
        String verifierTurn = null;
        String curatorTurn = null;
        String executorRun = null;
        Long candidateTurn = null;
        String rollout = null;
        switch (start.purpose()) {
            case EXECUTOR -> executorTurn = request.id();
            case VERIFIER -> verifierTurn = request.id();
            case CURATOR -> curatorTurn = request.id();
            case DELIVERY -> {
                executorRun = request.runId();
                candidateTurn = request.turnNumber();
            }
            case ROLLOUT -> rollout = start.relatedId().orElseThrow();
            case COMPACTION -> {
                executorRun = request.runId();
                if (request.verificationId().isPresent()) {
                    verifierTurn = start.relatedId().orElseThrow();
                } else {
                    executorTurn = start.relatedId().orElseThrow();
                }
            }
        }
        try (PreparedStatement insert = jdbc.prepareStatement("""
                INSERT INTO model_attempts(attempt_id, request_id, attempt_no, purpose, executor_turn_id,
                    verifier_turn_id, curator_turn_id, executor_run_id, candidate_turn_no, rollout_request_id,
                    provider, model, started_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, start.attemptId());
            insert.setString(2, start.requestId());
            insert.setInt(3, number);
            insert.setString(4, start.purpose().name());
            insert.setString(5, executorTurn);
            insert.setString(6, verifierTurn);
            insert.setString(7, curatorTurn);
            insert.setString(8, executorRun);
            insert.setObject(9, candidateTurn);
            insert.setString(10, rollout);
            insert.setString(11, request.input().options().provider());
            insert.setString(12, request.input().options().model());
            insert.setLong(13, start.startedAt().toEpochMilli());
            insert.executeUpdate();
        }
    }

    /**
     * 为写入和幂等检查绑定同一份快照，缺失字段按 SQL NULL 处理。
     *
     * @param statement 写入或检查语句
     * @param attemptId 已登记的尝试 ID
     * @param finishedAt 调用结束时间
     * @param status 调用结束状态
     * @param usage 供应商提供的用量
     * @throws SQLException 无法绑定参数
     */
    private static void bindUsage(PreparedStatement statement, String attemptId, Instant finishedAt,
            String status, TokenUsage usage) throws SQLException {
        statement.setObject(1, usage.inputTokens().orElse(null));
        statement.setObject(2, usage.cacheReadTokens().orElse(null));
        statement.setObject(3, usage.cacheWriteTokens().orElse(null));
        statement.setObject(4, usage.outputTokens().orElse(null));
        statement.setLong(5, finishedAt.toEpochMilli());
        statement.setString(6, status);
        statement.setString(7, attemptId);
    }

    /**
     * 在临时锁冲突或 JDBC 报告的临时错误后重试同一事务。
     *
     * @param <T> 事务返回值类型
     * @param work 可重复提交同一记录的事务
     * @return 成功提交的结果
     * @throws IllegalStateException 写入无法完成
     */
    private <T> T writeWithRetry(SqliteDatabase.DbWork<T> work) {
        for (int attempt = 1;; attempt++) {
            try {
                return database.write(work);
            } catch (IllegalStateException failure) {
                if (attempt >= WRITE_ATTEMPTS || !transientFailure(failure)) {
                    throw failure;
                }
            }
        }
    }

    /**
     * 识别 SQLite 锁冲突和 JDBC 临时错误，扩展 SQLite 状态码取其低八位主码。
     *
     * @param failure 写入失败
     * @return 错误允许再次尝试原事务时为真
     */
    private static boolean transientFailure(IllegalStateException failure) {
        if (failure.getCause() instanceof SQLException sql) {
            int code = sql.getErrorCode() & 0xff;
            return sql instanceof SQLTransientException || code == SQLiteErrorCode.SQLITE_BUSY.code
                    || code == SQLiteErrorCode.SQLITE_LOCKED.code;
        }
        return false;
    }
}
