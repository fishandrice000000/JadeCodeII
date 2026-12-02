package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.task.TaskReadPage.Cursor;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** 在调用方选定的正式版本或私有草稿上搜索目录、精读单条正文。 */
final class TaskMemoryLookup {

    /** 工具类隐藏构造器。 */
    private TaskMemoryLookup() {
    }

    /**
     * 根据工具参数过滤作用域，再生成包含版本和定位信息的回执。
     *
     * @param tool 搜索或精读工具名
     * @param args 已通过 Schema 校验的参数
     * @param snapshot 提供定义与版本的快照
     * @param memory 当前角色可查询的条目
     * @param workspace Executor 的当前工作区，Curator 为空
     * @param maxChars 调用方回执的字符额度，零表示不限
     * @return 搜索目录或指定条目的正文和证据
     * @throws IllegalArgumentException 定位、表达式或读取位置无效，或回执额度不足
     */
    static String read(String tool, ObjectNode args, TaskSnapshot snapshot, List<MemoryItem> memory,
            Optional<Path> workspace, int maxChars) {
        String header = "Task " + snapshot.taskId() + " 版本 " + snapshot.version() + "（内容版本 "
                + snapshot.contentVersion() + "）\n";
        int budget = maxChars == 0 ? Integer.MAX_VALUE : maxChars;
        if (TaskToolNames.SEARCH_TASK_MEMORY.equals(tool)) {
            String scope = args.path("scope").asText("all");
            List<MemoryItem> visible = memory;
            if (!args.has("scope") && workspace.isPresent()) {
                Scope local = Scope.of(workspace.orElseThrow());
                visible = memory.stream().filter(item -> item.scope().workspace().isEmpty()
                        || item.scope().equals(local)).toList();
            } else if (!scope.equals("all")) {
                Scope selected = concreteScope(scope);
                visible = memory.stream().filter(item -> item.scope().equals(selected)).toList();
            }
            String query = args.required("query").textValue();
            return TaskMemoryText.directory(TaskMemoryRegex.matches(visible, query), budget, header);
        }
        budget -= header.length();
        if (budget <= 0) {
            throw new IllegalArgumentException("字符额度不足以返回 Task 版本和内容");
        }
        Scope scope = concreteScope(args.required("scope").textValue());
        String topic = args.required("topic").textValue();
        MemoryItem item = memory.stream().filter(value -> scope.equals(value.scope()) && topic.equals(value.topic()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("该版本没有对应的 scope、topic: "
                        + TaskCurationPrompts.scopeLabel(scope) + " / " + topic));
        String body = TaskCurationPrompts.memoryItem(item);
        Cursor start = new Cursor(0, args.path("charOffset").asInt(0));
        return header + TaskReadPage.read(start, 1, 1, budget, ignored -> body,
                next -> next.offset() == 1 ? "" : "\n同一条目续读 charOffset=" + next.charOffset()).text();
    }

    /**
     * 将模型可见的 shared 或工作区路径解析为单一作用域。
     *
     * @param value 工具参数中的作用域
     * @return 共享作用域或规范路径对应的工作区
     * @throws IllegalArgumentException 作用域不是 shared 或规范的工作区绝对路径
     */
    static Scope concreteScope(String value) {
        if ("shared".equals(value)) {
            return Scope.shared();
        }
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.normalize().toString().equals(value)) {
            throw new IllegalArgumentException("scope 须为 shared 或规范的 Workspace 绝对路径");
        }
        return Scope.of(path);
    }
}
