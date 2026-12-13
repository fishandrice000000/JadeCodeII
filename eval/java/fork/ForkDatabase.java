package com.jadecode.eval.fork;

import com.jadecode.harness.tool.Sandbox.Registration;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 在服务退出后核对和派生本轮试次的 SQLite 状态。 */
final class ForkDatabase {
    /** 当前评测读取的表结构版本。 */
    static final int VERSION = 12;

    /** 仅通过静态方法访问试次库。 */
    private ForkDatabase() {
    }

    /**
     * 保存检查点的数据库和 Session 身份及容器登记。
     * @param databaseId 原数据库身份
     * @param sessionId 最后一条前缀消息所属会话
     * @param taskId 会话所属 Task
     * @param workspace 规范的原工作树路径
     * @param runId 最后一个已受理的 Run
     * @param registrations 全部原容器历史登记
     * @param parked 当前停放的主环境
     * @param hasTargetEnvironment 目标 Session 是否曾登记 Executor 环境
     */
    record State(String databaseId, String sessionId, String taskId, Path workspace, String runId,
            List<Registration> registrations, List<Parked> parked, boolean hasTargetEnvironment) {
        /**
         * 读取目标会话当前可接管的主环境。
         * @return 目标会话的停放容器记录，从未创建时为空
         */
        Optional<Parked> target() {
            return parked.stream().filter(use -> use.sessionId().equals(sessionId)).findFirst();
        }
    }

    /**
     * 停放代次的逻辑登记、物理登记和实际容器身份。
     * @param sessionId 当前所属会话
     * @param registrationId 末次接管的登记 ID
     * @param physical 原物理容器登记
     * @param dockerId Docker 容器 ID
     * @param definition 逻辑环境签名
     * @param generation 该物理容器的已停放代次
     */
    record Parked(String sessionId, String registrationId, Registration physical, String dockerId,
            String definition, long generation) {
    }

    /**
     * 取得正式服务使用的状态目录锁，长操作保持独占。
     * @param scratch 试次控制目录
     * @return 持有文件锁的通道，关闭时释放锁
     * @throws IOException 状态目录无法打开或服务尚在运行
     */
    static FileChannel lock(Path scratch) throws IOException {
        Path state = scratch.resolve("state");
        Files.createDirectories(state);
        if (!state.equals(state.toRealPath()) || Files.isSymbolicLink(state.resolve("sandbox.lock"))) {
            throw new IOException("不能使用重定向的试次状态目录或服务锁: " + state);
        }
        var channel = FileChannel.open(state.resolve("sandbox.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) {
                throw new IOException("试次状态目录仍被服务占用: " + state);
            }
            return channel;
        } catch (OverlappingFileLockException error) {
            channel.close();
            throw new IOException("试次状态目录仍被服务占用: " + state, error);
        } catch (IOException | RuntimeException error) {
            channel.close();
            throw error;
        }
    }

    /**
     * 定位服务保存的本次试次数据库。
     * @param scratch 试次控制目录
     * @return SQLite 文件路径
     */
    static Path file(Path scratch) {
        return scratch.resolve("state/jadecodeii.db");
    }

    /**
     * 以现存文件模式打开 SQLite，版本和文件须已存在。
     * @param path 数据库文件路径
     * @param writable 是否需要在库内提交派生事务
     * @return 已检查版本的连接
     * @throws IOException 文件缺失或不是普通文件
     * @throws SQLException 无法打开或表结构版本不符
     */
    private static Connection open(Path path, boolean writable) throws IOException, SQLException {
        if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("缺少试次 SQLite 文件: " + path);
        }
        Connection db = DriverManager
                .getConnection("jdbc:sqlite:" + path.toUri() + (writable ? "?mode=rw" : "?mode=ro"));
        try (var query = db.createStatement(); var rows = query.executeQuery("PRAGMA user_version")) {
            if (!rows.next() || rows.getInt(1) != VERSION) {
                throw new SQLException("试次数据库需要 SQLite 结构版本 " + VERSION);
            }
            return db;
        } catch (SQLException failure) {
            db.close();
            throw failure;
        }
    }

    /**
     * 只读核对完整性、已完成边界、维护覆盖及停放登记。
     * @param path 停机后的数据库
     * @param session 预期的最后一个会话
     * @return 核对后的检查点状态
     * @throws SQLException 库损坏、状态未排空或不匹配
     * @throws IOException 数据库文件不存在
     */
    static State inspect(Path path, String session) throws SQLException, IOException {
        try (var db = open(path, false); var query = db.createStatement()) {
            try (var check = query.executeQuery("PRAGMA quick_check")) {
                if (!check.next() || !"ok".equals(check.getString(1))) {
                    throw new SQLException("停机 SQLite 完整性检查失败");
                }
            }
            if (has(db, "PRAGMA foreign_key_check")) {
                throw new SQLException("停机 SQLite 外键检查失败");
            }
            checkStopped(db);
            checkCoverage(db);
            String identity = identity(db);
            String task;
            Path workspace;
            String run;
            try (var rows = query.executeQuery("""
                    SELECT s.id,s.task_id,s.workspace_path,r.id AS run_id,r.status
                    FROM executor_runs r JOIN sessions s ON s.id=r.session_id
                    ORDER BY r.accepted_order DESC LIMIT 1
                    """)) {
                if (!rows.next() || !session.equals(rows.getString("id"))
                        || !"COMPLETED".equals(rows.getString("status"))) {
                    throw new SQLException("最后受理的 Run 须已完成且属于指定 Session: " + session);
                }
                task = rows.getString("task_id");
                workspace = Path.of(rows.getString("workspace_path"));
                run = rows.getString("run_id");
            }
            try (var rows = query.executeQuery("SELECT workspace_path FROM sessions")) {
                while (rows.next()) {
                    if (!workspace.equals(Path.of(rows.getString(1)))) {
                        throw new SQLException("前缀历史包含不同的 Workspace");
                    }
                }
            }
            boolean targetHistory;
            try (var find = db.prepareStatement("""
                    SELECT 1 FROM sandbox_registrations sr JOIN executor_runs r ON r.id=sr.executor_run_id
                    WHERE r.session_id=? LIMIT 1
                    """)) {
                find.setString(1, session);
                try (var rows = find.executeQuery()) {
                    targetHistory = rows.next();
                }
            }
            var state = new State(identity, session, task, workspace, run, registrations(db), parked(db),
                    targetHistory);
            if (state.hasTargetEnvironment() && state.target().isEmpty()) {
                throw new SQLException("目标 Session 的主容器历史存在，但没有可封存的停放代次");
            }
            return state;
        }
    }

    /**
     * 检查所有持久执行、工具、正式验收和后台维护都已离开在途状态。
     * @param db 只读停机连接
     * @throws SQLException 仍有未结束状态或出现首版排除的权限和挂载
     */
    private static void checkStopped(Connection db) throws SQLException {
        if (has(db,
                """
                        SELECT 1 FROM executor_runs WHERE status IN ('QUEUED','RUNNING') OR abort_intent IS NOT NULL
                        UNION ALL SELECT 1 FROM verifier_runs WHERE status IN ('PREPARING','ACCEPTED','RUNNING') OR copy_state<>'CLEANED'
                        UNION ALL SELECT 1 FROM agent_tool_approvals WHERE decision IS NULL
                        UNION ALL SELECT 1 FROM agent_tool_attempts WHERE finished_at IS NULL
                        UNION ALL SELECT 1 FROM executor_environment_uses WHERE phase NOT IN ('PARKED','RETIRED')
                        UNION ALL SELECT 1 FROM task_rollout_requests WHERE completed=0
                        UNION ALL SELECT 1 FROM task_memory_notes WHERE status='PENDING'
                        UNION ALL SELECT 1 FROM curator_runs WHERE status='RUNNING' OR publication_status='PENDING'
                        LIMIT 1
                        """)) {
            throw new SQLException("停机库仍有 Run、授权、工具、验收、副本或 Task 维护待办");
        }
        if (has(db, """
                SELECT 1 FROM directory_grants
                UNION ALL SELECT 1 FROM external_workspace_calls
                UNION ALL SELECT 1 FROM agent_tool_approvals WHERE json_array_length(network_targets)>0
                UNION ALL SELECT 1 FROM sandbox_registrations WHERE external_tool_call_id IS NOT NULL
                  OR network_tool_call_id IS NOT NULL OR json_array_length(cache_mounts)>0
                  OR json_array_length(network_targets)>0
                LIMIT 1
                """)) {
            throw new SQLException("检查点包含外部目录、联网或缓存挂载记录");
        }
    }

    /**
     * 逐一核对已发布 rollout 连续覆盖到每个 Session 的最新原始证据。
     * @param db 只读停机连接
     * @throws SQLException 登记游标或已发布区间存在缺口
     */
    private static void checkCoverage(Connection db) throws SQLException {
        if (has(db,
                """
                        WITH evidence(session_id, sequence) AS (
                            SELECT session_id,evidence_sequence FROM session_input_messages
                            UNION ALL SELECT r.session_id,m.evidence_sequence FROM model_replies m
                                JOIN executor_turns t ON t.id=m.executor_turn_id JOIN executor_runs r ON r.id=t.executor_run_id
                            UNION ALL SELECT r.session_id,z.evidence_sequence FROM agent_tool_results z
                                JOIN agent_tool_calls c ON c.id=z.tool_call_id JOIN model_replies m ON m.id=c.model_reply_id
                                JOIN executor_turns t ON t.id=m.executor_turn_id JOIN executor_runs r ON r.id=t.executor_run_id
                            UNION ALL SELECT v.session_id,z.evidence_sequence FROM verifier_reports z
                                JOIN verifier_runs v ON v.id=z.verifier_run_id
                        ), ranges AS (
                            SELECT session_id,after_evidence_sequence,completed_version,
                                lag(through_evidence_sequence,1,0) OVER (PARTITION BY session_id ORDER BY after_evidence_sequence) AS prior
                            FROM task_rollout_requests
                        ) SELECT 1 FROM sessions s WHERE s.rollout_registered_through<>
                             COALESCE((SELECT max(sequence) FROM evidence WHERE session_id=s.id),0)
                            OR s.rollout_registered_through<>
                             COALESCE((SELECT max(through_evidence_sequence) FROM task_rollout_requests WHERE session_id=s.id),0)
                        UNION ALL SELECT 1 FROM ranges WHERE prior<>after_evidence_sequence OR completed_version IS NULL
                        LIMIT 1
                        """)) {
            throw new SQLException("Task 已发布的 rollout 未连续覆盖前缀 Session 证据");
        }
    }

    /**
     * 在派生副本的单个事务中换库身份并退役所有旧物理环境当前归属。
     * @param path 私有派生 SQLite 文件
     * @param sourceId 读过并核对的检查点库身份
     * @return 已提交的新数据库身份
     * @throws SQLException 身份在核对后变化或派生事务失败
     * @throws IOException 文件路径无效
     */
    static String derive(Path path, String sourceId) throws SQLException, IOException {
        String result = UUID.randomUUID().toString();
        try (var db = open(path, true)) {
            db.setAutoCommit(false);
            try (var update = db
                    .prepareStatement("UPDATE service_state SET database_id=? WHERE singleton=1 AND database_id=?");
                    var retire = db.createStatement()) {
                update.setString(1, result);
                update.setString(2, sourceId);
                if (update.executeUpdate() != 1) {
                    throw new SQLException("派生库身份与共同检查点不符");
                }
                retire.executeUpdate("""
                        UPDATE executor_environment_uses SET phase='RETIRED',retirement_reason='检查点派生，物理资源不共享'
                        WHERE phase='PARKED'
                        """);
                db.commit();
            } catch (SQLException failure) {
                db.rollback();
                throw failure;
            }
        }
        return result;
    }

    /**
     * 读取库身份及资源登记，允许库存在等待清理的非终态 Run。
     * @param path 本次独立试次 SQLite
     * @return 数据库身份和资源登记
     * @throws SQLException 结构或资源登记不能读取
     * @throws IOException 数据库不存在
     */
    static Resources resources(Path path) throws SQLException, IOException {
        try (var db = open(path, false);
                var query = db.createStatement();
                var rows = query.executeQuery(
                        "SELECT DISTINCT physical_id,docker_id FROM executor_environment_uses WHERE docker_id IS NOT NULL")) {
            var ids = new HashMap<String, String>();
            while (rows.next()) {
                if (ids.putIfAbsent(rows.getString(1), rows.getString(2)) != null) {
                    throw new SQLException("同一物理登记出现不同 Docker ID: " + rows.getString(1));
                }
            }
            return new Resources(identity(db), registrations(db), Map.copyOf(ids));
        }
    }

    /**
     * 清理时用库身份限定一组资源登记。
     * @param databaseId 资源所在数据库身份
     * @param registrations 该库关联的容器登记
     * @param physicalIds 已经确认的 Executor 物理登记与 Docker ID
     */
    record Resources(String databaseId, List<Registration> registrations, Map<String, String> physicalIds) {
    }

    /**
     * 读取库内不可空的持久身份。
     * @param db 试次数据库连接
     * @return 数据库身份
     * @throws SQLException 身份记录不存在或无法读取
     */
    private static String identity(Connection db) throws SQLException {
        try (var query = db.createStatement();
                var rows = query.executeQuery("SELECT database_id FROM service_state WHERE singleton=1")) {
            if (!rows.next() || rows.getString(1).isBlank()) {
                throw new SQLException("试次数据库缺少身份");
            }
            return rows.getString(1);
        }
    }

    /**
     * 按写入顺序读取 Runtime 或 Verifier 登记的容器。
     * @param db 试次数据库连接
     * @return 登记副本
     * @throws SQLException 无法查询容器登记
     */
    private static List<Registration> registrations(Connection db) throws SQLException {
        try (var query = db.createStatement(); var rows = query.executeQuery("""
                SELECT s.*,COALESCE(s.executor_run_id,v.executor_run_id) AS run_id FROM sandbox_registrations s
                    LEFT JOIN verifier_runs v ON v.id=s.verifier_run_id ORDER BY s.rowid
                """)) {
            var records = new ArrayList<Registration>();
            while (rows.next()) {
                records.add(physical(rows));
            }
            return List.copyOf(records);
        }
    }

    /**
     * 读取当前停放代次，并找到创建该物理容器时的最初登记。
     * @param db 只读停机连接
     * @return 每个会话的停放主环境列表
     * @throws SQLException 停放元数据不完整或容器代次读取失败
     */
    private static List<Parked> parked(Connection db) throws SQLException {
        try (var query = db.createStatement();
                var rows = query.executeQuery(
                        """
                                SELECT p.*,p.executor_run_id AS run_id,u.session_id,u.registration_id,u.docker_id,u.definition,u.generation,u.pool_key,
                                    r.session_id AS physical_session
                                FROM executor_environment_uses u JOIN sandbox_registrations p ON p.id=u.physical_id
                                LEFT JOIN executor_runs r ON r.id=p.executor_run_id
                                WHERE u.phase='PARKED' ORDER BY u.session_id
                                """)) {
            var records = new ArrayList<Parked>();
            while (rows.next()) {
                String session = rows.getString("session_id");
                String dockerId = rows.getString("docker_id");
                if (!rows.getString("pool_key").equals("main:" + session) || dockerId == null || dockerId.isBlank()
                        || !session.equals(rows.getString("physical_session"))) {
                    throw new SQLException("主容器停放登记缺少可核对的归属或物理身份");
                }
                records.add(new Parked(session, rows.getString("registration_id"), physical(rows), dockerId,
                        rows.getString("definition"), rows.getLong("generation")));
            }
            return List.copyOf(records);
        }
    }

    /**
     * 将包含物理归属的查询行转换成 Docker 登记。
     * @param row 已定位的资源登记行
     * @return 容器登记
     * @throws SQLException 登记字段无法读取
     */
    private static Registration physical(java.sql.ResultSet row) throws SQLException {
        return new Registration(row.getString("id"), row.getString("run_id"), row.getString("execution_id"),
                row.getString("container_name"), row.getString("image_identity"),
                Optional.ofNullable(row.getString("network_tool_call_id")));
    }

    /**
     * 判断只读查询是否发现一条记录。
     * @param db 查询连接
     * @param sql 由调用方常量定义的查询
     * @return 有结果时为真
     * @throws SQLException 查询无法完成
     */
    private static boolean has(Connection db, String sql) throws SQLException {
        try (var query = db.createStatement(); var rows = query.executeQuery(sql)) {
            return rows.next();
        }
    }
}
