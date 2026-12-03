package com.jadecode.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ScriptedModelScript;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;

/** 在试次私有服务中封存首次完工断点，或恢复其中一个验收、返修、自查分支。 */
public final class VerificationDeliveryMain {

    /** 评测入口仅供命令行调用。 */
    private VerificationDeliveryMain() {
    }

    /**
     * 从配置选择模型来源、报告规则和停止位置，启动正常的任务、工具和存储组件。
     *
     * @param args 服务设置与本分支私有的试次配置
     * @throws Exception 配置缺失、断点无法打开、服务启动失败或主线程等待时中断
     */
    public static void main(String[] args) throws Exception {
        var settings = LocalServiceConfig.load(Path.of(args[0]));
        var config = JsonMapper.builder().build().readTree(Path.of(args[1]).toFile());
        String arm = config.required("arm").asText();
        String run = config.required("run").asText();
        boolean capture = arm.equals("capture");
        boolean self = arm.equals("self");
        String source = config.required("modelSource").asText();
        if (!List.of("capture", "baseline", "revised", "self").contains(arm)
                || !List.of("offline", "real").contains(source)) {
            throw new IllegalArgumentException("未知的分支或模型来源");
        }
        Path db = settings.databaseFile();
        initialize(db, config, self);
        // 原 Run 的最后一条回复和工具停止都已持久化。驱动只在收到该退出码后读取断点。
        FaultHook hook = (point, id) -> {
            if ((capture || self) && point == FaultHook.CrashPoint.AFTER_EXECUTOR_FINAL_REPLY && id.equals(run)) {
                Runtime.getRuntime().halt(42);
            }
        };
        var service = new StandardLocalService(hook, config.required("emptyMemory").asBoolean()
                ? InventoryHandoffService.EmptyView::new
                : UnaryOperator.identity());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }));
        var script = source.equals("offline") ? ScriptedModelScript.load(Path.of(config.required("script").asText()))
                : null;
        var budget = capture ? null : new VerificationStudyBudget(db, config);
        var sandbox = new DockerSandbox("docker", Optional.empty(), Map.of("PYTHONDONTWRITEBYTECODE", "1"));
        var address = service.start(settings, upstream -> {
            ModelAdapter selected = script == null ? upstream : script;
            return budget == null ? selected : budget.meter(selected);
        }, (request, input) -> {
            if (request.verification().isPresent()) {
                if (self) {
                    throw new IllegalStateException("自查分支不应发起独立验收");
                }
                if (config.has("baselineInstructions")) {
                    return new ModelInput(input.options(), config.required("baselineInstructions").asText(),
                            input.messages(), input.tools());
                }
            } else if (!capture && !self && reports(db, run) >= 2) {
                // 第二次退回就是该分支的终点，在原 Executor 申请下一次模型回复前停止。
                Runtime.getRuntime().halt(43);
            }
            return input;
        }, sandbox);
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 保存分支和真实发送来源。自查在运行恢复前向原 Executor 追加一条中性的 Harness 消息。
     *
     * @param path 本分支私有数据库
     * @param config 记录试次身份、模型来源与自查文本的配置
     * @param self 当前是否恢复 Executor 自查
     * @throws SQLException 无法登记评测元数据
     */
    private static void initialize(Path path, JsonNode config, boolean self) throws SQLException {
        try (var database = SqliteDatabase.open(path);
                var db = DriverManager.getConnection("jdbc:sqlite:" + path);
                var sql = db.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS quality_launches(trial TEXT PRIMARY KEY,arm TEXT,source TEXT)");
            try (var add = db.prepareStatement("INSERT INTO quality_launches VALUES (?,?,?)")) {
                add.setString(1, config.required("trial").asText());
                add.setString(2, config.required("arm").asText());
                add.setString(3, config.required("modelSource").asText());
                add.executeUpdate();
            }
            if (self) {
                database.executionStore().appendHarnessMessage(config.required("run").asText(),
                        config.required("selfRequest").asText()).orElseThrow();
            }
        }
    }

    /**
     * 查询本次目标 Run 已落盘的正式报告数，用于限制返修次数。
     *
     * @param path 当前分支数据库
     * @param run 从完工断点恢复的 Run ID
     * @return 原 Run 所有已提交的验收报告数
     * @throws IllegalStateException 查询报告数失败
     */
    private static int reports(Path path, String run) {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + path);
                var query = db.prepareStatement("SELECT count(*) FROM verifier_reports r JOIN verifier_runs v "
                        + "ON v.id=r.verifier_run_id WHERE v.executor_run_id=?")) {
            query.setString(1, run);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("查询返修次数失败", failure);
        }
    }
}
