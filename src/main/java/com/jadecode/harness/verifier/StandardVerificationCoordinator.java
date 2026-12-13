package com.jadecode.harness.verifier;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.io.IOException;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 在 Executor 停止后按用户目标绑定完工回复、准备独立副本并受理验收。
 * 准备中的记录用于重启恢复，报告结束或中止后回收副本。
 */
public final class StandardVerificationCoordinator implements VerificationCoordinator {

    /** 记录副本清理失败的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardVerificationCoordinator.class.getName());

    /** 提供 run、消息和工具断点的执行存储。 */
    private final ExecutionStore store;

    /** 保存验收受理、报告和清理状态的验收存储。 */
    private final VerificationStore verifications;

    /** 准备和清理验收副本。 */
    private final VerificationWorkspace workspace;

    /** 新登记的验收候选使用的 Verifier 回复额度。 */
    private final int verifierReplyLimit;

    /**
     * 创建交付与验收协调器并保存新候选使用的默认回复额度。
     *
     * @param store 提供 run、消息和工具断点的执行存储
     * @param verifications 保存验收记录、报告和清理状态的存储
     * @param workspace 准备和清理验收副本
     * @param verifierReplyLimit 新候选受理后允许提交的 Verifier 完整回复条数
     * @throws IllegalArgumentException 回复额度小于一
     */
    public StandardVerificationCoordinator(ExecutionStore store, VerificationStore verifications,
            VerificationWorkspace workspace, int verifierReplyLimit) {
        this.store = Objects.requireNonNull(store, "store");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        if (verifierReplyLimit < 1) {
            throw new IllegalArgumentException("Verifier 回复额度必须为正数");
        }
        this.verifierReplyLimit = verifierReplyLimit;
    }

    /**
     * 核对当前目标、最新回复和待处理消息。新候选保存内容摘要与默认回复额度，已有候选复用原记录，副本就绪后才切换阶段。
     *
     * @param runId 完工回复所属 Run
     * @return 收尾后需要推进的工作
     * @throws NoSuchElementException Run 或 Session 不存在
     * @throws InterruptedException 计算摘要、复制或清理期间线程被中断
     */
    @Override
    public CompletionDecision checkCompletion(String runId) throws InterruptedException {
        RunProgress progress = store.findRun(runId).orElseThrow();
        if (progress.abortIntentReason().isPresent()) {
            return CompletionDecision.ABORT_REQUESTED;
        }
        Run run = progress.run();
        if (run.status() != Run.Status.RUNNING) {
            return CompletionDecision.READY;
        }
        if (verifications.findActive(runId).isPresent()) {
            return CompletionDecision.VERIFICATION_IN_PROGRESS;
        }
        if (!store.readPendingExecutorMessages(runId).isEmpty()) {
            return CompletionDecision.USER_MESSAGES_PENDING;
        }
        var currentGoal = store.readRunGoal(runId);
        if (currentGoal.isEmpty()) {
            return CompletionDecision.READY;
        }
        var turn = store.readLatestExecutorTurn(runId).orElseThrow();
        if (turn.reply().isEmpty() || !turn.reply().orElseThrow().toolCalls().isEmpty()
                || !store.readExecutorTurnGoal(turn.request().id()).equals(currentGoal)) {
            return CompletionDecision.USER_MESSAGES_PENDING;
        }
        var goal = currentGoal.orElseThrow();
        String replyId = turn.reply().orElseThrow().id();
        Session session = store.findSession(run.sessionId()).orElseThrow();
        try {
            Optional<VerificationRun> candidate = verifications.findByReply(replyId);
            if (candidate.isEmpty()) {
                VerificationRun proposed = new VerificationRun("verification-" + replyId, runId, replyId,
                        goal.messageId(), goal.body(), workspace.contentDigest(session.workspace()),
                        workspace.location(replyId),
                        verifierReplyLimit);
                candidate = verifications.beginPreparation(proposed);
            }
            if (candidate.isEmpty()) {
                return CompletionDecision.USER_MESSAGES_PENDING;
            }
            VerificationRun saved = candidate.orElseThrow();
            if (!workspace.prepare(session.workspace(), saved.copy(), saved.contentDigest())) {
                verifications.invalidatePreparation(saved.id(), "候选内容已变化，请检查当前 Workspace 后重新给出完工答复。");
                cleanupPending();
                return CompletionDecision.USER_MESSAGES_PENDING;
            }
            boolean accepted = verifications.acceptPrepared(saved.id());
            cleanupPending();
            return accepted ? CompletionDecision.VERIFICATION_IN_PROGRESS : CompletionDecision.USER_MESSAGES_PENDING;
        } catch (IOException failure) {
            boolean abort = verifications.failCandidate(runId, replyId, goal.messageId(), goal.body(),
                    "无法准备验收副本: " + failure.getMessage());
            return abort ? CompletionDecision.ABORT_REQUESTED : CompletionDecision.USER_MESSAGES_PENDING;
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
        // 中止事务可能已提交，而独立副本的清理还没有被调度。
        for (VerificationRun candidate : verifications.listActive()) {
            Run.Status status = store.findRun(candidate.runId()).orElseThrow().run().status();
            if (status == Run.Status.ABORTED || status == Run.Status.COMPLETED) {
                verifications.markActiveCleanupPending(candidate.runId());
            }
        }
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

}
