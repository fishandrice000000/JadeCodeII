package com.jadecode.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.tool.DockerSandbox;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验收 SQLite 登记清理在 Docker 删除失败时的报告和继续处理行为。
 */
class RegisteredResourceCleanupTest {

    /** 清理测试使用的基础镜像。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** 临时目录。 */
    @TempDir
    Path folder;

    /** 本用例创建的容器，按需清理。 */
    private final List<String> containers = new ArrayList<>();

    /**
     * 确认基础镜像可用。
     *
     * @throws Exception Docker 检查失败
     */
    @BeforeAll
    static void requireDockerImage() throws Exception {
        Process process = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, process.exitValue(), "缺少镜像 " + IMAGE);
    }

    /**
     * 删除本用例创建的容器。
     */
    @AfterEach
    void cleanup() {
        for (String container : containers) {
            command("docker", "rm", "-f", container);
        }
        containers.clear();
    }

    /**
     * 一条登记归属不符时返回失败信息，同时继续删除后续登记对应的容器。
     *
     * @throws Exception Docker 或 SQLite 操作失败
     */
    @Test
    void reportsDockerRemovalFailureAndContinuesRemainingRegistrations() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bad = "jcii-cleanup-bad-" + suffix;
        String good = "jcii-cleanup-good-" + suffix;
        containers.add(bad);
        containers.add(good);
        // 错误登记引用一个没有 Sandbox 标签的真实容器，DockerSandbox 会在删除前拒绝归属不符。
        runDocker("create", "--name", bad, IMAGE, "sleep", "infinity");
        String goodId = "sandbox-" + suffix;
        String goodExecution = "execution-" + suffix;
        runDocker("create", "--name", good,
                "--label", "jadecodeii.sandbox.id=" + goodId,
                "--label", "jadecodeii.execution.id=" + goodExecution,
                IMAGE, "sleep", "infinity");
        Path database = Files.createDirectories(folder.resolve("state")).resolve("jadecodeii.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE verifier_runs (id TEXT PRIMARY KEY, executor_run_id TEXT NOT NULL)");
            statement.execute("CREATE TABLE sandbox_registrations ("
                    + "id TEXT PRIMARY KEY, executor_run_id TEXT NOT NULL, verifier_run_id TEXT, execution_id TEXT NOT NULL, "
                    + "container_name TEXT NOT NULL UNIQUE, image_identity TEXT NOT NULL, "
                    + "network_tool_call_id TEXT)");
        }
        insert(database, "bad-" + suffix, "run-1", "execution-bad", bad, IMAGE);
        insert(database, goodId, "run-2", goodExecution, good, IMAGE);

        List<String> failures = RegisteredResourceCleanup.clean(database, new DockerSandbox());

        assertEquals(1, failures.size(), failures.toString());
        assertTrue(failures.getFirst().contains(bad), failures.getFirst());
        assertTrue(failures.getFirst().contains("归属"), failures.getFirst());
        assertTrue(dockerExists("container", bad), "归属不符的容器应保留供定位");
        assertFalse(dockerExists("container", good), "失败登记之后的容器仍应被清理");
    }

    /**
     * 写入一条 Sandbox 登记。
     *
     * @param database SQLite 文件
     * @param id Sandbox ID
     * @param runId run ID
     * @param executionId 执行 ID
     * @param container 容器名
     * @param image 镜像
     * @throws Exception 写入失败
     */
    private static void insert(Path database, String id, String runId, String executionId, String container,
            String image) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO sandbox_registrations(id, executor_run_id, execution_id, container_name, image_identity, "
                                + "network_tool_call_id) VALUES(?, ?, ?, ?, ?, NULL)")) {
            insert.setString(1, id);
            insert.setString(2, runId);
            insert.setString(3, executionId);
            insert.setString(4, container);
            insert.setString(5, image);
            insert.executeUpdate();
        }
    }

    /**
     * 检查 Docker 资源是否存在。
     *
     * @param kind 资源类型
     * @param name 名称
     * @return 存在时为 true
     * @throws Exception 命令执行失败
     */
    private static boolean dockerExists(String kind, String name) throws Exception {
        Process process = new ProcessBuilder("docker", kind, "inspect", name)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "docker 检查超时");
        return process.exitValue() == 0;
    }

    /**
     * 执行必须成功的 Docker 命令。
     *
     * @param arguments 命令参数
     * @throws Exception 命令失败
     */
    private static void runDocker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令超时");
        assertEquals(0, process.exitValue(), "docker 命令失败: " + output);
    }

    /**
     * 执行清理命令并忽略资源已不存在。
     *
     * @param arguments 命令参数
     */
    private static void command(String... arguments) {
        try {
            Process process = new ProcessBuilder(arguments).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.waitFor(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 资源已不存在或清理命令不可用时忽略，测试由容器存在性断言结果。
        }
    }
}
