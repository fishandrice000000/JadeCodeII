package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelScript;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/** 通过正式服务回放单次验收，按试次配置决定何时展示 Executor 的交付说明。 */
public final class VerifierReplayMain {

    /** 独立初判时说明本轮回复的用途，正文由试次提供冻结原文。 */
    private static final String PLAN_INSTRUCTIONS = """
            当前只形成独立初判，稍后收到候选交付说明和验收工具。请只用简短正文写出你准备检查的可观察行为。
            """;

    /** 入口只供命令行调用。 */
    private VerifierReplayMain() {
    }

    /**
     * 启动试次服务。交付判定和 Executor 使用本地脚本，正式模式仅允许验收相关请求访问真实模型。
     *
     * @param args 服务配置、固定回复脚本、验收输入和模式
     * @throws Exception 配置或脚本无效、服务启动失败或等待中断
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !List.of("offline", "real").contains(args[3])) {
            throw new IllegalArgumentException("用法: VerifierReplayMain <service> <script> <input> <offline|real>");
        }
        var settings = LocalServiceConfig.load(Path.of(args[0]));
        if (!(settings.modelSource() instanceof LocalService.DeepSeekModel)) {
            throw new IllegalArgumentException("回放需要历史模型路由，离线模式在适配器边界替换发送");
        }
        var script = ScriptedModelScript.load(Path.of(args[1]));
        var input = JsonMapper.builder().build().readTree(Path.of(args[2]).toFile());
        var mode = input.required("mode").asText();
        if (!List.of("current", "independent").contains(mode)) {
            throw new IllegalArgumentException("未知验收模式");
        }
        boolean independent = mode.equals("independent");
        boolean real = args[3].equals("real");
        var batchId = input.required("batchId").asText();
        var trialId = input.required("trialId").asText();
        var planMessage = new Message(Message.Role.USER,
                List.of(new TextBlock(PLAN_INSTRUCTIONS + "\n冻结的用户要求：\n"
                        + input.required("requirement").asText())),
                Optional.of(SessionMessage.Source.HARNESS));
        var service = new StandardLocalService();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                failure.printStackTrace(System.err);
            }
        }, "verifier-replay-shutdown"));
        var sandbox = new DockerSandbox("docker", Optional.of(settings.verificationCopies()),
                Map.of("PYTHONPYCACHEPREFIX", "/tmp/jadecodeii-pycache"));
        var address = service.start(settings, upstream -> route(script, upstream, real, independent),
                (request, assembled) -> independent && request.verification().isPresent()
                        ? independentInput(assembled, planMessage)
                        : assembled,
                sandbox);
        recordExecution(settings.databaseFile(), batchId, trialId, args[3]);
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 在发布就绪地址前，将本进程实际使用的模型来源和批次身份写入试次 Trace。
     *
     * @param database 服务已打开的试次 SQLite 路径
     * @param batchId 本批次随机生成的身份
     * @param trialId 本场试次身份
     * @param modelSource 本进程用于选择模型发送路径的来源
     * @throws SQLException 无法写入并提交启动记录
     */
    private static void recordExecution(Path database, String batchId, String trialId, String modelSource)
            throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            connection.setAutoCommit(false);
            try (var schema = connection.createStatement()) {
                schema.execute("""
                        CREATE TABLE benchmark_verifier_replay (
                            batch_id TEXT NOT NULL, trial_id TEXT NOT NULL, model_source TEXT NOT NULL,
                            copy_mount TEXT NOT NULL
                        )
                        """);
            }
            try (var insert = connection
                    .prepareStatement("INSERT INTO benchmark_verifier_replay VALUES (?, ?, ?, ?)")) {
                insert.setString(1, batchId);
                insert.setString(2, trialId);
                insert.setString(3, modelSource);
                insert.setString(4, "read-only");
                insert.executeUpdate();
            }
            connection.commit();
        }
    }

    /**
     * 在发送前选择固定脚本或供应商，并要求独立初判返回可保留的正文。
     *
     * @param script 脚本适配器
     * @param upstream 服务原有的供应商适配器
     * @param real 是否打开供应商发送
     * @param independent 是否先取得独立初判
     * @return 用于本试次发送的适配器
     */
    private static ModelAdapter route(ModelAdapter script, ModelAdapter upstream, boolean real,
            boolean independent) {
        return new ModelAdapter() {
            /**
             * 选择本次请求的发送路径，并在独立初判中核对可保存的正文。
             *
             * @param request Runtime 已固定的模型请求
             * @return 使用实际试次模式发送的调用
             */
            @Override
            public PreparedCall prepare(ModelRequest request) {
                var call = (real && request.verificationId().isPresent() ? upstream : script).prepare(request);
                if (!independent || !request.id().startsWith("vr-") || request.turnNumber() != 1) {
                    return call;
                }
                return (attempt, updates) -> {
                    var result = call.send(attempt, updates);
                    if (result instanceof Success success && (success.truncated()
                            || success.reply().content().stream().anyMatch(ToolCallBlock.class::isInstance)
                            || success.reply().content().stream().noneMatch(
                                    block -> block instanceof TextBlock text && !text.text().isBlank()))) {
                        return new Failure(FailureKind.INVALID_RESPONSE, false,
                                "独立初判缺少完整正文或包含工具调用", Optional.empty());
                    }
                    return result;
                };
            }

            /**
             * 按本场配置发送一次请求并返回经过检查的模型结果。
             *
             * @param request Runtime 已固定的模型请求
             * @param attemptNumber 本次发送的尝试序号
             * @param onUpdate 接收流式片段的回调
             * @return 供应商或固定脚本返回的结果
             * @throws InterruptedException 等待回复期间执行线程被中断
             */
            @Override
            public AttemptResult complete(ModelRequest request, int attemptNumber,
                    Consumer<StreamUpdate> onUpdate) throws InterruptedException {
                return prepare(request).send(attemptNumber, onUpdate);
            }
        };
    }

    /**
     * 首次验收只开放文字初判，之后在完整验收说明前重放初判交换。
     *
     * @param input 按正式流程展开的验收任务和本次验收历史
     * @param planMessage 只含冻结用户要求的初判消息
     * @return 将用于窗口检查、持久化与发送的输入
     */
    private static ModelInput independentInput(ModelInput input, Message planMessage) {
        if (input.messages().size() == 1) {
            return new ModelInput(input.options(), input.systemInstructions() + "\n\n" + PLAN_INSTRUCTIONS,
                    List.of(planMessage), List.of());
        }
        Message firstReply = input.messages().get(1);
        if (firstReply.role() != Message.Role.ASSISTANT) {
            // 已发布摘要覆盖了初判所在的 Turn，由正式组装器提供压缩后的历史。
            return input;
        }
        List<Message> messages = new ArrayList<>();
        messages.add(planMessage);
        messages.add(firstReply);
        messages.add(input.messages().getFirst());
        messages.addAll(input.messages().subList(2, input.messages().size()));
        return new ModelInput(input.options(), input.systemInstructions(), messages, input.tools());
    }
}
