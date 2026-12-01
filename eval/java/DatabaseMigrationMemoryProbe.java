package com.jadecode.eval;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.TaskMemoryEditor;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 把从历史归档选取的冻结条目发布到 E1 的新数据库，供下一 Session 召回。 */
public final class DatabaseMigrationMemoryProbe {

    /** 该入口仅通过命令行调用。 */
    private DatabaseMigrationMemoryProbe() {
    }

    /**
     * 在空数据库创建历史 Session，使用现行编辑和发布规则创建冻结版本，并输出绑定回执。
     *
     * @param args 新数据库路径、新 Workspace 路径和包含目标、约束、归档条目的 JSON
     * @throws Exception 数据库已存在，条目不符合发布规则，或无法读写夹具时抛出
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || Files.exists(Path.of(args[0]))) {
            throw new IllegalArgumentException("需要全新数据库、Workspace 和冻结条目文件");
        }
        Path workspace = Path.of(args[1]).toRealPath();
        var mapper = JsonMapper.builder().build();
        var root = mapper.readTree(Path.of(args[2]).toFile());
        var definition = new TaskDefinition(root.required("goal").asText(),
                List.of(mapper.treeToValue(root.required("constraints"), String[].class)));
        List<MemoryEdit> edits = new ArrayList<>();
        for (var item : root.required("items")) {
            Scope scope = switch (item.required("scope").asText()) {
                case "workspace" -> Scope.of(workspace);
                case "shared" -> Scope.shared();
                default -> throw new IllegalArgumentException("未知作用域");
            };
            edits.add(MemoryEdit.add(item.required("topic").asText(), scope, item.required("readWhen").asText(),
                    item.required("text").asText(),
                    List.of(mapper.treeToValue(item.required("evidenceSequences"), Long[].class)), List.of()));
        }
        var memory = TaskMemoryEditor.apply(List.of(), edits);
        try (var database = SqliteDatabase.open(Path.of(args[0]))) {
            var store = database.taskStore();
            var session = store.createSession(workspace, new NewTask(definition));
            var version = store.publish(new Publication(session.taskId(), 1, memory, edits, List.of(), List.of(),
                    List.of(), "载入 E1 冻结历史条目")).orElseThrow();
            System.out.println(mapper.writeValueAsString(Map.of("taskId", session.taskId(), "sessionId", session.id(),
                    "version", version.version())));
        }
    }
}
