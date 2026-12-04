package com.jadecode.harness.storage;

import com.jadecode.harness.runtime.ToolAuthorizationStore;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.SqliteDatabase.RunRow;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 在 SQLite 中保存 Session 的 Shell 授权模式和绑定原 Tool Call 的逐次授权。
 * 模式保存在会话和 run 行上，逐次授权保存在独立的授权表并按调用 ID 定位。
 * 登记授权请求和保存决定时，在同一事务内更新 run 的等待原因并登记回放视图，
 * 授权记录本身不进入回放流，经 {@link #findApproval} 与 {@link #findPendingApproval} 读取。
 * 全部数据库访问经所属 {@link SqliteDatabase} 的互斥锁串行执行，
 * 读写无法完成时抛出 {@link IllegalStateException}，失败的写入事务整体回滚。
 */
public final class SqliteToolAuthorizationStore implements ToolAuthorizationStore {

    /** 与工具审批共用事务的外部目录授权存储。 */
    private final ExternalWorkspaceStore directories;

    /** {@inheritDoc} */
    @Override
    public ExternalWorkspaceStore externalWorkspaces() {
        return directories;
    }

    /** 登记授权请求时写入 run 的等待原因，决定提交后清除。 */
    private static final String WAITING_FOR_APPROVAL_REASON = "等待授权决定";

    /** 存储写入的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的授权存储。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteToolAuthorizationStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
        directories = new ExternalWorkspaceStore(database);
    }

    /**
     * 查询 Session 当前的 Shell 授权模式。
     *
     * @param sessionId Session ID
     * @return 已提交的模式，Session 不存在时为空
     */
    @Override
    public Optional<Mode> readSessionMode(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc()
                    .prepareStatement("SELECT authorization_mode FROM sessions WHERE id = ?")) {
                find.setString(1, sessionId);
                try (ResultSet rows = find.executeQuery()) {
                    return rows.next() ? Optional.of(Mode.valueOf(rows.getString(1))) : Optional.<Mode>empty();
                }
            }
        });
    }

    /**
     * 在同一事务内检查 Session 空闲并保存用户选择的模式。
     * 排队或进行中的 run 均占用 Session，占用时保留原有模式并返回 false。
     *
     * @param sessionId Session ID
     * @param mode 用户明确选择的模式
     * @return 模式已保存时为 true，Session 被占用时为 false
     * @throws NoSuchElementException 指定的 Session 不存在
     */
    @Override
    public boolean setSessionMode(String sessionId, Mode mode) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(mode, "mode");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            db.requireSession(jdbc, sessionId);
            if (db.findUnfinishedRun(jdbc, sessionId).isPresent()) {
                return false;
            }
            try (PreparedStatement update = jdbc
                    .prepareStatement("UPDATE sessions SET authorization_mode = ? WHERE id = ?")) {
                update.setString(1, mode.name());
                update.setString(2, sessionId);
                update.executeUpdate();
            }
            return true;
        });
    }

    /**
     * 读取受理首条消息时随 run 持久化的授权模式。
     *
     * @param runId run ID
     * @return 原受理模式，run 不存在时为空
     */
    @Override
    public Optional<Mode> readRunMode(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc()
                    .prepareStatement("SELECT authorization_mode FROM executor_runs WHERE id = ?")) {
                find.setString(1, runId);
                try (ResultSet rows = find.executeQuery()) {
                    return rows.next() ? Optional.of(Mode.valueOf(rows.getString(1))) : Optional.<Mode>empty();
                }
            }
        });
    }

    /**
     * 在工具执行前登记针对原 Tool Call 的授权请求，并保存该 run 等待授权的原因。
     * 同一调用以相同目标重复登记时返回原记录，包括已提交的决定；目标不同视为冲突。
     * run 未处于进行中、已登记中止意图，或调用已有启动记录或最终结果时拒绝新登记。
     * 等待原因与回放视图在同一事务提交。
     *
     * @param toolCallId 需要授权的已持久化 Tool Call ID
     * @param networkTargets 申请访问的目标，离线调用使用空列表
     * @return 已提交的逐次授权请求
     * @throws NoSuchElementException 指定的工具调用不存在
     * @throws IllegalStateException 授权范围与原记录冲突，或 run 未处于进行中、已登记中止意图，
     *                               或调用已有启动记录或最终结果
     */
    @Override
    public Approval requestApproval(String toolCallId, List<String> networkTargets) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(networkTargets, "networkTargets");
        List<String> targets = List.copyOf(networkTargets);
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            CallSite site = requireCallSite(jdbc, toolCallId);
            RunRow row = requireRunningRowWithoutAbort(db, jdbc, site.runId());
            ApprovalRow existing = findApprovalRow(jdbc, toolCallId).orElse(null);
            if (existing != null) {
                if (!existing.approval().networkTargets().equals(targets)) {
                    throw new IllegalStateException("Tool call " + toolCallId + " 的授权范围与原记录冲突");
                }
                return existing.approval();
            }
            if (attemptCount(jdbc, toolCallId) > 0) {
                throw new IllegalStateException("Tool call " + toolCallId + " 已有启动记录，不能登记授权");
            }
            if (resultPresent(jdbc, toolCallId)) {
                throw new IllegalStateException("Tool call " + toolCallId + " 已有最终结果，不能登记授权");
            }
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO agent_tool_approvals(tool_call_id, network_targets, requested_at) VALUES(?, ?, ?)")) {
                insert.setString(1, toolCallId);
                insert.setString(2, SqliteDatabase.writeNetworkTargets(targets));
                insert.setLong(3, System.currentTimeMillis());
                insert.executeUpdate();
            }
            updateWaitingReason(db, jdbc, row, WAITING_FOR_APPROVAL_REASON);
            return new Approval(toolCallId, site.runId(), targets, Optional.empty());
        });
    }

    /**
     * 读取原调用的授权请求和已提交决定。
     *
     * @param toolCallId 原 Tool Call ID
     * @return 逐次授权记录，尚未登记时为空
     */
    @Override
    public Optional<Approval> findApproval(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return database.read(db -> findApprovalRow(db.jdbc(), toolCallId).map(ApprovalRow::approval));
    }

    /**
     * 查询原 run 当前可由用户决定的授权请求。
     * 使用同一已提交视图核对 run 状态和中止意图，run 未处于进行中或正在中止时没有可处理请求。
     * Executor 与 Verifier 等待的原调用都按请求归属的 run 定位。
     *
     * @param runId 原 run ID
     * @return 当前等待决定的已提交记录，没有可处理的请求时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<Approval> findPendingApproval(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            if (row.run().status() != Run.Status.RUNNING || row.abortIntent().isPresent()) {
                return Optional.<Approval>empty();
            }
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT a.tool_call_id, a.network_targets, a.decision, q.run_id AS run_id "
                            + "FROM agent_tool_approvals a "
                            + "JOIN agent_tool_calls c ON a.tool_call_id = c.id "
                            + "JOIN model_replies v ON c.model_reply_id = v.id "
                            + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                            + " = q.id "
                            + "WHERE q.run_id = ? AND a.decision IS NULL ORDER BY c.block_index")) {
                find.setString(1, runId);
                try (ResultSet rows = find.executeQuery()) {
                    return rows.next() ? Optional.of(mapApproval(rows)) : Optional.<Approval>empty();
                }
            }
        });
    }

    /**
     * 保存用户对原申请范围的决定，并在同一事务清除相应的等待原因。
     * 重复提交相同决定返回原记录，不同决定视为冲突。所属 run 正在中止或已终结时拒绝保存。
     *
     * @param toolCallId 已登记授权请求的原 Tool Call ID
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 用户的批准或拒绝
     * @return 已提交的授权记录及决定
     * @throws NoSuchElementException 指定调用没有授权请求
     * @throws StateConflictException 已有不同决定，或所属 run 正在中止或已终结
     */
    @Override
    public Approval saveDecision(String toolCallId, Decision decision, Choice directoryChoice) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(decision, "decision");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            ApprovalRow existing = findApprovalRow(jdbc, toolCallId)
                    .orElseThrow(() -> new NoSuchElementException("Tool call " + toolCallId + " 尚未登记授权请求"));
            if (decision == Decision.APPROVED) {
                ExternalWorkspaceStore.approve(jdbc, toolCallId, directoryChoice);
            }
            if (existing.approval().decision().isPresent()) {
                if (existing.approval().decision().get() != decision) {
                    throw new StateConflictException("Tool call " + toolCallId + " 已保存不同决定");
                }
                return existing.approval();
            }
            RunRow row = requireRunningRowWithoutAbort(db, jdbc, existing.approval().runId());
            try (PreparedStatement update = jdbc
                    .prepareStatement(
                            "UPDATE agent_tool_approvals SET decision = ?, decided_at = ? WHERE tool_call_id = ?")) {
                update.setString(1, decision.name());
                update.setLong(2, System.currentTimeMillis());
                update.setString(3, toolCallId);
                update.executeUpdate();
            }
            updateWaitingReason(db, jdbc, row, null);
            return new Approval(toolCallId, existing.approval().runId(), existing.approval().networkTargets(),
                    Optional.of(decision));
        });
    }

    /**
     * 复核 run 处于进行中且没有待处理的中止意图。
     *
     * @param db 提供共享设施的数据句柄
     * @param jdbc 事务使用的连接
     * @param runId 待复核的 run ID
     * @return 已复核的 run 行
     * @throws StateConflictException run 未处于进行中或已登记中止意图
     * @throws SQLException 查询失败
     */
    private RunRow requireRunningRowWithoutAbort(SqliteDatabase db, Connection jdbc, String runId)
            throws SQLException {
        RunRow row = db.requireRunRow(jdbc, runId);
        if (row.run().status() != Run.Status.RUNNING) {
            throw new StateConflictException("Run " + runId + " 未处于进行中，无法处理授权");
        }
        if (row.abortIntent().isPresent()) {
            throw new StateConflictException("Run " + runId + " 已登记中止意图，无法处理授权");
        }
        return row;
    }

    /**
     * 读取一条调用的完整位置信息。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 调用所属的回复、请求和 run 位置
     * @throws NoSuchElementException Tool Call 不存在
     * @throws SQLException 查询失败
     */
    private CallSite requireCallSite(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT q.run_id FROM agent_tool_calls c "
                        + "JOIN model_replies v ON c.model_reply_id = v.id "
                        + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                        + " = q.id WHERE c.id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Tool call " + toolCallId);
                }
                return new CallSite(toolCallId, rows.getString("run_id"));
            }
        }
    }

    /**
     * 读取指定调用的已提交授权记录。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId 原 Tool Call ID
     * @return 授权记录行，尚未登记时为空
     * @throws SQLException 查询失败
     */
    private Optional<ApprovalRow> findApprovalRow(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT a.tool_call_id, a.network_targets, a.decision, q.run_id AS run_id "
                        + "FROM agent_tool_approvals a "
                        + "JOIN agent_tool_calls c ON a.tool_call_id = c.id "
                        + "JOIN model_replies v ON c.model_reply_id = v.id "
                        + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID + " = q.id "
                        + "WHERE a.tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(new ApprovalRow(mapApproval(rows))) : Optional.empty();
            }
        }
    }

    /**
     * 从授权表与调用位置的联查行还原授权记录。
     *
     * @param rows 联查结果集的当前行
     * @return 已提交的授权信息
     * @throws SQLException 列读取失败
     */
    private static Approval mapApproval(ResultSet rows) throws SQLException {
        String decision = rows.getString("decision");
        return new Approval(rows.getString("tool_call_id"), rows.getString("run_id"),
                SqliteDatabase.readNetworkTargets(rows.getString("network_targets")),
                Optional.ofNullable(decision).map(Decision::valueOf));
    }

    /**
     * 统计调用已登记的启动记录数。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用已保存的启动记录数
     * @throws SQLException 统计失败
     */
    private static long attemptCount(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement count = jdbc
                .prepareStatement("SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            count.setString(1, toolCallId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 查询调用是否已有最终结果。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已保存最终结果时为 true
     * @throws SQLException 查询失败
     */
    private static boolean resultPresent(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc
                .prepareStatement("SELECT 1 FROM agent_tool_results WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * 在同一事务内更新 run 的等待原因并登记回放视图，等待原因清除时同样登记。
     *
     * @param db 提供共享设施的数据句柄
     * @param jdbc 事务使用的连接
     * @param row 待更新的 run 行
     * @param reason 新的等待原因，清除时为空
     * @throws SQLException 更新或视图登记失败
     */
    private static void updateWaitingReason(SqliteDatabase db, Connection jdbc, RunRow row, String reason)
            throws SQLException {
        Run run = row.run();
        try (PreparedStatement update = jdbc
                .prepareStatement("UPDATE executor_runs SET status_reason = ? WHERE id = ?")) {
            update.setString(1, reason);
            update.setString(2, run.id());
            update.executeUpdate();
        }
        Run updated = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(), run.status(),
                run.phase(), Optional.ofNullable(reason));
        long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
        db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, run.id(),
                CommitLogJson.writeRunView(updated));
    }

    /**
     * 保存一条调用与所属 run 的位置关系。
     *
     * @param toolCallId 调用的持久 ID
     * @param runId 调用所属请求归属的 run ID
     */
    private record CallSite(String toolCallId, String runId) {
    }

    /**
     * 保存一条已提交的授权记录。
     *
     * @param approval 调用的授权信息
     */
    private record ApprovalRow(Approval approval) {
    }
}
