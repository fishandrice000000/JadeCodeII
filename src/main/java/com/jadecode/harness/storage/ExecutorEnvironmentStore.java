package com.jadecode.harness.storage;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 记录 Executor 容器的物理身份、每次接管及收回网络的进度。 */
public final class ExecutorEnvironmentStore {
    /** 管理本地事务的数据库。 */
    private final SqliteDatabase database;

    /** 接管时使用的目录授权存储。 */
    private final ExternalWorkspaceStore directories;

    /** 创建容器登记存储。
     * @param database 服务使用的 SQLite 数据库
     */
    public ExecutorEnvironmentStore(SqliteDatabase database) {
        this.database = database;
        directories = new ExternalWorkspaceStore(database);
    }

    /** 一次接管对应一条独立的工具环境登记。
     * @param use 本次执行登记
     * @param physical 最初创建物理容器的登记
     * @param dockerId Docker 实际容器 ID，尚未创建时为空
     * @param definition 影响容器复用的配置
     * @param generation 物理容器上的启动序号
     * @param phase 接管、撤权或停放进度
     * @param deadline 联网截止毫秒，离线为零
     * @param parkedAt 最近停机时间
     */
    public record Use(Registration use, Registration physical, String dockerId, String definition,
            long generation, String phase, long deadline, long parkedAt) {
    }

    /** 将 SQL 行还原为包含原容器和本次调用的登记。
     * @param jdbc 当前事务
     * @param rows 定位好的记录
     * @return 接管记录
     * @throws SQLException 读取登记失败
     */
    private Use read(Connection jdbc, ResultSet rows) throws SQLException {
        Registration physical = database.findSandboxRegistration(jdbc, rows.getString("physical_id")).orElseThrow()
                .registration();
        return new Use(
                database.findSandboxRegistration(jdbc, rows.getString("registration_id")).orElseThrow().registration(),
                new Registration(physical.id(), physical.runId(), physical.executionId(), physical.containerName(),
                        physical.imageIdentity(), Optional.empty()),
                rows.getString("docker_id"), rows.getString("definition"), rows.getLong("generation"),
                rows.getString("phase"), rows.getLong("deadline"), rows.getLong("parked_at"));
    }

    /** 读取某代环境派发时使用的完整挂载定义。
     * @param id 使用登记
     * @return 持久化环境
     */
    public Environment environment(String id) {
        return database.read(db -> db.findSandboxRegistration(db.jdbc(), id).orElseThrow());
    }

    /** 取得目录授权存储。
     * @return 用于派发复核的授权入口
     */
    public ExternalWorkspaceStore directories() {
        return directories;
    }

    /** 计算本代操作的互斥范围，主容器按会话、外部容器按 Task 和批准根分组。
     * @param reg 使用登记
     * @return 同一逻辑环境共用的互斥键
     */
    public String owner(Registration reg) {
        return database.read(db -> {
            var env = db.findSandboxRegistration(db.jdbc(), reg.id());
            var run = db.requireRunRow(db.jdbc(), reg.runId()).run();
            if (env.isEmpty() || env.get().externalToolCallId().isEmpty())
                return "main:" + run.sessionId();
            return "external:" + db.requireSession(db.jdbc(), run.sessionId()).taskId() + ":"
                    + env.get().workingDirectory();
        });
    }

    /** 用登记 ID 查询其接管进度。
     * @param id 本次登记
     * @return 对应的使用记录
     */
    public Optional<Use> find(String id) {
        return lookup("registration_id=?", id);
    }

    /** 检查会话是否仍有等待或运行中的任务，重置时据此保护验收期间停放的容器。
     * @param session 会话 ID
     * @return 会话空闲时为真
     */
    public boolean sessionIdle(String session) {
        return database.read(db -> {
            db.requireSession(db.jdbc(), session);
            return db.findUnfinishedRun(db.jdbc(), session).isEmpty();
        });
    }

    /** 查询指定会话的当前使用记录。
     * @param session 会话 ID
     * @return 尚未销毁的最新记录
     */
    public Optional<Use> forSession(String session) {
        return current("main:" + session);
    }

    /** 按主环境或外部池键查询尚可接管的当前容器。
     * @param key 池中的环境键
     * @return 最近一代，已销毁时为空
     */
    public Optional<Use> current(String key) {
        return lookup("phase!='RETIRED' AND pool_key=?", key);
    }

    /** 按唯一条件查询登记。
     * @param condition 内部选用的条件
     * @param value 条件参数
     * @return 匹配记录
     */
    private Optional<Use> lookup(String condition, String value) {
        return database.read(db -> {
            try (var q = db.jdbc().prepareStatement("SELECT * FROM executor_environment_uses WHERE " + condition)) {
                q.setString(1, value);
                try (var rows = q.executeQuery()) {
                    return rows.next() ? Optional.of(read(db.jdbc(), rows)) : Optional.empty();
                }
            }
        });
    }

    /** 先持久化新的接管意图，已停用的登记仅供历史查询。
     * @param env 本次工具环境
     * @param previous 可复用的停放记录
     * @param definition 所选环境配置
     * @param key 授权、Task 和容器定义共同确定的环境键
     * @param deadline 本次联网截止时刻
     * @return 已提交的新记录
     */
    public Use claim(Environment env, Use previous, String definition, long deadline, String key) {
        Registration registration = env.registration();
        database.write(db -> {
            Connection jdbc = db.jdbc();
            var run = db.requireRunRow(jdbc, registration.runId());
            if (run.run().status() != Run.Status.RUNNING || run.run().phase().orElse(null) != Run.Phase.WORK
                    || run.abortIntent().isPresent()) {
                throw new IllegalStateException("Run 未持有 Executor 写入资格");
            }
            if (env.externalToolCallId().isPresent()) {
                try (var q = jdbc.prepareStatement(
                        """
                                SELECT 1 FROM external_workspace_calls c JOIN directory_grants g ON c.grant_id=g.id AND c.task_id=g.task_id
                                WHERE c.call_id=? AND c.run_id=? AND g.root=? AND g.revoked_at IS NULL AND (g.task_wide=1 OR g.id=c.call_id)""")) {
                    q.setString(1, env.externalToolCallId().get());
                    q.setString(2, registration.runId());
                    q.setString(3, env.workingDirectory().toString());
                    try (var rows = q.executeQuery()) {
                        if (!rows.next())
                            throw new StateConflictException("外部目录授权已撤销");
                    }
                }
            }
            if (registration.networkToolCallId().isPresent()) {
                try (var q = jdbc.prepareStatement(
                        "SELECT network_targets FROM agent_tool_approvals WHERE tool_call_id=? AND decision='APPROVED'")) {
                    q.setString(1, registration.networkToolCallId().orElseThrow());
                    try (var rows = q.executeQuery()) {
                        if (!rows.next()
                                || !SqliteDatabase.readNetworkTargets(rows.getString(1)).equals(env.networkTargets()))
                            throw new IllegalStateException("联网目标与本次审批不符");
                    }
                }
            }
            if (previous != null) {
                try (var q = jdbc.prepareStatement(
                        "UPDATE executor_environment_uses SET phase='RETIRED',retirement_reason='已交接下一代' WHERE registration_id=? AND phase='PARKED' AND pool_key=?")) {
                    q.setString(1, previous.use().id());
                    q.setString(2, key);
                    if (q.executeUpdate() != 1)
                        throw new IllegalStateException("待接管环境未停放");
                }
            }
            try (var q = jdbc.prepareStatement(
                    "INSERT INTO executor_environment_uses(registration_id,physical_id,generation,session_id,definition,docker_id,deadline,pool_key,phase) VALUES(?,?,?,?,?,?,?,?,'PREPARING')")) {
                q.setString(1, registration.id());
                q.setString(2, previous == null ? registration.id() : previous.physical().id());
                q.setLong(3, previous == null ? 1 : previous.generation() + 1);
                q.setString(4, run.run().sessionId());
                q.setString(5, definition);
                q.setString(6, previous == null ? null : previous.dockerId());
                q.setLong(7, deadline);
                q.setString(8, key);
                q.executeUpdate();
            }
            return null;
        });
        return find(registration.id()).orElseThrow();
    }

    /** 更新当前代的状态，迟到的操作无法改写后来接管的记录。
     * @param use 已取得独占权的登记
     * @param phase 新状态
     * @param dockerId 已核实的物理容器 ID
     */
    public void mark(Use use, String phase, String dockerId) {
        database.write(db -> {
            try (var q = db.jdbc().prepareStatement(
                    "UPDATE executor_environment_uses SET phase=?,docker_id=COALESCE(?,docker_id),parked_at=? WHERE registration_id=? AND phase!='RETIRED'")) {
                q.setString(1, phase);
                q.setString(2, dockerId);
                q.setLong(3, System.currentTimeMillis());
                q.setString(4, use.use().id());
                if (q.executeUpdate() != 1)
                    throw new IllegalStateException("环境代次已结束");
            }
            return null;
        });
    }

    /** 记录可写层离开当前会话的原因，旧代保留供审计。
     * @param use 当前接管记录
     * @param reason 回收或丢失的原因
     */
    public void retire(Use use, String reason) {
        database.write(db -> {
            try (var q = db.jdbc().prepareStatement(
                    "UPDATE executor_environment_uses SET phase='RETIRED',retirement_reason=? WHERE registration_id=? AND phase!='RETIRED'")) {
                q.setString(1, reason);
                q.setString(2, use.use().id());
                if (q.executeUpdate() != 1)
                    throw new IllegalStateException("环境代次已结束");
            }
            return null;
        });
    }

    /** 查询同一工具调用此前已登记的截止时间。
     * @param call 工具调用 ID
     * @param proposed 首次开网时的截止时间
     * @return 重试期间也有效的最早截止时间
     */
    public long deadline(String call, long proposed) {
        return database.read(db -> {
            try (var q = db.jdbc().prepareStatement(
                    "SELECT MIN(deadline) FROM executor_environment_uses JOIN sandbox_registrations ON id=registration_id WHERE network_tool_call_id=?")) {
                q.setString(1, call);
                try (var rows = q.executeQuery()) {
                    rows.next();
                    long old = rows.getLong(1);
                    return rows.wasNull() ? proposed : Math.min(old, proposed);
                }
            }
        });
    }

    /** 找出所属 Run 已终结的闲置容器，优先保留最近使用的容器。
     * @return 按停放时间倒序的容器
     */
    public List<Use> idle() {
        return database.read(db -> {
            List<Use> result = new ArrayList<>();
            try (var q = db.jdbc().prepareStatement(
                    "SELECT u.* FROM executor_environment_uses u JOIN sandbox_registrations s ON s.id=u.registration_id JOIN executor_runs r ON r.id=s.executor_run_id WHERE u.phase='PARKED' AND (s.external_tool_call_id IS NOT NULL OR r.status IN ('COMPLETED','ABORTED')) ORDER BY parked_at DESC");
                    var rows = q.executeQuery()) {
                while (rows.next())
                    result.add(read(db.jdbc(), rows));
            }
            return result;
        });
    }
}
