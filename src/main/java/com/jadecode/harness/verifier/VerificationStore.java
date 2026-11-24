package com.jadecode.harness.verifier;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 管理每次正式验收的独立历史、配额、副本状态和原子阶段切换。
 * 验收记录在副本准备完成后受理，报告与报告动作的工具结果在确认 Verifier 执行停止后原子提交。
 */
public interface VerificationStore {

    /**
     * 在验收副本准备完成后，原子保存验收记录、副本、提交动作的成功结果，并将原 run 切到验收阶段。
     * 每次受理固定一份独立额度，额度以 Executor 获准的总额度为依据，数值与 Executor 额度区分。
     * 同一提交动作重复受理时返回原验收。事务提交后 Runtime 才启动 Verifier。
     *
     * @param verification 当前提交的目标、要求来源、可用副本和已配置的 Verifier 额度
     * @param submissionResult 与验收一同持久化的成功工具结果，对应原提交调用
     * @return 已受理的验收记录
     * @throws java.util.NoSuchElementException 原 run、提交调用或要求消息不存在
     * @throws IllegalArgumentException 提交调用不属于该 run、不是独占批次，或要求来源不符合约定
     * @throws IllegalStateException 当前 run 无法受理新验收，例如已有另一验收正在进行或已开始中止
     */
    VerificationRun accept(VerificationRun verification, ToolResult submissionResult);

    /**
     * 读取某个独占提交动作原先受理的验收。
     *
     * @param toolCallId 提交验收动作的持久 ID
     * @return 对应的验收，尚未完成受理时为空
     */
    Optional<VerificationRun> findBySubmission(String toolCallId);

    /**
     * 读取原 run 当前仍在进行的验收，供崩溃后使用同一副本和同一角色断点恢复。
     *
     * @param runId 原 run ID
     * @return 当前正式验收，没有在途验收时为空
     */
    Optional<VerificationRun> findActive(String runId);

    /**
     * 首次开始推进验收时登记实际开始时间。
     *
     * @param verificationId 正式验收 ID
     */
    void markVerifierRunStarted(String verificationId);

    /**
     * 读取原 run 最近一次受理的验收，包括已经提交报告或正在清理副本的验收。
     *
     * @param runId 原 run ID
     * @return 最近受理的验收，尚未受理过验收时为空
     */
    Optional<VerificationRun> findLatest(String runId);

    /**
     * 读取全部仍在进行的验收，供启动清理时保留这些验收副本。
     *
     * @return 尚未提交报告且未进入清理的验收，按受理顺序排列
     */
    List<VerificationRun> listActive();

    /**
     * 读取已经结束但副本尚未确认清理的验收。
     *
     * @return 待清理的验收，按受理顺序排列
     */
    List<VerificationRun> listPendingCleanup();

    /**
     * 把原 run 当前在途的验收标记为待清理。run 中止且没有提交报告时使用。
     * 重复调用保持幂等，已有报告的验收保持原报告记录。
     *
     * @param runId 原 run ID
     */
    void markActiveCleanupPending(String runId);

    /**
     * 在确认副本已经删除后标记该次验收的收尾完成。已标记的验收重复确认时保持幂等。
     *
     * @param verificationId 正式验收 ID
     */
    void markCopyCleaned(String verificationId);

    /**
     * 按单次正式验收的模型请求位置读取其独立历史。
     *
     * @param verificationId 正式验收 ID
     * @return 该次验收的模型回复及按调用位置排列的工具结果
     * @throws java.util.NoSuchElementException 验收不存在
     */
    List<ModelTurn> readHistory(String verificationId);

    /**
     * 读取该次验收位置最近的模型请求及其已提交断点，包括尚待取得回复的请求。
     *
     * @param verificationId 正式验收 ID
     * @return 最近请求的固定输入、尝试次数及完整回复，尚无请求时为空
     * @throws java.util.NoSuchElementException 验收不存在
     */
    Optional<ModelProgress> readLatestVerifierTurn(String verificationId);

    /**
     * 统计该次验收已经提交的完整模型回复，以同一计数在重启后继续检查额度。
     *
     * @param verificationId 正式验收 ID
     * @return 该次验收已消耗的回复额度
     * @throws java.util.NoSuchElementException 验收不存在
     */
    int countCommittedReplies(String verificationId);

    /**
     * 在同一事务提交报告、报告动作的工具结果，并推进原 run。
     * 未通过时回到工作阶段。通过时在事务内检查待处理的用户补充，
     * 有补充则回到工作阶段，否则提交完成并释放资格。
     * 同一次验收的相同报告重交时返回原提交结果。
     *
     * @param report 对当前正式验收及其交付目标作出的结论
     * @param reportResult 报告动作的最终工具结果，与报告同一事务保存
     * @return 报告和本次提交后的 run 状态
     * @throws java.util.NoSuchElementException 验收或报告调用不存在
     * @throws IllegalArgumentException 报告工具结果不属于该次验收或不是独占批次
     * @throws IllegalStateException 报告与已提交结果冲突，或验收已经失去推进原 run 的资格
     */
    ReportCommit commitReport(VerificationReport report, ToolResult reportResult);

    /**
     * 保存 Harness 在已受理验收中发现的环境故障。调用方在确认旧执行已停止后提交。
     * 同一事务保存失败报告、标记副本待清理、将原 run 切回工作阶段并通知 Executor。
     * 重复提交同一报告返回原报告记录。
     *
     * @param verificationId 正式验收 ID
     * @param summary 环境故障原因
     * @param evidence 可追溯到本次故障的执行信息
     * @return 已提交的失败报告与当前 run 状态
     * @throws java.util.NoSuchElementException 指定验收不存在
     * @throws IllegalArgumentException 报告说明或证据不符合报告契约
     * @throws IllegalStateException 已有不同报告，或验收已失去推进原 run 的资格
     */
    ReportCommit commitEnvironmentFailure(String verificationId, String summary, List<String> evidence);

    /**
     * 读取原 run 各次已结束验收的报告及其原始证据序号。
     *
     * @param runId 原 run ID
     * @return 按报告提交顺序排列的验收证据
     */
    List<Evidence<VerificationReport>> readReports(String runId);

    /**
     * 描述此次提交的交付目标。
     *
     * @param goal 提交时的交付目标
     * @param acceptanceCriteria 可用于独立检查的验收条件
     */
    record Delivery(String goal, List<String> acceptanceCriteria) {

        /**
         * 保存本次交付的目标和验收条件。
         *
         * @param goal 提交时的交付目标
         * @param acceptanceCriteria 可用于独立检查的验收条件
         * @throws IllegalArgumentException 目标为空白或验收条件含空白项
         */
        public Delivery {
            Objects.requireNonNull(goal, "goal");
            acceptanceCriteria = List.copyOf(acceptanceCriteria);
            if (goal.isBlank()) {
                throw new IllegalArgumentException("Delivery goal cannot be blank");
            }
            for (String criterion : acceptanceCriteria) {
                if (criterion == null || criterion.isBlank()) {
                    throw new IllegalArgumentException("Acceptance criteria cannot contain blank entries");
                }
            }
        }
    }

    /**
     * 保存与某次正式受理绑定的资料，供独立验收及崩溃续接使用。
     *
     * @param id 正式验收的持久 ID
     * @param runId 发起提交的原 run ID
     * @param submissionToolCallId 原提交动作的持久 ID
     * @param delivery 受理时确定的交付目标
     * @param requirementMessageIds 受理时确定且按会话顺序排列的用户要求来源
     * @param copy 用于此次验收的独立可写副本
     * @param replyLimit 本次 Verifier 的完整模型回复额度
     * @param deliveryGeneration 受理时 run 的交付代次
     */
    record VerificationRun(String id, String runId, String submissionToolCallId, Delivery delivery,
            List<String> requirementMessageIds, Copy copy, int replyLimit, long deliveryGeneration) {

        /**
         * 保存一次正式验收的完整受理资料。
         *
         * @param id 正式验收的持久 ID
         * @param runId 发起提交的原 run ID
         * @param submissionToolCallId 原提交动作的持久 ID
         * @param delivery 受理时确定的交付目标
         * @param requirementMessageIds 受理时确定且按会话顺序排列的用户要求来源
         * @param copy 用于此次验收的独立可写副本
         * @param replyLimit 本次 Verifier 的完整模型回复额度
         * @param deliveryGeneration 受理时 run 的交付代次
         * @throws IllegalArgumentException 额度、代次或要求来源不合法
         */
        public VerificationRun {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(submissionToolCallId, "submissionToolCallId");
            Objects.requireNonNull(delivery, "delivery");
            Objects.requireNonNull(copy, "copy");
            requirementMessageIds = List.copyOf(requirementMessageIds);
            if (replyLimit < 1) {
                throw new IllegalArgumentException("Verifier reply limit must be positive");
            }
            if (deliveryGeneration < 0) {
                throw new IllegalArgumentException("Delivery generation cannot be negative");
            }
        }
    }

    /**
     * 表示独立 Verifier 按原用户要求、交付目标和实际证据得出的结论。
     *
     * @param verificationId 报告所针对的正式验收 ID
     * @param passed 当前交付是否通过验收，环境故障导致无法判断时填 false
     * @param summary 结论及失败原因
     * @param evidence 支撑判断的实际测试结果、代码变更或环境故障信息
     */
    record VerificationReport(String verificationId, boolean passed, String summary, List<String> evidence) {

        /**
         * 保存一次结构化验收结论。
         *
         * @param verificationId 报告所针对的正式验收 ID
         * @param passed 当前交付是否通过验收
         * @param summary 结论及失败原因
         * @param evidence 支撑判断的实际测试结果、代码变更或环境故障信息
         * @throws IllegalArgumentException 验收 ID 为空、结论为空白或依据含空白项
         */
        public VerificationReport {
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(summary, "summary");
            evidence = List.copyOf(evidence);
            if (verificationId.isBlank() || summary.isBlank()) {
                throw new IllegalArgumentException("Verification report identity and summary cannot be blank");
            }
            for (String item : evidence) {
                if (item == null || item.isBlank()) {
                    throw new IllegalArgumentException("Verification evidence cannot contain blank entries");
                }
            }
        }
    }

    /**
     * 表示原子提交验收报告及推进原 run 后的结果。
     *
     * @param report 已持久化的独立验收报告和可比较的证据序号
     * @param run 同一次提交保存的 run 状态
     */
    record ReportCommit(Evidence<VerificationReport> report, Run run) {

        /**
         * 保存报告提交结果。
         *
         * @param report 已持久化的独立验收报告和可比较的证据序号
         * @param run 同一次提交保存的 run 状态
         */
        public ReportCommit {
            Objects.requireNonNull(report, "report");
            Objects.requireNonNull(run, "run");
        }
    }
}
