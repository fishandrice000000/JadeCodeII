package com.jadecode.harness.storage;

import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;

/**
 * 读取已提交的 Session History、原始证据及供交互端补读的提交位置。
 * 会话快照、区间读取和回放中的模型 turn 均来自 Executor。Verifier 的内部 turn 归属对应的验收 History。
 * 每次读取使用一致的已提交视图。证据序号用于跨 Session 比较原始证据的先后，
 * 回放游标用于定位同一 Session 的已提交更新。读取失败时抛出 {@link IllegalStateException}。
 */
public interface HistoryReader extends ShellLogReader {

    /**
     * 按 run、会话消息序号、模型请求位置和工具调用位置组织已提交的历史记录。
     * 每条消息保留受理时的 run 及实际纳入的模型请求。调用方据此将已纳入的消息放入相应的模型 turn，
     * 并将仍待纳入的追加消息显示在原 run。
     *
     * @param sessionId 需要读取的会话 ID
     * @return 会话历史，会话不存在时为空
     */
    Optional<SessionHistory> readHistory(String sessionId);

    /**
     * 按正式验收 ID 读取 Verifier 的独立模型历史。
     * 结果只包含该次验收的模型请求、完整回复和工具结果，不包含 Session 消息或 Executor 模型 turn。
     *
     * @param verificationId 正式验收 ID
     * @return 按请求位置排列的 Verifier 模型 turn
     * @throws NoSuchElementException 验收不存在
     */
    List<ModelTurn> readVerifierHistory(String verificationId);

    /**
     * 读取同一 Session 中摘要覆盖边界之后的 Executor 自动注入，按 Turn 位置排列。
     * 每个快照的消息取自首次注入时保存的输入，含没有完整回复的已提交 Turn。
     *
     * @param sessionId 自动注入所属的会话 ID
     * @param coveredThroughTurnId 排除的摘要覆盖端点，无摘要时为空
     * @return 按历史顺序由 Executor Turn ID 索引的已提交自动注入
     */
    SequencedMap<String, TaskContextSnapshot> readTaskContextInjections(String sessionId,
            Optional<String> coveredThroughTurnId);

    /**
     * 读取同一会话中证据序号大于下界且小于等于上界的原始证据。
     * 返回证据所属的 run 和模型请求位置，按完整 History 的规则组织。
     * 调用方为 Compaction 选择区间时，以结果齐备的工具批次作为边界。
     *
     * @param sessionId 证据所属的会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界，零表示从首条证据开始
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 区间内的历史，会话不存在时为空，区间内无证据时返回空历史
     * @throws IllegalArgumentException 下界小于零，或上界小于下界
     */
    Optional<SessionHistory> readHistoryRange(String sessionId, long afterEvidenceSequence,
            long throughEvidenceSequence);

    /**
     * 读取一次模型请求首次发送前保存的输入及供应商报告的实测输入量。
     * 组装器据此在输入原样扩展时以实测输入量加新增内容估算，配置或前缀改变时重新估算整份输入。
     *
     * @param requestId 模型请求 ID
     * @return 已提交的输入快照与可用的实测输入 token 总量，请求不存在时为空
     */
    Optional<MeasuredInput> readMeasuredInput(String requestId);

    /**
     * 根据原 Tool Call 的持久 ID 读取已经保存的完整结果。
     * 返回的输出和核对依据与原持久结果一致。
     *
     * @param toolCallId Harness 分配的持久 Tool Call ID
     * @return 完整结果，调用尚无已提交结果或调用不存在时为空
     */
    Optional<ToolResult> readToolResult(String toolCallId);

    /**
     * 在同一个已提交的读取位置上取得 History、最近受理 run 的状态和回放游标。
     * 后续提交通过 {@link #readUpdatesAfter(ReplayCursor)} 衔接。
     *
     * @param sessionId 需要创建快照的会话 ID
     * @return 一致快照，会话不存在时为空
     */
    Optional<HistorySnapshot> readSnapshot(String sessionId);

    /**
     * 补读指定游标之后已经提交的会话更新，直到本次读取的提交位置。
     * 结果按提交位置递增。同一个提交对 History 和状态的影响作为一项返回，更新按各记录的持久 ID 应用。
     * 消息从待处理状态纳入模型请求时，更新保留原证据序号。
     *
     * @param after 该会话的快照或前一次更新提供的排他游标
     * @return 游标之后的已提交更新，尚无新更新时返回空列表
     * @throws NoSuchElementException 游标对应的会话不存在
     * @throws IllegalArgumentException 游标位置超出该会话当前可读的范围
     */
    List<CommittedUpdate> readUpdatesAfter(ReplayCursor after);

    /**
     * 组织同一 Session 的状态与交互记录。消息的纳入位置通过模型请求 ID 关联。
     *
     * @param runs 按会话内 run 序号排列的已提交状态
     * @param messages 按会话消息序号排列的用户或 Harness 输入，包含原始归属和实际纳入位置
     * @param turns 按 run 序号和模型请求位置排列的 Executor 模型 turn
     */
    record SessionHistory(List<Run> runs, List<Evidence<SessionMessage>> messages, List<ModelTurn> turns) {
    }

    /**
     * 表示执行历史中的一个模型请求及其已提交的回复和工具结果。
     * 完整回复保留有序模型消息和基于原块下标的调用引用。工具结果按持久调用 ID 与原调用配对。
     *
     * @param runId 模型 turn 所属的 run ID
     * @param verificationId Verifier Turn 所属的验收 ID，Executor Turn 为空
     * @param requestId 模型请求 ID，用于定位实际纳入该请求的消息
     * @param turnNumber 模型请求在对应 Executor 历史或该次 Verifier 历史中的序号
     * @param reply 已提交且位于读取范围内的完整回复
     * @param results 位于读取范围内的已提交工具结果，按原批次中的调用位置排列
     */
    record ModelTurn(String runId, Optional<String> verificationId, String requestId, long turnNumber,
            Optional<Evidence<StoredModelReply>> reply,
            List<Evidence<ToolResult>> results) {
    }

    /**
     * 保存一次模型请求的输入快照与供应商报告的实测输入量。
     *
     * @param input 首次发送前固定的完整模型输入
     * @param inputTokens 供应商报告的输入 token 总量（含缓存命中的输入），未提供时为空
     */
    record MeasuredInput(ModelInput input, Optional<Integer> inputTokens) {

        /**
         * 固定输入快照与实测用量。
         *
         * @param input 首次发送前固定的完整模型输入
         * @param inputTokens 供应商报告的输入 token 总量，未提供时为空
         */
        public MeasuredInput {
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(inputTokens, "inputTokens");
        }
    }

    /**
     * 将原始 History 记录与其持久证据序号关联。
     * 序号在原始记录写入时分配，跨 Session 可比较。同一消息后续纳入新 run 时沿用原序号。
     *
     * @param <T> 原始记录类型
     * @param sequence 原始证据的正整数序号
     * @param value 已提交的原始记录，例如消息、完整回复、工具结果或验收报告
     */
    record Evidence<T>(long sequence, T value) {
    }

    /**
     * 标明一个会话的回放起点。同一会话的更新按提交位置递增。
     *
     * @param sessionId 游标所属的会话 ID
     * @param commitPosition 此游标包含的最后提交位置
     */
    record ReplayCursor(String sessionId, long commitPosition) {
    }

    /**
     * 保存同一读取位置上的会话历史和回放起点。
     *
     * @param timelineEvents 该位置上可见的完整运行时间线
     * @param latestRun 会话最近受理的 run 状态，尚无 run 时为空
     * @param cursor 该快照已覆盖的提交位置
     */
    record HistorySnapshot(RunTimelineEvents timelineEvents, Optional<Run> latestRun, ReplayCursor cursor) {
    }

    /**
     * 表示一个提交在当前会话中造成的已持久化更新。
     *
     * @param cursor 应用该更新后到达的提交位置
     * @param changes 该次提交新增或更新的运行时间线记录
     */
    record CommittedUpdate(ReplayCursor cursor, RunTimelineEvents changes) {
    }
}
