package com.jadecode.harness.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

/** 保存外部工作区请求、用户批准的目录身份以及每条调用使用的授权。 */
public final class ExternalWorkspaceStore {
    /** 本地服务的事务入口。 */
    private final SqliteDatabase database;

    /** 创建目录授权存储。
     * @param database 当前服务数据库
     */
    public ExternalWorkspaceStore(SqliteDatabase database) {
        this.database = database;
    }

    /** 用户选择的可见范围和授权期限。 */
    public enum Choice {
        /** 仅本次读取请求目录。 */
        DIRECTORY_ONCE,
        /** 本 Task 可读取请求目录。 */
        DIRECTORY_TASK,
        /** 仅本次读取整个工作树。 */
        WORKTREE_ONCE,
        /** 本 Task 可读取整个工作树。 */
        WORKTREE_TASK
    }

    /** 审批时向用户展示的固定目录范围。
     * @param requested 请求的规范绝对路径
     * @param worktree 所属 Git 工作树，无工作树时为空
     * @param grantId 已绑定的授权，无授权时为空
     */
    public record Request(String requested, String worktree, String grantId) {
    }

    /** 一个 Task 已批准的只读目录。
     * @param id 授权来源调用
     * @param root 允许挂载的根
     * @param identity 宿主文件系统的设备号及 inode
     */
    public record Grant(String id, String root, String identity) {
    }

    /** 派发时重新核对过的挂载范围。
     * @param grant 本次使用的授权
     * @param requested 真实工作目录
     * @param identity 工作目录身份
     */
    public record Binding(Grant grant, Path requested, String identity) {
    }

    /** 读取 Linux 目录身份，在路径被替换时可以区分新旧目录。
     * @param path 已解析的目录
     * @return 十进制设备号和 inode
     * @throws IOException 目标不存在或无法读取
     */
    private static String identity(Path path) throws IOException {
        if (!Files.isDirectory(path) || !path.equals(path.toRealPath()))
            throw new IOException("目录不存在或路径已改变: " + path);
        var attributes = Files.readAttributes(path, "unix:dev,ino");
        return attributes.get("dev") + ":" + attributes.get("ino");
    }

    /** 检查授权时记录的目录是否仍存在。
     * @param root 授权时的路径
     * @param expected 授权时的设备号及 inode
     * @return 目录仍为同一对象时为真
     */
    private static boolean matches(String root, String expected) {
        try {
            return identity(Path.of(root)).equals(expected);
        } catch (IOException failure) {
            return false;
        }
    }

    /** 从请求目录查询其 Git 工作树，清除进程继承的 Git 定位变量。
     * @param requested 请求目录
     * @return 真实祖先工作树，无工作树时为空
     * @throws IOException Git 无法运行或读取路径失败
     * @throws InterruptedException 查询被中断
     */
    private static Path worktree(Path requested) throws IOException, InterruptedException {
        var builder = new ProcessBuilder("git", "-C", requested.toString(), "rev-parse", "--show-toplevel");
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            // 无本机 Git 时仍可按请求目录审批。
            return null;
        }
        try {
            String output = new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (process.waitFor() != 0 || !output.endsWith("\n"))
                return null;
            Path root = Path.of(output.substring(0, output.length() - 1)).toRealPath();
            return requested.startsWith(root)
                    && Files.exists(root.resolve(".git"), java.nio.file.LinkOption.NOFOLLOW_LINKS) ? root : null;
        } finally {
            process.destroyForcibly();
        }
    }

    /** 登记 Executor 的真实请求；已有 Task 授权时选择覆盖请求的最小目录。
     * @param run 所属 Run
     * @param call 工具调用
     * @param path 模型请求的绝对路径
     * @return 固定的审批范围与已绑定的授权
     * @throws IOException 路径无法核实
     * @throws InterruptedException 查询工作树被中断
     */
    public Request prepare(String run, String call, Path path) throws IOException, InterruptedException {
        if (!path.isAbsolute())
            throw new IOException("workdir 必须是外部目录的绝对路径");
        var existing = request(call);
        if (existing.isPresent())
            return existing.get();
        Path requested = path.toRealPath();
        String identity = identity(requested);
        Path tree = worktree(requested);
        String treeId = tree == null ? null : identity(tree);
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            String task;
            try (var query = jdbc.prepareStatement("""
                    SELECT s.task_id FROM agent_tool_calls c JOIN model_replies v ON v.id=c.model_reply_id
                    JOIN executor_turns t ON t.id=v.executor_turn_id JOIN executor_runs r ON r.id=t.executor_run_id
                    JOIN sessions s ON s.id=r.session_id WHERE c.id=? AND r.id=?""")) {
                query.setString(1, call);
                query.setString(2, run);
                try (var rows = query.executeQuery()) {
                    if (!rows.next())
                        throw new IllegalArgumentException("调用不属于当前 Executor");
                    task = rows.getString(1);
                }
            }
            String grant = null;
            for (Grant candidate : grants(jdbc, task)) {
                if (requested.startsWith(Path.of(candidate.root()))
                        && matches(candidate.root(), candidate.identity())) {
                    grant = candidate.id();
                    break;
                }
            }
            try (var query = jdbc.prepareStatement(
                    """
                            INSERT INTO external_workspace_calls(call_id,run_id,task_id,requested,identity,worktree,tree_identity,grant_id)
                            VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(call_id) DO NOTHING""")) {
                query.setString(1, call);
                query.setString(2, run);
                query.setString(3, task);
                query.setString(4, requested.toString());
                query.setString(5, identity);
                query.setString(6, tree == null ? null : tree.toString());
                query.setString(7, treeId);
                query.setString(8, grant);
                query.executeUpdate();
            }
            return request(jdbc, call).orElseThrow();
        });
    }

    /** 查询原调用的目录审批视图。
     * @param call 调用 ID
     * @return 已登记的请求
     */
    public Optional<Request> request(String call) {
        return database.read(db -> request(db.jdbc(), call));
    }

    /** 从当前事务读取目录请求。
     * @param jdbc 数据库连接
     * @param call 原调用
     * @return 目录请求视图
     * @throws SQLException 查询失败
     */
    private static Optional<Request> request(Connection jdbc, String call) throws SQLException {
        try (var query = jdbc
                .prepareStatement("SELECT requested,worktree,grant_id FROM external_workspace_calls WHERE call_id=?")) {
            query.setString(1, call);
            try (var rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new Request(rows.getString(1), rows.getString(2), rows.getString(3)))
                        : Optional.empty();
            }
        }
    }

    /** 在保存审批决定的同一事务内记录用户选择；重复提交须与原选择相同。
     * @param jdbc 决定所在的事务
     * @param call 原调用
     * @param choice 用户所选的目录和期限
     * @throws SQLException 决定无法写入
     */
    static void approve(Connection jdbc, String call, Choice choice) throws SQLException {
        try (var query = jdbc.prepareStatement("SELECT * FROM external_workspace_calls WHERE call_id=?")) {
            query.setString(1, call);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    if (choice != Choice.DIRECTORY_ONCE)
                        throw new StateConflictException("此调用没有待审批目录");
                    return;
                }
                if (rows.getString("grant_id") != null) {
                    String previous = rows.getString("choice");
                    if (choice != (previous == null ? Choice.DIRECTORY_ONCE : Choice.valueOf(previous)))
                        throw new StateConflictException("审批目录范围与原请求不符");
                    return;
                }
                boolean tree = choice == Choice.WORKTREE_TASK || choice == Choice.WORKTREE_ONCE;
                String root = rows.getString(tree ? "worktree" : "requested");
                String id = rows.getString(tree ? "tree_identity" : "identity");
                if (root == null || !matches(root, id)
                        || !matches(rows.getString("requested"), rows.getString("identity")))
                    throw new StateConflictException("审批时目录身份已改变或没有 Git 工作树");
                try (var insert = jdbc.prepareStatement(
                        "INSERT INTO directory_grants(id,task_id,root,identity,task_wide) VALUES(?,?,?,?,?)")) {
                    insert.setString(1, call);
                    insert.setString(2, rows.getString("task_id"));
                    insert.setString(3, root);
                    insert.setString(4, id);
                    insert.setBoolean(5, choice == Choice.WORKTREE_TASK || choice == Choice.DIRECTORY_TASK);
                    insert.executeUpdate();
                }
            }
        }
        try (var query = jdbc
                .prepareStatement("UPDATE external_workspace_calls SET grant_id=?,choice=? WHERE call_id=?")) {
            query.setString(1, call);
            query.setString(2, choice.name());
            query.setString(3, call);
            query.executeUpdate();
        }
    }

    /** 在派发、接管或重试时复核原调用绑定的授权和目录身份。
     * @param run 当前执行的 Run
     * @param call 原调用
     * @return 可挂载的授权与工作目录
     * @throws IOException 授权已撤销、身份变化或调用不匹配
     */
    public Binding binding(String run, String call) throws IOException {
        Binding result = database.read(db -> {
            try (var query = db.jdbc().prepareStatement(
                    """
                            SELECT c.requested,c.identity AS requested_identity,g.id,g.root,g.identity AS root_identity FROM external_workspace_calls c
                            JOIN directory_grants g ON g.id=c.grant_id AND g.task_id=c.task_id
                            WHERE c.call_id=? AND c.run_id=? AND g.revoked_at IS NULL AND (g.task_wide=1 OR g.id=c.call_id)""")) {
                query.setString(1, call);
                query.setString(2, run);
                try (var rows = query.executeQuery()) {
                    if (!rows.next())
                        return null;
                    Grant grant = new Grant(rows.getString("id"), rows.getString("root"),
                            rows.getString("root_identity"));
                    return new Binding(grant, Path.of(rows.getString("requested")),
                            rows.getString("requested_identity"));
                }
            }
        });
        if (result == null || !result.requested().startsWith(Path.of(result.grant().root())) ||
                !matches(result.grant().root(), result.grant().identity())
                || !matches(result.requested().toString(), result.identity()))
            throw new IOException("外部目录授权已失效，请重新申请");
        return result;
    }

    /** 查询可在其他 Session 使用的有效 Task 授权。
     * @param task Task ID
     * @return 从最小范围到最大范围的目录
     */
    public List<Grant> grants(String task) {
        return database.read(db -> grants(db.jdbc(), task));
    }

    /** 在当前事务读取尚未撤销的 Task 授权。
     * @param jdbc 数据库连接
     * @param task Task ID
     * @return 已批准的目录
     * @throws SQLException 查询失败
     */
    private static List<Grant> grants(Connection jdbc, String task) throws SQLException {
        List<Grant> result = new ArrayList<>();
        try (var query = jdbc.prepareStatement(
                "SELECT id,root,identity FROM directory_grants WHERE task_id=? AND task_wide=1 AND revoked_at IS NULL ORDER BY length(root) DESC,id")) {
            query.setString(1, task);
            try (var rows = query.executeQuery()) {
                while (rows.next())
                    result.add(new Grant(rows.getString(1), rows.getString(2), rows.getString(3)));
            }
        }
        return List.copyOf(result);
    }

    /** 提交撤销，并返回所有仍须确认停机的使用登记；重复撤销可重试清理。
     * @param task 所属 Task
     * @param grant 被撤销的授权
     * @return 正在接管或执行的登记
     */
    public List<Registration> revoke(String task, String grant) {
        return database.write(db -> {
            var jdbc = db.jdbc();
            try (var query = jdbc.prepareStatement(
                    "UPDATE directory_grants SET revoked_at=coalesce(revoked_at,?) WHERE id=? AND task_id=? AND task_wide=1")) {
                query.setLong(1, System.currentTimeMillis());
                query.setString(2, grant);
                query.setString(3, task);
                if (query.executeUpdate() != 1)
                    throw new NoSuchElementException("没有该 Task 的目录授权");
            }
            var result = new ArrayList<Registration>();
            try (var query = jdbc.prepareStatement(
                    """
                            SELECT s.id FROM sandbox_registrations s JOIN external_workspace_calls c ON c.call_id=s.external_tool_call_id
                            JOIN executor_environment_uses u ON u.registration_id=s.id
                            WHERE c.grant_id=? AND u.phase NOT IN ('PARKED','RETIRED')""")) {
                query.setString(1, grant);
                try (var rows = query.executeQuery()) {
                    while (rows.next())
                        result.add(db.findSandboxRegistration(jdbc, rows.getString(1)).orElseThrow().registration());
                }
            }
            return List.copyOf(result);
        });
    }
}
