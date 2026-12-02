package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 按主题和适用范围把显式改动应用到基线记忆。
 * 新增要求目标不存在，更新和移除要求目标存在；同一条目在一次提交中只能操作一次。
 * 应用结果保持基线顺序，更新原位替换，新增追加到末尾。
 */
public final class TaskMemoryEditor {

    /** 单个发布版本中共享和各工作区合计允许的条目数。 */
    static final int MAX_ITEMS = 100;

    /** 单个条目正文允许的 Unicode 码点数。 */
    static final int MAX_TEXT_CODE_POINTS = 1_500;

    /** 生成模型可据此修正调用的错误回执。 */
    private static final TaskCurationDiagnostics DIAGNOSTICS = new StandardTaskCurationDiagnostics();

    /** 工具类隐藏构造器。 */
    private TaskMemoryEditor() {
    }

    /**
     * 把一组显式改动应用到基线记忆，并检查目标身份和最终唯一性。
     *
     * @param base 发布基线中的记忆
     * @param edits 按提交顺序排列的改动
     * @return 应用改动后的完整记忆
     * @throws IllegalArgumentException 目标重复、目标不存在、新增已存在，最终出现重复条目，或最终条数及单条正文超过上限
     */
    public static List<MemoryItem> apply(List<MemoryItem> base, List<MemoryEdit> edits) {
        List<MemoryItem> memory = overlay(base, edits);
        List<String> issues = capacityIssues(memory.size(), memory);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", issues));
        }
        return memory;
    }

    /**
     * 按候选条数和指定条目的正文逐项计算超额，供编辑回执和最终发布共用。
     *
     * @param count 所有作用域的候选条数
     * @param items 本次需检查正文的条目
     * @return 各项实际值、上限及需要减少的数量
     */
    static List<String> capacityIssues(int count, List<MemoryItem> items) {
        List<String> issues = new ArrayList<>();
        if (count > MAX_ITEMS) {
            issues.add("Task 记忆共 " + count + " 条，上限 " + MAX_ITEMS + " 条，还需减少 " + (count - MAX_ITEMS) + " 条");
        }
        for (MemoryItem item : items) {
            int size = item.text().codePointCount(0, item.text().length());
            if (size > MAX_TEXT_CODE_POINTS) {
                issues.add(TaskCurationPrompts.scopeLabel(item.scope()) + " / " + item.topic()
                        + " 正文 " + size + " 个 Unicode 码点，上限 " + MAX_TEXT_CODE_POINTS
                        + "，还需压减 " + (size - MAX_TEXT_CODE_POINTS) + " 个码点");
            }
        }
        return issues;
    }

    /**
     * 将每个身份的一项净改动叠加到冻结基线，保留原有顺序和当前草稿的超额条目。
     *
     * @param base 冻结基线中的条目
     * @param edits 每个作用域和主题对应的最终改动
     * @return 可用于搜索、精读及发布校验的候选
     * @throws IllegalArgumentException 条目身份重复或改动目标无效
     */
    static List<MemoryItem> overlay(List<MemoryItem> base, List<MemoryEdit> edits) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(edits, "edits");
        List<MemoryItem> memory = new ArrayList<>(base);
        Set<Target> touched = new HashSet<>();
        for (MemoryEdit edit : edits) {
            Target target = new Target(edit.topic(), edit.scope());
            if (!touched.add(target)) {
                throw new IllegalArgumentException("同一记忆条目在一次提交中被操作多次: " + edit.topic());
            }
            int index = indexOf(memory, target);
            switch (edit.kind()) {
                case ADD -> {
                    if (index >= 0) {
                        throw new IllegalArgumentException("新增的记忆条目已经存在: " + edit.topic());
                    }
                    memory.add(new MemoryItem(edit.topic(), edit.scope(), edit.readWhen(), edit.text(),
                            edit.evidenceSequences()));
                }
                case UPDATE -> {
                    if (index < 0) {
                        throw new IllegalArgumentException(
                                DIAGNOSTICS.missingTarget(edit.topic(), edit.scope()));
                    }
                    memory.set(index, new MemoryItem(edit.topic(), edit.scope(), edit.readWhen(), edit.text(),
                            edit.evidenceSequences()));
                }
                case REMOVE -> {
                    if (index < 0) {
                        throw new IllegalArgumentException(
                                DIAGNOSTICS.missingTarget(edit.topic(), edit.scope()));
                    }
                    memory.remove(index);
                }
            }
        }
        Set<Target> keys = new HashSet<>();
        for (MemoryItem item : memory) {
            if (!keys.add(new Target(item.topic(), item.scope()))) {
                throw new IllegalArgumentException("Task 记忆存在重复条目: " + item.topic());
            }
        }
        return List.copyOf(memory);
    }

    /**
     * 查找指定身份在当前记忆中的位置。
     *
     * @param memory 当前记忆
     * @param target 目标身份
     * @return 条目下标，不存在时为负一
     */
    private static int indexOf(List<MemoryItem> memory, Target target) {
        for (int index = 0; index < memory.size(); index++) {
            MemoryItem item = memory.get(index);
            if (item.topic().equals(target.topic()) && item.scope().equals(target.scope())) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 用主题和适用范围标识一个记忆条目。
     *
     * @param topic 主题
     * @param scope 适用范围
     */
    private record Target(String topic, Scope scope) {

        /**
         * 保存条目身份。
         *
         * @param topic 主题
         * @param scope 适用范围
         */
        private Target {
            Objects.requireNonNull(topic, "topic");
            Objects.requireNonNull(scope, "scope");
        }
    }
}
