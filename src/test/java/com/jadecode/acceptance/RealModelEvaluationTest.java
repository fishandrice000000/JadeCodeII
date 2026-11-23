package com.jadecode.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.app.ExecutionSettings;
import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.StandardLocalService;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 真实模型代表性任务评估。仅在设置了 OPENCODE_GO_API_KEY 时执行；
 * 记录 Executor/Verifier 回复数、阶段耗时、验收结果和中止原因，写入本地实施记录。
 */
class RealModelEvaluationTest {

    /** 评估使用的项目镜像。 */
    private static final String IMAGE = "jadecodeii-eval-python:dev";

    /** HTTP JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 运行一个有 Python 单元测试的修复交付，并归档评估数据。
     *
     * @throws Exception 服务、模型或持久化操作失败
     */
    @Test
    void evaluatePythonRepairDelivery() throws Exception {
        Assumptions.assumeTrue(System.getenv("OPENCODE_GO_API_KEY") != null
                && !System.getenv("OPENCODE_GO_API_KEY").isBlank(), "未设置 OpenCode Go 凭据");
        ensureImage();
        Path workspace = Files.createDirectories(folder.resolve("workspace")).toRealPath();
        Files.writeString(workspace.resolve("app.py"), """
                def add(left, right):
                    return left - right


                def sub(left, right):
                    return left - right
                """, StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("test_app.py"), """
                import unittest

                from app import add, sub


                class ArithmeticTest(unittest.TestCase):
                    def test_add(self):
                        self.assertEqual(add(2, 3), 5)

                    def test_sub(self):
                        self.assertEqual(sub(5, 2), 3)


                if __name__ == "__main__":
                    unittest.main()
                """, StandardCharsets.UTF_8);
        Settings settings = new Settings(folder.resolve("state"), 0, new DeepSeekModel(Provider.OPENCODE_GO),
                ExecutionSettings.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode created = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"修复 Python 计算器并提交验收\","
                            + "\"constraints\":[\"不修改测试文件\"]}}",
                    201));
            String sessionId = created.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            long started = System.nanoTime();
            JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                    "{\"requestId\":\"evaluation-1\",\"body\":"
                            + JSON.writeValueAsString("项目中的 test_app.py 当前失败。请读取代码，修复 app.py 的"
                                    + "实现，使 `python -m unittest` 通过；不要修改测试文件。完成后调用 "
                                    + "submit_verification 提交验收。")
                            + "}",
                    202));
            String runId = accepted.get("runId").asText();
            Evaluation evaluation = awaitRun(address, settings.databaseFile(), runId, started);
            assertTrue(evaluation.status().equals("COMPLETED"), "评估 run 未完成: " + evaluation.reason());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
                int executorReplies = count(connection,
                        "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                                + "ON v.model_request_id = q.id WHERE q.run_id = ? AND q.verification_id IS NULL",
                        runId);
                int verifierReplies = count(connection,
                        "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                                + "ON v.model_request_id = q.id JOIN verifications x ON q.verification_id = x.id "
                                + "WHERE x.run_id = ?",
                        runId);
                int reports = count(connection,
                        "SELECT COUNT(*) FROM verification_reports r JOIN verifications x "
                                + "ON r.verification_id = x.id WHERE x.run_id = ?",
                        runId);
                boolean passed = count(connection,
                        "SELECT COUNT(*) FROM verification_reports r JOIN verifications x "
                                + "ON r.verification_id = x.id WHERE x.run_id = ? AND r.passed = 1",
                        runId) > 0;
                assertEquals(0, verifyPython(workspace));
                String report = report(runId, sessionId, evaluation, executorReplies, verifierReplies, reports,
                        passed, workspace);
                Path archive = Path.of("docs/specs/implementations/09-real-model-evaluation.md");
                Files.createDirectories(archive.getParent());
                Files.writeString(archive, report, StandardCharsets.UTF_8);
                System.out.println(report);
            }
        } finally {
            cleanRootOwned(folder);
        }
    }

    /**
     * 清理 Sandbox 容器以 root 写入的 Python 缓存，避免 JUnit 临时目录无法删除。
     *
     * @param root 测试临时根目录
     * @throws Exception 清理命令失败
     */
    private static void cleanRootOwned(Path root) throws Exception {
        Process process = new ProcessBuilder("docker", "run", "--rm", "-v",
                root + ":/workspace", "--entrypoint", "/bin/sh", IMAGE,
                "-c", "find /workspace -name __pycache__ -type d -prune -exec rm -rf {} +")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "清理 Python 缓存超时");
    }

    /**
     * 运行需要 Verifier 退回修复的交付，记录验收轮次和修复后的结果。
     *
     * @throws Exception 服务、模型或持久化操作失败
     */
    @Test
    void evaluateRepairAfterVerifierRejection() throws Exception {
        Assumptions.assumeTrue(System.getenv("OPENCODE_GO_API_KEY") != null
                && !System.getenv("OPENCODE_GO_API_KEY").isBlank(), "未设置 OpenCode Go 凭据");
        ensureImage();
        Path workspace = Files.createDirectories(folder.resolve("repair-workspace")).toRealPath();
        Files.writeString(workspace.resolve("app.py"), """
                def add(left, right):
                    return left - right
                """, StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("test_app.py"), """
                import unittest

                from app import add


                class ArithmeticTest(unittest.TestCase):
                    def test_add(self):
                        self.assertEqual(add(2, 3), 5)


                if __name__ == "__main__":
                    unittest.main()
                """, StandardCharsets.UTF_8);
        Settings settings = new Settings(folder.resolve("repair-state"), 0, new DeepSeekModel(Provider.OPENCODE_GO),
                ExecutionSettings.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode created = json(send(address, "POST", "/sessions",
                    "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                            + ",\"newTask\":{\"goal\":\"修复计算器并按验收条件补充说明文件\","
                            + "\"constraints\":[\"不修改测试文件\"]}}",
                    201));
            String sessionId = created.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            long started = System.nanoTime();
            JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                    "{\"requestId\":\"repair-evaluation-1\",\"body\":"
                            + JSON.writeValueAsString("项目中的 test_app.py 当前失败。请读取并修复 app.py 的 add，"
                                    + "使 `python -m unittest` 通过；不要修改测试文件。"
                                    + "本次交付的验收条件还包括：工作区根目录的 NOTES.md 内容必须逐字为 DONE。"
                                    + "请先在不创建 NOTES.md 的情况下调用 submit_verification 提交一次，让独立 Verifier"
                                    + "检查；收到失败报告后，再创建 NOTES.md 并重新提交验收。")
                            + "}",
                    202));
            String runId = accepted.get("runId").asText();
            Evaluation evaluation = awaitRun(address, settings.databaseFile(), runId, started);
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
                int executorReplies = count(connection,
                        "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                                + "ON v.model_request_id = q.id WHERE q.run_id = ? AND q.verification_id IS NULL",
                        runId);
                int verifierReplies = count(connection,
                        "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                                + "ON v.model_request_id = q.id JOIN verifications x ON q.verification_id = x.id "
                                + "WHERE x.run_id = ?",
                        runId);
                int reports = count(connection,
                        "SELECT COUNT(*) FROM verification_reports r JOIN verifications x "
                                + "ON r.verification_id = x.id WHERE x.run_id = ?",
                        runId);
                boolean passed = count(connection,
                        "SELECT COUNT(*) FROM verification_reports r JOIN verifications x "
                                + "ON r.verification_id = x.id WHERE x.run_id = ? AND r.passed = 1",
                        runId) > 0;
                String report = """
                        # 09 真实模型评估：Verifier 退回修复

                        - 运行时间：%s
                        - Provider / 模型：OpenCode Go / deepseek-v4.1-flash
                        - 镜像：%s
                        - Workspace：%s
                        - Session：%s
                        - run：%s
                        - 结果：%s
                        - 中止原因：%s
                        - Executor 完整回复数：%d
                        - Verifier 完整回复数：%d
                        - 验收报告数：%d，通过：%s
                        - 观察总耗时：%s
                        - 观察 Verifier 阶段耗时：%s
                        - NOTES.md 内容：%s

                        任务：修复失败的 Python 测试，并按用户要求先提交一次缺少 NOTES.md 的交付，
                        让 Verifier 退回后补充说明文件。
                        """.formatted(Instant.now(), IMAGE, workspace, sessionId, runId, evaluation.status(),
                        evaluation.reason().isBlank() ? "（无）" : evaluation.reason(), executorReplies,
                        verifierReplies, reports, passed, evaluation.total(), evaluation.verification(),
                        Files.isRegularFile(workspace.resolve("NOTES.md"))
                                ? Files.readString(workspace.resolve("NOTES.md")).strip()
                                : "（未创建）");
                Path archive = Path.of("docs/specs/implementations/09-real-model-repair-evaluation.md");
                Files.createDirectories(archive.getParent());
                Files.writeString(archive, report, StandardCharsets.UTF_8);
                System.out.println(report);
            }
        } finally {
            cleanRootOwned(folder);
        }
    }

    /**
     * 运行 Python 单元测试。
     *
     * @param workspace 工作目录
     * @return 测试进程退出码
     * @throws Exception 启动或等待失败
     */
    private static int verifyPython(Path workspace) throws Exception {
        Process process = new ProcessBuilder("python3", "-m", "unittest", "-v")
                .directory(workspace.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Python 测试超时");
        return process.exitValue();
    }

    /**
     * 轮询 run，记录阶段耗时。
     *
     * @param address 服务地址
     * @param database 数据库文件
     * @param runId run ID
     * @param started 开始时间
     * @return 评估观察结果
     * @throws Exception 请求或等待失败
     */
    private static Evaluation awaitRun(URI address, Path database, String runId, long started) throws Exception {
        Instant startedAt = Instant.now();
        Instant verificationStarted = null;
        Instant verificationEnded = null;
        String seenPhase = "WORK";
        long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            String status = run.get("status").asText();
            String phase = run.get("phase").isNull() ? "" : run.get("phase").asText();
            if ("VERIFICATION".equals(phase) && verificationStarted == null) {
                verificationStarted = Instant.now();
            }
            if (!"VERIFICATION".equals(phase) && verificationStarted != null && verificationEnded == null) {
                verificationEnded = Instant.now();
            }
            seenPhase = phase;
            if (status.equals("COMPLETED") || status.equals("ABORTED")) {
                if (verificationEnded == null && verificationStarted != null) {
                    verificationEnded = Instant.now();
                }
                Duration total = Duration.between(startedAt, Instant.now());
                Duration verification = verificationStarted == null ? Duration.ZERO
                        : Duration.between(verificationStarted, verificationEnded);
                return new Evaluation(status, run.get("reason").isNull() ? "" : run.get("reason").asText(),
                        total, verification, seenPhase);
            }
            Thread.sleep(250);
        }
        throw new AssertionError("等待真实模型 run 超时: " + runId);
    }

    /**
     * 生成评估归档。
     *
     * @param runId run ID
     * @param sessionId Session ID
     * @param evaluation 观察结果
     * @param executorReplies Executor 回复数
     * @param verifierReplies Verifier 回复数
     * @param reports 报告数
     * @param passed 是否存在通过报告
     * @param workspace Workspace
     * @return Markdown 报告
     */
    private static String report(String runId, String sessionId, Evaluation evaluation, int executorReplies,
            int verifierReplies, int reports, boolean passed, Path workspace) {
        return """
                # 09 真实模型评估

                - 运行时间：%s
                - Provider / 模型：OpenCode Go / deepseek-v4.1-flash
                - 镜像：%s
                - Workspace：%s
                - Session：%s
                - run：%s
                - 结果：%s
                - 中止原因：%s
                - Executor 完整回复数：%d
                - Verifier 完整回复数：%d
                - 验收报告数：%d，通过：%s
                - 观察总耗时：%s
                - 观察 Verifier 阶段耗时：%s

                任务：修复 Python 计算器的 add 实现，使 unittest 通过并提交验收。
                """.formatted(Instant.now(), IMAGE, workspace, sessionId, runId, evaluation.status(),
                evaluation.reason().isBlank() ? "（无）" : evaluation.reason(), executorReplies, verifierReplies,
                reports, passed, evaluation.total(), evaluation.verification());
    }

    /**
     * 查询计数。
     *
     * @param connection 数据库连接
     * @param sql SQL
     * @param parameter 参数
     * @return 计数
     * @throws Exception 查询失败
     */
    private static int count(Connection connection, String sql, String parameter) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 确保评估镜像存在。
     *
     * @throws Exception 构建失败
     */
    private static void ensureImage() throws Exception {
        Process inspect = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(inspect.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        if (inspect.exitValue() != 0) {
            Process build = new ProcessBuilder("bash", "scripts/build-eval-image.sh")
                    .redirectErrorStream(true).start();
            assertTrue(build.waitFor(300, TimeUnit.SECONDS), "构建评估镜像超时");
            assertEquals(0, build.exitValue(), "构建评估镜像失败");
        }
    }

    /**
     * 发送 HTTP 请求。
     *
     * @param address 服务地址
     * @param method 方法
     * @param path 路径
     * @param body 正文
     * @param status 期望状态码
     * @return 响应
     * @throws Exception 请求失败
     */
    private static HttpResponse<String> send(URI address, String method, String path, String body, int status)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(address.resolve(path))
                .timeout(Duration.ofSeconds(60));
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response;
    }

    /**
     * 解析 JSON。
     *
     * @param response 响应
     * @return JSON
     * @throws Exception 解析失败
     */
    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    /**
     * 保存一次评估观察。
     *
     * @param status 终态
     * @param reason 原因
     * @param total 总耗时
     * @param verification Verifier 阶段耗时
     * @param phase 最后阶段
     */
    private record Evaluation(String status, String reason, Duration total, Duration verification, String phase) {
    }
}
