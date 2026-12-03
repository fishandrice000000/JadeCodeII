package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ScriptedModelScript;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ReplayInputEvidence;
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
import java.util.concurrent.atomic.AtomicReference;

/** 在正式服务中执行固定补丁验收，配对组在同一用户目标后加入归档的交付说明。 */
public final class VerifierReplayMain {

    /** 入口只供命令行调用。 */
    private VerifierReplayMain() {
    }

    /**
     * 启动固定回复或正式模型试次，并在 Verifier 的每次发送处保存输入摘要。
     *
     * @param args 服务配置、固定回复脚本、试次输入和模型来源
     * @throws Exception 配置或脚本无效、服务启动失败或等待中断
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !List.of("offline", "real").contains(args[3])) {
            throw new IllegalArgumentException("用法: VerifierReplayMain <service> <script> <input> <offline|real>");
        }
        var settings = LocalServiceConfig.load(Path.of(args[0]));
        if (!(settings.modelSource() instanceof LocalService.DeepSeekModel)) {
            throw new IllegalArgumentException("回放需要固定模型路由，离线模式在适配器边界替换发送");
        }
        var script = ScriptedModelScript.load(Path.of(args[1]));
        var input = JsonMapper.builder().build().readTree(Path.of(args[2]).toFile());
        String mode = input.required("mode").asText();
        if (!List.of("user-goal", "executor-criteria").contains(mode)) {
            throw new IllegalArgumentException("未知验收模式: " + mode);
        }
        boolean real = args[3].equals("real");
        Optional<String> criteria = mode.equals("executor-criteria")
                ? Optional.of(input.required("controlText").asText())
                : Optional.empty();
        var instructions = new AtomicReference<String>();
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
        var address = service.start(settings,
                upstream -> route(settings.databaseFile(), script, upstream, real, instructions,
                        settings.execution().toolResultExcerptChars()),
                (request, assembled) -> {
                    if (request.verification().isEmpty()) {
                        return assembled;
                    }
                    // 实验只在指定旧版时替换角色指令。逐次发送的凭据记录实际选中的指令。
                    var selected = input.has("verifierInstructions")
                            ? new ModelInput(assembled.options(), input.required("verifierInstructions").asText(),
                                    assembled.messages(), assembled.tools())
                            : assembled;
                    instructions.compareAndSet(null, selected.systemInstructions());
                    return criteria.map(text -> withCriteria(selected, text)).orElse(selected);
                }, sandbox);
        recordExecution(settings.databaseFile(), input.required("batchId").asText(),
                input.required("trialId").asText(), args[3]);
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 在对照组的用户目标后附上归档中的候选说明，保留已组装的全部验收历史。
     *
     * @param input 正式输入
     * @param criteria 归档中提供的本候选交付说明和条件
     * @return 带对照消息的试次输入
     */
    private static ModelInput withCriteria(ModelInput input, String criteria) {
        var messages = new ArrayList<>(input.messages());
        messages.add(1, new Message(Message.Role.USER, List.of(new TextBlock(criteria)),
                Optional.of(SessionMessage.Source.HARNESS)));
        return new ModelInput(input.options(), input.systemInstructions(), messages, input.tools());
    }

    /**
     * 创建试次回执与逐次模型发送表，登记当前进程的来源和挂载方式。
     *
     * @param database 服务已打开的 SQLite 路径
     * @param batchId 本批次身份
     * @param trialId 当前试次身份
     * @param modelSource 实际使用的模型来源
     * @throws SQLException 无法写入启动记录
     */
    private static void recordExecution(Path database, String batchId, String trialId, String modelSource)
            throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            connection.setAutoCommit(false);
            try (var schema = connection.createStatement()) {
                schema.execute("CREATE TABLE benchmark_verifier_replay (batch_id TEXT, trial_id TEXT, "
                        + "model_source TEXT, copy_mount TEXT)");
                schema.execute(
                        "CREATE TABLE benchmark_verifier_results (tool_call_id TEXT PRIMARY KEY, rendered TEXT NOT NULL)");
                schema.execute("CREATE TABLE benchmark_verifier_inputs (turn_id TEXT, attempt_no INTEGER, "
                        + "input_sha256 TEXT NOT NULL, system_sha256 TEXT NOT NULL, PRIMARY KEY(turn_id,attempt_no))");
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
     * 将 Executor 请求交给固定脚本，按试次来源发送验收请求。每个 Verifier 尝试都保留实际输入凭据。
     *
     * @param database 试次数据库
     * @param script 固定回复适配器
     * @param upstream 服务配置的真实模型适配器
     * @param real 本场是否启用真实模型
     * @param instructions 来自生产组装请求的角色指令
     * @param excerptChars 当前试次工具回执的正文额度
     * @return 试次使用的适配器
     */
    private static ModelAdapter route(Path database, ModelAdapter script, ModelAdapter upstream, boolean real,
            AtomicReference<String> instructions, int excerptChars) {
        return (request, attempt, updates) -> {
            if (request.id().startsWith("vr-")) {
                ReplayInputEvidence.record(database, request, attempt, instructions.get(), excerptChars);
            }
            ModelAdapter selected = real && request.verificationId().isPresent() ? upstream : script;
            return selected.prepare(request).send(attempt, updates);
        };
    }
}
