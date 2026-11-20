package com.jadecode.harness.verifier;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.util.List;
import java.util.Optional;

/** 管理每次正式验收的独立历史、配额和原子阶段切换。 */
public interface VerificationStore {

    /**
     * 在验收副本准备完成后，原子保存验收记录、副本、提交动作的成功结果，并将原 run 切到验收阶段。
     * 每次受理固定一份独立额度，额度以 Executor 获准的总额度为依据，数值与 Executor 额度区分。
     * 同一提交动作重复受理时返回原验收。事务提交后 Runtime 才启动 Verifier。
     *
     * @param verification 当前提交的目标、要求来源、可用副本和已配置的 Verifier 额度
     * @param submissionResult 可与验收一同持久化的成功工具结果，对应原提交调用
     * @return 已受理的验收记录
     * @throws java.util.NoSuchElementException 原 run 或提交调用不存在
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
    Optional<ModelProgress> readLatestModelProgress(String verificationId);

    /**
     * 统计该次验收已经提交的完整模型回复，以同一计数在重启后继续检查额度。
     *
     * @param verificationId 正式验收 ID
     * @return 该次验收已消耗的回复额度
     * @throws java.util.NoSuchElementException 验收不存在
     */
    int countCommittedReplies(String verificationId);

    /**
     * 在同一事务提交报告，分配原始证据序号，并推进原 run。
     * 未通过时回到工作阶段。通过时在事务内检查待处理的用户补充，
     * 有补充则回到工作阶段，否则提交完成并释放资格。
     * 同一次验收的相同报告重交时返回原提交结果。
     *
     * @param report 对当前正式验收及其交付目标作出的结论
     * @return 报告和本次提交后的 run 状态
     * @throws java.util.NoSuchElementException 验收不存在
     * @throws IllegalStateException 报告与已提交结果冲突，或验收已经失去推进原 run 的资格
     */
    ReportCommit commitReport(VerificationReport report);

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
     */
    record VerificationRun(String id, String runId, String submissionToolCallId, Delivery delivery,
            List<String> requirementMessageIds, Copy copy, int replyLimit) {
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
    }

    /**
     * 表示原子提交验收报告及推进原 run 后的结果。
     *
     * @param report 已持久化的独立验收报告和可比较的证据序号
     * @param run 同一次提交保存的 run 状态
     */
    record ReportCommit(Evidence<VerificationReport> report, Run run) {
    }
}
