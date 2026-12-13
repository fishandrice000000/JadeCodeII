package com.jadecode.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.app.LocalService.ScriptedModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 用真实 SQLite、目录锁和回环 HTTP 检查启动失败及关闭后的资源归还。 */
class LocalServiceLifecycleTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * HTTP 端口绑定失败后立即释放数据库和目录锁，活动服务拒绝并行实例，关闭后允许再次启动。
     *
     * @throws Exception 套接字、临时文件或服务操作失败
     */
    @Test
    void failedListenAndNormalCloseReleaseStateDirectory() throws Exception {
        Path script = Files.writeString(folder.resolve("script.json"), """
                {"requests":{"mr-run-1-t1":[{"reply":{"content":[{"type":"text","text":"完成。"}]}}]}}
                """);
        DockerSandbox sandbox = new DockerSandbox(imageLookupStub().toString());
        try (ServerSocket blocker = new ServerSocket();
                StandardLocalService failed = new StandardLocalService();
                StandardLocalService running = new StandardLocalService();
                StandardLocalService competing = new StandardLocalService()) {
            blocker.bind(new InetSocketAddress("127.0.0.1", 0));
            assertThrows(BindException.class, () -> failed.start(settings(script, blocker.getLocalPort()),
                    UnaryOperator.identity(), (request, input) -> input, sandbox));

            Settings ephemeral = settings(script, 0);
            URI address = running.start(ephemeral, UnaryOperator.identity(), (request, input) -> input, sandbox);
            assertWorkbenchResponds(address);
            IOException occupied = assertThrows(IOException.class, () -> competing.start(ephemeral,
                    UnaryOperator.identity(), (request, input) -> input, sandbox));
            assertTrue(occupied.getMessage().contains("状态目录已有活跃的 Harness"));

            running.close();
            URI reopened = competing.start(ephemeral, UnaryOperator.identity(), (request, input) -> input, sandbox);
            assertWorkbenchResponds(reopened);
        }
    }

    /**
     * 创建共享状态目录的固定回复服务设置。
     *
     * @param script 固定模型脚本文件
     * @param port 指定服务端口，零表示由系统选择
     * @return 该测试使用的服务设置
     */
    private Settings settings(Path script, int port) {
        return new Settings(folder.resolve("state"), port, new ScriptedModel(script), ExecutionSettings.defaults(),
                TaskMaintenanceConfig.defaults(), "test-image", Map.of());
    }

    /**
     * 写出只回应镜像 ID 查询的 Docker 命令替身。这组测试没有 Run 或容器需要恢复。
     *
     * @return 具有执行权限的本地脚本
     * @throws IOException 无法写入脚本或设置权限
     */
    private Path imageLookupStub() throws IOException {
        Path executable = Files.writeString(folder.resolve("image-lookup"), """
                #!/bin/sh
                if [ "$1 $2" = "image inspect" ]; then
                    printf 'sha256:%064d\\n' 1
                    exit 0
                fi
                exit 1
                """);
        return Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
    }

    /**
     * 访问实际监听的回环地址，确认工作台能够接收请求。
     *
     * @param address 正式服务返回的监听地址
     * @throws Exception HTTP 访问失败
     */
    private static void assertWorkbenchResponds(URI address) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(3)).GET().build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }
}
