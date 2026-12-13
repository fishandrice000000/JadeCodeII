package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskCurationValidator.CurationPlan;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用固定材料核对 Memory Curator 提交的材料、证据、作用域和条目校验。
 */
class TaskCurationValidatorTest {

    /** 临时目录，用于生成稳定的 Workspace 路径。 */
    @TempDir
    Path folder;

    /**
     * 仅由单个 Workspace 证据支持的共享改动被拒绝。
     */
    @Test
    void rejectsSharedEditBackedOnlyByLocalEvidence() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("共享结论", Scope.shared(), "核对适用范围时读", "适用于所有 Workspace", List.of(2L),
                        List.of(material))),
                List.of(material));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(material), 0));
        assertTrue(failure.getMessage().contains("共享"));
    }

    /**
     * 由对应 Workspace 证据支持的局部改动可以提交。
     */
    @Test
    void acceptsWorkspaceEditBackedByLocalEvidence() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("后端状态", Scope.of(workspaceA()), "核对适用范围时读", "通过", List.of(2L),
                        List.of(material))),
                List.of(material));
        CurationPlan plan = TaskCurationValidator.validate(context, submission, Set.of(material), 0);
        assertEquals(1, plan.memory().size());
        assertEquals(List.of("rollout-a"), plan.completedRolloutIds());
        assertEquals(List.of(), plan.reviewedNoteIds());
    }

    /**
     * 两个 Workspace 的局部证据不能仅因数量而支持共享结论。
     */
    @Test
    void rejectsSharedEditBackedByTwoWorkspaces() {
        CurationContext context = context();
        String first = TaskMaterialIds.rollout("rollout-a");
        String second = TaskMaterialIds.rollout("rollout-b");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("共同结论", Scope.shared(), "核对适用范围时读", "两个 Workspace 一致", List.of(2L, 4L),
                        List.of(first, second))),
                List.of(first, second));
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(first, second), 0));
    }

    /**
     * 未读取、未引用的共享材料不能借用其作用域支持共享改动。
     */
    @Test
    void rejectsSharedEditBackedByUnreferencedSharedMaterial() {
        Path workspace = workspaceA();
        MemoryItem backend = new MemoryItem("后端状态", Scope.of(workspace), "配置发件人时读", "后端需要固定发件人", List.of(2L));
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("测试目标", List.of()),
                List.of(backend), List.of());
        RolloutRequest request = new RolloutRequest("rollout-a", "task-1",
                new HistoryRange("session-a", 0, 2), 1, 200, false);
        RolloutSummary summary = new RolloutSummary("rollout-a",
                List.of(new MemoryFact("共享配置", Scope.shared(), "整个 Task 使用固定发件人", List.of(2L))));
        CurationContext context = new CurationContext(base,
                List.of(new SummaryMaterial(request, workspace, summary)), List.of());
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("共享配置", Scope.shared(), "核对适用范围时读", "整个 Task 使用固定发件人", List.of(2L),
                        List.of())),
                List.of());
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(), 0));
    }

    /**
     * 共享材料中的共享条目可以直接支持共享改动。
     */
    @Test
    void acceptsSharedEditBackedBySharedMaterialItem() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("共享事实", Scope.shared(), "核对适用范围时读", "适用于所有 Workspace", List.of(3L),
                        List.of(material))),
                List.of(material));
        CurationPlan plan = TaskCurationValidator.validate(context, submission, Set.of(material), 0);
        assertEquals(1, plan.memory().size());
    }

    /**
     * 同一身份在一次提交中被操作多次时整份拒绝。
     */
    @Test
    void rejectsDuplicateTargetEdits() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("重复", Scope.of(workspaceA()), "核对适用范围时读", "新增", List.of(2L), List.of(material)),
                        MemoryEdit.remove("重复", Scope.of(workspaceA()), "移除", List.of(2L), List.of(material))),
                List.of(material));
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(material), 0));
    }

    /**
     * 材料正文未呈现时不能标记为已审阅。
     */
    @Test
    void rejectsUnreadReviewedMaterial() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1, List.of(), List.of(material));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(), 0));
        assertTrue(failure.getMessage().contains("呈现"));
    }

    /**
     * 引用未列入已审阅集合的材料时整份拒绝。
     */
    @Test
    void rejectsEvidenceFromUnreviewedMaterial() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        CurationSubmission submission = new CurationSubmission(1,
                List.of(MemoryEdit.add("后端状态", Scope.of(workspaceA()), "核对适用范围时读", "通过", List.of(2L),
                        List.of(material))),
                List.of());
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, submission, Set.of(material), 0));
    }

    /**
     * 核对提交校验返回的完整证据定位与缺失目标提示。
     */
    @Test
    void explainsUnsupportedEvidenceAndMissingEditTarget() {
        CurationContext context = context();
        String material = TaskMaterialIds.rollout("rollout-a");
        var unsupported = new CurationSubmission(1,
                List.of(MemoryEdit.add("共享事实", Scope.shared(), "核对时读", "正文", List.of(99L),
                        List.of(material))),
                List.of(material));
        var evidenceFailure = assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, unsupported, Set.of(material), 0));
        assertEquals("shared / 共享事实 的 evidenceSequences 引用了未呈现的证据 [99]，sourceMaterials=[rollout:rollout-a]。"
                + "请用 read_task_memory 核对基线，或用 read_material 核对材料。", evidenceFailure.getMessage());

        var missing = new CurationSubmission(1,
                List.of(MemoryEdit.remove("缺少的主题", Scope.shared(), "移除", List.of(3L), List.of(material))),
                List.of(material));
        var missingFailure = assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, missing, Set.of(material), 0));
        assertEquals("记忆改动无效: 记忆条目不存在，topic=缺少的主题，scope=shared。请用 read_task_memory 核对基线目标。",
                missingFailure.getMessage());
    }

    /**
     * 提交基线版本过期或没有任何改动与材料时拒绝。
     */
    @Test
    void rejectsStaleBaselineAndEmptySubmission() {
        CurationContext context = context();
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, new CurationSubmission(2, List.of(), List.of()),
                        Set.of(), 0));
        assertThrows(IllegalArgumentException.class,
                () -> TaskCurationValidator.validate(context, new CurationSubmission(1, List.of(), List.of()),
                        Set.of(), 0));
    }

    /**
     * 构造包含两个 Workspace 摘要材料的空基线。
     *
     * @return Curator 输入
     */
    private CurationContext context() {
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("测试目标", List.of()),
                List.of(), List.of());
        RolloutRequest firstRequest = new RolloutRequest("rollout-a", "task-1",
                new HistoryRange("session-a", 0, 2), 1, 200, false);
        RolloutSummary firstSummary = new RolloutSummary("rollout-a", List.of(
                new MemoryFact("后端状态", Scope.of(workspaceA()), "通过", List.of(2L)),
                new MemoryFact("共享事实", Scope.shared(), "适用于所有 Workspace", List.of(3L))));
        RolloutRequest secondRequest = new RolloutRequest("rollout-b", "task-1",
                new HistoryRange("session-b", 0, 4), 1, 200, false);
        RolloutSummary secondSummary = new RolloutSummary("rollout-b",
                List.of(new MemoryFact("前端状态", Scope.of(workspaceB()), "通过", List.of(4L))));
        return new CurationContext(base,
                List.of(new SummaryMaterial(firstRequest, workspaceA(), firstSummary),
                        new SummaryMaterial(secondRequest, workspaceB(), secondSummary)),
                List.of());
    }

    /**
     * 返回第一个测试 Workspace。
     *
     * @return Workspace 路径
     */
    private Path workspaceA() {
        return folder.resolve("workspace-a").toAbsolutePath().normalize();
    }

    /**
     * 返回第二个测试 Workspace。
     *
     * @return Workspace 路径
     */
    private Path workspaceB() {
        return folder.resolve("workspace-b").toAbsolutePath().normalize();
    }
}
