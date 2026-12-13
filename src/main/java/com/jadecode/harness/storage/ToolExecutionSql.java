package com.jadecode.harness.storage;

import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 使用调用方的当前连接读写一条工具调用的尝试和最终结果。
 * 最终结果写入同时更新相关尝试和联网登记，业务调用方负责同一事务内的校验和回放。
 */
final class ToolExecutionSql {

    /** 工具类只提供静态的 SQL 操作。 */
    private ToolExecutionSql() {
    }

    /**
     * 在当前事务追加无 Sandbox 的执行尝试。
     *
     * @param jdbc 写事务连接
     * @param toolCallId 工具调用 ID
     * @throws SQLException 启动记录无法保存
     */
    static void insertInProcessToolAttempt(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO agent_tool_attempts(tool_call_id, attempt_no, started_at) VALUES(?, ?, ?)")) {
            insert.setString(1, toolCallId);
            insert.setInt(2, nextAttemptNumber(jdbc, toolCallId));
            insert.setLong(3, System.currentTimeMillis());
            insert.executeUpdate();
        }
    }

    /**
     * 在给定事务中结束调用最新的一次未结算尝试。
     *
     * @param jdbc 写事务连接
     * @param toolCallId 工具调用 ID
     * @param outcome 本次尝试结局
     * @param reason 可用的结束原因
     * @throws SQLException 无法写入结局
     */
    static void finishOpenToolAttempt(Connection jdbc, String toolCallId, String outcome, String reason)
            throws SQLException {
        try (PreparedStatement update = jdbc.prepareStatement("""
                UPDATE agent_tool_attempts SET finished_at = ?, outcome = ?, outcome_reason = ?
                WHERE tool_call_id = ? AND finished_at IS NULL AND attempt_no = (
                    SELECT MAX(attempt_no) FROM agent_tool_attempts WHERE tool_call_id = ?)
                """)) {
            update.setLong(1, System.currentTimeMillis());
            update.setString(2, outcome);
            update.setString(3, reason);
            update.setString(4, toolCallId);
            update.setString(5, toolCallId);
            update.executeUpdate();
        }
    }

    /**
     * 结束最新的未结算尝试，将仍为 ACTIVE 的关联联网登记转为 REVOKING，再保存最终回执。
     * 需要结束尝试时，核对回执将尝试标为结果未知，未执行回执将尝试标为中断。
     *
     * @param jdbc 事务使用的连接
     * @param result 对应原调用的最终结果
     * @param evidenceSequence 结果写入时分配的证据序号
     * @throws SQLException 结果写入失败
     */
    static void insertToolResult(Connection jdbc, ToolResult result, long evidenceSequence) throws SQLException {
        String attemptOutcome = result.source() == ToolResult.Source.RECONCILIATION ? "OUTCOME_UNKNOWN"
                : result.status() == ToolResult.Status.NOT_EXECUTED ? "INTERRUPTED" : result.status().name();
        finishOpenToolAttempt(jdbc, result.toolCallId(), attemptOutcome, null);
        try (PreparedStatement revoke = jdbc.prepareStatement("""
                UPDATE executor_environment_uses SET phase = 'REVOKING'
                WHERE phase = 'ACTIVE' AND registration_id IN (
                    SELECT id FROM sandbox_registrations WHERE network_tool_call_id = ?)
                """)) {
            revoke.setString(1, result.toolCallId());
            revoke.executeUpdate();
        }
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO agent_tool_results(tool_call_id, status, output, source, evidence, evidence_sequence, committed_at, exit_code) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, result.toolCallId());
            insert.setString(2, result.status().name());
            insert.setString(3, result.output());
            insert.setString(4, result.source().name());
            insert.setString(5, result.evidence().orElse(null));
            insert.setLong(6, evidenceSequence);
            insert.setLong(7, System.currentTimeMillis());
            insert.setObject(8, result.exitCode().isPresent() ? result.exitCode().getAsInt() : null);
            insert.executeUpdate();
        }
    }

    /**
     * 读取调用已登记的启动记录，按尝试序号排列。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用已保存的启动记录
     * @throws SQLException 查询失败
     */
    static List<ToolAttempt> attemptsOf(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT * FROM agent_tool_attempts WHERE tool_call_id = ? ORDER BY attempt_no")) {
            list.setString(1, toolCallId);
            try (ResultSet rows = list.executeQuery()) {
                List<ToolAttempt> attempts = new ArrayList<>();
                while (rows.next()) {
                    attempts.add(mapToolAttempt(rows));
                }
                return attempts;
            }
        }
    }

    /**
     * 统计调用已登记的启动记录数。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用已保存的启动记录数
     * @throws SQLException 统计失败
     */
    static long attemptCount(Connection jdbc, String toolCallId) throws SQLException {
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
     * 读取调用的下一个尝试序号。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用的下一个尝试序号，从一开始递增
     * @throws SQLException 查询失败
     */
    static int nextAttemptNumber(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return (int) rows.getLong(1);
            }
        }
    }

    /**
     * 按 Tool Call ID 查询已提交的最终结果。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的最终结果，尚无结果时为空
     * @throws SQLException 查询失败
     */
    static Optional<ToolResult> findToolResult(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc
                .prepareStatement("SELECT * FROM agent_tool_results WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapToolResult(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 从结果集还原工具启动记录。
     *
     * @param rows 启动记录表当前行
     * @return 关联原调用和 Sandbox 的启动记录
     * @throws SQLException 列读取失败
     */
    private static ToolAttempt mapToolAttempt(ResultSet rows) throws SQLException {
        return new ToolAttempt(rows.getString("tool_call_id"), SqliteDatabase.optionalColumn(rows, "sandbox_id"),
                rows.getInt("attempt_no"), Instant.ofEpochMilli(rows.getLong("started_at")));
    }

    /**
     * 从结果集还原工具最终结果，区分 SQL NULL 与退出码 0。
     *
     * @param rows 工具结果表当前行
     * @return 调用的状态、输出、来源、核对依据和可选退出码
     * @throws SQLException 列读取失败
     */
    static ToolResult mapToolResult(ResultSet rows) throws SQLException {
        int exit = rows.getInt("exit_code");
        OptionalInt exitCode = rows.wasNull() ? OptionalInt.empty() : OptionalInt.of(exit);
        return new ToolResult(rows.getString("tool_call_id"),
                SqliteDatabase.enumColumn(rows, "status", ToolResult.Status.class), rows.getString("output"),
                SqliteDatabase.enumColumn(rows, "source", ToolResult.Source.class),
                SqliteDatabase.optionalColumn(rows, "evidence"), exitCode);
    }
}
