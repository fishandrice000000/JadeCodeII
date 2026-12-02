package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryEdit.Kind;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import java.util.ArrayList;
import java.util.List;

/**
 * 保存一个 Curator Run 在冻结基线上尚待发布的净改动，每个作用域和主题最多一项。
 *
 * @param revision 已成功保存的编辑次数
 * @param edits 按首次改动顺序排列的净改动
 */
public record TaskMemoryDraft(long revision, List<MemoryEdit> edits) {

    /** 新一轮整理的初始草稿。 */
    public static final TaskMemoryDraft EMPTY = new TaskMemoryDraft(0, List.of());

    /**
     * 固定此次修订的改动列表。
     *
     * @param revision 已成功保存的编辑次数
     * @param edits 相对基线的净改动
     */
    public TaskMemoryDraft {
        edits = List.copyOf(edits);
    }

    /**
     * 在当前草稿中执行一次增删改，并折算为相对基线的单项改动。
     *
     * @param base 冻结基线条目
     * @param edit 本次编辑的目标、内容和来源
     * @return 修订号加一的草稿
     * @throws IllegalArgumentException 新增目标已存在，或更新、删除的目标不存在
     */
    TaskMemoryDraft edit(List<MemoryItem> base, MemoryEdit edit) {
        int index = indexOf(edit.scope(), edit.topic());
        MemoryItem original = base.stream().filter(item -> item.scope().equals(edit.scope())
                && item.topic().equals(edit.topic())).findFirst().orElse(null);
        boolean exists = index < 0 ? original != null : edits.get(index).kind() != Kind.REMOVE;
        String target = TaskCurationPrompts.scopeLabel(edit.scope()) + " / " + edit.topic();
        if (exists && edit.kind() == Kind.ADD) {
            throw new IllegalArgumentException("草稿条目已存在：" + target);
        }
        if (!exists && edit.kind() != Kind.ADD) {
            throw new IllegalArgumentException("草稿条目不存在：" + target);
        }
        List<MemoryEdit> next = new ArrayList<>(edits);
        boolean restored = original != null && edit.kind() != Kind.REMOVE
                && original.readWhen().equals(edit.readWhen()) && original.text().equals(edit.text())
                && original.evidenceSequences().equals(edit.evidenceSequences());
        if (restored || (original == null && edit.kind() == Kind.REMOVE)) {
            // 抄回原内容与证据，或移除本轮新增项，均不占用净改动额度。
            if (index >= 0) {
                next.remove(index);
            }
        } else {
            Kind kind = edit.kind();
            if (kind != Kind.REMOVE) {
                kind = original == null ? Kind.ADD : Kind.UPDATE;
            }
            MemoryEdit net = new MemoryEdit(kind, edit.topic(), edit.scope(), edit.readWhen(), edit.text(),
                    edit.evidenceSequences(), edit.reason(), edit.sourceMaterials());
            if (index < 0) {
                next.add(net);
            } else {
                next.set(index, net);
            }
        }
        return new TaskMemoryDraft(revision + 1, next);
    }

    /**
     * 查找同一作用域和主题已有的净改动。
     *
     * @param scope 目标作用域
     * @param topic 目标主题
     * @return 改动在列表中的位置，尚无改动时返回负一
     */
    private int indexOf(Scope scope, String topic) {
        for (int index = 0; index < edits.size(); index++) {
            MemoryEdit edit = edits.get(index);
            if (edit.scope().equals(scope) && edit.topic().equals(topic)) {
                return index;
            }
        }
        return -1;
    }
}
