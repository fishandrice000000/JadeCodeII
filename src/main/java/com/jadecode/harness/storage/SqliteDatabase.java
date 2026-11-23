package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.CacheMount;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 持有本地 SQLite 数据库的单一连接，提供表结构、短事务、计数器和回放提交日志等共享设施。
 * 表结构以 SPEC 01 附录的九张基础表为起点，按已声明接口补充受理顺序、中止意图、受理时授权模式、
 * Task 归属、跨会话证据序号、每会话提交位置、绑定 Tool Call 的逐次授权和上下文摘要等列与辅助表。
 * 全部数据库访问在同一个互斥锁内按获取顺序串行执行，写事务使用 {@code BEGIN IMMEDIATE} 短事务，
 * 模型、Docker 和文件操作一律留在事务之外。数据库读写无法完成时抛出 {@link IllegalStateException}，
 * 失败的写入事务整体回滚。
 */
public final class SqliteDatabase implements AutoCloseable {

    /** 首版基础表和补充列的建表语句，按外键依赖排列。 */
    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS service_state ("
                    + "singleton INTEGER PRIMARY KEY CHECK (singleton = 1), "
                    + "database_id TEXT NOT NULL, model_source TEXT)",
            "CREATE TABLE IF NOT EXISTS store_counters ("
                    + "name TEXT PRIMARY KEY, "
                    + "value INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS tasks ("
                    + "id TEXT PRIMARY KEY, "
                    + "current_version INTEGER NOT NULL, "
                    + "created_order INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS task_versions ("
                    + "task_id TEXT NOT NULL REFERENCES tasks(id), "
                    + "version INTEGER NOT NULL, "
                    + "content_version INTEGER NOT NULL, "
                    + "goal TEXT NOT NULL, "
                    + "constraints TEXT NOT NULL, "
                    + "memory TEXT NOT NULL, "
                    + "covered_history TEXT NOT NULL, "
                    + "description TEXT NOT NULL, "
                    + "edits TEXT NOT NULL, "
                    + "definition_changed INTEGER NOT NULL, "
                    + "content_changed INTEGER NOT NULL, "
                    + "created_order INTEGER NOT NULL, "
                    + "PRIMARY KEY(task_id, version))",
            "CREATE TABLE IF NOT EXISTS sessions ("
                    + "id TEXT PRIMARY KEY, "
                    + "workspace_path TEXT NOT NULL, "
                    + "task_id TEXT NOT NULL REFERENCES tasks(id), "
                    + "rollout_registered_through INTEGER NOT NULL DEFAULT 0, "
                    + "authorization_mode TEXT NOT NULL DEFAULT 'NORMAL')",
            "CREATE TABLE IF NOT EXISTS runs ("
                    + "id TEXT PRIMARY KEY, "
                    + "session_id TEXT NOT NULL REFERENCES sessions(id), "
                    + "run_no INTEGER NOT NULL, "
                    + "accepted_order INTEGER NOT NULL, "
                    + "status TEXT NOT NULL, "
                    + "phase TEXT, "
                    + "status_reason TEXT, "
                    + "reply_limit INTEGER NOT NULL, "
                    + "authorization_mode TEXT NOT NULL, "
                    + "abort_intent TEXT, "
                    + "delivery_required INTEGER NOT NULL DEFAULT 0, "
                    + "delivery_generation INTEGER NOT NULL DEFAULT 0, "
                    + "UNIQUE(session_id, run_no))",
            "CREATE UNIQUE INDEX IF NOT EXISTS runs_accepted_order ON runs(accepted_order)",
            "CREATE TABLE IF NOT EXISTS session_messages ("
                    + "id TEXT PRIMARY KEY, "
                    + "session_id TEXT NOT NULL REFERENCES sessions(id), "
                    + "original_run_id TEXT NOT NULL REFERENCES runs(id), "
                    + "message_no INTEGER NOT NULL, "
                    + "source TEXT NOT NULL, "
                    + "body TEXT NOT NULL, "
                    + "client_request_id TEXT, "
                    + "included_model_request_id TEXT REFERENCES model_requests(id), "
                    + "evidence_sequence INTEGER NOT NULL, "
                    + "UNIQUE(session_id, message_no))",
            "CREATE UNIQUE INDEX IF NOT EXISTS session_messages_client_request"
                    + " ON session_messages(session_id, client_request_id) WHERE client_request_id IS NOT NULL",
            "CREATE TABLE IF NOT EXISTS model_requests ("
                    + "id TEXT PRIMARY KEY, "
                    + "run_id TEXT NOT NULL REFERENCES runs(id), "
                    + "verification_id TEXT, "
                    + "turn_no INTEGER NOT NULL, "
                    + "attempt_count INTEGER NOT NULL DEFAULT 0, "
                    + "input_snapshot TEXT NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS model_requests_executor_turn"
                    + " ON model_requests(run_id, turn_no) WHERE verification_id IS NULL",
            "CREATE UNIQUE INDEX IF NOT EXISTS model_requests_verification_turn"
                    + " ON model_requests(verification_id, turn_no) WHERE verification_id IS NOT NULL",
            "CREATE TABLE IF NOT EXISTS model_responses ("
                    + "id TEXT PRIMARY KEY, "
                    + "model_request_id TEXT NOT NULL UNIQUE REFERENCES model_requests(id), "
                    + "payload TEXT NOT NULL, "
                    + "evidence_sequence INTEGER NOT NULL, "
                    + "input_tokens INTEGER)",
            "CREATE TABLE IF NOT EXISTS tool_calls ("
                    + "id TEXT PRIMARY KEY, "
                    + "model_response_id TEXT NOT NULL REFERENCES model_responses(id), "
                    + "block_index INTEGER NOT NULL, "
                    + "UNIQUE(model_response_id, block_index))",
            "CREATE TABLE IF NOT EXISTS tool_results ("
                    + "tool_call_id TEXT PRIMARY KEY REFERENCES tool_calls(id), "
                    + "status TEXT NOT NULL, "
                    + "payload TEXT NOT NULL, "
                    + "source TEXT NOT NULL, "
                    + "evidence TEXT, "
                    + "evidence_sequence INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS sandbox_instances ("
                    + "id TEXT PRIMARY KEY, "
                    + "run_id TEXT NOT NULL REFERENCES runs(id), "
                    + "execution_id TEXT NOT NULL, "
                    + "container_name TEXT NOT NULL UNIQUE, "
                    + "image_identity TEXT NOT NULL, "
                    + "network_tool_call_id TEXT REFERENCES tool_calls(id), "
                    + "working_directory TEXT NOT NULL, "
                    + "cache_mounts TEXT NOT NULL, "
                    + "network_targets TEXT NOT NULL, "
                    + "verification_id TEXT)",
            "CREATE TABLE IF NOT EXISTS tool_attempts ("
                    + "tool_call_id TEXT NOT NULL REFERENCES tool_calls(id), "
                    + "sandbox_id TEXT NOT NULL REFERENCES sandbox_instances(id), "
                    + "attempt_no INTEGER NOT NULL, "
                    + "started_at TEXT NOT NULL, "
                    + "PRIMARY KEY(tool_call_id, attempt_no))",
            "CREATE TABLE IF NOT EXISTS delivery_judgements ("
                    + "model_request_id TEXT PRIMARY KEY REFERENCES model_requests(id), "
                    + "required INTEGER NOT NULL, "
                    + "reason TEXT NOT NULL, "
                    + "attempt_count INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS verifications ("
                    + "id TEXT PRIMARY KEY, "
                    + "run_id TEXT NOT NULL REFERENCES runs(id), "
                    + "submission_tool_call_id TEXT NOT NULL UNIQUE REFERENCES tool_calls(id), "
                    + "delivery_goal TEXT NOT NULL, "
                    + "acceptance_criteria TEXT NOT NULL, "
                    + "requirement_message_ids TEXT NOT NULL, "
                    + "copy_id TEXT NOT NULL, "
                    + "copy_path TEXT NOT NULL, "
                    + "reply_limit INTEGER NOT NULL, "
                    + "delivery_generation INTEGER NOT NULL, "
                    + "created_order INTEGER NOT NULL, "
                    + "report_submitted INTEGER NOT NULL DEFAULT 0, "
                    + "copy_state TEXT NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS verifications_active_run"
                    + " ON verifications(run_id) WHERE report_submitted = 0 AND copy_state = 'ACTIVE'",
            "CREATE TABLE IF NOT EXISTS verification_reports ("
                    + "verification_id TEXT PRIMARY KEY REFERENCES verifications(id), "
                    + "passed INTEGER NOT NULL, "
                    + "summary TEXT NOT NULL, "
                    + "evidence TEXT NOT NULL, "
                    + "evidence_sequence INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS tool_authorizations ("
                    + "tool_call_id TEXT PRIMARY KEY REFERENCES tool_calls(id), "
                    + "network_targets TEXT NOT NULL, "
                    + "decision TEXT)",
            "CREATE TABLE IF NOT EXISTS context_summaries ("
                    + "session_id TEXT NOT NULL REFERENCES sessions(id), "
                    + "scope TEXT NOT NULL, "
                    + "covered_through_request_id TEXT NOT NULL REFERENCES model_requests(id), "
                    + "summary_text TEXT NOT NULL, "
                    + "PRIMARY KEY(session_id, scope))",
            "CREATE TABLE IF NOT EXISTS task_rollout_requests ("
                    + "id TEXT PRIMARY KEY, "
                    + "task_id TEXT NOT NULL REFERENCES tasks(id), "
                    + "session_id TEXT NOT NULL REFERENCES sessions(id), "
                    + "after_evidence_sequence INTEGER NOT NULL, "
                    + "through_evidence_sequence INTEGER NOT NULL, "
                    + "completed INTEGER NOT NULL DEFAULT 0, "
                    + "completed_version INTEGER, "
                    + "created_order INTEGER NOT NULL, "
                    + "UNIQUE(session_id, after_evidence_sequence, through_evidence_sequence))",
            "CREATE INDEX IF NOT EXISTS task_rollout_requests_pending"
                    + " ON task_rollout_requests(task_id, completed, created_order)",
            "CREATE TABLE IF NOT EXISTS task_rollout_summaries ("
                    + "request_id TEXT PRIMARY KEY REFERENCES task_rollout_requests(id), "
                    + "items TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS task_memory_notes ("
                    + "tool_call_id TEXT PRIMARY KEY REFERENCES tool_calls(id), "
                    + "task_id TEXT NOT NULL REFERENCES tasks(id), "
                    + "session_id TEXT NOT NULL REFERENCES sessions(id), "
                    + "topic TEXT NOT NULL, "
                    + "workspace_path TEXT, "
                    + "text TEXT NOT NULL, "
                    + "evidence_sequences TEXT NOT NULL, "
                    + "source_evidence_sequence INTEGER NOT NULL, "
                    + "status TEXT NOT NULL, "
                    + "reviewed_version INTEGER, "
                    + "created_order INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS task_memory_notes_pending"
                    + " ON task_memory_notes(task_id, status, created_order)",
            "CREATE TABLE IF NOT EXISTS session_commit_log ("
                    + "session_id TEXT NOT NULL, "
                    + "commit_position INTEGER NOT NULL, "
                    + "record_kind TEXT NOT NULL, "
                    + "record_id TEXT NOT NULL, "
                    + "record_json TEXT NOT NULL, "
                    + "PRIMARY KEY(session_id, commit_position, record_kind, record_id))", };

    /** 解析已保存 JSON 文本使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造输出 JSON 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 数据库的唯一 JDBC 连接。 */
    private final Connection connection;

    /** 串行化全部数据库访问的互斥锁，按获取顺序确定并发操作的提交顺序。 */
    private final ReentrantLock accessLock = new ReentrantLock();

    /** 同步接收已写入但尚未提交的事务边界。 */
    private final FaultHook faultHook;

    /** 验收测试登记的一次性提交拦截点，下次事务提交前触发后自动清除。 */
    private Runnable commitInterceptor;

    /**
     * 打开或创建本地 SQLite 数据库文件，启用外键检查并初始化表结构。
     *
     * @param databaseFile 数据库文件位置，父目录不存在时先创建
     * @return 已完成初始化的数据库句柄
     * @throws IllegalStateException 无法创建目录、连接数据库或初始化表结构
     */
    public static SqliteDatabase open(Path databaseFile) {
        return open(databaseFile, FaultHook.NONE);
    }

    /**
     * 打开数据库并登记验收所需的事务边界回调。
     *
     * @param databaseFile 数据库文件位置，父目录不存在时先创建
     * @param faultHook 在对应事务的写入完成后、提交前同步调用的回调
     * @return 已完成初始化的数据库句柄
     * @throws IllegalStateException 无法创建目录、连接数据库或初始化表结构
     */
    public static SqliteDatabase open(Path databaseFile, FaultHook faultHook) {
        Objects.requireNonNull(databaseFile, "databaseFile");
        Objects.requireNonNull(faultHook, "faultHook");
        Path location = databaseFile.toAbsolutePath().normalize();
        try {
            Path parent = location.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建数据库所在目录: " + location.getParent(), failure);
        }
        try {
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + location);
            try {
                return new SqliteDatabase(connection, faultHook);
            } catch (SQLException failure) {
                try {
                    connection.close();
                } catch (SQLException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("无法打开 SQLite 数据库: " + location, failure);
        }
    }

    /**
     * 建立连接并完成连接级设置与表结构初始化。
     *
     * @param connection 数据库的唯一 JDBC 连接
     * @param faultHook 提交前的同步边界回调
     * @throws SQLException 连接级设置、建表或数据库身份初始化失败
     */
    private SqliteDatabase(Connection connection, FaultHook faultHook) throws SQLException {
        this.connection = connection;
        this.faultHook = faultHook;
        try (Statement setup = connection.createStatement()) {
            setup.execute("PRAGMA foreign_keys = ON");
            setup.execute("PRAGMA busy_timeout = 10000");
        }
        for (String statement : SCHEMA) {
            try (Statement ddl = connection.createStatement()) {
                ddl.execute(statement);
            }
        }
        try (Statement ddl = connection.createStatement()) {
            ddl.execute("CREATE INDEX IF NOT EXISTS sandbox_instances_verification"
                    + " ON sandbox_instances(run_id, verification_id)");
        }
        try (PreparedStatement identity = connection.prepareStatement(
                "INSERT INTO service_state(singleton, database_id) VALUES(1, ?) ON CONFLICT(singleton) DO NOTHING")) {
            identity.setString(1, UUID.randomUUID().toString());
            identity.executeUpdate();
        }
    }

    /**
     * 读取本数据库的持久身份。新数据库初始化时生成，重启复用原值。
     *
     * @return 用于派生模型供应商会话身份的数据库 ID
     */
    public String databaseId() {
        return read(db -> {
            try (Statement query = db.jdbc().createStatement();
                    ResultSet row = query.executeQuery("SELECT database_id FROM service_state WHERE singleton = 1")) {
                row.next();
                return row.getString(1);
            }
        });
    }

    /**
     * 在启动恢复前绑定此次服务的模型来源。原来源与配置一致时可以接续当前 run。
     * 来源切换和未结束 run 的检查在同一事务进行，以保留原请求的模型路由。
     *
     * @param sourceId 不含凭据的来源标识，能区分 Provider、模型或验收脚本
     * @throws IllegalArgumentException 来源标识为空白
     * @throws IllegalStateException 存在进行中或排队的 run 且原来源不同
     */
    public void bindModelSource(String sourceId) {
        if (Objects.requireNonNull(sourceId, "sourceId").isBlank()) {
            throw new IllegalArgumentException("模型来源标识不能为空");
        }
        write(db -> {
            Connection jdbc = db.jdbc();
            String previous;
            try (Statement query = jdbc.createStatement();
                    ResultSet row = query.executeQuery("SELECT model_source FROM service_state WHERE singleton = 1")) {
                row.next();
                previous = row.getString(1);
            }
            if (sourceId.equals(previous)) {
                return null;
            }
            if (previous != null) {
                try (Statement query = jdbc.createStatement();
                        ResultSet active = query.executeQuery(
                                "SELECT 1 FROM runs WHERE status IN ('RUNNING', 'QUEUED') LIMIT 1")) {
                    if (active.next()) {
                        throw new IllegalStateException("未结束的 run 仍使用模型来源 " + previous
                                + "，启动配置选择了 " + sourceId);
                    }
                }
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE service_state SET model_source = ? WHERE singleton = 1")) {
                update.setString(1, sourceId);
                update.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 在同一写线程上通知指定提交边界。
     *
     * @param point 已到达的事务边界
     * @param subjectId 即将提交的业务对象 ID
     */
    void reachFault(CrashPoint point, String subjectId) {
        faultHook.reached(point, subjectId);
    }

    /**
     * 创建包裹本数据库的执行存储。
     *
     * @return 供 Runtime 与恢复流程调用的执行存储
     */
    public SqliteExecutionStore executionStore() {
        return new SqliteExecutionStore(this);
    }

    /**
     * 创建包裹本数据库的历史读取器。
     *
     * @return 供交互端读取历史与回放更新的读取器
     */
    public SqliteHistoryReader historyReader() {
        return new SqliteHistoryReader(this);
    }

    /**
     * 创建包裹本数据库的授权存储。
     *
     * @return 供 Runtime 与交互端读写授权模式的授权存储
     */
    public SqliteToolAuthorizationStore toolAuthorizationStore() {
        return new SqliteToolAuthorizationStore(this);
    }

    /**
     * 创建包裹本数据库的上下文摘要存储。
     *
     * @return 供上下文压缩发布摘要与覆盖边界的存储
     */
    public SqliteContextSummaryStore contextSummaryStore() {
        return new SqliteContextSummaryStore(this);
    }

    /**
     * 创建包裹本数据库的验收存储。
     *
     * @return 供 Runtime、Verifier 和交互端读取受理、报告与副本状态的存储
     */
    public SqliteVerificationStore verificationStore() {
        return new SqliteVerificationStore(this);
    }

    /**
     * 创建包裹本数据库的 Task 存储。
     *
     * @return 供 Session 创建、Task 发布和维护流程使用的存储
     */
    public SqliteTaskStore taskStore() {
        return new SqliteTaskStore(this);
    }

    /**
     * 关闭数据库连接，句柄关闭后不再可用。
     *
     * @throws IllegalStateException 无法关闭连接
     */
    @Override
    public void close() {
        accessLock.lock();
        try {
            try {
                connection.close();
            } catch (SQLException failure) {
                throw new IllegalStateException("无法关闭 SQLite 数据库", failure);
            }
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 在互斥锁内执行一个短写事务。事务以 {@code BEGIN IMMEDIATE} 取得写资格，
     * 工作体完成后提交；工作体或提交失败时整体回滚并抛出对应异常。
     * 已登记的提交拦截点在提交前触发一次。
     *
     * @param <R> 工作体的返回类型
     * @param work 事务内执行的数据库操作
     * @return 工作体返回的结果
     * @throws IllegalStateException 数据库操作无法完成
     */
    <R> R write(DbWork<R> work) {
        Objects.requireNonNull(work, "work");
        accessLock.lock();
        try {
            try (Statement begin = connection.createStatement()) {
                begin.execute("BEGIN IMMEDIATE");
            } catch (SQLException failure) {
                throw new IllegalStateException("无法开始数据库写入事务", failure);
            }
            try {
                R result = work.apply(this);
                fireCommitInterceptor();
                try (Statement commit = connection.createStatement()) {
                    commit.execute("COMMIT");
                }
                return result;
            } catch (SQLException failure) {
                rollbackQuietly(failure);
                throw new StorageException("数据库写入失败", failure);
            } catch (RuntimeException failure) {
                rollbackQuietly(failure);
                throw failure;
            }
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 在互斥锁内执行一次读取，读取期间没有打开的写事务。
     *
     * @param <R> 工作体的返回类型
     * @param work 读取数据库的查询操作
     * @return 工作体返回的结果
     * @throws IllegalStateException 数据库读取无法完成
     */
    <R> R read(DbWork<R> work) {
        Objects.requireNonNull(work, "work");
        accessLock.lock();
        try {
            try {
                return work.apply(this);
            } catch (SQLException failure) {
                throw new StorageException("数据库读取失败", failure);
            }
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 登记一个一次性的提交拦截点，供验收测试在事务提交前注入失败。
     * 拦截点在下一次写事务的提交边界触发后自动清除。
     *
     * @param interceptor 提交前执行的动作，抛出异常时当前事务回滚
     */
    void armCommitInterceptor(Runnable interceptor) {
        Objects.requireNonNull(interceptor, "interceptor");
        accessLock.lock();
        try {
            commitInterceptor = interceptor;
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 提供事务内使用的 JDBC 连接。
     *
     * @return 数据库的唯一 JDBC 连接
     */
    Connection jdbc() {
        return connection;
    }

    /**
     * 分配一个全局递增的计数器值，供会话、run、消息身份和证据序号共用。
     * 必须在写事务内调用。
     *
     * @param jdbc 事务使用的连接
     * @param name 计数器名称
     * @return 分配出的新值，从一开始递增
     * @throws SQLException 计数器读写失败
     */
    long nextCounter(Connection jdbc, String name) throws SQLException {
        long next;
        try (PreparedStatement select = jdbc
                .prepareStatement("SELECT value FROM store_counters WHERE name = ?")) {
            select.setString(1, name);
            try (ResultSet rows = select.executeQuery()) {
                next = rows.next() ? rows.getLong(1) + 1 : 1;
            }
        }
        try (PreparedStatement upsert = jdbc.prepareStatement(
                "INSERT INTO store_counters(name, value) VALUES(?, ?) "
                        + "ON CONFLICT(name) DO UPDATE SET value = excluded.value")) {
            upsert.setString(1, name);
            upsert.setLong(2, next);
            upsert.executeUpdate();
        }
        return next;
    }

    /**
     * 为指定会话分配下一个提交位置。位置只随改动回放记录的提交递增。
     * 必须在写事务内调用。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 提交所影响的会话 ID
     * @return 该会话的下一个提交位置，从一开始递增
     * @throws SQLException 提交位置查询失败
     */
    long nextCommitPosition(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(commit_position), 0) + 1 FROM session_commit_log WHERE session_id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 读取指定会话当前的提交位置，供快照游标和游标范围校验使用。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 查询的会话 ID
     * @return 该会话最近一次可回放提交的位置，没有提交时为零
     * @throws SQLException 提交位置查询失败
     */
    long currentCommitPosition(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(commit_position), 0) FROM session_commit_log WHERE session_id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 在指定提交位置追加一条回放记录视图。必须与同一次事务的主写入一起提交。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 提交所影响的会话 ID
     * @param position 本次写入分配到的提交位置
     * @param kind 记录视图的种类标识
     * @param recordId 视图对应的记录持久 ID
     * @param recordJson 视图的 JSON 文本
     * @throws SQLException 日志写入失败
     */
    void logCommitEntry(Connection jdbc, String sessionId, long position, String kind, String recordId,
            String recordJson) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO session_commit_log(session_id, commit_position, record_kind, record_id, record_json) "
                        + "VALUES(?, ?, ?, ?, ?)")) {
            insert.setString(1, sessionId);
            insert.setLong(2, position);
            insert.setString(3, kind);
            insert.setString(4, recordId);
            insert.setString(5, recordJson);
            insert.executeUpdate();
        }
    }

    /**
     * 按持久 ID 查询会话。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @return 已提交的会话，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<Session> findSession(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM sessions WHERE id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapSession(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询会话，找不到时抛出 {@link NoSuchElementException}。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @return 已提交的会话
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 会话不存在
     */
    Session requireSession(Connection jdbc, String sessionId) throws SQLException {
        return findSession(jdbc, sessionId).orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
    }

    /**
     * 按持久 ID 查询 run 的完整持久化行。
     *
     * @param jdbc 读取使用的连接
     * @param runId run ID
     * @return run 状态、Executor 回复额度和待处理的中止意图，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<RunRow> findRunRow(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM runs WHERE id = ?")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapRunRow(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询 run 的完整持久化行，找不到时抛出 {@link NoSuchElementException}。
     *
     * @param jdbc 读取使用的连接
     * @param runId run ID
     * @return run 状态、Executor 回复额度和待处理的中止意图
     * @throws SQLException 查询失败
     * @throws NoSuchElementException run 不存在
     */
    RunRow requireRunRow(Connection jdbc, String runId) throws SQLException {
        return findRunRow(jdbc, runId).orElseThrow(() -> new NoSuchElementException("Run " + runId));
    }

    /**
     * 按持久 ID 查询会话消息及其原始证据序号。
     *
     * @param jdbc 读取使用的连接
     * @param messageId 消息 ID
     * @return 已提交的消息及其证据序号，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<MessageRow> findMessageRow(Connection jdbc, String messageId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM session_messages WHERE id = ?")) {
            find.setString(1, messageId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapMessageRow(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按会话和客户端请求 ID 查询已受理的用户消息。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @param clientRequestId 客户端分配的消息请求 ID
     * @return 该请求 ID 首次受理的消息，尚未受理时为空
     * @throws SQLException 查询失败
     */
    Optional<SessionMessage> findUserMessageByRequest(Connection jdbc, String sessionId, String clientRequestId)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM session_messages WHERE session_id = ? AND client_request_id = ?")) {
            find.setString(1, sessionId);
            find.setString(2, clientRequestId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapMessage(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 查询会话当前未结束的 run，同一会话至多一条。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @return 排队或进行中的 run，会话空闲时为空
     * @throws SQLException 查询失败
     */
    Optional<Run> findUnfinishedRun(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM runs WHERE session_id = ? AND status IN ('QUEUED', 'RUNNING') "
                        + "ORDER BY run_no DESC LIMIT 1")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapRun(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询模型请求及其固定输入。
     *
     * @param jdbc 读取使用的连接
     * @param requestId 模型请求 ID
     * @return 已提交的模型请求，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<ModelRequest> findModelRequest(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM model_requests WHERE id = ?")) {
            find.setString(1, requestId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapModelRequest(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询模型请求，找不到时抛出 {@link NoSuchElementException}。
     *
     * @param jdbc 读取使用的连接
     * @param requestId 模型请求 ID
     * @return 已提交的模型请求
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 模型请求不存在
     */
    ModelRequest requireModelRequest(Connection jdbc, String requestId) throws SQLException {
        return findModelRequest(jdbc, requestId)
                .orElseThrow(() -> new NoSuchElementException("Model request " + requestId));
    }

    /**
     * 按模型请求 ID 查询已提交的完整回复及其证据序号。
     *
     * @param jdbc 读取使用的连接
     * @param requestId 模型请求 ID
     * @return 完整回复及其证据序号，尚未提交时为空
     * @throws SQLException 查询失败
     */
    Optional<ReplyRow> findReply(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc
                .prepareStatement("SELECT * FROM model_responses WHERE model_request_id = ?")) {
            find.setString(1, requestId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                String replyId = rows.getString("id");
                StoredModelReply reply = new StoredModelReply(replyId, requestId,
                        ModelJson.readMessage(rows.getString("payload")), toolCallsOf(jdbc, replyId));
                return Optional.of(new ReplyRow(rows.getLong("evidence_sequence"), reply));
            }
        }
    }

    /**
     * 按持久 ID 查询 Tool Call。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的调用引用，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<ToolCall> findToolCall(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM tool_calls WHERE id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapToolCall(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询 Tool Call，找不到时抛出 {@link NoSuchElementException}。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的调用引用
     * @throws SQLException 查询失败
     * @throws NoSuchElementException Tool Call 不存在
     */
    ToolCall requireToolCall(Connection jdbc, String toolCallId) throws SQLException {
        return findToolCall(jdbc, toolCallId)
                .orElseThrow(() -> new NoSuchElementException("Tool call " + toolCallId));
    }

    /**
     * 按 Tool Call ID 查询已提交的最终结果。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的最终结果，尚无结果时为空
     * @throws SQLException 查询失败
     */
    Optional<ToolResult> findToolResult(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM tool_results WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapToolResult(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询 Sandbox 登记及其环境定义。
     *
     * @param jdbc 读取使用的连接
     * @param sandboxId Sandbox 登记 ID
     * @return 已提交的环境定义，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    Optional<Environment> findSandbox(Connection jdbc, String sandboxId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM sandbox_instances WHERE id = ?")) {
            find.setString(1, sandboxId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapSandbox(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 读取一个模型回复的全部调用引用。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 模型回复 ID
     * @return 按内容块下标排列的调用引用，回复没有调用块时为空列表
     * @throws SQLException 查询失败
     */
    List<ToolCall> toolCallsOf(Connection jdbc, String replyId) throws SQLException {
        try (PreparedStatement find = jdbc
                .prepareStatement("SELECT * FROM tool_calls WHERE model_response_id = ? ORDER BY block_index")) {
            find.setString(1, replyId);
            try (ResultSet rows = find.executeQuery()) {
                List<ToolCall> calls = new ArrayList<>();
                while (rows.next()) {
                    calls.add(mapToolCall(rows));
                }
                return calls;
            }
        }
    }

    /**
     * 从结果集还原会话记录。
     *
     * @param rows 会话表当前行
     * @return 会话的身份、工作目录和 Task 归属
     * @throws SQLException 列读取失败
     */
    static Session mapSession(ResultSet rows) throws SQLException {
        return new Session(rows.getString("id"), Path.of(rows.getString("workspace_path")),
                rows.getString("task_id"));
    }

    /**
     * 从结果集还原 run 状态。
     *
     * @param rows run 表当前行
     * @return run 的状态、阶段和原因快照
     * @throws SQLException 列读取失败
     */
    static Run mapRun(ResultSet rows) throws SQLException {
        return new Run(rows.getString("id"), rows.getString("session_id"), rows.getLong("run_no"),
                rows.getLong("accepted_order"), enumColumn(rows, "status", Run.Status.class),
                optionalEnumColumn(rows, "phase", Run.Phase.class), optionalColumn(rows, "status_reason"));
    }

    /**
     * 从结果集还原 run 的完整持久化行。
     *
     * @param rows run 表当前行
     * @return run 状态、Executor 回复额度和待处理的中止意图
     * @throws SQLException 列读取失败
     */
    static RunRow mapRunRow(ResultSet rows) throws SQLException {
        return new RunRow(mapRun(rows), rows.getInt("reply_limit"), optionalColumn(rows, "abort_intent"));
    }

    /**
     * 从结果集还原会话消息。
     *
     * @param rows 会话消息表当前行
     * @return 保留原始归属与纳入位置的消息记录
     * @throws SQLException 列读取失败
     */
    static SessionMessage mapMessage(ResultSet rows) throws SQLException {
        return new SessionMessage(rows.getString("id"), rows.getString("session_id"),
                rows.getString("original_run_id"), rows.getLong("message_no"),
                enumColumn(rows, "source", SessionMessage.Source.class), rows.getString("body"),
                optionalColumn(rows, "client_request_id"), optionalColumn(rows, "included_model_request_id"));
    }

    /**
     * 从结果集还原会话消息及其原始证据序号。
     *
     * @param rows 会话消息表当前行
     * @return 消息记录及其写入时分配的证据序号
     * @throws SQLException 列读取失败
     */
    static MessageRow mapMessageRow(ResultSet rows) throws SQLException {
        return new MessageRow(rows.getLong("evidence_sequence"), mapMessage(rows));
    }

    /**
     * 从结果集还原模型请求及其固定输入。
     *
     * @param rows 模型请求表当前行
     * @return 保留展开后完整输入的模型请求
     * @throws SQLException 列读取失败
     */
    static ModelRequest mapModelRequest(ResultSet rows) throws SQLException {
        return new ModelRequest(rows.getString("id"), rows.getString("run_id"),
                optionalColumn(rows, "verification_id"), rows.getLong("turn_no"),
                ModelJson.readInput(rows.getString("input_snapshot")));
    }

    /**
     * 从结果集还原工具调用引用。
     *
     * @param rows 工具调用表当前行
     * @return 调用的持久身份和回复块位置
     * @throws SQLException 列读取失败
     */
    static ToolCall mapToolCall(ResultSet rows) throws SQLException {
        return new ToolCall(rows.getString("id"), rows.getString("model_response_id"), rows.getInt("block_index"));
    }

    /**
     * 从结果集还原工具启动记录。
     *
     * @param rows 启动记录表当前行
     * @return 关联原调用和 Sandbox 的启动记录
     * @throws SQLException 列读取失败
     */
    static ToolAttempt mapToolAttempt(ResultSet rows) throws SQLException {
        return new ToolAttempt(rows.getString("tool_call_id"), rows.getString("sandbox_id"),
                rows.getInt("attempt_no"), instantColumn(rows, "started_at"));
    }

    /**
     * 从结果集还原工具最终结果。
     *
     * @param rows 工具结果表当前行
     * @return 调用的状态、输出、来源和核对依据
     * @throws SQLException 列读取失败
     */
    static ToolResult mapToolResult(ResultSet rows) throws SQLException {
        return new ToolResult(rows.getString("tool_call_id"), enumColumn(rows, "status", ToolResult.Status.class),
                rows.getString("payload"), enumColumn(rows, "source", ToolResult.Source.class),
                optionalColumn(rows, "evidence"));
    }

    /**
     * 从结果集还原 Sandbox 环境定义。
     *
     * @param rows Sandbox 实例表当前行
     * @return 登记身份与创建环境所需的目录、缓存和网络定义
     * @throws SQLException 列读取失败
     */
    static Environment mapSandbox(ResultSet rows) throws SQLException {
        Sandbox.Registration registration = new Sandbox.Registration(rows.getString("id"), rows.getString("run_id"),
                rows.getString("execution_id"), rows.getString("container_name"), rows.getString("image_identity"),
                optionalColumn(rows, "network_tool_call_id"));
        return new Environment(registration, Path.of(rows.getString("working_directory")),
                readCacheMounts(rows.getString("cache_mounts")),
                readNetworkTargets(rows.getString("network_targets")));
    }

    /**
     * 将依赖缓存挂载序列化为 JSON 数组文本。
     *
     * @param mounts 项目显式声明的缓存挂载
     * @return 保留源路径和容器内目标的 JSON 数组文本
     */
    static String writeCacheMounts(List<CacheMount> mounts) {
        ArrayNode root = NODES.arrayNode();
        for (CacheMount mount : mounts) {
            ObjectNode node = root.addObject();
            node.put("source", mount.source().toString());
            node.put("destination", mount.destination());
        }
        return root.toString();
    }

    /**
     * 将网络授权目标序列化为 JSON 数组文本。
     *
     * @param targets 该次调用获准访问的目标
     * @return 保留原顺序的目标列表文本
     */
    static String writeNetworkTargets(List<String> targets) {
        ArrayNode root = NODES.arrayNode();
        for (String target : targets) {
            root.add(target);
        }
        return root.toString();
    }

    /**
     * 解析已保存的缓存挂载 JSON 数组。
     *
     * @param json 存储中的挂载列表文本
     * @return 还原的缓存挂载列表
     * @throws IllegalStateException 文本无法解析或缺少字段
     */
    private static List<CacheMount> readCacheMounts(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法解析已保存的缓存挂载", invalid);
        }
        if (root == null || !root.isArray()) {
            throw new IllegalStateException("已保存的缓存挂载不是 JSON 数组");
        }
        List<CacheMount> mounts = new ArrayList<>();
        for (JsonNode item : root) {
            JsonNode source = item.get("source");
            JsonNode destination = item.get("destination");
            if (source == null || !source.isTextual() || destination == null || !destination.isTextual()) {
                throw new IllegalStateException("已保存的缓存挂载缺少路径字段");
            }
            mounts.add(new CacheMount(Path.of(source.asText()), destination.asText()));
        }
        return mounts;
    }

    /**
     * 解析已保存的网络目标 JSON 数组。
     *
     * @param json 存储中的目标列表文本
     * @return 还原的网络目标列表
     * @throws IllegalStateException 文本无法解析或元素不是文本
     */
    static List<String> readNetworkTargets(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法解析已保存的网络目标", invalid);
        }
        if (root == null || !root.isArray()) {
            throw new IllegalStateException("已保存的网络目标不是 JSON 数组");
        }
        List<String> targets = new ArrayList<>();
        for (JsonNode item : root) {
            if (item == null || !item.isTextual()) {
                throw new IllegalStateException("已保存的网络目标不是文本");
            }
            targets.add(item.asText());
        }
        return targets;
    }

    /**
     * 触发并清除已登记的一次性提交拦截点。
     */
    private void fireCommitInterceptor() {
        Runnable interceptor = commitInterceptor;
        if (interceptor != null) {
            commitInterceptor = null;
            interceptor.run();
        }
    }

    /**
     * 在写入失败后尽力回滚当前事务，回滚失败时附加为被抑制异常。
     *
     * @param failure 已发生的写入失败
     */
    private void rollbackQuietly(Exception failure) {
        try (Statement rollback = connection.createStatement()) {
            rollback.execute("ROLLBACK");
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    /**
     * 读取允许为空的文本列。
     *
     * @param rows 查询结果集的当前行
     * @param column 列名
     * @return 列的文本值，SQL NULL 时为空
     * @throws SQLException 列读取失败
     */
    private static Optional<String> optionalColumn(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        return value == null ? Optional.empty() : Optional.of(value);
    }

    /**
     * 读取必填的枚举列，未知取值按存储损坏处理。
     *
     * @param <E> 枚举类型
     * @param rows 查询结果集的当前行
     * @param column 列名
     * @param type 枚举的 Java 类型
     * @return 列的枚举值
     * @throws SQLException 列读取失败
     * @throws IllegalStateException 列取值不属于声明的枚举
     */
    private static <E extends Enum<E>> E enumColumn(ResultSet rows, String column, Class<E> type)
            throws SQLException {
        String name = rows.getString(column);
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException | NullPointerException unknown) {
            throw new IllegalStateException("数据库列 " + column + " 含未知枚举值: " + name);
        }
    }

    /**
     * 读取允许为空的枚举列。
     *
     * @param <E> 枚举类型
     * @param rows 查询结果集的当前行
     * @param column 列名
     * @param type 枚举的 Java 类型
     * @return 列的枚举值，SQL NULL 时为空
     * @throws SQLException 列读取失败
     * @throws IllegalStateException 列取值不属于声明的枚举
     */
    private static <E extends Enum<E>> Optional<E> optionalEnumColumn(ResultSet rows, String column, Class<E> type)
            throws SQLException {
        String name = rows.getString(column);
        if (name == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Enum.valueOf(type, name));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalStateException("数据库列 " + column + " 含未知枚举值: " + name);
        }
    }

    /**
     * 读取必填的时间戳列。
     *
     * @param rows 查询结果集的当前行
     * @param column 列名
     * @return 列的 UTC 时间点
     * @throws SQLException 列读取失败
     * @throws IllegalStateException 列取值不是有效时间
     */
    private static Instant instantColumn(ResultSet rows, String column) throws SQLException {
        String text = rows.getString(column);
        try {
            return Instant.parse(text);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("数据库列 " + column + " 含无效时间: " + text);
        }
    }

    /**
     * 保存 run 表一行的完整读取结果。
     *
     * @param run run 的状态、阶段和原因快照
     * @param replyLimit 受理该 run 时保存的 Executor 回复额度
     * @param abortIntent 尚待处理的中止原因
     */
    record RunRow(Run run, int replyLimit, Optional<String> abortIntent) {
    }

    /**
     * 保存一条已提交完整回复及其证据序号。
     *
     * @param evidenceSequence 回复写入时分配的原始证据序号
     * @param reply 含有序内容块和调用引用的完整回复
     */
    record ReplyRow(long evidenceSequence, StoredModelReply reply) {
    }

    /**
     * 保存一条会话消息及其原始证据序号。
     *
     * @param evidenceSequence 消息写入时分配的原始证据序号
     * @param message 保留原始归属与纳入位置的消息记录
     */
    record MessageRow(long evidenceSequence, SessionMessage message) {
    }

    /**
     * 供读写两端的存储操作在事务或读取内使用的回调。
     *
     * @param <R> 回调的返回类型
     */
    @FunctionalInterface
    interface DbWork<R> {

        /**
         * 在持有的数据库连接上执行操作。
         *
         * @param db 提供连接与共享查询设施的数据库句柄
         * @return 操作的结果
         * @throws SQLException 数据库访问失败，由外层统一包装
         */
        R apply(SqliteDatabase db) throws SQLException;
    }
}
