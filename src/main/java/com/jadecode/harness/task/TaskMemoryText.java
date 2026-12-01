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
 * 自动目录按作用域列出主题及读取提示，分页工具展开已发布正文和证据。
 */
public final class TaskMemoryText {

    /** 工具类隐藏构造器。 */
    private TaskMemoryText() {
    }

    /**
     * 为当前 Workspace 生成带版本定位的短目录，每个适用条目占一行。
     *
     * @param snapshot 最新已发布快照
     * @param workspace 当前 Session 的 Workspace
     * @return 共享目标、约束、当前 Workspace 和共享条目的读取提示
     */
    public static String forContext(TaskSnapshot snapshot, Path workspace) {
        StringBuilder text = new StringBuilder();
        text.append("【Harness Task 自动快照】\n")
                .append("Task ").append(snapshot.taskId()).append(" 版本 ").append(snapshot.version())
                .append("（内容版本 ").append(snapshot.contentVersion()).append("）\n")
                .append("共享目标:\n").append(snapshot.definition().goal()).append('\n')
                .append("共享约束:\n");
        appendConstraints(text, snapshot);
        Path local = workspace.toAbsolutePath().normalize();
        StringBuilder shared = new StringBuilder();
        StringBuilder current = new StringBuilder();
        for (MemoryItem item : snapshot.memory()) {
            if (item.scope().workspace().isEmpty()) {
                appendRoute(shared, item);
            } else if (item.scope().workspace().orElseThrow().equals(local)) {
                appendRoute(current, item);
            }
        }
        text.append("当前 Workspace (").append(local).append("):\n")
                .append(current.isEmpty() ? "（无）\n" : current)
                .append("共享记忆:\n").append(shared.isEmpty() ? "（无）\n" : shared)
                .append("按本目录版本调用 read_task_memory(version, scope, topic) 读取正文和证据。")
                .append("scope 填 shared 或 Workspace 绝对路径。可用 task_memory_search(query) 搜索正文。\n");
        text.append("【Harness Task 自动快照结束】");
        return text.toString();
    }

    /**
     * 把已发布条目的主题名和读取提示追加到对应的目录分组。
     *
     * @param group 接收本条目录的分组
     * @param item 当前版本的一条记忆
     */
    private static void appendRoute(StringBuilder group, MemoryItem item) {
        group.append("- [").append(item.topic()).append("] ").append(item.readWhen()).append('\n');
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
                + snapshot.version() + "，内容版本 " + snapshot.contentVersion()
                + "）。可指定 version=" + snapshot.version() + " 搜索或读取新版。";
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
            appendRoute(text, item);
            text.append(item.text());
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
