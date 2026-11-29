package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.context.ContextSummaryStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/**
 * 在 SQLite 中保存各执行历史的最近已提交上下文摘要及其累计覆盖边界。
 * 每个会话与作用域（Executor 会话历史或某次独立验收）保留一份最新摘要。
 * 发布在一个短写事务内核对摘要生成时使用的基线、端点归属、位置推进与工具批次完整性，
 * 模型生成摘要的调用发生在事务之外。摘要不进入会话回放流，按作用域查询。
 * 数据库访问经所属 {@link SqliteDatabase} 的互斥锁串行执行，
 * 读写无法完成时抛出 {@link IllegalStateException}，失败的发布事务整体回滚。
 */
public final class SqliteContextSummaryStore implements ContextSummaryStore {

    /** Executor 会话历史的摘要作用域。 */
    private static final String EXECUTOR_SCOPE = "";

    /** 在摘要行与文件清单之间转换 JSON 的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 摘要存储使用的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的摘要存储。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteContextSummaryStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 从同一行读取指定作用域最近已提交的正文、累计文件清单和端点。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，读取 Executor 的 Session History 摘要时为空
     * @return 已提交的摘要和覆盖端点，尚未发布时为空
     * @throws IllegalStateException SQLite 读取失败或清单 JSON 无法解码
     */
    @Override
    public Optional<ContextSummary> findLatest(String sessionId, Optional<String> verificationId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(verificationId, "verificationId");
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc().prepareStatement(
                    "SELECT COALESCE(s.covered_through_executor_turn_id, s.covered_through_verifier_turn_id) AS endpoint,"
                            + " s.summary_text, s.appendix_json FROM context_compaction_summaries s"
                            + " LEFT JOIN verifier_runs v ON s.verifier_run_id = v.id"
                            + " WHERE COALESCE(s.session_id, v.session_id) = ? AND s.verifier_run_id IS ?")) {
                find.setString(1, sessionId);
                find.setString(2, verificationId.orElse(null));
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new ContextSummary(sessionId, verificationId,
                            rows.getString("endpoint"), rows.getString("summary_text"),
                            readAppendix(rows.getString("appendix_json"))));
                }
            }
        });
    }

    /**
     * 在同一事务核对摘要基线并发布新摘要及其累计覆盖端点。
     * 校验端点归属、上一份边界、位置推进和工具批次完整性，再在一条语句内写入正文、文件清单和端点。
     *
     * @param summary 待发布的摘要和覆盖端点
     * @param expectedPreviousRequestId 生成摘要时使用的上一份覆盖端点，首次发布时为空
     * @return 已原子发布时为 true，基线已被其他摘要推进时为 false
     * @throws IllegalArgumentException 摘要为空、覆盖端点不属于该历史、位置未推进，或工具批次结果尚未齐备
     * @throws java.util.NoSuchElementException 会话不存在
     * @throws IllegalStateException SQLite 写入失败或清单 JSON 无法编码
     */
    @Override
    public boolean publish(ContextSummary summary, Optional<String> expectedPreviousRequestId) {
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(expectedPreviousRequestId, "expectedPreviousRequestId");
        if (summary.body().isBlank()) {
            throw new IllegalArgumentException("摘要正文不能为空白");
        }
        String scope = scopeOf(summary.verificationId());
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            db.requireSession(jdbc, summary.sessionId());
            Boundary boundary = findBoundary(jdbc, summary.coveredThroughRequestId())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "摘要覆盖端点不存在: " + summary.coveredThroughRequestId()));
            if (!boundary.sessionId().equals(summary.sessionId()) || !boundary.scope().equals(scope)) {
                throw new IllegalArgumentException(
                        "摘要覆盖端点不属于该历史: " + summary.coveredThroughRequestId());
            }
            Optional<Boundary> current = findCurrent(jdbc, summary.sessionId(), scope);
            if (!current.map(Boundary::requestId).equals(expectedPreviousRequestId)) {
                return false;
            }
            if (current.isPresent() && !current.orElseThrow().isBefore(boundary)) {
                throw new IllegalArgumentException(
                        "摘要覆盖端点未推进: " + summary.coveredThroughRequestId());
            }
            requireCompleteBatch(jdbc, summary.coveredThroughRequestId());
            boolean verifier = summary.verificationId().isPresent();
            String owner = verifier ? "verifier_run_id" : "session_id";
            String endpoint = verifier ? "covered_through_verifier_turn_id" : "covered_through_executor_turn_id";
            try (PreparedStatement upsert = jdbc.prepareStatement(
                    "INSERT INTO context_compaction_summaries(" + owner + ", " + endpoint
                            + ", summary_text, appendix_json)"
                            + " VALUES(?, ?, ?, ?) ON CONFLICT(" + owner + ") DO UPDATE SET "
                            + endpoint + " = excluded." + endpoint
                            + ", summary_text = excluded.summary_text, appendix_json = excluded.appendix_json")) {
                upsert.setString(1, summary.verificationId().orElse(summary.sessionId()));
                upsert.setString(2, summary.coveredThroughRequestId());
                upsert.setString(3, summary.body());
                upsert.setString(4, writeAppendix(summary.appendix()));
                upsert.executeUpdate();
            }
            db.reachFault(CrashPoint.BEFORE_CONTEXT_SUMMARY_COMMIT, summary.coveredThroughRequestId());
            return true;
        });
    }

    /**
     * 将累计清单编码为含读取与写入路径数组的 JSON 对象。
     *
     * @param appendix 待发布的清单
     * @return 存入摘要行的 JSON 文本
     * @throws IllegalStateException 映射器无法序列化清单
     */
    private static String writeAppendix(SummaryAppendix appendix) {
        try {
            return JSON.writeValueAsString(appendix);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法编码摘要文件清单", failure);
        }
    }

    /**
     * 从摘要行恢复读取与写入路径列表。
     *
     * @param text 已提交的清单 JSON
     * @return 按摘要契约构造的不可变清单
     * @throws IllegalStateException JSON 无法解析、缺少清单字段或值为 null
     */
    private static SummaryAppendix readAppendix(String text) {
        try {
            return Objects.requireNonNull(JSON.readValue(text, SummaryAppendix.class), "appendix");
        } catch (JsonProcessingException | NullPointerException failure) {
            throw new IllegalStateException("无法读取已提交的摘要文件清单", failure);
        }
    }

    /**
     * 把可选的验收 ID 转换为摘要作用域。Executor 历史使用空作用域。
     *
     * @param verificationId 独立验收 ID，Executor 时为空
     * @return 摘要表使用的作用域值
     */
    private static String scopeOf(Optional<String> verificationId) {
        return verificationId.orElse(EXECUTOR_SCOPE);
    }

    /**
     * 读取一个模型请求作为摘要覆盖端点时的归属与位置。
     *
     * @param jdbc 事务使用的连接
     * @param requestId 模型请求 ID
     * @return 端点的会话、作用域和位置，请求不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<Boundary> findBoundary(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT q.id AS request_id, q.turn_no AS turn_no, q.verification_id AS verification_id, "
                        + "r.session_id AS session_id, r.run_no AS run_no "
                        + "FROM " + SqliteDatabase.SESSION_TURNS
                        + " q JOIN executor_runs r ON q.run_id = r.id WHERE q.id = ?")) {
            find.setString(1, requestId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapBoundary(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 读取指定作用域当前已提交的摘要端点。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 原 Session ID
     * @param scope 摘要作用域
     * @return 当前端点，尚未发布摘要时为空
     * @throws SQLException 查询失败
     */
    private static Optional<Boundary> findCurrent(Connection jdbc, String sessionId, String scope)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT q.id AS request_id, q.turn_no AS turn_no, "
                        + "q.verification_id AS verification_id, r.session_id AS session_id, "
                        + "r.run_no AS run_no FROM context_compaction_summaries s "
                        + "JOIN " + SqliteDatabase.SESSION_TURNS
                        + " q ON COALESCE(s.covered_through_executor_turn_id, s.covered_through_verifier_turn_id) = q.id "
                        + "JOIN executor_runs r ON q.run_id = r.id WHERE r.session_id = ? AND s.verifier_run_id IS ?")) {
            find.setString(1, sessionId);
            find.setString(2, scope.isEmpty() ? null : scope);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapBoundary(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 从查询结果读取摘要端点的位置与作用域。
     *
     * @param rows 指向当前行的查询结果
     * @return 端点记录
     * @throws SQLException 读取失败
     */
    private static Boundary mapBoundary(ResultSet rows) throws SQLException {
        Optional<String> verificationId = Optional.ofNullable(rows.getString("verification_id"));
        return new Boundary(rows.getString("request_id"), rows.getString("session_id"),
                scopeOf(verificationId), rows.getLong("run_no"), rows.getLong("turn_no"));
    }

    /**
     * 确认覆盖端点已经形成完整的工具批次边界：完整回复已提交，且全部调用都有最终结果。
     *
     * @param jdbc 事务使用的连接
     * @param requestId 待检查的模型请求 ID
     * @throws SQLException 查询失败
     * @throws IllegalArgumentException 覆盖端点尚无完整回复或仍有调用缺少结果
     */
    private static void requireCompleteBatch(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement reply = jdbc.prepareStatement(
                "SELECT COUNT(*) FROM model_replies v WHERE " + SqliteDatabase.REPLY_TURN_ID + " = ?")) {
            reply.setString(1, requestId);
            try (ResultSet rows = reply.executeQuery()) {
                rows.next();
                if (rows.getLong(1) == 0) {
                    throw new IllegalArgumentException("摘要覆盖端点尚无完整回复: " + requestId);
                }
            }
        }
        try (PreparedStatement missing = jdbc.prepareStatement(
                "SELECT COUNT(*) FROM agent_tool_calls c JOIN model_replies v ON c.model_reply_id = v.id "
                        + "LEFT JOIN agent_tool_results t ON t.tool_call_id = c.id "
                        + "WHERE " + SqliteDatabase.REPLY_TURN_ID + " = ? AND t.tool_call_id IS NULL")) {
            missing.setString(1, requestId);
            try (ResultSet rows = missing.executeQuery()) {
                rows.next();
                if (rows.getLong(1) > 0) {
                    throw new IllegalArgumentException("摘要覆盖端点仍有调用缺少结果: " + requestId);
                }
            }
        }
    }

    /**
     * 记录一个摘要端点的归属与在历史中的位置。
     *
     * @param requestId 模型请求 ID
     * @param sessionId 所属会话 ID
     * @param scope 摘要作用域
     * @param runNumber 请求所属 run 的序号
     * @param turnNumber 请求在该 run 内的序号
     */
    private record Boundary(String requestId, String sessionId, String scope, long runNumber, long turnNumber) {

        /**
         * 判断另一个端点是否位于当前端点之后。
         *
         * @param other 待比较的端点
         * @return 另一个端点按 run 序号与请求序号严格居后时为 true
         */
        private boolean isBefore(Boundary other) {
            if (other.runNumber != runNumber) {
                return other.runNumber > runNumber;
            }
            return other.turnNumber > turnNumber;
        }
    }
}
