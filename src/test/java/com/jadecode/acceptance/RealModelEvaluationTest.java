package com.jadecode.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 真实模型代表性任务评估。仅在设置了 OPENCODE_GO_API_KEY 时执行；
 * 每个验收按 verificationId 记录回复数、报告结果和轮询观察耗时，并单列 Executor 工作阶段。
 */
class RealModelEvaluationTest {

    /** 评估使用的项目镜像。 */
    private static final String IMAGE = "jadecodeii-eval-python:dev";

    /** HTTP JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** HTTP 客户端。 */
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 阶段观察的轮询间隔。 */
    private static final Duration OBSERVATION_INTERVAL = Duration.ofMillis(250);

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
        Assumptions.assumeTrue(hasCredential(), "未设置 OpenCode Go 凭据");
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
        Settings settings = settings("state", workspace);
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode session = createSession(address, workspace, "修复 Python 计算器并提交验收");
            String sessionId = session.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            long started = System.nanoTime();
            String runId = submit(address, sessionId, "evaluation-1",
                    "项目中的 test_app.py 当前失败。请读取代码，修复 app.py 的实现，使 `python -m unittest` 通过；"
                            + "不要修改测试文件。完成后调用 submit_verification 提交验收。");
            Evaluation evaluation = awaitRun(address, settings.databaseFile(), runId, started);
            assertTrue(evaluation.status().equals("COMPLETED"), "评估 run 未完成: " + evaluation.reason());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
                List<Boolean> reports = reports(connection, runId);
                assertFalse(reports.isEmpty());
                assertTrue(reports.getLast(), "直接交付应有通过报告");
                assertEquals(0, verifyPython(workspace));
                EvaluationDetails details = details(connection, runId, evaluation);
                String report = textReport(runId, sessionId, evaluation, details, workspace, "直接交付");
                writeArchive("docs/specs/implementations/09-real-model-evaluation.md", report);
            }
        } finally {
            cleanRootOwned(folder);
        }
    }

    /**
     * 运行需要 Verifier 退回修复的交付，记录验收轮次和修复后的结果。
     *
     * @throws Exception 服务、模型或持久化操作失败
     */
    @Test
    void evaluateRepairAfterVerifierRejection() throws Exception {
        Assumptions.assumeTrue(hasCredential(), "未设置 OpenCode Go 凭据");
        ensureImage();
        Path workspace = Files.createDirectories(folder.resolve("repair-workspace")).toRealPath();
        Files.writeString(workspace.resolve("app.py"), """
                def add(left, right):
                    return left - right
                """, StandardCharsets.UTF_8);
        Path testFile = workspace.resolve("test_app.py");
        Files.writeString(testFile, """
                import unittest

                from app import add


                class ArithmeticTest(unittest.TestCase):
                    def test_add(self):
                        self.assertEqual(add(2, 3), 5)


                if __name__ == "__main__":
                    unittest.main()
                """, StandardCharsets.UTF_8);
        byte[] originalTest = Files.readAllBytes(testFile);
        Settings settings = settings("repair-state", workspace);
        try (StandardLocalService service = new StandardLocalService()) {
            URI address = service.start(settings);
            JsonNode session = createSession(address, workspace, "修复计算器并按验收条件补充说明文件");
            String sessionId = session.get("sessionId").asText();
            send(address, "PUT", "/sessions/" + sessionId + "/mode", "{\"mode\":\"YOLO\"}", 200);
            long started = System.nanoTime();
            String runId = submit(address, sessionId, "repair-evaluation-1",
                    "项目中的 test_app.py 当前失败。请读取并修复 app.py 的 add，使 `python -m unittest` 通过；"
                            + "不要修改测试文件。本次交付的验收条件还包括：工作区根目录的 NOTES.md 内容必须逐字为 DONE。"
                            + "请先在不创建 NOTES.md 的情况下调用 submit_verification 提交一次，让独立 Verifier 检查；"
                            + "收到失败报告后，再创建 NOTES.md 并重新提交验收。");
            Evaluation evaluation = awaitRun(address, settings.databaseFile(), runId, started);
            assertTrue(evaluation.status().equals("COMPLETED"), "评估 run 未完成: " + evaluation.reason());
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + settings.databaseFile())) {
                List<Boolean> reports = reports(connection, runId);
                assertEquals(2, reports.size(), "应观察到一次退回和一次通过");
                assertFalse(reports.get(0), "第一份报告应失败");
                assertTrue(reports.get(1), "第二份报告应通过");
                assertEquals(0, verifyPython(workspace));
                assertTrue(Files.readString(workspace.resolve("NOTES.md")).strip().equals("DONE"));
                assertTrue(java.util.Arrays.equals(originalTest, Files.readAllBytes(testFile)),
                        "测试文件字节内容不应改变");
                EvaluationDetails details = details(connection, runId, evaluation);
                String report = textReport(runId, sessionId, evaluation, details, workspace, "退回修复");
                writeArchive("docs/specs/implementations/09-real-model-repair-evaluation.md", report);
            }
        } finally {
            cleanRootOwned(folder);
        }
    }

    /**
     * 检查评估凭据。
     *
     * @return 已设置 OpenCode Go 凭据时为 true
     */
    private static boolean hasCredential() {
        return System.getenv("OPENCODE_GO_API_KEY") != null
                && !System.getenv("OPENCODE_GO_API_KEY").isBlank();
    }

    /**
     * 构造评估设置。
     *
     * @param stateName 状态目录名
     * @param workspace Workspace
     * @return 服务设置
     */
    private Settings settings(String stateName, Path workspace) {
        return new Settings(folder.resolve(stateName), 0, new DeepSeekModel(Provider.OPENCODE_GO),
                ExecutionSettings.defaults(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
    }

    /**
     * 创建新 Task 的 Session。
     *
     * @param address 服务地址
     * @param workspace Workspace
     * @param goal Task 目标
     * @return Session JSON
     * @throws Exception 请求失败
     */
    private static JsonNode createSession(URI address, Path workspace, String goal) throws Exception {
        return json(send(address, "POST", "/sessions",
                "{\"workspace\":" + JSON.writeValueAsString(workspace.toString())
                        + ",\"newTask\":{\"goal\":" + JSON.writeValueAsString(goal)
                        + ",\"constraints\":[\"不修改测试文件\"]}}",
                201));
    }

    /**
     * 提交评估消息。
     *
     * @param address 服务地址
     * @param sessionId Session ID
     * @param requestId 请求 ID
     * @param body 正文
     * @return run ID
     * @throws Exception 请求失败
     */
    private static String submit(URI address, String sessionId, String requestId, String body) throws Exception {
        JsonNode accepted = json(send(address, "POST", "/sessions/" + sessionId + "/messages",
                "{\"requestId\":" + JSON.writeValueAsString(requestId) + ",\"body\":"
                        + JSON.writeValueAsString(body) + "}",
                202));
        return accepted.get("runId").asText();
    }

    /**
     * 轮询 run，记录工作与各次验收阶段的实际耗时。
     *
     * <p>耗时由单调时钟和 250ms 轮询得到，报告中的观察值包含轮询误差。</p>
     *
     * @param address 服务地址
     * @param database 数据库文件
     * @param runId run ID
     * @param started 提交前的单调时钟起点
     * @return 评估观察结果
     * @throws Exception 请求、数据库或等待失败
     */
    private static Evaluation awaitRun(URI address, Path database, String runId, long started) throws Exception {
        long workNanos = 0;
        long verifierNanos = 0;
        long phaseStarted = started;
        String phase = "START";
        String verificationId = null;
        Map<String, Long> verificationDurations = new LinkedHashMap<>();
        long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode run = json(send(address, "GET", "/runs/" + runId, null, 200));
            String status = run.get("status").asText();
            String current = run.get("phase").isNull() ? "" : run.get("phase").asText();
            long now = System.nanoTime();
            if (!current.equals(phase)) {
                long elapsed = now - phaseStarted;
                if ("WORK".equals(phase)) {
                    workNanos += elapsed;
                } else if ("VERIFICATION".equals(phase) && verificationId != null) {
                    verifierNanos += elapsed;
                    verificationDurations.put(verificationId, elapsed);
                }
                if ("VERIFICATION".equals(current)) {
                    verificationId = scalarString(database,
                            "SELECT id FROM verifications WHERE run_id = ? ORDER BY created_order DESC LIMIT 1", runId);
                }
                phase = current;
                phaseStarted = now;
            }
            if (status.equals("COMPLETED") || status.equals("ABORTED")) {
                long elapsed = System.nanoTime() - phaseStarted;
                if ("WORK".equals(phase)) {
                    workNanos += elapsed;
                } else if ("VERIFICATION".equals(phase) && verificationId != null) {
                    verifierNanos += elapsed;
                    verificationDurations.put(verificationId, elapsed);
                }
                long total = System.nanoTime() - started;
                List<VerificationObservation> observations = new ArrayList<>();
                for (Map.Entry<String, Long> entry : verificationDurations.entrySet()) {
                    observations.add(new VerificationObservation(entry.getKey(), Duration.ofNanos(entry.getValue())));
                }
                return new Evaluation(status, run.get("reason").isNull() ? "" : run.get("reason").asText(),
                        Duration.ofNanos(total), Duration.ofNanos(workNanos), Duration.ofNanos(verifierNanos),
                        List.copyOf(observations));
            }
            Thread.sleep(OBSERVATION_INTERVAL.toMillis());
        }
        throw new AssertionError("等待真实模型 run 超时: " + runId);
    }

    /**
     * 汇总数据库观察值和运行额度。
     *
     * @param connection 数据库连接
     * @param runId run ID
     * @param evaluation 轮询观察
     * @return 评估细节
     * @throws Exception 查询失败
     */
    private static EvaluationDetails details(Connection connection, String runId, Evaluation evaluation)
            throws Exception {
        int executorReplies = count(connection,
                "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                        + "ON v.model_request_id = q.id WHERE q.run_id = ? AND q.verification_id IS NULL",
                runId);
        int executorQuota = integer(connection, "SELECT reply_limit FROM runs WHERE id = ?", runId);
        List<VerificationDetail> verifications = new ArrayList<>();
        for (VerificationObservation observation : evaluation.observations()) {
            int replies = count(connection,
                    "SELECT COUNT(*) FROM model_responses v JOIN model_requests q "
                            + "ON v.model_request_id = q.id WHERE q.verification_id = ?",
                    observation.id());
            Optional<Boolean> passed = optionalBoolean(connection,
                    "SELECT passed FROM verification_reports WHERE verification_id = ?", observation.id());
            int quota = integer(connection, "SELECT reply_limit FROM verifications WHERE id = ?", observation.id());
            verifications.add(new VerificationDetail(observation.id(), replies, quota, passed,
                    observation.duration()));
        }
        return new EvaluationDetails(executorReplies, executorQuota, List.copyOf(verifications));
    }

    /**
     * 生成直接交付或退回修复的 Markdown 报告。
     *
     * @param runId run ID
     * @param sessionId Session ID
     * @param evaluation 观察结果
     * @param details 数据库细节
     * @param workspace Workspace
     * @param kind 场景类型
     * @return Markdown 文本
     * @throws Exception 镜像或提交查询失败
     */
    private static String textReport(String runId, String sessionId, Evaluation evaluation,
            EvaluationDetails details, Path workspace, String kind) throws Exception {
        StringBuilder report = new StringBuilder();
        report.append("# 09 真实模型评估：").append(kind).append("\n\n")
                .append("- 运行时间：").append(java.time.Instant.now()).append('\n')
                .append("- Commit：").append(gitHead()).append('\n')
                .append("- Provider / 模型：OpenCode Go / deepseek-v4.1-flash\n")
                .append("- 实际镜像 ID：").append(imageId()).append('\n')
                .append("- Workspace：").append(workspace).append('\n')
                .append("- Session：").append(sessionId).append('\n')
                .append("- run：").append(runId).append('\n')
                .append("- 结果：").append(evaluation.status()).append('\n')
                .append("- 中止原因：")
                .append(evaluation.reason().isBlank() ? "（无）" : evaluation.reason()).append('\n')
                .append("- Executor 完整回复数：").append(details.executorReplies())
                .append(" / 额度 ").append(details.executorQuota()).append('\n')
                .append("- Executor 工作阶段观察耗时：").append(evaluation.executorWork()).append('\n')
                .append("- Verifier 阶段观察总耗时：").append(evaluation.verifierTotal()).append('\n')
                .append("- 观察总耗时：").append(evaluation.total()).append('\n')
                .append("- 观察口径：System.nanoTime 单调时钟，").append(OBSERVATION_INTERVAL.toMillis())
                .append("ms 轮询 run 阶段，含轮询误差\n");
        for (VerificationDetail verification : details.verifications()) {
            report.append("- 验收 ").append(verification.id()).append("：回复 ")
                    .append(verification.replies()).append(" / 额度 ").append(verification.quota())
                    .append("，报告=").append(verification.passed().map(Object::toString).orElse("无"))
                    .append("，观察耗时 ").append(verification.duration()).append('\n');
        }
        report.append('\n').append(kind).append("任务见对应 fixture 和提示词；额度换算待更多样本后再调整。\n");
        return report.toString();
    }

    /**
     * 写入本地归档并打印。
     *
     * @param file 归档路径
     * @param report 报告文本
     * @throws Exception 写入失败
     */
    private static void writeArchive(String file, String report) throws Exception {
        Path archive = Path.of(file);
        Files.createDirectories(archive.getParent());
        Files.writeString(archive, report, StandardCharsets.UTF_8);
        System.out.println(report);
    }

    /**
     * 读取 run 的验收报告结果。
     *
     * @param connection 数据库连接
     * @param runId run ID
     * @return 按提交顺序排列的是否通过
     * @throws Exception 查询失败
     */
    private static List<Boolean> reports(Connection connection, String runId) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT r.passed FROM verification_reports r JOIN verifications x "
                        + "ON r.verification_id = x.id WHERE x.run_id = ? ORDER BY r.evidence_sequence")) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                List<Boolean> reports = new ArrayList<>();
                while (rows.next()) {
                    reports.add(rows.getInt(1) != 0);
                }
                return List.copyOf(reports);
            }
        }
    }

    /**
     * 查询整数标量。
     *
     * @param connection 数据库连接
     * @param sql SQL
     * @param parameter 参数
     * @return 整数
     * @throws Exception 查询失败
     */
    private static int integer(Connection connection, String sql, String parameter) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    /**
     * 查询可选布尔标量。
     *
     * @param connection 数据库连接
     * @param sql SQL
     * @param parameter 参数
     * @return 布尔值
     * @throws Exception 查询失败
     */
    private static Optional<Boolean> optionalBoolean(Connection connection, String sql, String parameter)
            throws Exception {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(rows.getInt(1) != 0) : Optional.empty();
            }
        }
    }

    /**
     * 查询字符串标量。
     *
     * @param database SQLite 文件
     * @param sql SQL
     * @param parameter 参数
     * @return 字符串
     * @throws Exception 查询失败
     */
    private static String scalarString(Path database, String sql, String parameter) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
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
        return integer(connection, sql, parameter);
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
     * 读取实际镜像 ID。
     *
     * @return 镜像 ID
     * @throws Exception 查询失败
     */
    private static String imageId() throws Exception {
        Process process = new ProcessBuilder("docker", "image", "inspect", "--format", "{{.Id}}", IMAGE).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "镜像查询超时");
        assertEquals(0, process.exitValue(), "镜像查询失败");
        return output;
    }

    /**
     * 读取当前提交短 hash。
     *
     * @return 提交 hash
     * @throws Exception 查询失败
     */
    private static String gitHead() throws Exception {
        Process process = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "git 查询超时");
        return process.exitValue() == 0 ? output : "unknown";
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
     * 保存一次 run 的阶段观察。
     *
     * @param status 终态
     * @param reason 原因
     * @param total 总耗时
     * @param executorWork Executor 工作阶段累计观察耗时
     * @param verifierTotal Verifier 阶段累计观察耗时
     * @param observations 各次验收观察
     */
    private record Evaluation(String status, String reason, Duration total, Duration executorWork,
            Duration verifierTotal, List<VerificationObservation> observations) {

        /**
         * 固定验收观察列表。
         *
         * @param status 终态
         * @param reason 原因
         * @param total 总耗时
         * @param executorWork Executor 工作阶段累计观察耗时
         * @param verifierTotal Verifier 阶段累计观察耗时
         * @param observations 各次验收观察
         */
        private Evaluation {
            observations = List.copyOf(observations);
        }
    }

    /**
     * 保存一次验收的阶段观察。
     *
     * @param id 验收 ID
     * @param duration 观察耗时
     */
    private record VerificationObservation(String id, Duration duration) {
    }

    /**
     * 保存数据库汇总的评估细节。
     *
     * @param executorReplies Executor 回复数
     * @param executorQuota run 的 Executor 额度
     * @param verifications 各次验收细节
     */
    private record EvaluationDetails(int executorReplies, int executorQuota,
            List<VerificationDetail> verifications) {
    }

    /**
     * 保存一次验收的回复数、额度和报告结果。
     *
     * @param id 验收 ID
     * @param replies Verifier 回复数
     * @param quota 该次验收额度
     * @param passed 报告结果
     * @param duration 观察耗时
     */
    private record VerificationDetail(String id, int replies, int quota, Optional<Boolean> passed,
            Duration duration) {
    }
}
