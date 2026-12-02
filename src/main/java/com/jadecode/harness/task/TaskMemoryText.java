package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/**
 * 把已发布 Task 快照格式化为模型可见文本。
 * 自动目录按作用域列出主题及读取提示，搜索回执按作用域列出命中的完整目录项。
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
                shared.append(route(item));
            } else if (item.scope().workspace().orElseThrow().equals(local)) {
                current.append(route(item));
            }
        }
        text.append("当前 Workspace (").append(local).append("):\n")
                .append(current.isEmpty() ? "（无）\n" : current)
                .append("共享记忆:\n").append(shared.isEmpty() ? "（无）\n" : shared)
                .append("按本目录版本调用 read_task_memory(version, scope, topic) 读取正文和证据。")
                .append("scope 填 shared 或 Workspace 绝对路径。可用 search_task_memory(query) 搜索正文。\n");
        text.append("【Harness Task 自动快照结束】");
        return text.toString();
    }

    /**
     * 为记忆目录生成一个完整条目。
     *
     * @param item 当前版本的一条记忆
     * @return 含主题和读取提示的一行
     */
    private static String route(MemoryItem item) {
        return "- [" + item.topic() + "] " + item.readWhen() + "\n";
    }

    /**
     * 按作用域、主题排序后列出完整目录项。全部命中放不下时，为实际命中数与显示数预留位置。
     *
     * @param items 本次选中的全部条目
     * @param maxChars 页头、目录和截断提示共用的字符额度
     * @param header 本次搜索的版本说明，初始目录传入空串
     * @return 按作用域分组的目录，或零命中提示
     * @throws IllegalArgumentException 额度不足以显示结果说明
     */
    static String directory(List<MemoryItem> items, int maxChars, String header) {
        int budget = maxChars - header.length();
        if (items.isEmpty()) {
            if (maxChars < "无匹配。".length()) {
                throw new IllegalArgumentException("字符额度不足以返回搜索结果");
            }
            return budget >= "无匹配。".length() ? header + "无匹配。" : "无匹配。";
        }
        List<MemoryItem> sorted = items.stream().sorted(Comparator
                .comparing((MemoryItem item) -> TaskCurationPrompts.scopeLabel(item.scope()))
                .thenComparing(MemoryItem::topic)).toList();
        StringBuilder body = new StringBuilder();
        String previous = "";
        int shown = 0;
        for (MemoryItem item : sorted) {
            String scope = TaskCurationPrompts.scopeLabel(item.scope());
            String group = scope.equals(previous) ? "" : scope + "\n";
            String row = group + route(item);
            if (row.length() > maxChars - body.length()) {
                break;
            }
            body.append(row);
            previous = scope;
            shown++;
        }
        if (shown == sorted.size()) {
            return body.length() <= budget ? header + body : body.toString();
        }
        // 完整目录放不下时，重新按包含截断提示的额度取行，跳过单行过长的条目。
        if (budget < truncated(sorted.size(), 0).length()) {
            header = "";
            budget = maxChars;
        }
        body.setLength(0);
        previous = "";
        shown = 0;
        for (MemoryItem item : sorted) {
            String scope = TaskCurationPrompts.scopeLabel(item.scope());
            String row = (scope.equals(previous) ? "" : scope + "\n") + route(item);
            if (row.length() <= budget - body.length() - truncated(sorted.size(), shown + 1).length()) {
                body.append(row);
                previous = scope;
                shown++;
            }
        }
        String notice = truncated(sorted.size(), shown);
        if (notice.length() > budget) {
            String counts = "已截断，显示 0/" + sorted.size() + " 条。";
            if (counts.length() <= budget) {
                return counts;
            }
            throw new IllegalArgumentException(counts);
        }
        return header + body.append(notice);
    }

    /**
     * 生成搜索截断计数和缩小范围的提示。
     *
     * @param total 匹配条数
     * @param shown 实际返回条数
     * @return 追加在最后一个完整条目之后的提示
     */
    private static String truncated(int total, int shown) {
        return "结果已截断，共命中 " + total + " 条，已显示 " + shown + " 条。可缩小搜索表达式或限定 scope。";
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

}
