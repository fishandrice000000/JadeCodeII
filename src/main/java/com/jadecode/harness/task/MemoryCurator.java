package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 使用受限工具阅读本轮基线、材料并提交显式记忆改动。 */
public interface MemoryCurator {

    /**
     * 对本轮冻结的基线和材料执行一次有界整理。提交无效时返回空值，材料保持待处理。
     *
     * @param context 冻结的基线、rollout 摘要和候选笔记
     * @return 已通过 Harness 校验的提交，未提交或额度耗尽时为空
     * @throws InterruptedException 模型调用被中断
     */
    Optional<CurationSubmission> curate(CurationContext context) throws InterruptedException;

    /**
     * 保存一轮 Memory Curator 的冻结输入。
     *
     * @param base 本轮冻结的 Task 基线
     * @param summaries 本轮可见的 rollout 摘要及其来源
     * @param notes 本轮可见的候选笔记
     */
    record CurationContext(TaskSnapshot base, List<SummaryMaterial> summaries, List<MemoryNote> notes) {

        /**
         * 保存冻结输入。
         *
         * @param base 本轮冻结的 Task 基线
         * @param summaries 本轮可见的 rollout 摘要及其来源
         * @param notes 本轮可见的候选笔记
         */
        public CurationContext {
            Objects.requireNonNull(base, "base");
            summaries = List.copyOf(summaries);
            notes = List.copyOf(notes);
        }
    }

    /**
     * 保存一份 rollout 摘要及其来源。
     *
     * @param request 摘要对应的 rollout 请求
     * @param workspace 来源 Session 的 Workspace
     * @param summary 已保存的摘要
     */
    record SummaryMaterial(RolloutRequest request, Path workspace, RolloutSummary summary) {

        /**
         * 保存摘要材料。
         *
         * @param request 摘要对应的 rollout 请求
         * @param workspace 来源 Session 的 Workspace
         * @param summary 已保存的摘要
         */
        public SummaryMaterial {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(workspace, "workspace");
            Objects.requireNonNull(summary, "summary");
        }
    }

    /**
     * 表示 Memory Curator 已通过工具提交的显式改动。
     *
     * @param baselineVersion 提交时依据的基线版本
     * @param edits 显式记忆改动
     * @param reviewedMaterials 本轮实际审阅的材料标识
     */
    record CurationSubmission(long baselineVersion, List<MemoryEdit> edits, List<String> reviewedMaterials) {

        /**
         * 保存一次提交。
         *
         * @param baselineVersion 提交时依据的基线版本
         * @param edits 显式记忆改动
         * @param reviewedMaterials 本轮实际审阅的材料标识
         * @throws IllegalArgumentException 基线版本小于一
         */
        public CurationSubmission {
            edits = List.copyOf(edits);
            reviewedMaterials = List.copyOf(reviewedMaterials);
            if (baselineVersion < 1) {
                throw new IllegalArgumentException("Curation baseline version starts at one");
            }
        }
    }
}
