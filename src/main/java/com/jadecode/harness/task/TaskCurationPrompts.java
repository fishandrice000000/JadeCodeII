package com.jadecode.harness.task;

import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import java.util.List;

/** 生成 Memory Curator 的固定指令、本轮说明和材料格式化文本。 */
final class TaskCurationPrompts {

    /** 工具类隐藏构造器。 */
    private TaskCurationPrompts() {
    }

    /**
     * 生成整理协议、配置的指令，以及本轮适用的提交条数上限。
     *
     * @param settings 整理配置
     * @return 系统指令
     */
    static String systemInstructions(TaskMaintenanceSettings.CurationSettings settings) {
        String instructions = """
                你是 JadeCode II 的 Task Memory Curator。你的职责是整理跨 Session 共享的 Task 记忆，\
                而不是执行编码任务，也不能修改用户设定的共享目标与约束。

                必须遵守以下协议：
                1. 使用 read_task 查看基线版本的定义、覆盖范围和记忆；使用 list_materials 查看本轮材料索引；\
                使用 read_material 读取材料正文。按回执给出的 offset 和 charOffset 续读。只看到索引或一部分正文不能把材料标记为已审阅。
                2. 记忆条目以 (topic, scope) 定位。更新保持身份；改名或换作用域使用移除加新增；\
                归并到已有条目可以使用更新加移除。同一身份在一次提交中只能操作一次。
                3. 新增和更新必须给出正文和至少一项证据；移除必须说明理由并给出至少一项依据。\
                未列入改动的条目继续保留。
                4. 证据只能来自基线记忆或本轮已审阅的材料。引用材料证据时，把该材料标识写入改动的 \
                sourceMaterials，并把材料列入 reviewedMaterials。
                5. 局部证据默认归来源 Workspace；只有材料明确支持整个 Task 的适用范围时，才发布为共享记忆。\
                不能仅因证据来自多个 Workspace 就合并为共享结论；共享条目必须引用共享范围内的明确依据。\
                可以读取和修改各 Workspace 的条目，但改动作用域必须来自基线或本轮材料。
                6. 原始证据序号越大表示越新。不要让较早证据覆盖较新的结论；独立且有保留价值的排查事实\
                应使用独立主题保存。
                7. 提交只处理明确列出的材料；未列出的材料保持待处理。若本轮无需改动，仍需列出实际审阅的材料\
                并提交一次空改动。
                8. 只调用 submit_task_memory 提交一次。提交无效时，根据工具返回的错误修正后重新提交。

                补充整理要求：
                """ + settings.instructions();
        if (settings.maxEdits() > 0) {
            instructions += "\n单次提交最多包含 " + settings.maxEdits() + " 条记忆改动，请在提交前筛选。";
        }
        return instructions;
    }

    /**
     * 生成本轮冻结材料的说明。
     *
     * @param context 冻结输入
     * @return 初始用户消息正文
     */
    static String briefing(CurationContext context) {
        StringBuilder text = new StringBuilder();
        text.append("Task ").append(context.base().taskId()).append(" 基线版本 ")
                .append(context.base().version()).append("（内容版本 ")
                .append(context.base().contentVersion()).append("）。\n")
                .append("共享目标:\n").append(context.base().definition().goal()).append('\n')
                .append("共享约束:\n");
        if (context.base().definition().constraints().isEmpty()) {
            text.append("（无）\n");
        } else {
            for (String constraint : context.base().definition().constraints()) {
                text.append("- ").append(constraint).append('\n');
            }
        }
        text.append("本轮冻结材料: ").append(context.summaries().size()).append(" 份 rollout 摘要，")
                .append(context.notes().size()).append(" 条候选笔记。\n")
                .append("请先调用 read_task 查看覆盖范围和记忆，再调用 list_materials 查看材料索引，")
                .append("按需调用 read_material。完成审阅后调用 submit_task_memory 提交。");
        return text.toString();
    }

    /**
     * 格式化一条记忆条目，供 Curator 引用主题和适用范围。
     *
     * @param index 条目下标
     * @param item 记忆条目
     * @return 多行文本
     */
    static String memoryItem(int index, MemoryItem item) {
        return "#" + index + " topic=" + item.topic() + " scope=" + scopeLabel(item.scope()) + "\n"
                + "  " + item.text() + "\n"
                + "  证据: " + evidenceLabel(item.evidenceSequences()) + "\n";
    }

    /**
     * 格式化证据序号列表。
     *
     * @param sequences 证据序号
     * @return 形如 {@code #1, #2} 的文本，空列表返回 {@code （无）}
     */
    static String evidenceLabel(List<Long> sequences) {
        if (sequences.isEmpty()) {
            return "（无）";
        }
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < sequences.size(); index++) {
            if (index > 0) {
                text.append(", ");
            }
            text.append('#').append(sequences.get(index));
        }
        return text.toString();
    }

    /**
     * 格式化适用范围标签。
     *
     * @param scope 适用范围
     * @return {@code shared} 或 {@code workspace:<路径>}
     */
    static String scopeLabel(Scope scope) {
        return scope.workspace().map(path -> "workspace:" + path).orElse("shared");
    }

    /**
     * 格式化覆盖范围。
     *
     * @param ranges 覆盖区间
     * @return 多行文本
     */
    static String coverage(List<HistoryRange> ranges) {
        if (ranges.isEmpty()) {
            return "（尚无覆盖）\n";
        }
        StringBuilder text = new StringBuilder();
        for (HistoryRange range : ranges) {
            text.append("- ").append(range.sessionId()).append(" #").append(range.afterEvidenceSequence())
                    .append("..#").append(range.throughEvidenceSequence()).append('\n');
        }
        return text.toString();
    }
}
