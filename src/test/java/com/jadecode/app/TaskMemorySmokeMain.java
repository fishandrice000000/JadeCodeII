package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.WorkspaceExecution;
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

/** 为数据库迁移整场离线演练提供固定回复，并按实际冻结的材料生成 Curator 工具调用。 */
public final class TaskMemorySmokeMain {
    /** 构造回复参数并读取 SQLite 保存的冻结材料 ID。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 本类通过命令行启动。 */
    private TaskMemorySmokeMain() {
    }

    /**
     * 用正式服务和脚本模型执行整场演练。Extractor、Executor 和 Verifier 从已有脚本读取回复。
     *
     * @param args Benchmark 服务模板、展开配置、源仓库、Workspace、镜像、真实模型开关、故障目录和重启开关
     * @throws Exception 配置非离线脚本、参数与自然场不符、读写文件或启动服务失败
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 8 || !args[5].equals("false") || !args[6].isEmpty() || !args[7].equals("false")) {
            throw new IllegalArgumentException("固定模型演练仅支持无故障的离线服务");
        }
        var template = LocalServiceConfig.load(Path.of(args[0]));
        if (!(template.modelSource() instanceof LocalService.ScriptedModel)) {
            throw new IllegalArgumentException("需要固定模型脚本");
        }
        var config = Path.of(args[1]);
        var workspace = Path.of(args[3]).toRealPath();
        var environment = new WorkspaceExecution(args[4], List.of(), List.of());
        var trial = new LocalService.Settings(config.resolveSibling("state"), 0, template.modelSource(),
                template.execution(), template.taskMaintenance(), args[4], Map.of(workspace, environment));
        LocalServiceConfig.write(config, trial);
        var service = new StandardLocalService();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                failure.printStackTrace(System.err);
            }
        }));
        var address = service.start(trial, scripted -> (request, attempt, progress) -> {
            if (request.id().startsWith("curation-")) {
                return curate(trial.databaseFile(), request);
            }
            return scripted.complete(request, attempt, progress);
        }, (request, input) -> input, new DockerSandbox());
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 在首轮请求读取本轮冻结材料，第二轮提交空的修改。每次回复仍由正式 Runtime 登记、执行和发布。
     *
     * @param database 当前试次的 SQLite
     * @param request 当前 Curator 已登记的模型请求
     * @return 包含材料读取或整理提交的固定回复
     * @throws IllegalStateException 当前请求缺少冻结轮次、材料读取失败或超出固定两轮
     */
    private static Success curate(Path database, ModelRequest request) {
        var sql = "SELECT r.base_version,r.frozen_materials FROM curator_runs r JOIN curator_turns t "
                + "ON t.curator_run_id=r.id WHERE t.id=?";
        try (var db = DriverManager.getConnection("jdbc:sqlite:file:" + database + "?mode=ro");
                var select = db.prepareStatement(sql)) {
            select.setString(1, request.id());
            try (var row = select.executeQuery()) {
                if (!row.next()) {
                    throw new IllegalStateException("未找到固定整理请求 " + request.id());
                }
                var frozen = JSON.readTree(row.getString(2));
                List<String> ids = new ArrayList<>();
                frozen.required("rolloutRequestIds").forEach(id -> ids.add("rollout:" + id.asText()));
                frozen.required("noteToolCallIds").forEach(id -> ids.add("note:" + id.asText()));
                List<ContentBlock> calls = new ArrayList<>();
                if (request.turnNumber() == 1) {
                    for (String id : ids) {
                        calls.add(new ToolCallBlock("read-" + calls.size(), "read_material",
                                JSON.createObjectNode().put("materialId", id)));
                    }
                } else if (request.turnNumber() == 2) {
                    var args = JSON.createObjectNode().put("baselineVersion", row.getLong(1));
                    args.set("reviewedMaterials", JSON.valueToTree(ids));
                    args.put("draftRevision", 0);
                    calls.add(new ToolCallBlock("submit", "submit_task_memory", args));
                } else {
                    throw new IllegalStateException("固定整理未在两轮内完成 " + request.id());
                }
                return new Success(new Message(Message.Role.ASSISTANT, calls, Optional.empty()),
                        new TokenUsage(Optional.of(12L), Optional.of(8L), Optional.of(0L), Optional.of(4L)),
                        Optional.of("end_turn"));
            }
        } catch (SQLException | IOException failure) {
            throw new IllegalStateException("无法读取固定整理请求 " + request.id(), failure);
        }
    }
}
