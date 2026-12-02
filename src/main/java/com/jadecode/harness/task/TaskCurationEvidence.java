package com.jadecode.harness.task;

import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按本轮冻结基线和材料索引证据，用相同的来源与作用域规则检查编辑和提交。 */
final class TaskCurationEvidence {

    /** 基线中每个证据号出现过的作用域。 */
    private final Map<Long, Set<Scope>> baseline = new HashMap<>();

    /** 各份冻结材料中每个证据号出现过的作用域。 */
    private final Map<String, Map<Long, Set<Scope>>> materials = new LinkedHashMap<>();

    /** 本轮基线、材料来源或事实条目中出现的 Workspace。 */
    private final Set<Path> workspaces = new HashSet<>();

    /**
     * 从基线、rollout 摘要和候选笔记收集证据号及作用域。
     *
     * @param context 本轮冻结输入
     * @throws IllegalArgumentException 同一份材料在冻结输入中重复出现
     */
    TaskCurationEvidence(CurationContext context) {
        for (MemoryItem item : context.base().memory()) {
            index(baseline, item.scope(), item.evidenceSequences());
        }
        for (SummaryMaterial material : context.summaries()) {
            String id = TaskMaterialIds.rollout(material.request().id());
            workspaces.add(material.workspace().toAbsolutePath().normalize());
            addMaterial(id, material.summary().items());
        }
        for (MemoryNote note : context.notes()) {
            addMaterial(TaskMaterialIds.note(note.toolCallId()), List.of(note.candidate()));
        }
    }

    /**
     * 为材料内每条事实登记证据。空摘要也占有独立的材料标识。
     *
     * @param id 本轮材料标识
     * @param facts 材料中的全部事实
     * @throws IllegalArgumentException 该标识已经登记
     */
    private void addMaterial(String id, List<MemoryFact> facts) {
        Map<Long, Set<Scope>> byNumber = new HashMap<>();
        if (materials.putIfAbsent(id, byNumber) != null) {
            String kind = TaskMaterialIds.isRollout(id) ? "rollout 摘要" : "候选笔记";
            throw new IllegalArgumentException(kind + "材料重复: " + id);
        }
        for (MemoryFact fact : facts) {
            index(byNumber, fact.scope(), fact.evidenceSequences());
        }
    }

    /**
     * 将条目的作用域登记到每个证据号下，同时收集其 Workspace。
     *
     * @param byNumber 基线或单份材料的证据索引
     * @param scope 条目作用域
     * @param sequences 条目证据号
     */
    private void index(Map<Long, Set<Scope>> byNumber, Scope scope, List<Long> sequences) {
        scope.workspace().ifPresent(workspaces::add);
        for (Long sequence : sequences) {
            byNumber.computeIfAbsent(sequence, ignored -> new HashSet<>()).add(scope);
        }
    }

    /**
     * 判断某标识是否属于本轮冻结材料。
     *
     * @param id 材料标识
     * @return 冻结材料中存在该标识时为真
     */
    boolean containsMaterial(String id) {
        return materials.containsKey(id);
    }

    /**
     * 判断一个条目作用域是否属于本轮 Task。
     *
     * @param scope 条目作用域
     * @return 共享范围或本轮已知 Workspace 时为真
     */
    boolean containsScope(Scope scope) {
        return scope.workspace().isEmpty() || workspaces.contains(scope.workspace().orElseThrow());
    }

    /**
     * 检查各个证据号的归属，并按所有已引用证据共同检查目标作用域。
     *
     * @param edit 待检查的净改动
     * @param sources 该改动明确引用并可用的材料
     * @return 无来源的证据号和目标作用域是否有依据
     */
    Support check(MemoryEdit edit, Collection<String> sources) {
        List<Long> missing = new ArrayList<>();
        boolean scopeSupported = false;
        for (long number : edit.evidenceSequences()) {
            Set<Scope> scopes = new HashSet<>(baseline.getOrDefault(number, Set.of()));
            for (String id : sources) {
                scopes.addAll(materials.get(id).getOrDefault(number, Set.of()));
            }
            if (scopes.isEmpty()) {
                missing.add(number);
            }
            if (supports(edit.scope(), scopes)) {
                scopeSupported = true;
            }
        }
        return new Support(List.copyOf(missing), scopeSupported);
    }

    /**
     * 检查已引用证据所在的范围能否支持目标，Workspace 也可使用共享依据。
     *
     * @param target 待编辑条目的作用域
     * @param scopes 证据实际出现的作用域
     * @return 存在共享依据或与目标相同的依据时为真
     */
    private static boolean supports(Scope target, Set<Scope> scopes) {
        return scopes.contains(Scope.shared()) || scopes.contains(target);
    }

    /**
     * 为单个净改动生成来源提醒。只从已向模型完整呈现的材料中查找候选。
     *
     * @param edit 本次保存后该主题的净改动
     * @param presented 当前模型请求已经收到完整正文的材料
     * @return 需追加到成功回执的各条提醒，依据齐全时为空
     */
    List<String> advice(MemoryEdit edit, Set<String> presented) {
        List<String> issues = new ArrayList<>();
        List<String> available = edit.sourceMaterials().stream().filter(presented::contains).toList();
        for (String id : edit.sourceMaterials()) {
            if (!containsMaterial(id)) {
                issues.add("sourceMaterials 中的 " + id + " 不属于本轮冻结材料，请用 list_materials 核对材料 ID。");
            } else if (!presented.contains(id)) {
                issues.add("sourceMaterials 中的 " + id + " 尚未随模型请求完整呈现，请核对材料 ID 并用 read_material 读完正文。");
            }
        }
        Support support = check(edit, available);
        if (support.missing().isEmpty() && support.scopeSupported()) {
            return issues;
        }
        List<String> visible = materials.keySet().stream().filter(presented::contains).toList();
        Map<List<String>, List<String>> groups = new LinkedHashMap<>();
        for (long number : support.missing()) {
            List<String> candidates = visible.stream().filter(id -> materials.get(id).containsKey(number)).toList();
            groups.computeIfAbsent(candidates, ignored -> new ArrayList<>()).add("#" + number);
        }
        for (var group : groups.entrySet()) {
            String numbers = String.join("、", group.getValue());
            if (group.getKey().isEmpty()) {
                issues.add(numbers + " 在基线和已读材料中均找不到来源，请核对证据号或用 read_material 核对原材料。");
            } else {
                issues.add(numbers + " 缺少来源。已读材料 " + String.join("、", group.getKey())
                        + " 含有这些证据号，请核对并填写 sourceMaterials。");
            }
        }
        if (!support.scopeSupported()) {
            List<String> candidates = visible.stream().filter(id -> edit.evidenceSequences().stream()
                    .anyMatch(n -> supports(edit.scope(), materials.get(id).getOrDefault(n, Set.of())))).toList();
            // 若某一组的任一候选都能同时解决作用域问题，上面的来源提醒已给足信息。
            boolean covered = groups.keySet().stream().anyMatch(ids -> !ids.isEmpty() && candidates.containsAll(ids));
            if (candidates.isEmpty()) {
                issues.add("这些证据在基线和已读材料中缺少支持目标作用域的依据，请核对作用域和证据号。");
            } else if (!covered) {
                issues.add("已引用的依据未支持目标作用域。请核对已读材料 " + String.join("、", candidates)
                        + "，并在 sourceMaterials 中填写适用的来源。");
            }
        }
        return issues;
    }

    /**
     * 汇总一项编辑的证据判定。
     *
     * @param missing 基线和可用的已声明材料均未收录的证据号
     * @param scopeSupported 引用的全部证据中是否有依据适用于目标作用域
     */
    record Support(List<Long> missing, boolean scopeSupported) {
    }
}
