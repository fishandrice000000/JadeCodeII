package com.jadecode.acceptance;

import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 按验收数据库登记的 Sandbox 身份清理本次服务创建的容器、代理和临时网络。
 * 供浏览器验收运行器在服务退出后执行，清理失败会保留数据库和日志供定位，
 * 不能把 Docker 删除失败静默当作清理成功。
 */
public final class RegisteredResourceCleanup {

    /** 隐藏构造器，入口只通过静态 main 使用。 */
    private RegisteredResourceCleanup() {
    }

    /**
     * 读取 SQLite 登记并清理对应 Docker 资源。数据库不存在、无法读取或任一登记清理失败时返回非零状态。
     *
     * @param args 第一个参数为 SQLite 数据库路径
     */
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("用法: RegisteredResourceCleanup <database>");
            System.exit(2);
        }
        Path database = Path.of(args[0]).toAbsolutePath().normalize();
        List<String> failures;
        try {
            failures = clean(database, new DockerSandbox());
        } catch (Exception failure) {
            System.err.println("资源清理无法执行: " + failure.getMessage());
            System.exit(2);
            return;
        }
        if (!failures.isEmpty()) {
            for (String failure : failures) {
                System.err.println("资源清理失败: " + failure);
            }
            System.exit(1);
            return;
        }
        System.out.println("已按 SQLite 登记清理全部 Sandbox 资源: " + database);
    }

    /**
     * 在临时状态目录删除前清理其中登记的物理容器和单次网络。
     * @param database 该次测试的数据库文件
     * @throws IOException 登记读取失败或有资源未能确认删除
     */
    public static void cleanIfPresent(Path database) throws IOException {
        if (!Files.isRegularFile(database)) {
            return;
        }
        List<String> failures;
        try {
            failures = clean(database, new DockerSandbox());
        } catch (Exception failure) {
            throw new IOException("无法清理测试环境 " + database, failure);
        }
        if (!failures.isEmpty()) {
            throw new IOException(String.join("\n", failures));
        }
    }

    /**
     * 按 SQLite 中保存的 Sandbox 登记逐条调用 {@link DockerSandbox#remove(Registration)}。
     * 单条失败时记录容器名和原因并继续处理其余登记，返回全部失败信息。
     *
     * @param database 已保存 Sandbox 登记的 SQLite 文件
     * @param sandbox 清理使用的 Sandbox 实现
     * @return 按登记顺序收集的失败信息；全部成功时为空列表
     * @throws IOException 数据库不存在或无法读取登记
     * @throws Exception 数据库查询或清理过程发生未分类异常
     */
    static List<String> clean(Path database, Sandbox sandbox) throws Exception {
        if (!Files.isRegularFile(database)) {
            throw new IOException("数据库不存在: " + database);
        }
        List<Registration> registrations = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT s.id, COALESCE(s.executor_run_id, v.executor_run_id) AS run_id, s.execution_id, "
                                + "s.container_name, s.image_identity, s.network_tool_call_id "
                                + "FROM sandbox_registrations s LEFT JOIN verifier_runs v ON s.verifier_run_id = v.id "
                                + "ORDER BY s.rowid");
                ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                registrations.add(new Registration(rows.getString("id"), rows.getString("run_id"),
                        rows.getString("execution_id"), rows.getString("container_name"),
                        rows.getString("image_identity"),
                        Optional.ofNullable(rows.getString("network_tool_call_id"))));
            }
        }
        List<String> failures = new ArrayList<>();
        for (Registration registration : registrations) {
            try {
                sandbox.remove(registration);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failures.add(registration.containerName() + ": 清理等待被中断");
            } catch (Exception failure) {
                String detail = failure.getMessage() == null ? failure.getClass().getSimpleName()
                        : failure.getMessage();
                failures.add(registration.containerName() + ": " + detail);
            }
        }
        return List.copyOf(failures);
    }
}
