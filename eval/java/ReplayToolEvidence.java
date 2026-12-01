package com.jadecode.harness.context;

import com.jadecode.harness.tool.ToolResult;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.OptionalInt;

/** 按已提交的实际工具回执独立重建 Verifier 可见的正文，供试次逐项核对历史输入。 */
public final class ReplayToolEvidence {

    /** 工具类仅提供回执归档操作。 */
    private ReplayToolEvidence() {
    }

    /**
     * 补录该次验收刚提交的工具回执，以持久调用位置区分供应商复用的调用 ID。
     *
     * @param connection 本次试次的 SQLite 连接
     * @param verificationId 正在验收的候选 ID
     * @param excerptChars 生产配置采用的工具回执长度
     * @throws SQLException 无法读取原始回执或保存独立渲染结果
     */
    public static void record(Connection connection, String verificationId, int excerptChars) throws SQLException {
        try (var select = connection.prepareStatement("""
                SELECT r.tool_call_id, r.status, r.output, r.source, r.evidence, r.exit_code, c.tool_name
                FROM agent_tool_results r JOIN agent_tool_calls c ON c.id=r.tool_call_id
                JOIN model_replies m ON m.id=c.model_reply_id JOIN verifier_turns t ON t.id=m.verifier_turn_id
                WHERE t.verifier_run_id=? AND NOT EXISTS (
                    SELECT 1 FROM benchmark_verifier_results e WHERE e.tool_call_id=c.id)
                """);
                var insert = connection.prepareStatement("INSERT INTO benchmark_verifier_results VALUES (?,?)")) {
            select.setString(1, verificationId);
            try (var rows = select.executeQuery()) {
                while (rows.next()) {
                    int exitCode = rows.getInt("exit_code");
                    OptionalInt exit = rows.wasNull() ? OptionalInt.empty() : OptionalInt.of(exitCode);
                    var result = new ToolResult(rows.getString("tool_call_id"),
                            ToolResult.Status.valueOf(rows.getString("status")), rows.getString("output"),
                            ToolResult.Source.valueOf(rows.getString("source")),
                            Optional.ofNullable(rows.getString("evidence")), exit);
                    insert.setString(1, result.toolCallId());
                    insert.setString(2,
                            ContextTexts.toolResultForModel(rows.getString("tool_name"), result, excerptChars));
                    insert.addBatch();
                }
            }
            insert.executeBatch();
        }
    }
}
