package com.jadecode.harness.storage;

import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.session.Turn;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 提供 Session 受理、大轮次推进及模型和工具断点的持久化操作。
 * 每次写入成功返回时，该方法约定的记录已整体提交。读操作使用已提交的数据。
 * 存储无法完成读写时抛出 {@link IllegalStateException}。失败的写入事务整体回滚。
 */
public interface ExecutionStore {

    /**
     * 持久化一个未绑定 Task 的新 Session，由存储分配会话 ID。
     *
     * @param workspace 调用方确定的 Workspace 目录，与其他会话共享该目录时使用同一工作目录身份
     * @return 已提交的 Session
     */
    Session createSession(Path workspace);

    /**
     * 按持久 ID 查询 Session。
     *
     * @param sessionId 会话 ID
     * @return 已提交的 Session，找不到该 ID 时为空
     */
    Optional<Session> findSession(String sessionId);

    /**
     * 读取同一提交位置的大轮次状态、Executor 回复额度和待处理的中止意图。
     *
     * @param turnId 大轮次 ID
     * @return 当前进度，找不到该 ID 时为空
     */
    Optional<TurnProgress> findTurn(String turnId);

    /**
     * 在同一事务中按会话和客户端请求 ID 去重，确定大轮次归属，并保存消息及回执。
     * 空闲时创建排队的大轮次，并保存其受理顺序、Executor 回复额度和当时的 Session 授权模式。
     * 已有排队或进行中的轮次时向该轮追加。
     * 同一请求 ID 和相同正文返回原回执，额度沿用原记录。该 ID 对应另一正文时返回冲突。
     * 与 {@link #tryCompleteTurn(String)} 并发时，按事务提交顺序确定消息归属。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端分配的消息请求 ID
     * @param body 用户提交的正文
     * @param executorReplyLimit 新建大轮次时使用的正数回复额度
     * @return 已受理的回执或请求 ID 冲突
     * @throws NoSuchElementException 会话不存在
     * @throws IllegalArgumentException 需要新建大轮次且回复额度小于一
     */
    MessageAcceptance acceptUserMessage(String sessionId, String requestId, String body, int executorReplyLimit);

    /**
     * 将 Harness 生成的输入保存到指定的未结束大轮次，分配持久消息 ID 和会话消息序号。
     * 新消息处于待纳入状态，供该轮次后续的新模型请求读取。
     *
     * @param turnId 输入指向的大轮次 ID
     * @param body Harness 提供的正文
     * @return 已提交的消息，大轮次已终结时为空
     * @throws NoSuchElementException 大轮次不存在
     */
    Optional<SessionMessage> appendHarnessMessage(String turnId, String body);

    /**
     * 按会话消息序号读取下一次新模型请求可纳入的消息。
     * 结果包含当前大轮次待处理的消息。首个请求还带入同一 Session 较早中止的大轮次遗留的未处理用户追加消息。
     * 此操作返回候选记录。纳入关系由 {@link #saveModelRequest} 随输入快照提交。
     *
     * @param turnId 正在组装新模型请求的大轮次 ID
     * @return 仍待纳入的消息，保留各自的原始归属
     * @throws NoSuchElementException 大轮次不存在
     */
    List<SessionMessage> readPendingMessages(String turnId);

    /**
     * 按跨 Session 的受理顺序读取待启动候选。已有中止意图的候选由恢复流程处理。
     * 启动资格以 {@link #tryStartTurn(String)} 中的检查结果为准。
     *
     * @return 尚未启动且未提出中止的排队大轮次
     */
    List<Turn> listQueuedTurns();

    /**
     * 读取目标大轮次对应的 Workspace 和 Task 在同一提交位置的占用情况。
     * 进行中的大轮次在执行、等待和恢复期间持续持有已经取得的资格。
     *
     * @param turnId 用于定位 Workspace 和已绑定 Task 的大轮次 ID
     * @return 两项资格的占用者，大轮次不存在时为空
     */
    Optional<ExecutionOccupancy> readExecutionOccupancy(String turnId);

    /**
     * 将 Runtime 选中的排队候选启动为 {@link Turn.Status#RUNNING} 和 {@link Turn.Phase#WORK}。
     * 同一事务复核排队状态、中止意图、所需资格及受理顺序。当前最早满足全部资格的候选才能同时取得资格并启动。
     * 启动受阻时保留现有队列和占用。
     *
     * @param turnId 待启动的大轮次 ID
     * @return 启动结果或需要重新检查队列的原因
     * @throws NoSuchElementException 大轮次不存在
     */
    StartResult tryStartTurn(String turnId);

    /**
     * 记录大轮次的持久中止意图。Runtime 在提交成功后停止发起新调用，再结束在途执行。
     * 已有意图时保留首次记录的原因。已取得的资格持续到提交终态。
     *
     * @param turnId 需要中止的大轮次 ID
     * @param reason 用户取消或无法继续推进的原因
     * @return 已登记中止意图时为 true，大轮次已终结时为 false
     * @throws NoSuchElementException 大轮次不存在
     */
    boolean recordAbortIntent(String turnId, String reason);

    /**
     * 在 Runtime 确认在途执行已结束后，将已有中止意图的大轮次标记为 {@link Turn.Status#ABORTED}，
     * 保存中止原因并在同一事务释放占用。排队轮次可直接提交中止。重复提交已中止轮次时返回原终态。
     * 待处理的用户追加消息保留在原大轮次，供同一 Session 的下一大轮次读取。
     *
     * @param turnId 已登记中止意图的大轮次 ID
     * @return 已提交的中止状态
     * @throws NoSuchElementException 大轮次不存在
     * @throws IllegalStateException 大轮次已完成或尚未登记中止意图
     */
    Turn commitAbortedTurn(String turnId);

    /**
     * 在 Runtime 确认正常完成条件后，复核仍应由该轮处理的用户补充和中止意图。
     * 在同一事务提交 {@link Turn.Status#COMPLETED} 并释放执行资格。先提交的用户补充留在原大轮次处理，
     * 完成提交后到达的用户消息开启新大轮次。已完成的轮次重复提交时返回原完成结果。
     *
     * @param turnId 达到完成条件的大轮次 ID
     * @return 已完成或当前无法结束的原因
     * @throws NoSuchElementException 大轮次不存在
     */
    CompletionResult tryCompleteTurn(String turnId);

    /**
     * 读取进程重启后需要处理的进行中轮次及已登记中止意图的排队轮次。
     * 先返回尚待完成中止的轮次，再返回其余进行中轮次，各组按受理顺序排列。
     * 进行中轮次沿用原有执行资格。
     *
     * @return 可恢复的轮次、原 Executor 回复额度及中止意图
     */
    List<TurnProgress> listRecoverableTurns();

    /**
     * 在首次发送前一并保存固定输入和按会话顺序纳入的消息关联。
     * 提交时复核请求在所属历史中的位置以及每条消息的待纳入状态。消息保留受理时的大轮次归属，
     * 包括按 {@link #readPendingMessages(String)} 从中止轮次带入的追加消息。
     * 验收期间待处理的用户追加消息由 Executor 后续纳入。重试复用已保存的输入和关联。
     *
     * @param request 带有输入快照及稳定位置的模型请求
     * @param includedMessageIds 本次纳入的待处理会话消息 ID，按会话消息序号排列
     * @throws NoSuchElementException 请求归属的大轮次或指定消息不存在
     * @throws IllegalArgumentException 消息不满足当前请求的纳入条件、重复出现或顺序不符
     * @throws IllegalStateException 大轮次未处于进行中、已登记中止意图、请求身份或位置已登记，或指定消息已纳入
     */
    void saveModelRequest(ModelRequest request, List<String> includedMessageIds);

    /**
     * 在向模型发起一次尝试前递增该逻辑请求的持久尝试次数。
     *
     * @param requestId 已保存的模型请求 ID
     * @return 新的累计尝试次数
     * @throws NoSuchElementException 模型请求不存在
     * @throws IllegalStateException 大轮次未处于进行中、已登记中止意图，或该请求已有已提交的完整回复
     */
    int recordModelAttempt(String requestId);

    /**
     * 读取同一逻辑模型请求的固定输入、尝试次数以及已提交的完整回复。
     *
     * @param requestId 模型请求 ID
     * @return 已提交的请求进度，请求不存在时返回空值
     */
    Optional<ModelProgress> readModelProgress(String requestId);

    /**
     * 按大轮次查找 Executor 最近的模型请求及其已提交的进度。
     * 以请求位置判定先后，最后一个请求仍等待完整回复时也会返回。
     *
     * @param turnId 大轮次 ID
     * @return 最近请求的固定输入、累计尝试数和可用的完整回复，尚无 Executor 请求时为空
     * @throws NoSuchElementException 大轮次不存在
     */
    Optional<ModelProgress> readLatestExecutorModelProgress(String turnId);

    /**
     * 统计大轮次中已经提交的 Executor 完整回复，工作和修复计入同一额度。
     * 每个有完整回复的模型请求计一次。
     *
     * @param turnId 大轮次 ID
     * @return 已消耗的 Executor 回复额度
     * @throws NoSuchElementException 大轮次不存在
     */
    int countCommittedExecutorReplies(String turnId);

    /**
     * 原子保存完整回复及有序 Tool Call 批次。
     * 每个模型请求最多保存一条完整回复，回复提交后计入所属执行角色的额度。
     * Runtime 在提交成功后才启动首条调用。
     *
     * @param reply 完整回复及已经分配持久 ID 的整批调用
     * @throws NoSuchElementException 对应的模型请求不存在
     * @throws IllegalStateException 已有已提交的回复，或回复及调用的持久身份与已保存记录冲突
     */
    void saveModelReply(StoredModelReply reply);

    /**
     * 在同一事务保存 Sandbox 登记及本次使用的环境定义，提交成功后可创建 Sandbox。
     * 恢复时用原登记定位遗留实例，并用已保存的镜像、工作目录、缓存挂载和网络范围确定重建所需的定义。
     *
     * @param environment Sandbox 的身份登记与已确定的环境定义
     * @throws NoSuchElementException 所属大轮次或关联的联网调用不存在
     * @throws IllegalStateException Sandbox ID 或容器名已经登记
     */
    void registerSandbox(Sandbox.Environment environment);

    /**
     * 按大轮次读取已持久化的 Sandbox 环境及其登记，供恢复时定位、清理并重建环境。
     * 返回常规和绑定单次调用的联网环境，容器的实际状态由 Runtime 通过 Sandbox 查询。
     *
     * @param turnId 需要恢复的原大轮次 ID
     * @return 属于该大轮次的环境记录，包括已经登记名称且尚未创建的实例
     * @throws NoSuchElementException 大轮次不存在
     */
    List<Sandbox.Environment> listSandboxEnvironments(String turnId);

    /**
     * 在发起工具执行前保存该次启动记录。
     * 本次尝试沿用调用的持久 ID，使用该调用的下一个尝试序号。批次前序调用的最终结果先于本次启动提交。
     *
     * @param attempt 关联原调用和 Sandbox 的启动记录
     * @throws NoSuchElementException Tool Call 或 Sandbox 登记不存在
     * @throws IllegalArgumentException Sandbox 登记与调用所属大轮次或关联的联网调用不一致
     * @throws IllegalStateException 大轮次未处于进行中、已登记中止意图、调用已结束、尝试序号冲突或前序调用尚无最终结果
     */
    void recordToolStart(ToolAttempt attempt);

    /**
     * 保存单次调用的最终结果。每条 Tool Call 最多有一条最终结果。
     * 结果未知及由此产生的未执行结果由 {@link #saveUnknownToolBatch} 一起提交。
     *
     * @param result 对应原 Tool Call 的最终结果
     * @throws NoSuchElementException Tool Call 不存在
     * @throws IllegalArgumentException 结果为必须和批次尾部一起提交的 {@code OUTCOME_UNKNOWN}
     * @throws IllegalStateException 该调用已有最终结果
     */
    void saveToolResult(ToolResult result);

    /**
     * 确认旧执行停止后，在一个事务中保存结果未知的结论及同批尚未启动的所有未执行结果。
     * 原批次中已完成的调用结果继续保留。
     *
     * @param unknown 对应原调用的 {@code OUTCOME_UNKNOWN} 结果
     * @param unstartedTail 同批尚未启动的调用的 {@code NOT_EXECUTED} 结果，按批次顺序排列
     * @throws NoSuchElementException 指定的 Tool Call 不存在
     * @throws IllegalArgumentException 结果状态、批次归属或尾部调用的集合不符合约定
     * @throws IllegalStateException 原调用缺少启动记录、相关调用已有结果，或尾部已有调用启动
     */
    void saveUnknownToolBatch(ToolResult unknown, List<ToolResult> unstartedTail);

    /**
     * 按原回复中的调用顺序读取整批 Tool Call 的持久执行进度。
     *
     * @param replyId 已提交的完整模型回复 ID
     * @return 按批次顺序排列的调用、启动记录及最终结果
     * @throws NoSuchElementException 模型回复不存在
     */
    List<ToolProgress> readToolProgress(String replyId);

    /**
     * 保存用于大轮次推进和恢复的持久状态。
     *
     * @param turn 大轮次已提交的状态与阶段
     * @param executorReplyLimit 受理该轮时保存的 Executor 回复额度
     * @param abortIntentReason 尚待处理的中止原因，当前无待处理中止意图时为空
     */
    record TurnProgress(Turn turn, int executorReplyLimit, Optional<String> abortIntentReason) {
    }

    /**
     * 保存同一个提交位置上的 Workspace 和 Task 占用。
     *
     * @param workspaceHolderTurnId 当前占用 Workspace 的轮次 ID，空闲时为空
     * @param taskHolderTurnId 当前占用关联 Task 的轮次 ID，Task 空闲或 Session 未绑定时为空
     */
    record ExecutionOccupancy(Optional<String> workspaceHolderTurnId, Optional<String> taskHolderTurnId) {
    }

    /** 表示尝试启动排队大轮次的结果。 */
    enum StartResult {
        /** 已取得所需资格并提交进行中状态。 */
        STARTED,
        /** Workspace 或已绑定 Task 仍被占用。 */
        RESOURCES_OCCUPIED,
        /** 当前有受理更早且满足全部资格的候选。 */
        EARLIER_ELIGIBLE_TURN,
        /** 已存在尚待处理的中止意图。 */
        ABORT_REQUESTED,
        /** 大轮次已经启动或终结。 */
        NOT_QUEUED
    }

    /** 表示尝试完成大轮次的结果。 */
    enum CompletionResult {
        /** 已提交完成状态，或该轮此前已完成。 */
        COMPLETED,
        /** 有待处理的用户补充，由 Runtime 在该轮继续处理。 */
        USER_MESSAGES_PENDING,
        /** 已存在尚待处理的中止意图。 */
        ABORT_REQUESTED,
        /** 大轮次尚未启动或已经中止。 */
        NOT_RUNNING
    }

    /** 表示受理用户消息得到的持久回执或冲突。 */
    sealed interface MessageAcceptance permits MessageReceipt, RequestConflict {
    }

    /**
     * 标识用户消息首次受理时获得的稳定回执。
     *
     * @param messageId 已受理的会话消息 ID
     * @param turnId 受理消息时关联的大轮次 ID
     */
    record MessageReceipt(String messageId, String turnId) implements MessageAcceptance {

        /**
         * 保存消息的持久身份和原始大轮次归属。
         *
         * @param messageId 已受理的会话消息 ID
         * @param turnId 受理消息时关联的大轮次 ID
         */
        public MessageReceipt {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(turnId, "turnId");
        }
    }

    /** 表示同一会话已用该客户端请求 ID 受理另一份正文。 */
    record RequestConflict() implements MessageAcceptance {
    }

    /**
     * 保存恢复模型执行时读取的固定请求和持久进度。
     *
     * @param request 含首次发送前所保存输入的模型请求
     * @param attemptCount 已登记的尝试次数
     * @param reply 已提交的完整回复，尚未提交时为空
     */
    record ModelProgress(ModelRequest request, int attemptCount, Optional<StoredModelReply> reply) {

        /**
         * 创建包含模型请求提交状态的读取结果。
         *
         * @param request 含首次发送前所保存输入的模型请求
         * @param attemptCount 已登记的尝试次数
         * @param reply 已提交的完整回复，尚未提交时为空
         * @throws IllegalArgumentException 尝试次数小于零
         */
        public ModelProgress {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(reply, "reply");
            if (attemptCount < 0) {
                throw new IllegalArgumentException("Attempt count cannot be negative");
            }
        }
    }

    /**
     * 保存一条调用的断点。存在启动记录且缺少最终结果时，该调用可能已经执行。
     *
     * @param call 已提交的 Tool Call
     * @param attempts 该调用已经登记的启动记录，按尝试序号排列
     * @param result 已提交的最终结果，尚未提交时为空
     */
    record ToolProgress(ToolCall call, List<ToolAttempt> attempts, Optional<ToolResult> result) {

        /**
         * 创建包含工具启动记录和结束状态的读取结果。
         *
         * @param call 已提交的 Tool Call
         * @param attempts 该调用已经登记的启动记录，按尝试序号排列
         * @param result 已提交的最终结果，尚未提交时为空
         */
        public ToolProgress {
            Objects.requireNonNull(call, "call");
            attempts = List.copyOf(attempts);
            Objects.requireNonNull(result, "result");
        }
    }
}
