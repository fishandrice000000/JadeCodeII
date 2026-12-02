package com.jadecode.harness.task;

import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 校验 Memory Curator 的提交并把显式改动应用到冻结基线。
 * 校验材料身份、已审阅集合、Workspace 归属、证据来源、条目目标和最终唯一性。
 * 提交无效时抛出 {@link IllegalArgumentException}，调用方保持基线、材料和版本不变。
 */
public final class TaskCurationValidator {

    /** 生成模型可据此修正调用的错误回执。 */
    private static final TaskCurationDiagnostics DIAGNOSTICS = new StandardTaskCurationDiagnostics();

    /** 工具类隐藏构造器。 */
    private TaskCurationValidator() {
    }

    /**
     * 校验一次提交并生成可发布的完整记忆。
     *
     * @param context 本轮冻结的基线和材料
     * @param submission 待校验的提交
     * @param presentedMaterials 已随提交前的模型请求呈现正文的材料标识；为空时只校验提交声明的审阅集合
     * @param maxEdits 单次提交允许的最大改动条数，零表示不限制
     * @return 校验后的发布计划
     * @throws IllegalArgumentException 提交无效
     */
    public static CurationPlan validate(CurationContext context, CurationSubmission submission,
            Set<String> presentedMaterials, int maxEdits) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(submission, "submission");
        if (submission.baselineVersion() != context.base().version()) {
            throw new IllegalArgumentException("提交基线版本已过期: " + submission.baselineVersion()
                    + "，当前基线 " + context.base().version());
        }
        if (maxEdits > 0 && submission.edits().size() > maxEdits) {
            throw new IllegalArgumentException("草稿改动 " + submission.edits().size() + " 条，上限 " + maxEdits
                    + "，还需减少 " + (submission.edits().size() - maxEdits) + " 条改动");
        }
        List<String> reviewed = distinct(submission.reviewedMaterials(), "材料");
        if (submission.edits().isEmpty() && reviewed.isEmpty()) {
            throw new IllegalArgumentException("提交至少需要一项改动或一份已审阅材料");
        }
        TaskCurationEvidence evidence = new TaskCurationEvidence(context);
        for (String materialId : reviewed) {
            if (!evidence.containsMaterial(materialId)) {
                throw new IllegalArgumentException(DIAGNOSTICS.unknownMaterial(materialId));
            }
        }
        if (presentedMaterials != null) {
            for (String materialId : reviewed) {
                if (!presentedMaterials.contains(materialId)) {
                    throw new IllegalArgumentException("材料正文尚未随模型请求呈现，不能标记为已审阅: " + materialId);
                }
            }
        }
        Set<String> sourceMaterials = new LinkedHashSet<>();
        for (MemoryEdit edit : submission.edits()) {
            String change = TaskCurationPrompts.scopeLabel(edit.scope()) + " / " + edit.topic();
            if (!evidence.containsScope(edit.scope())) {
                throw new IllegalArgumentException(change + " 的作用域不在本轮已知 Workspace 中");
            }
            for (String materialId : edit.sourceMaterials()) {
                if (!evidence.containsMaterial(materialId)) {
                    throw new IllegalArgumentException(
                            change + ".sourceMaterials: " + DIAGNOSTICS.unknownMaterial(materialId));
                }
                if (!reviewed.contains(materialId)) {
                    throw new IllegalArgumentException(change + ".sourceMaterials 未列入 reviewedMaterials: " + materialId
                            + "。请用 read_material 核对正文，再填写已审阅材料。");
                }
                sourceMaterials.add(materialId);
            }
            TaskCurationEvidence.Support support = evidence.check(edit, edit.sourceMaterials());
            if (!support.missing().isEmpty()) {
                throw new IllegalArgumentException(DIAGNOSTICS.unsupportedEvidence(change, support.missing(),
                        edit.sourceMaterials()));
            }
            if (!support.scopeSupported()) {
                if (edit.scope().workspace().isEmpty()) {
                    throw new IllegalArgumentException("共享记忆缺少共享范围内的明确依据: " + edit.topic());
                }
                throw new IllegalArgumentException("Workspace 记忆缺少适用于该 Workspace 的依据: " + change);
            }
        }
        List<MemoryItem> memory;
        try {
            memory = TaskMemoryEditor.apply(context.base().memory(), submission.edits());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("记忆改动无效: " + invalid.getMessage(), invalid);
        }
        List<String> completedRollouts = new ArrayList<>();
        List<String> incorporatedNotes = new ArrayList<>();
        List<String> reviewedNotes = new ArrayList<>();
        for (String materialId : reviewed) {
            if (TaskMaterialIds.isRollout(materialId)) {
                completedRollouts.add(TaskMaterialIds.requestId(materialId));
            } else if (TaskMaterialIds.isNote(materialId)) {
                if (sourceMaterials.contains(materialId)) {
                    incorporatedNotes.add(TaskMaterialIds.toolCallId(materialId));
                } else {
                    reviewedNotes.add(TaskMaterialIds.toolCallId(materialId));
                }
            } else {
                throw new IllegalArgumentException("未知的材料类型: " + materialId);
            }
        }
        return new CurationPlan(memory, List.copyOf(submission.edits()), completedRollouts, incorporatedNotes,
                reviewedNotes);
    }

    /**
     * 校验并去重一组材料或记录标识。
     *
     * @param values 待校验标识
     * @param label 错误信息中的对象名称
     * @return 按原顺序排列的去重标识
     * @throws IllegalArgumentException 存在空白或重复项
     */
    private static List<String> distinct(List<String> values, String label) {
        Set<String> seen = new HashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(label + "标识不能为空白");
            }
            if (!seen.add(value)) {
                throw new IllegalArgumentException(label + "标识重复: " + value);
            }
        }
        return List.copyOf(values);
    }

    /**
     * 描述一次已校验的发布计划。
     *
     * @param memory 应用改动后的完整记忆
     * @param edits 已校验的显式改动
     * @param completedRolloutIds 本次计入覆盖的 rollout 请求 ID
     * @param incorporatedNoteIds 本次采用的笔记调用 ID
     * @param reviewedNoteIds 本次已审阅但未采用的笔记调用 ID
     */
    public record CurationPlan(List<MemoryItem> memory, List<MemoryEdit> edits,
            List<String> completedRolloutIds, List<String> incorporatedNoteIds,
            List<String> reviewedNoteIds) {

        /**
         * 保存发布计划。
         *
         * @param memory 应用改动后的完整记忆
         * @param edits 已校验的显式改动
         * @param completedRolloutIds 本次计入覆盖的 rollout 请求 ID
         * @param incorporatedNoteIds 本次采用的笔记调用 ID
         * @param reviewedNoteIds 本次已审阅但未采用的笔记调用 ID
         */
        public CurationPlan {
            memory = List.copyOf(memory);
            edits = List.copyOf(edits);
            completedRolloutIds = List.copyOf(completedRolloutIds);
            incorporatedNoteIds = List.copyOf(incorporatedNoteIds);
            reviewedNoteIds = List.copyOf(reviewedNoteIds);
        }
    }
}
