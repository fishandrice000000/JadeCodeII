package com.jadecode.acceptance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 按验收数据库登记的容器名清理本次服务创建的容器、代理和临时网络。
 * 供浏览器验收运行器在服务退出后执行，避免失败用例遗留 Docker 资源。
 */
public final class RegisteredResourceCleanup {

    /** 隐藏构造器，入口只通过静态 main 使用。 */
    private RegisteredResourceCleanup() {
    }

    /**
     * 读取 SQLite 登记并清理对应 Docker 资源。
     *
     * @param args 第一个参数为 SQLite 数据库路径
     * @throws Exception 数据库无法读取
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("用法: RegisteredResourceCleanup <database>");
        }
        Path database = Path.of(args[0]).toAbsolutePath().normalize();
        if (!Files.isRegularFile(database)) {
            return;
        }
        List<String> containers = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(
                        "SELECT container_name FROM sandbox_instances")) {
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    containers.add(rows.getString(1));
                }
            }
        }
        for (String container : containers) {
            command("docker", "rm", "-f", container);
            command("docker", "rm", "-f", container + "-proxy");
            command("docker", "network", "rm", container + "-net");
            command("docker", "network", "rm", container + "-egress");
        }
    }

    /**
     * 执行清理命令并忽略单个资源已不存在的情况。
     *
     * @param command 命令及参数
     */
    private static void command(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.waitFor(30, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            if (ignored instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
