package com.jadecode.harness.verifier;

import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.DeliveryState;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.Delivery;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 判断交付完成条件、受理显式提交并维护验收副本的生命周期。
 * 提交动作独占批次后先确认 Executor 执行停止，再由 Runtime 调用本类准备副本并原子受理。
 * 完成条件同时核对用户补充、最新验收报告和当前交付代次；咨询判定不会清除尚未通过的交付要求。
 * 副本删除失败时保留待清理记录，启动恢复会继续处理。
 */
public final class StandardVerificationCoordinator implements VerificationCoordinator {

    /** 记录副本清理失败的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardVerificationCoordinator.class.getName());

    /** 提供 run、消息和工具断点的执行存储。 */
    private final ExecutionStore store;

    /** 保存验收受理、报告和清理状态的验收存储。 */
    private final VerificationStore verifications;

    /** 读取会话历史与工具结果。 */
    private final HistoryReader history;

    /** 准备和清理验收副本。 */
    private final VerificationWorkspace workspace;

    /** 提供 Verifier 额度计算。 */
    private final AgentRuntimeSettings settings;

    /**
     * 创建交付与验收协调器。
     *
     * @param store 提供 run、消息和工具断点的执行存储
     * @param verifications 保存验收记录、报告和清理状态的存储
     * @param history 读取会话历史与工具结果
     * @param workspace 准备和清理验收副本
     * @param settings 提供 Verifier 额度计算
     */
    public StandardVerificationCoordinator(ExecutionStore store, VerificationStore verifications,
            HistoryReader history, VerificationWorkspace workspace, AgentRuntimeSettings settings) {
        this.store = Objects.requireNonNull(store, "store");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.history = Objects.requireNonNull(history, "history");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 检查 Executor 准备结束时是否可以完成。
     *
     * @param runId Executor 准备结束的 run ID
     * @return 可以尝试完成或需要采取的下一步
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public CompletionDecision checkCompletion(String runId) {
        Objects.requireNonNull(runId, "runId");
        RunProgress progress = store.findRun(runId)
                .orElseThrow(() -> new NoSuchElementException("Run " + runId));
        Run run = progress.run();
        if (run.status() != Run.Status.RUNNING) {
            return CompletionDecision.READY;
        }
        if (verifications.findActive(runId).isPresent()) {
            return CompletionDecision.VERIFICATION_IN_PROGRESS;
        }
        if (store.readPendingExecutorMessages(runId).stream()
                .anyMatch(message -> message.source() == SessionMessage.Source.USER)) {
            return CompletionDecision.USER_MESSAGES_PENDING;
        }
        if (!settings.deliveryEnabled()) {
            return CompletionDecision.READY;
        }
        DeliveryState delivery = store.readDeliveryState(runId);
        Optional<VerificationRun> latest = verifications.findLatest(runId);
        if (latest.isEmpty()) {
            return delivery.required() ? CompletionDecision.SUBMISSION_REQUIRED : CompletionDecision.READY;
        }
        VerificationRun verification = latest.orElseThrow();
        Optional<VerificationReport> report = verifications.readReports(runId).stream()
                .map(Evidence::value)
                .filter(value -> value.verificationId().equals(verification.id()))
                .findFirst();
        if (report.isEmpty()) {
            return CompletionDecision.SUBMISSION_REQUIRED;
        }
        if (report.orElseThrow().passed() && verification.deliveryGeneration() == delivery.generation()) {
            return CompletionDecision.READY;
        }
        return CompletionDecision.SUBMISSION_REQUIRED;
    }

    /**
     * 处理已持久化回复中的提交验收动作。混入普通调用时只保存提示，独占批次时准备副本并原子受理。
     *
     * @param submission 原调用位置与提交时的交付目标
     * @return 该提交动作的持久结果，以及正式受理后可运行的验收
     * @throws NoSuchElementException run、模型回复或工具调用不存在
     * @throws IllegalArgumentException 指定的调用与 run 或回复不匹配
     * @throws IOException 无法准备验收副本
     * @throws InterruptedException 副本准备期间执行线程被中断
     */
    @Override
    public SubmissionResult submit(Submission submission) throws IOException, InterruptedException {
        Objects.requireNonNull(submission, "submission");
        List<ToolProgress> batch = store.readToolProgress(submission.replyId());
        ToolProgress call = batch.stream()
                .filter(progress -> progress.call().id().equals(submission.toolCallId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("提交调用不属于指定模型回复"));
        Optional<VerificationRun> accepted = verifications.findBySubmission(submission.toolCallId());
        if (accepted.isPresent()) {
            VerificationRun verification = accepted.orElseThrow();
            if (!verification.runId().equals(submission.runId())) {
                throw new IllegalArgumentException("提交调用已被另一 run 的验收受理");
            }
            ToolResult original = call.result()
                    .or(() -> history.readToolResult(submission.toolCallId()))
                    .orElseThrow(() -> new IllegalStateException("已受理验收缺少提交工具结果"));
            return new SubmissionResult(Optional.of(verification), original);
        }
        if (call.result().isPresent()) {
            return new SubmissionResult(Optional.empty(), call.result().orElseThrow());
        }
        if (batch.size() > 1) {
            ToolResult hint = new ToolResult(submission.toolCallId(), ToolResult.Status.FAILURE,
                    "提交验收动作必须独占工具批次；请单独调用 " + VerificationTools.SUBMIT_VERIFICATION + "。",
                    ToolResult.Source.HARNESS, Optional.empty());
            store.saveToolResult(hint);
            return new SubmissionResult(Optional.empty(), hint);
        }
        RunProgress progress = store.findRun(submission.runId())
                .orElseThrow(() -> new NoSuchElementException("Run " + submission.runId()));
        Run run = progress.run();
        if (run.status() != Run.Status.RUNNING || run.phase().orElse(null) != Run.Phase.WORK
                || progress.abortIntentReason().isPresent()) {
            throw new IllegalStateException("Run 当前不能受理验收: " + run.status() + " " + run.phase());
        }
        Session session = store.findSession(run.sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + run.sessionId()));
        List<String> requirementMessageIds = requirementMessageIds(run.id(), run.sessionId());
        VerificationWorkspace.Copy copy = workspace.prepare(session.workspace(), submission.toolCallId());
        String verificationId = "verification-" + submission.toolCallId();
        VerificationRun verification = new VerificationRun(verificationId, run.id(), submission.toolCallId(),
                submission.delivery(), requirementMessageIds, copy,
                settings.verifierReplyLimit(progress.executorReplyLimit()), 0);
        ToolResult success = new ToolResult(submission.toolCallId(), ToolResult.Status.SUCCESS,
                "验收已受理: " + verificationId + "。Verifier 已启动。", ToolResult.Source.HARNESS,
                Optional.empty());
        try {
            VerificationRun acceptedVerification = verifications.accept(verification, success);
            return new SubmissionResult(Optional.of(acceptedVerification), success);
        } catch (IllegalStateException raced) {
            Optional<VerificationRun> existing = verifications.findBySubmission(submission.toolCallId());
            if (existing.isPresent()) {
                ToolResult original = call.result().or(() -> history.readToolResult(submission.toolCallId()))
                        .orElseThrow(() -> new IllegalStateException("已受理验收缺少提交工具结果", raced));
                return new SubmissionResult(existing, original);
            }
            throw raced;
        }
    }

    /**
     * 在 run 验收结束并确认 Verifier 执行停止后标记并清理副本。
     * 单个副本删除失败时保留待清理记录，不阻塞原 run 继续推进。
     *
     * @param runId 原 run ID
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    @Override
    public void cleanupEnded(String runId) throws InterruptedException {
        Objects.requireNonNull(runId, "runId");
        RunProgress progress = store.findRun(runId).orElse(null);
        boolean enteringVerification = progress != null
                && progress.run().status() == Run.Status.RUNNING
                && progress.run().phase().orElse(null) == Run.Phase.VERIFICATION
                && progress.abortIntentReason().isEmpty();
        if (!enteringVerification) {
            // 提交受理刚开始验收时保留在途副本；报告结束或取消时才把验收标记为待清理
            verifications.markActiveCleanupPending(runId);
        }
        cleanupPending();
    }

    /**
     * 处理上次未完成的副本清理，并删除未被在途验收保留的残留副本。
     *
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    @Override
    public void recoverCleanup() throws InterruptedException {
        cleanupPending();
        Set<String> retained = verifications.listActive().stream()
                .map(verification -> verification.copy().id())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        try {
            workspace.removeOrphans(retained);
        } catch (IOException failure) {
            LOGGER.log(Level.WARNING, "验收残留副本清扫失败", failure);
        }
    }

    /**
     * 逐项清理已登记待删除的副本。删除成功后标记收尾完成，失败时保留下次重试依据。
     *
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    private void cleanupPending() throws InterruptedException {
        for (VerificationRun verification : verifications.listPendingCleanup()) {
            try {
                workspace.remove(verification.copy());
                verifications.markCopyCleaned(verification.id());
            } catch (IOException failure) {
                LOGGER.log(Level.WARNING, "验收副本清理失败，保留待清理记录: " + verification.id(), failure);
            }
        }
    }

    /**
     * 收集截至提交请求已实际纳入当前 Executor run 的用户消息。
     * 结果按会话消息序号排列，排除受理时仍待处理的消息和旧 run 未被纳入的首条消息。
     *
     * @param runId 当前 Executor run ID
     * @param sessionId 原 Session ID
     * @return 冻结的用户要求消息 ID
     * @throws NoSuchElementException 会话不存在
     */
    private List<String> requirementMessageIds(String runId, String sessionId) {
        SessionHistory committed = history.readHistory(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        Map<String, String> requestRun = new LinkedHashMap<>();
        for (ModelTurn turn : committed.turns()) {
            requestRun.put(turn.requestId(), turn.runId());
        }
        List<SessionMessage> requirements = new ArrayList<>();
        for (Evidence<SessionMessage> evidence : committed.messages()) {
            SessionMessage message = evidence.value();
            if (message.source() != SessionMessage.Source.USER || message.includedModelRequestId().isEmpty()) {
                continue;
            }
            String included = message.includedModelRequestId().orElseThrow();
            if (runId.equals(requestRun.get(included))) {
                requirements.add(message);
            }
        }
        requirements.sort(java.util.Comparator.comparingLong(SessionMessage::number));
        return requirements.stream().map(SessionMessage::id).toList();
    }
}
