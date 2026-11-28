package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 把已发布 Task 快照格式化为模型可见文本。
 * 上下文自动装入共享记忆和当前 Workspace 的记忆；只读工具返回全部 Workspace 分组。
 */
public final class TaskMemoryText {

    /** 工具类隐藏构造器。 */
    private TaskMemoryText() {
    }

    /**
     * 生成带固定边界标记的 Executor 自动快照正文。
     *
     * @param snapshot 最新已发布快照
     * @param workspace 当前 Session 的 Workspace
     * @return 共享目标、约束、当前 Workspace 和共享记忆、覆盖范围
     */
    public static String forContext(TaskSnapshot snapshot, Path workspace) {
        StringBuilder text = new StringBuilder();
        text.append("【Harness Task 自动快照】\n")
                .append("Task ").append(snapshot.taskId()).append(" 版本 ").append(snapshot.version())
                .append("（内容版本 ").append(snapshot.contentVersion()).append("）\n")
                .append("共享目标:\n").append(snapshot.definition().goal()).append('\n')
                .append("共享约束:\n");
        appendConstraints(text, snapshot);
        List<MemoryItem> shared = new ArrayList<>();
        List<MemoryItem> current = new ArrayList<>();
        for (MemoryItem item : snapshot.memory()) {
            if (item.scope().workspace().isEmpty()) {
                shared.add(item);
            } else if (item.scope().workspace().orElseThrow().equals(workspace.toAbsolutePath().normalize())) {
                current.add(item);
            }
        }
        text.append("当前 Workspace 记忆 (")
                .append(workspace.toAbsolutePath().normalize()).append("):\n");
        appendItems(text, current);
        text.append("共享记忆:\n");
        appendItems(text, shared);
        text.append("其他 Workspace 的记忆不在本次输入中；如需完整内容可调用 ")
                .append(TaskToolNames.READ_TASK_MEMORY).append("。\n");
        appendCoverage(text, snapshot.coveredHistory());
        text.append("【Harness Task 自动快照结束】");
        return text.toString();
    }

    /**
     * 建立稳定的分页条目顺序。每条记忆独立生成正文，覆盖范围也可跨页。
     *
     * @param snapshot 本次读取固定的 Task 快照
     * @param currentWorkspace 当前 Session 的 Workspace
     * @param historical 当前调用读取历史版本
     * @return 按定义、共享记忆、当前 Workspace、其他 Workspace 和覆盖区间排列的按需渲染项
     */
    static List<Supplier<String>> toolEntries(TaskSnapshot snapshot, Path currentWorkspace, boolean historical) {
        List<Supplier<String>> entries = new ArrayList<>();
        entries.add(() -> {
            StringBuilder text = new StringBuilder();
            if (historical) {
                text.append("这是显式查询的历史版本。\n");
            }
            text.append("共享目标:\n").append(snapshot.definition().goal()).append('\n')
                    .append("共享约束:\n");
            appendConstraints(text, snapshot);
            return text.toString();
        });
        Map<String, List<MemoryItem>> byWorkspace = new LinkedHashMap<>();
        List<MemoryItem> shared = new ArrayList<>();
        for (MemoryItem item : snapshot.memory()) {
            if (item.scope().workspace().isEmpty()) {
                shared.add(item);
            } else {
                byWorkspace.computeIfAbsent(item.scope().workspace().orElseThrow().toString(),
                        ignored -> new ArrayList<>()).add(item);
            }
        }
        addMemoryEntries(entries, "共享记忆:\n", shared);
        String current = currentWorkspace.toAbsolutePath().normalize().toString();
        if (byWorkspace.containsKey(current)) {
            addMemoryEntries(entries, "当前 Workspace (" + current + "):\n", byWorkspace.remove(current));
        }
        byWorkspace.forEach((path, memory) -> addMemoryEntries(entries, "Workspace " + path + ":\n", memory));
        entries.add(() -> {
            StringBuilder text = new StringBuilder();
            appendCoverage(text, snapshot.coveredHistory());
            return text.toString();
        });
        return entries;
    }

    /**
     * 为一组记忆登记可以逐条读取的文本。
     *
     * @param entries 输出条目列表
     * @param heading 该作用域的标题
     * @param memory 此作用域下的记忆
     */
    private static void addMemoryEntries(List<Supplier<String>> entries, String heading, List<MemoryItem> memory) {
        if (memory.isEmpty()) {
            entries.add(() -> heading + "（无）\n");
            return;
        }
        for (int index = 0; index < memory.size(); index++) {
            MemoryItem item = memory.get(index);
            String prefix = index == 0 ? heading : "";
            entries.add(() -> {
                StringBuilder text = new StringBuilder(prefix);
                appendItems(text, List.of(item));
                return text.toString();
            });
        }
    }

    /**
     * 生成 Task 版本更新提醒。
     *
     * @param snapshot 最新已发布快照
     * @return 带固定前缀的提醒正文
     */
    public static String reminder(TaskSnapshot snapshot) {
        return TaskToolNames.TASK_REMINDER_PREFIX + " Task " + snapshot.taskId() + " 已有内容更新（最新版本 "
                + snapshot.version() + "，内容版本 " + snapshot.contentVersion() + "）。可调用 "
                + TaskToolNames.READ_TASK_MEMORY + " 查询最新内容。";
    }

    /**
     * 追加共享约束。
     *
     * @param text 输出
     * @param snapshot Task 快照
     */
    private static void appendConstraints(StringBuilder text, TaskSnapshot snapshot) {
        if (snapshot.definition().constraints().isEmpty()) {
            text.append("（无）\n");
            return;
        }
        for (String constraint : snapshot.definition().constraints()) {
            text.append("- ").append(constraint).append('\n');
        }
    }

    /**
     * 追加一组记忆条目。
     *
     * @param text 输出
     * @param items 记忆条目
     */
    private static void appendItems(StringBuilder text, List<MemoryItem> items) {
        if (items.isEmpty()) {
            text.append("（无）\n");
            return;
        }
        for (MemoryItem item : items) {
            text.append("- [").append(item.topic()).append("] ").append(item.text());
            if (item.evidenceSequences().isEmpty()) {
                text.append("（无证据序号）");
            } else {
                text.append("（证据 ");
                for (int index = 0; index < item.evidenceSequences().size(); index++) {
                    if (index > 0) {
                        text.append(", ");
                    }
                    text.append('#').append(item.evidenceSequences().get(index));
                }
                text.append("）");
            }
            text.append('\n');
        }
    }

    /**
     * 追加覆盖区间。
     *
     * @param text 输出
     * @param ranges 已覆盖区间
     */
    private static void appendCoverage(StringBuilder text, List<HistoryRange> ranges) {
        text.append("覆盖范围:\n");
        if (ranges.isEmpty()) {
            text.append("（尚未覆盖）\n");
            return;
        }
        for (HistoryRange range : ranges) {
            text.append("- ").append(range.sessionId()).append(" #").append(range.afterEvidenceSequence())
                    .append("..#").append(range.throughEvidenceSequence()).append('\n');
        }
    }

}
