package com.jadecode.harness.storage;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.task.TaskContextSnapshot.Injection;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.FileEditIntentStore;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 提供 Session 受理、run 推进及模型和工具断点的持久化操作。
 * 每次写入成功返回时，该方法约定的记录已整体提交。读操作使用已提交的数据。
 * 存储无法完成读写时抛出 {@link IllegalStateException}。失败的写入事务整体回滚。
 */
public interface ExecutionStore extends FileEditIntentStore {

    /**
     * 按持久 ID 查询 Session。
     *
     * @param sessionId 会话 ID
     * @return 已提交的 Session，找不到该 ID 时为空
     */
    Optional<Session> findSession(String sessionId);

    /**
     * 在同一已提交视图中列出已有会话及其当前 Task 归属，供用户重新打开会话。
     * 结果按会话 ID 升序排列。
     *
     * @return 已提交的会话列表，没有会话时返回空列表
     */
    List<Session> listSessions();

    /**
     * 读取同一提交位置的 run 状态、Executor 回复额度和待处理的中止意图。
     *
     * @param runId run ID
     * @return 当前进度，找不到该 ID 时为空
     */
    Optional<RunProgress> findRun(String runId);

    /**
     * 在同一事务中按会话和客户端请求 ID 去重，确定 run 归属，并保存消息及回执。
     * 以 /goal 命令提交的正文成为所属 run 的新目标版本，消息重放返回首次回执。
     * 空闲时创建排队的 run，并保存其受理顺序、Executor 回复额度和当时的 Session 授权模式。
     * 已有排队或进行中的 run 时向该 run 追加。
     * 同一请求 ID 和相同正文返回原回执，额度沿用原记录。该 ID 对应另一正文时返回冲突。
     * 与 {@link #tryCompleteRun(String)} 并发时，按事务提交顺序确定消息归属。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端分配的消息请求 ID
     * @param body 用户提交的正文
     * @param executorReplyLimit 新建 run 时使用的正数回复额度
     * @return 已受理的回执或请求 ID 冲突
     * @throws NoSuchElementException 会话不存在
     * @throws IllegalArgumentException 目标命令缺少正文，或需要新建 run 且回复额度小于一
     */
    MessageAcceptance acceptUserMessage(String sessionId, String requestId, String body, int executorReplyLimit);

    /**
     * 将 Harness 生成的输入保存到指定的未结束 run，分配持久消息 ID 和会话消息序号。
     * 新消息处于待纳入状态，供该 run 后续的新模型请求读取。
     *
     * @param runId 输入指向的 run ID
     * @param body Harness 提供的正文
     * @return 已提交的消息，run 已终结时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<SessionMessage> appendHarnessMessage(String runId, String body);

    /**
     * 按会话消息序号读取 Executor 下一次新模型请求可纳入的消息。
     * 结果包含当前 run 待处理的消息，以及同一 Session 较早中止的 run 遗留的普通用户追加消息。
     * 指定目标的消息始终留在原 run。
     * 此操作返回候选记录。纳入关系由 {@link #saveExecutorTurn} 随输入快照提交。
     *
     * @param runId Executor 正在组装新模型请求的 run ID
     * @return 仍待纳入的消息，保留各自的原始归属
     * @throws NoSuchElementException run 不存在
     */
    List<SessionMessage> readPendingExecutorMessages(String runId);

    /**
     * 按跨 Session 的受理顺序读取待启动候选。已有中止意图的候选由恢复流程处理。
     * 启动资格以 {@link #tryStartRun(String)} 中的检查结果为准。
     *
     * @return 尚未启动且未提出中止的排队 run
     */
    List<Run> listQueuedRuns();

    /**
     * 读取目标 run 对应的 Workspace 和 Task 在同一提交位置的占用情况。
     * 进行中的 run 在执行、等待和恢复期间持续持有已经取得的资格。
     *
     * @param runId 用于定位 Workspace 和已绑定 Task 的 run ID
     * @return 两项资格的占用者，run 不存在时为空
     */
    Optional<ExecutionOccupancy> readExecutionOccupancy(String runId);

    /**
     * 将 Runtime 选中的排队候选启动为 {@link Run.Status#RUNNING} 和 {@link Run.Phase#WORK}。
     * 同一事务复核排队状态、中止意图、所需资格及受理顺序。当前最早满足全部资格的候选才能同时取得资格并启动。
     * 启动受阻时保留现有队列和占用。
     *
     * @param runId 待启动的 run ID
     * @return 启动结果或需要重新检查队列的原因
     * @throws NoSuchElementException run 不存在
     */
    StartResult tryStartRun(String runId);

    /**
     * 记录 run 的持久中止意图。Runtime 在提交成功后停止发起新调用，再结束在途执行。
     * 已有意图时保留首次记录的原因。已取得的资格持续到提交终态。
     *
     * @param runId 需要中止的 run ID
     * @param reason 用户取消或无法继续推进的原因
     * @return 已登记意图时返回首次有效原因，run 已终结时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<String> recordAbortIntent(String runId, String reason);

    /**
     * 在 Runtime 确认在途执行已结束后，将已有中止意图的 run 标记为 {@link Run.Status#ABORTED}，
     * 保存中止原因并在同一事务释放占用。排队 run 可直接提交中止。重复提交已中止 run 时返回原终态。
     * 待处理的普通用户追加消息保留在原 run，供同一 Session 的下一 run 读取，目标修订留在原 run。
     *
     * @param runId 已登记中止意图的 run ID
     * @return 已提交的中止状态
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException run 已完成或尚未登记中止意图
     */
    Run commitAbortedRun(String runId);

    /**
     * 在 Runtime 确认正常完成条件后，复核用户补充、中止意图和 run 目标。已设目标的 run 等待验收放行。
     * 在同一事务提交 {@link Run.Status#COMPLETED} 并释放执行资格。先提交的用户补充留在原 run 处理，
     * 完成提交后到达的用户消息开启新 run。已完成的 run 重复提交时返回原完成结果。
     *
     * @param runId 达到完成条件的 run ID
     * @return 已完成或当前无法结束的原因
     * @throws NoSuchElementException run 不存在
     */
    CompletionResult tryCompleteRun(String runId);

    /**
     * 记录或清除进行中 run 的等待原因，同一事务登记回放视图。
     * 授权等待的原因由授权存储在登记请求和保存决定时维护，本方法供执行循环记录
     * 其他等待状态，例如确认旧环境停止失败后的等待。
     *
     * @param runId 进行中的 run ID
     * @param reason 新的等待原因，清除时为空
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException run 未处于进行中
     */
    void recordWaitingReason(String runId, Optional<String> reason);

    /**
     * 将已结束的 Task 等待追加为会话回放节点。
     *
     * @param wait 等待所属的 run、等待结果和所用快照
     * @throws java.util.NoSuchElementException 等待所属的 run 不存在
     */
    void recordTaskContextWait(RunTimelineEvents.TaskContextWait wait);

    /**
     * 读取进程重启后需要处理的进行中 run 及已登记中止意图的排队 run。
     * 先返回尚待完成中止的 run，再返回其余进行中 run，各组按受理顺序排列。
     * 进行中 run 沿用原有执行资格。
     *
     * @return 可恢复的 run、原 Executor 回复额度及中止意图
     */
    List<RunProgress> listRecoverableRuns();

    /**
     * 保存 Executor 输入快照、该次输入可见的目标版本、实际纳入的消息和 Task 自动快照位置。
     *
     * @param request 带有输入快照及稳定位置的 Executor 请求，验收 ID 为空
     * @param includedMessageIds 本次纳入的待处理会话消息 ID，按会话消息序号排列
     * @param goal 根据本次纳入消息和此前已纳入消息确定的 run 目标，尚无目标时为空
     * @param taskInjection 与输入和消息关联一起提交的目录位置，本次缺少目录时为空
     * @throws NoSuchElementException 请求归属的 run 或指定消息不存在
     * @throws IllegalArgumentException 请求带有验收 ID，消息、目标或自动注入的位置和归属不合法
     * @throws IllegalStateException run 未处于进行中、已登记中止意图、请求身份或位置已登记，或指定消息已纳入
     */
    void saveExecutorTurn(ModelRequest request, List<String> includedMessageIds,
            Optional<RunGoal> goal, Optional<Injection> taskInjection);

    /**
     * 读取 run 最后一次受理的目标。
     *
     * @param runId run ID
     * @return 当前目标消息、版本和正文，尚未设置时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<RunGoal> readRunGoal(String runId);

    /**
     * 读取本次 Executor 新输入可见的最新目标。已纳入的目标和本批消息中的目标参与选择。
     *
     * @param runId 当前 run ID
     * @param pendingMessageIds 本次准备纳入的待处理消息 ID
     * @return 本次输入应使用的目标，尚无可见目标时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<RunGoal> readExecutorInputGoal(String runId, List<String> pendingMessageIds);

    /**
     * 按已持久化的 Executor 请求读取该次输入所用的目标。
     *
     * @param executorTurnId Executor 请求 ID
     * @return 保存请求时绑定的目标，当时尚无目标时为空
     * @throws NoSuchElementException Executor 请求不存在
     */
    Optional<RunGoal> readExecutorTurnGoal(String executorTurnId);

    /**
     * 在首次发送 Verifier 请求前保存展开后的完整输入和验收内的请求位置。
     * Runtime 依据正式验收记录组装输入。该请求的提交归入独立验收，Session 中的待处理消息仍由 Executor 纳入。
     * 重试沿用已提交的输入快照。
     *
     * @param request 带有输入快照及稳定位置的 Verifier 请求，验收 ID 来自该次正式受理
     * @throws NoSuchElementException 原 run 不存在
     * @throws IllegalArgumentException 请求缺少验收 ID
     * @throws IllegalStateException 原 run 未处于进行中、已登记中止意图，或请求身份或位置已登记
     */
    void saveVerifierTurn(ModelRequest request);

    /**
     * 读取同一逻辑模型请求的固定输入、尝试次数以及已提交的完整回复。
     *
     * @param requestId 模型请求 ID
     * @return 已提交的请求进度，请求不存在时返回空值
     */
    Optional<ModelProgress> readTurnProgress(String requestId);

    /**
     * 读取 Executor 原请求实际看见的目录版本，供该回复中的搜索在恢复后仍查询同一版本。
     *
     * @param requestId 工具调用所属回复的模型请求 ID
     * @return 输入快照中标记的目录版本，请求或目录缺失时为空
     */
    OptionalLong readTaskDirectoryVersion(String requestId);

    /**
     * 按 run 查找 Executor 最近的模型请求及其已提交的进度。
     * 以请求位置判定先后，最后一个请求仍等待完整回复时也会返回。
     *
     * @param runId run ID
     * @return 最近请求的固定输入、累计尝试数和可用的完整回复，尚无 Executor 请求时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<ModelProgress> readLatestExecutorTurn(String runId);

    /**
     * 统计 run 中已经提交的 Executor 完整回复，工作和修复计入同一额度。
     * 每个有完整回复的模型请求计一次。
     *
     * @param runId run ID
     * @return 已消耗的 Executor 回复额度
     * @throws NoSuchElementException run 不存在
     */
    int countCommittedExecutorReplies(String runId);

    /**
     * 原子保存完整回复及有序工具调用引用。名称和参数以回复的原始内容块为准。
     * 每个模型请求最多保存一条完整回复，回复提交后计入所属执行角色的额度。
     * Runtime 在提交成功后才启动首条调用。适配器提供实测输入量时，同一事务一并保存。
     *
     * @param reply 含有完整有序消息、持久调用 ID 与调用块下标的回复
     * @param attemptId 该回复来自的同一 Turn 已登记尝试
     * @param inputTokens 供应商报告的本次输入 token 总量，未提供时为空
     * @throws NoSuchElementException 对应的模型请求不存在
     * @throws IllegalArgumentException 实测输入量为负
     * @throws IllegalStateException 已有已提交的回复，或回复及调用的持久身份与已保存记录冲突
     */
    void saveModelReply(StoredModelReply reply, String attemptId, Optional<Integer> inputTokens);

    /**
     * 在同一事务保存 Sandbox 登记及本次使用的环境定义，提交成功后可创建 Sandbox。
     * 恢复时用原登记定位遗留实例，并用已保存的镜像、工作目录、缓存挂载和网络范围确定重建所需的定义。
     *
     * @param environment Sandbox 的身份登记与已确定的环境定义
     * @throws NoSuchElementException 所属 run 或关联的联网调用不存在
     * @throws IllegalStateException Sandbox ID 或容器名已经登记
     */
    void saveSandboxRegistration(Sandbox.Environment environment);

    /**
     * 按 run 读取已持久化的 Sandbox 环境及其登记，供恢复时定位、清理并重建环境。
     * 返回常规和绑定单次调用的联网环境，容器的实际状态由 Runtime 通过 Sandbox 查询。
     *
     * @param runId 需要恢复的原 run ID
     * @return 属于该 run 的环境记录，包括已经登记名称且尚未创建的实例
     * @throws NoSuchElementException run 不存在
     */
    List<Sandbox.Environment> listSandboxEnvironments(String runId);

    /**
     * 按所属角色读取 run 已持久化的 Sandbox 环境。
     * Executor 环境使用空验收 ID，Verifier 环境使用对应正式验收 ID。
     *
     * @param runId 原 run ID
     * @param verificationId 正式验收 ID，Executor 环境使用空值
     * @return 属于该 run 和角色的环境记录，按登记顺序排列
     * @throws NoSuchElementException run 不存在
     */
    List<Sandbox.Environment> listSandboxEnvironments(String runId, Optional<String> verificationId);

    /**
     * 在发起工具执行前保存该次启动记录。
     * 本次尝试沿用调用的持久 ID，使用该调用的下一个尝试序号。批次前序调用的最终结果先于本次启动提交。
     *
     * @param attempt 关联原调用和 Sandbox 的启动记录
     * @throws NoSuchElementException Tool Call 或 Sandbox 登记不存在
     * @throws IllegalArgumentException Sandbox 登记与调用所属 run 或关联的联网调用不一致
     * @throws IllegalStateException run 未处于进行中、已登记中止意图、调用已结束、尝试序号冲突或前序调用尚无最终结果
     */
    void recordToolAttempt(ToolAttempt attempt);

    /**
     * 登记进程内工具的执行尝试，中断后重新运行时结束上一次尝试。
     *
     * @param toolCallId 工具调用 ID
     */
    void recordInProcessToolAttempt(String toolCallId);

    /**
     * 保存调用最近一次工具尝试的观察结局。
     *
     * @param toolCallId 工具调用 ID
     * @param outcome 观察到的结局
     * @param reason 可用的结束原因
     */
    void finishToolAttempt(String toolCallId, String outcome, String reason);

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
     * 按调用块在原回复中的下标读取整批 Tool Call 的持久执行进度。
     *
     * @param replyId 已提交的完整模型回复 ID
     * @return 按块下标排列的调用引用、启动记录及最终结果
     * @throws NoSuchElementException 模型回复不存在
     */
    List<ToolProgress> readToolProgress(String replyId);

    /**
     * 按持久 Tool Call ID 读取原调用的展示信息和归属。
     * Executor 与 Verifier 的调用都可以通过该入口定位，授权等待和交互展示据此读取工具名与完整参数。
     *
     * @param toolCallId Harness 分配的持久 Tool Call ID
     * @return 原调用的工具名、参数、回复位置和归属，调用不存在时为空
     * @throws IllegalStateException 已提交的回复或调用引用缺失，无法还原原调用
     */
    Optional<ToolCallDetails> findToolCallDetails(String toolCallId);

    /**
     * 保存用于 run 推进和恢复的持久状态。
     *
     * @param run run 已提交的状态与阶段
     * @param executorReplyLimit 受理该 run 时保存的 Executor 回复额度
     * @param abortIntentReason 尚待处理的中止原因，当前无待处理中止意图时为空
     */
    record RunProgress(Run run, int executorReplyLimit, Optional<String> abortIntentReason) {
    }

    /**
     * 保存一批新用户消息是否要求交付的判定。
     *
     * @param required 本批新用户消息要求实际交付时为 true
     * @param reason 判定依据或判定失败后的回退说明
     * @param attemptCount 取得该结论使用的模型尝试次数，输入超窗回退时为零
     */
    record DeliveryJudgement(boolean required, String reason, int attemptCount) {

        /**
         * 保存交付判定及其来源说明。
         *
         * @param required 本批新用户消息要求实际交付时为 true
         * @param reason 判定依据或判定失败后的回退说明
         * @param attemptCount 取得该结论使用的模型尝试次数，输入超窗回退时为零
         * @throws IllegalArgumentException 尝试次数为负
         */
        public DeliveryJudgement {
            Objects.requireNonNull(reason, "reason");
            if (attemptCount < 0) {
                throw new IllegalArgumentException("交付判定尝试次数不能为负");
            }
        }
    }

    /**
     * 保存用户在一个 run 内指定的一版验收目标。
     *
     * @param messageId 指定目标的原始用户消息 ID
     * @param revision 同一 run 内从一开始递增的版本
     * @param body 去除命令及分隔符后的用户原文
     */
    record RunGoal(String messageId, long revision, String body) {

        /**
         * 创建带原始消息标识的目标版本。
         *
         * @param messageId 指定目标的原始用户消息 ID
         * @param revision 同一 run 内从一开始递增的版本
         * @param body 去除命令及分隔符后的用户原文
         * @throws IllegalArgumentException 版本小于一或正文为空白
         */
        public RunGoal {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(body, "body");
            if (revision < 1 || body.isBlank()) {
                throw new IllegalArgumentException("目标版本必须为正数，正文必须包含非空白字符");
            }
        }
    }

    /**
     * 保存同一个提交位置上的 Workspace 和 Task 占用。
     *
     * @param workspaceHolderRunId 当前占用 Workspace 的 run ID，空闲时为空
     * @param taskHolderRunId 当前占用关联 Task 的 run ID，Task 空闲或 Session 未绑定时为空
     */
    record ExecutionOccupancy(Optional<String> workspaceHolderRunId, Optional<String> taskHolderRunId) {
    }

    /** 表示尝试启动排队 run 的结果。 */
    enum StartResult {
        /** 已取得所需资格并提交进行中状态。 */
        STARTED,
        /** Workspace 或已绑定 Task 仍被占用。 */
        RESOURCES_OCCUPIED,
        /** 当前有受理更早且满足全部资格的候选。 */
        EARLIER_ELIGIBLE_TURN,
        /** 已存在尚待处理的中止意图。 */
        ABORT_REQUESTED,
        /** run 已经启动或终结。 */
        NOT_QUEUED
    }

    /** 表示尝试完成 run 的结果。 */
    enum CompletionResult {
        /** 已提交完成状态，或该 run 此前已完成。 */
        COMPLETED,
        /** 有待处理的用户补充，由 Runtime 在该 run 继续处理。 */
        USER_MESSAGES_PENDING,
        /** 已设定 run 目标，须由该目标的验收报告提交完成。 */
        GOAL_REQUIRES_VERIFICATION,
        /** 已存在尚待处理的中止意图。 */
        ABORT_REQUESTED,
        /** run 尚未启动或已经中止。 */
        NOT_RUNNING
    }

    /** 表示受理用户消息得到的持久回执或冲突。 */
    sealed interface MessageAcceptance permits MessageReceipt, RequestConflict {
    }

    /**
     * 标识用户消息首次受理时获得的稳定回执。
     *
     * @param messageId 已受理的会话消息 ID
     * @param runId 受理消息时关联的 run ID
     */
    record MessageReceipt(String messageId, String runId) implements MessageAcceptance {

        /**
         * 保存消息的持久身份和原始 run 归属。
         *
         * @param messageId 已受理的会话消息 ID
         * @param runId 受理消息时关联的 run ID
         */
        public MessageReceipt {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(runId, "runId");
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
     * 保存一条已提交 Tool Call 的展示信息和归属。
     * 工具名、供应商调用 ID 和参数取自原模型回复中的调用块，供授权等待和页面展示使用。
     *
     * @param toolCallId Harness 分配的持久 Tool Call ID
     * @param runId 调用所属的 run ID
     * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
     * @param replyId 包含调用块的完整模型回复 ID
     * @param blockIndex 调用块在原回复中的下标，计入正文和思考块
     * @param providerCallId 供应商用于配对调用与结果的标识
     * @param toolName 模型选择的工具名
     * @param arguments 原调用块的完整参数对象
     */
    record ToolCallDetails(String toolCallId, String runId, Optional<String> verificationId, String replyId,
            int blockIndex, String providerCallId, String toolName, ObjectNode arguments) {

        /**
         * 保存调用展示信息并固定参数副本。
         *
         * @param toolCallId Harness 分配的持久 Tool Call ID
         * @param runId 调用所属的 run ID
         * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
         * @param replyId 包含调用块的完整模型回复 ID
         * @param blockIndex 调用块在原回复中的下标，计入正文和思考块
         * @param providerCallId 供应商用于配对调用与结果的标识
         * @param toolName 模型选择的工具名
         * @param arguments 原调用块的完整参数对象
         * @throws IllegalArgumentException 调用块下标小于零或工具名为空白
         */
        public ToolCallDetails {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(replyId, "replyId");
            Objects.requireNonNull(providerCallId, "providerCallId");
            Objects.requireNonNull(toolName, "toolName");
            arguments = Objects.requireNonNull(arguments, "arguments").deepCopy();
            if (blockIndex < 0 || toolName.isBlank()) {
                throw new IllegalArgumentException("Tool call details require a nonnegative block and tool name");
            }
        }

        /**
         * 返回参数对象的独立副本。
         *
         * @return 原调用块的完整参数对象
         */
        @Override
        public ObjectNode arguments() {
            return arguments.deepCopy();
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
