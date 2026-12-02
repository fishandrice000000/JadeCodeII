package com.jadecode.harness.task;

import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
        Map<String, SummaryMaterial> summaries = new LinkedHashMap<>();
        for (SummaryMaterial material : context.summaries()) {
            String id = TaskMaterialIds.rollout(material.request().id());
            if (summaries.put(id, material) != null) {
                throw new IllegalArgumentException("rollout 摘要材料重复: " + id);
            }
        }
        Map<String, MemoryNote> notes = new LinkedHashMap<>();
        for (MemoryNote note : context.notes()) {
            String id = TaskMaterialIds.note(note.toolCallId());
            if (notes.put(id, note) != null) {
                throw new IllegalArgumentException("候选笔记材料重复: " + id);
            }
        }
        Set<String> known = new HashSet<>(summaries.keySet());
        known.addAll(notes.keySet());
        for (String materialId : reviewed) {
            if (!known.contains(materialId)) {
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
        Set<Long> baselineEvidence = new HashSet<>();
        Map<Long, Set<Scope>> baselineEvidenceScopes = new HashMap<>();
        for (MemoryItem item : context.base().memory()) {
            baselineEvidence.addAll(item.evidenceSequences());
            for (Long sequence : item.evidenceSequences()) {
                baselineEvidenceScopes.computeIfAbsent(sequence, ignored -> new HashSet<>())
                        .add(item.scope());
            }
        }
        Map<String, Set<Long>> materialEvidence = new HashMap<>();
        Map<String, Map<Long, Set<Scope>>> materialEvidenceScopes = new HashMap<>();
        for (Map.Entry<String, SummaryMaterial> entry : summaries.entrySet()) {
            Set<Long> evidence = new HashSet<>();
            Map<Long, Set<Scope>> scopes = new HashMap<>();
            for (MemoryFact item : entry.getValue().summary().items()) {
                evidence.addAll(item.evidenceSequences());
                for (Long sequence : item.evidenceSequences()) {
                    scopes.computeIfAbsent(sequence, ignored -> new HashSet<>()).add(item.scope());
                }
            }
            materialEvidence.put(entry.getKey(), evidence);
            materialEvidenceScopes.put(entry.getKey(), scopes);
        }
        for (Map.Entry<String, MemoryNote> entry : notes.entrySet()) {
            MemoryFact candidate = entry.getValue().candidate();
            materialEvidence.put(entry.getKey(), Set.copyOf(candidate.evidenceSequences()));
            Map<Long, Set<Scope>> scopes = new HashMap<>();
            for (Long sequence : candidate.evidenceSequences()) {
                scopes.computeIfAbsent(sequence, ignored -> new HashSet<>()).add(candidate.scope());
            }
            materialEvidenceScopes.put(entry.getKey(), scopes);
        }
        Set<Path> workspaces = new HashSet<>();
        for (MemoryItem item : context.base().memory()) {
            item.scope().workspace().ifPresent(workspaces::add);
        }
        for (SummaryMaterial material : context.summaries()) {
            workspaces.add(material.workspace().toAbsolutePath().normalize());
            for (MemoryFact item : material.summary().items()) {
                item.scope().workspace().ifPresent(workspaces::add);
            }
        }
        for (MemoryNote note : context.notes()) {
            note.candidate().scope().workspace().ifPresent(workspaces::add);
        }
        Set<String> sourceMaterials = new LinkedHashSet<>();
        for (MemoryEdit edit : submission.edits()) {
            String change = TaskCurationPrompts.scopeLabel(edit.scope()) + " / " + edit.topic();
            edit.scope().workspace().ifPresent(workspace -> {
                if (!workspaces.contains(workspace.toAbsolutePath().normalize())) {
                    throw new IllegalArgumentException(change + " 的作用域不在本轮已知 Workspace 中");
                }
            });
            Set<Long> allowed = new HashSet<>(baselineEvidence);
            for (String materialId : edit.sourceMaterials()) {
                if (!known.contains(materialId)) {
                    throw new IllegalArgumentException(
                            change + ".sourceMaterials: " + DIAGNOSTICS.unknownMaterial(materialId));
                }
                if (!reviewed.contains(materialId)) {
                    throw new IllegalArgumentException(change + ".sourceMaterials 未列入 reviewedMaterials: " + materialId
                            + "。请用 read_material 核对正文，再填写已审阅材料。");
                }
                allowed.addAll(materialEvidence.getOrDefault(materialId, Set.of()));
                sourceMaterials.add(materialId);
            }
            List<Long> unsupported = edit.evidenceSequences().stream().filter(sequence -> !allowed.contains(sequence))
                    .toList();
            if (!unsupported.isEmpty()) {
                throw new IllegalArgumentException(DIAGNOSTICS.unsupportedEvidence(change, unsupported,
                        edit.sourceMaterials()));
            }
            validateScopeSupport(edit, baselineEvidenceScopes, materialEvidenceScopes);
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
     * 按本次改动实际引用的基线条目和来源材料校验作用域。
     * 共享结论必须引用共享范围内的明确依据；Workspace 结论需要该 Workspace 或共享依据。
     * 未列入 sourceMaterials 的材料，即使含有相同证据序号，也不参与作用域判断。
     *
     * @param edit 待校验改动
     * @param baselineEvidenceScopes 基线证据序号到条目作用域的索引
     * @param materialEvidenceScopes 材料证据序号到条目作用域的索引
     * @throws IllegalArgumentException 作用域缺少适用依据
     */
    private static void validateScopeSupport(MemoryEdit edit, Map<Long, Set<Scope>> baselineEvidenceScopes,
            Map<String, Map<Long, Set<Scope>>> materialEvidenceScopes) {
        Set<Scope> scopes = new HashSet<>();
        for (Long sequence : edit.evidenceSequences()) {
            scopes.addAll(baselineEvidenceScopes.getOrDefault(sequence, Set.of()));
            for (String materialId : edit.sourceMaterials()) {
                Map<Long, Set<Scope>> materialScopes = materialEvidenceScopes.get(materialId);
                if (materialScopes != null) {
                    scopes.addAll(materialScopes.getOrDefault(sequence, Set.of()));
                }
            }
        }
        if (edit.scope().workspace().isEmpty()) {
            if (scopes.stream().noneMatch(scope -> scope.workspace().isEmpty())) {
                throw new IllegalArgumentException("共享记忆缺少共享范围内的明确依据: " + edit.topic());
            }
            return;
        }
        Path workspace = edit.scope().workspace().orElseThrow().toAbsolutePath().normalize();
        boolean supported = scopes.stream().anyMatch(scope -> scope.workspace().isEmpty()
                || scope.workspace().orElseThrow().toAbsolutePath().normalize().equals(workspace));
        if (!supported) {
            throw new IllegalArgumentException("Workspace 记忆缺少适用于该 Workspace 的依据: " + workspace + " / " + edit.topic());
        }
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
