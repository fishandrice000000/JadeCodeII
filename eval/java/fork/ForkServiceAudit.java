package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在本次试次的 SQLite 中以只读事务核对封存及启动条件。 */
final class ForkServiceAudit {

    /** 进入维护排空前必须全部结束的执行工作。 */
    private static final Map<String, String> EXECUTION_CHECKS = Map.of(
            "有排队或运行的 Run", "SELECT COUNT(*) FROM executor_runs WHERE status IN ('QUEUED','RUNNING')",
            "有尚未决定的工具授权", "SELECT COUNT(*) FROM agent_tool_approvals WHERE decision IS NULL",
            "有尚未结束的工具尝试", "SELECT COUNT(*) FROM agent_tool_attempts WHERE finished_at IS NULL",
            "有正在验收或待清理副本", """
                    SELECT COUNT(*) FROM verifier_runs
                    WHERE status IN ('PREPARING','ACCEPTED','RUNNING') OR copy_state <> 'CLEANED'
                    """);

    /** 公共维护状态中可能待登记证据的最新序号。 */
    private static final String SESSION_EVIDENCE = """
            WITH evidence(session_id, sequence) AS (
                SELECT session_id, evidence_sequence FROM session_input_messages
                UNION ALL
                SELECT e.session_id, r.evidence_sequence FROM model_replies r
                JOIN executor_turns t ON t.id = r.executor_turn_id JOIN executor_runs e ON e.id = t.executor_run_id
                UNION ALL
                SELECT e.session_id, o.evidence_sequence FROM agent_tool_results o
                JOIN agent_tool_calls c ON c.id = o.tool_call_id JOIN model_replies r ON r.id = c.model_reply_id
                JOIN executor_turns t ON t.id = r.executor_turn_id JOIN executor_runs e ON e.id = t.executor_run_id
                UNION ALL
                SELECT e.session_id, r.evidence_sequence FROM verifier_reports r
                JOIN verifier_runs v ON v.id = r.verifier_run_id JOIN executor_runs e ON e.id = v.executor_run_id
            )
            SELECT s.id, s.task_id, s.rollout_registered_through, COALESCE(MAX(e.sequence), 0) AS latest
            FROM sessions s LEFT JOIN evidence e ON s.id = e.session_id
            GROUP BY s.id ORDER BY s.id
            """;

    /** 审计以无状态静态方法查询。 */
    private ForkServiceAudit() {
    }

    /**
     * 从同一个 SQLite 读事务中读取当前边界的全部状态。
     *
     * @param database 本试次的数据库文件
     * @return 执行、维护、发布、模型用量及身份的快照
     * @throws SQLException 数据库无法读取或必要记录缺失
     */
    static Snapshot inspect(Path database) throws SQLException {
        try (Connection connection = open(database)) {
            List<String> execution = new ArrayList<>();
            for (var check : EXECUTION_CHECKS.entrySet()) {
                if (scalar(connection, check.getValue()) > 0) {
                    execution.add(check.getKey());
                }
            }
            List<Session> sessions = sessions(connection);
            List<String> pending = pendingTasks(connection, sessions);
            long attempts = scalar(connection, "SELECT COUNT(*) FROM model_attempts");
            long noReceipt = scalar(connection, """
                    SELECT COUNT(*) FROM model_attempts a LEFT JOIN model_attempt_usage u ON a.attempt_id = u.attempt_id
                    WHERE u.attempt_id IS NULL
                    """);
            Map<String, Long> versions = versions(connection);
            String identity = databaseIdentity(connection);
            return new Snapshot(execution, sessions, pending, attempts, noReceipt, versions, identity);
        }
    }

    /**
     * 汇总排空阶段新产生的模型尝试及供应商返回用量。用量缺失保持空值。
     *
     * @param database 已停止写入的数据库
     * @param before 开始排空前的模型尝试总数
     * @return 按用途和提供方聚合的用量
     * @throws SQLException 无法核对新尝试的用量
     */
    static List<ObjectNode> usage(Path database, long before) throws SQLException {
        String sql = """
                WITH suffix AS (SELECT * FROM model_attempts ORDER BY rowid LIMIT -1 OFFSET ?)
                SELECT a.purpose, a.provider, a.model, COUNT(*) AS attempts, COUNT(u.attempt_id) AS finished,
                       COUNT(u.input_tokens) AS measuredInput, SUM(u.input_tokens) AS inputTokens,
                       SUM(u.cache_read_tokens) AS cacheReadTokens, SUM(u.cache_write_tokens) AS cacheWriteTokens,
                       COUNT(u.output_tokens) AS measuredOutput, SUM(u.output_tokens) AS outputTokens
                FROM suffix a LEFT JOIN model_attempt_usage u ON u.attempt_id = a.attempt_id
                GROUP BY a.purpose, a.provider, a.model ORDER BY a.purpose, a.provider, a.model
                """;
        try (Connection connection = open(database); var query = connection.prepareStatement(sql)) {
            query.setLong(1, before);
            try (ResultSet rows = query.executeQuery()) {
                List<ObjectNode> result = new ArrayList<>();
                while (rows.next()) {
                    ObjectNode entry = ForkServicePlan.JSON.createObjectNode().put("purpose", rows.getString(1))
                            .put("provider", rows.getString(2)).put("model", rows.getString(3));
                    for (int column = 4; column <= 11; column++) {
                        long number = rows.getLong(column);
                        String field = rows.getMetaData().getColumnLabel(column);
                        if (rows.wasNull()) {
                            entry.putNull(field);
                        } else {
                            entry.put(field, number);
                        }
                    }
                    result.add(entry);
                }
                return List.copyOf(result);
            }
        }
    }

    /**
     * 建立最多短暂等待写者的只读 SQLite 事务。
     *
     * @param database 现有试次库的绝对路径
     * @return 由调用方关闭的连接
     * @throws SQLException 数据库不存在或连接无法建立
     */
    private static Connection open(Path database) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro");
        try {
            try (var statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=1000");
            }
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    /**
     * 检查每个 Session 的证据末端、登记游标、连续发布覆盖末端。
     *
     * @param connection 本次审计的读事务
     * @return 按 Session 排序的边界
     * @throws SQLException 登记或证据表无法查询
     */
    private static List<Session> sessions(Connection connection) throws SQLException {
        List<Session> sessions = new ArrayList<>();
        try (var query = connection.createStatement(); ResultSet rows = query.executeQuery(SESSION_EVIDENCE)) {
            while (rows.next()) {
                String session = rows.getString("id");
                long covered = coverage(connection, session);
                sessions.add(new Session(session, rows.getString("task_id"), rows.getLong("latest"),
                        rows.getLong("rollout_registered_through"), covered));
            }
        }
        return List.copyOf(sessions);
    }

    /**
     * 沿登记顺序查找实际提交到发布版本的连续覆盖上界。
     *
     * @param connection 本次审计的读事务
     * @param sessionId rollout 来源会话
     * @return 连续覆盖末端，没有发布时为零
     * @throws SQLException rollout 登记无法查询
     */
    private static long coverage(Connection connection, String sessionId) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT r.after_evidence_sequence, r.through_evidence_sequence, r.completed_version, v.version
                FROM task_rollout_requests r
                LEFT JOIN task_versions v ON v.task_id = r.task_id AND v.version = r.completed_version
                WHERE r.session_id = ? ORDER BY r.after_evidence_sequence
                """)) {
            query.setString(1, sessionId);
            try (ResultSet ranges = query.executeQuery()) {
                long through = 0;
                while (ranges.next()) {
                    if (ranges.getLong(1) != through || ranges.getObject(3) == null || ranges.getObject(4) == null) {
                        break;
                    }
                    through = ranges.getLong(2);
                }
                return through;
            }
        }
    }

    /**
     * 收集未覆盖、尚未审阅或尚未完成发布的 Task。
     *
     * @param connection 本次审计的读事务
     * @param sessions 本次已测量的登记与发布边界
     * @return 仍应由维护器处理的 Task ID
     * @throws SQLException 维护状态无法查询
     */
    private static List<String> pendingTasks(Connection connection, List<Session> sessions) throws SQLException {
        var pending = new java.util.TreeSet<String>();
        for (Session session : sessions) {
            if (session.latestEvidence() != session.registeredThrough()
                    || session.latestEvidence() != session.coveredThrough()) {
                pending.add(session.taskId());
            }
        }
        try (var statement = connection.createStatement(); ResultSet rows = statement.executeQuery("""
                SELECT task_id FROM task_rollout_requests WHERE completed = 0
                UNION SELECT task_id FROM task_memory_notes WHERE status = 'PENDING'
                UNION SELECT task_id FROM curator_runs WHERE status = 'RUNNING' OR publication_status = 'PENDING'
                """)) {
            while (rows.next()) {
                pending.add(rows.getString(1));
            }
        }
        return List.copyOf(pending);
    }

    /**
     * 读取当前所有 Task 已发布的头部版本。
     *
     * @param connection 本次审计的读事务
     * @return Task 到版本的只读映射
     * @throws SQLException Task 记录无法查询
     */
    private static Map<String, Long> versions(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); ResultSet rows = statement.executeQuery("""
                SELECT id,current_version FROM tasks ORDER BY id
                """)) {
            Map<String, Long> versions = new LinkedHashMap<>();
            while (rows.next()) {
                versions.put(rows.getString(1), rows.getLong(2));
            }
            return Map.copyOf(versions);
        }
    }

    /**
     * 读取当前物理数据库的出站命名空间来源。
     *
     * @param connection 本次审计的读事务
     * @return 派生库或前缀库的持久身份
     * @throws SQLException 持久身份缺失或无法查询
     */
    private static String databaseIdentity(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); ResultSet rows = statement.executeQuery("""
                SELECT database_id FROM service_state WHERE singleton = 1
                """)) {
            if (!rows.next() || rows.getString(1).isBlank()) {
                throw new SQLException("试次 SQLite 缺少持久身份");
            }
            return rows.getString(1);
        }
    }

    /**
     * 读取一项标量计数。
     *
     * @param connection 本次审计的读事务
     * @param sql 始终返回一条数值的查询
     * @return 计数
     * @throws SQLException 查询执行失败或没有结果
     */
    private static long scalar(Connection connection, String sql) throws SQLException {
        try (var query = connection.createStatement(); ResultSet rows = query.executeQuery(sql)) {
            if (!rows.next()) {
                throw new SQLException("缺少审计计数");
            }
            return rows.getLong(1);
        }
    }

    /**
     * 保存同一个 Session 的证据登记和连续发布边界。
     *
     * @param sessionId 会话身份
     * @param taskId 该会话绑定的 Task
     * @param latestEvidence 现有最大原始证据序号
     * @param registeredThrough 已登记范围上界
     * @param coveredThrough 连续发布覆盖范围上界
     */
    record Session(String sessionId, String taskId, long latestEvidence, long registeredThrough, long coveredThrough) {
    }

    /**
     * 本次读事务观察到的执行与持久状态。
     *
     * @param execution 尚未稳定的执行相关状态
     * @param sessions 各会话维护情况
     * @param pendingTasks 有遗漏登记或尚未完成整理的 Task
     * @param modelAttempts 已登记的模型尝试数量
     * @param unfinishedModelAttempts 未写入发送结束记录的尝试数量
     * @param versions 此库中各 Task 已提交的最新版本
     * @param databaseId 持久数据库身份
     */
    record Snapshot(List<String> execution, List<Session> sessions, List<String> pendingTasks,
            long modelAttempts, long unfinishedModelAttempts, Map<String, Long> versions, String databaseId) {
    }
}
