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

    /** 单个发布版本所有作用域正文合计可使用的 Unicode 码点数。 */
    static final int MAX_BODY_CODE_POINTS = 100_000;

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
     * @throws IllegalArgumentException 目标重复、目标不存在、新增已存在，最终出现重复条目，或正文总量超过上限
     */
    public static List<MemoryItem> apply(List<MemoryItem> base, List<MemoryEdit> edits) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(edits, "edits");
        List<MemoryItem> memory = new ArrayList<>(base);
        Set<Target> touched = new HashSet<>();
        for (int changeIndex = 0; changeIndex < edits.size(); changeIndex++) {
            MemoryEdit edit = edits.get(changeIndex);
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
                                DIAGNOSTICS.missingTarget(changeIndex, edit.topic(), edit.scope()));
                    }
                    memory.set(index, new MemoryItem(edit.topic(), edit.scope(), edit.readWhen(), edit.text(),
                            edit.evidenceSequences()));
                }
                case REMOVE -> {
                    if (index < 0) {
                        throw new IllegalArgumentException(
                                DIAGNOSTICS.missingTarget(changeIndex, edit.topic(), edit.scope()));
                    }
                    memory.remove(index);
                }
            }
        }
        Set<Target> keys = new HashSet<>();
        long bodySize = 0;
        for (MemoryItem item : memory) {
            bodySize += item.text().codePointCount(0, item.text().length());
            if (!keys.add(new Target(item.topic(), item.scope()))) {
                throw new IllegalArgumentException("Task 记忆存在重复条目: " + item.topic());
            }
        }
        if (bodySize > MAX_BODY_CODE_POINTS) {
            throw new IllegalArgumentException("正文 " + bodySize + "，上限 " + MAX_BODY_CODE_POINTS
                    + "，还需压减 " + (bodySize - MAX_BODY_CODE_POINTS) + " 个 Unicode 码点");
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
