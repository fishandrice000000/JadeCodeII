package com.jadecode.harness.task;

import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 从有界执行记录提炼可用于 Task 更新的 rollout 摘要。 */
public interface TaskMemoryExtractor {

    /**
     * 从请求区间的已提交 History 和实际验收证据提炼语义记忆。
     * 每项结论关联其适用范围和原始证据序号，供后续跨 Session 合并。
     *
     * @param request 待处理的持久 rollout 请求
     * @param context 提炼所用的 Task 基线、来源 Workspace、History 和验收报告
     * @return 该区间的提炼结果，提炼失败时为空且请求仍待处理
     * @throws InterruptedException 提炼期间执行线程被中断
     */
    Optional<RolloutSummary> summarize(RolloutRequest request, RolloutContext context) throws InterruptedException;

    /**
     * 表示一次提炼所需的已提交材料。
     *
     * @param base 提炼开始时的 Task 已发布版本，用于复用已有主题和共享定义
     * @param workspace 来源 Session 的 Workspace，用于确定默认适用范围
     * @param history 按请求区间读取的原始会话证据
     * @param reports 适用于该区间的已提交验收报告及证据序号
     */
    record RolloutContext(TaskSnapshot base, Path workspace, SessionHistory history,
            List<Evidence<VerificationReport>> reports) {

        /**
         * 保存一次提炼材料。
         *
         * @param base 提炼开始时的 Task 已发布版本
         * @param workspace 来源 Session 的 Workspace
         * @param history 区间内的原始会话证据
         * @param reports 区间内的验收报告
         */
        public RolloutContext {
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(workspace, "workspace");
            Objects.requireNonNull(history, "history");
            reports = List.copyOf(reports);
        }
    }

    /**
     * 表示从一个来源区间成功提取的语义记忆。
     *
     * @param requestId 摘要对应的原 rollout 请求 ID
     * @param items 候选结论、适用范围和证据
     */
    record RolloutSummary(String requestId, List<MemoryItem> items) {

        /**
         * 保存一个区间的提炼结果。
         *
         * @param requestId 摘要对应的原 rollout 请求 ID
         * @param items 候选结论、适用范围和证据
         */
        public RolloutSummary {
            Objects.requireNonNull(requestId, "requestId");
            items = List.copyOf(items);
        }
    }
}
