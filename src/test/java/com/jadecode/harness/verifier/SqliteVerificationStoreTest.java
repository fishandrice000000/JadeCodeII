package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 验证验收受理的幂等、报告原子提交、冲突识别、历史读取和清理状态。
 */
class SqliteVerificationStoreTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 两个工作线程从同一完工回复登记候选，两条准备路径都到达后同时推进副本受理。
     * 核对在途记录、磁盘副本和会话中的送验事件均只有一份，并关联同一回复。
     *
     * @throws Exception 并发准备、读取副本或回放时间线失败
     */
    @Test
    void concurrentCompletionAcceptsOneCopyAndOneTimelineEvent() throws Exception {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of());
                var workers = Executors.newFixedThreadPool(2)) {
            String runId = start(fixture).runId();
            var barrier = new CyclicBarrier(2);
            Callable<VerificationRun> submit = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                VerificationRun prepared = prepareRecord(fixture, runId);
                barrier.await(10, TimeUnit.SECONDS);
                assertEquals(VerificationCoordinator.CompletionDecision.VERIFICATION_IN_PROGRESS,
                        fixture.coordinator().checkCompletion(runId));
                return prepared;
            };
            var first = workers.submit(submit);
            var second = workers.submit(submit);
            VerificationRun candidate = first.get(30, TimeUnit.SECONDS);
            assertEquals(candidate, second.get(30, TimeUnit.SECONDS));
            assertEquals(List.of(candidate), fixture.verifications().listActive());
            assertEquals(Optional.of(candidate), fixture.verifications().findActive(runId));
            try (var copies = Files.list(fixture.copyRoot())) {
                assertEquals(List.of(candidate.copy().directory()), copies.toList());
            }
            assertEquals("hello\n", Files.readString(candidate.copy().directory().resolve("notes.txt")));
            String sessionId = fixture.run(runId).sessionId();
            var requests = fixture.history().readSnapshot(sessionId).orElseThrow().timelineEvents()
                    .verificationRequests();
            assertEquals(1, requests.size());
            assertEquals(candidate.id(), requests.getFirst().verificationId());
            assertEquals(candidate.executorFinalReplyId(), requests.getFirst().executorFinalReplyId());
        }
    }

    /**
     * 重复调度同一完工回复时只启动一次正式验收，验收阶段阻止 Executor 新请求。
     */
    @Test
    void acceptIsIdempotentForSameSubmission() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            assertEquals(VerificationCoordinator.CompletionDecision.VERIFICATION_IN_PROGRESS,
                    fixture.coordinator().checkCompletion(started.runId));
            VerificationRun first = fixture.verifications().findActive(started.runId).orElseThrow();
            assertEquals(VerificationCoordinator.CompletionDecision.VERIFICATION_IN_PROGRESS,
                    fixture.coordinator().checkCompletion(started.runId));
            assertEquals(first, fixture.verifications().findActive(started.runId).orElseThrow());
            assertEquals(1, fixture.verifications().listActive().size());
            assertEquals(Optional.of(started.runId), fixture.verifications().findActive(started.runId)
                    .map(VerificationRun::runId));
            String requestId = "mr-run-1-t2";
            assertThrows(IllegalStateException.class,
                    () -> fixture.store().saveExecutorTurn(new com.jadecode.harness.model.ModelRequest(requestId,
                            started.runId, Optional.empty(), 2,
                            new com.jadecode.harness.model.ModelInput(
                                    fixture.settings().executor().modelOptions().base(), "固定输入",
                                    List.of(), List.of())),
                            List.of(), Optional.empty(), Optional.empty()));
            assertThrows(NoSuchElementException.class,
                    () -> fixture.history().readVerifierHistory("verification-missing"));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 报告与报告工具结果同事务提交；相同报告重交幂等，冲突报告被拒绝；清理状态可推进。
     */
    @Test
    void reportCommitIsAtomicIdempotentAndConflictAware() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            fixture.coordinator().checkCompletion(started.runId);
            VerificationRun verification = fixture.verifications().findActive(started.runId).orElseThrow();
            String reportCall = "vcall-" + verification.id() + "-t1-b0";
            fixture.seedVerifierReport(started.runId, verification.id(), 1, reportCall, true);
            VerificationReport report = new VerificationReport(verification.id(), true, "通过", List.of("测试通过"));
            ToolResult result = new ToolResult(reportCall, ToolResult.Status.SUCCESS, "报告已提交",
                    ToolResult.Source.HARNESS, Optional.empty());
            VerificationStore.ReportCommit first = fixture.verifications().commitReport(report, result);
            VerificationStore.ReportCommit second = fixture.verifications().commitReport(report, result);
            assertEquals(first.report(), second.report());
            assertEquals(Run.Status.COMPLETED, first.run().status());
            assertEquals(1, fixture.verifications().readReports(started.runId).size());
            assertThrows(IllegalStateException.class, () -> fixture.verifications().commitReport(
                    new VerificationReport(verification.id(), false, "冲突", List.of("冲突依据")), result));
            List<Evidence<VerificationReport>> reports = fixture.verifications().readReports(started.runId);
            assertTrue(reports.getFirst().value().passed());
            assertEquals(1, fixture.verifications().listPendingCleanup().size());
            fixture.verifications().markCopyCleaned(verification.id());
            assertTrue(fixture.verifications().listPendingCleanup().isEmpty());
            fixture.verifications().markCopyCleaned(verification.id());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 开始复制后用户改写目标，受理事务应废弃旧准备记录并把新原文留给原 Run。
     *
     * @throws Exception 注册准备记录或计算副本摘要失败
     */
    @Test
    void goalChangedDuringPreparationRejectsTheOldCopy() throws Exception {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            VerificationRun pending = prepareRecord(fixture, started.runId);
            String sessionId = fixture.store().findRun(started.runId).orElseThrow().run().sessionId();
            MessageReceipt replacement = (MessageReceipt) fixture.store()
                    .acceptUserMessage(sessionId, "changed", "/goal 后续用户目标", 20);
            assertFalse(fixture.verifications().acceptPrepared(pending.id()));
            assertEquals(Run.Phase.WORK, fixture.store().findRun(started.runId)
                    .orElseThrow().run().phase().orElseThrow());
            assertTrue(fixture.verifications().findActive(started.runId).isEmpty());
            assertEquals(List.of(pending), fixture.verifications().listPendingCleanup());
            assertEquals(replacement.messageId(), fixture.store().readPendingExecutorMessages(started.runId)
                    .getFirst().id());
        }
    }

    /**
     * 失去当前目标的验收耗尽额度时回到原 Run。新验收启动后再重放旧故障也不会改变它的状态。
     *
     * @throws Exception 验收调度或数据库操作失败
     */
    @Test
    void lateVerifierFailureLeavesNewGoalAndNewCandidateRunning() throws Exception {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            String runId = start(fixture).runId();
            fixture.coordinator().checkCompletion(runId);
            VerificationRun old = fixture.verifications().findActive(runId).orElseThrow();
            String sessionId = fixture.store().findRun(runId).orElseThrow().run().sessionId();
            MessageReceipt newer = (MessageReceipt) fixture.store().acceptUserMessage(sessionId, "new", "/goal 新目标", 8);
            String failure = "旧 Verifier 回复额度用尽";
            assertFalse(fixture.verifications().failCandidate(runId, old.executorFinalReplyId(), old.goalMessageId(),
                    old.goal(), failure));
            assertEquals(Run.Phase.WORK, fixture.store().findRun(runId).orElseThrow().run().phase().orElseThrow());
            assertEquals(List.of(newer.messageId()), fixture.store().readPendingExecutorMessages(runId)
                    .stream().map(message -> message.id()).toList());
            fixture.seedFinalReply(runId, List.of(newer.messageId()), 2, "新目标已完成");
            fixture.coordinator().checkCompletion(runId);
            VerificationRun current = fixture.verifications().findActive(runId).orElseThrow();
            assertEquals(newer.messageId(), current.goalMessageId());
            assertFalse(fixture.verifications().failCandidate(runId, old.executorFinalReplyId(), old.goalMessageId(),
                    old.goal(), failure));
            assertEquals(Optional.of(current), fixture.verifications().findActive(runId));
            assertTrue(fixture.store().findRun(runId).orElseThrow().abortIntentReason().isEmpty());
        }
    }

    /**
     * 用户在副本发布后、进入正式验收前中止，重启应处理已提交的中止意图并清理该候选。
     *
     * @throws Exception 操作临时 Workspace 或启动恢复失败
     */
    @Test
    void abortDuringPreparationFinishesAndCleansThePublishedCopyOnRestart() throws Exception {
        VerificationRun pending;
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            pending = prepareRecord(fixture, started.runId);
            assertTrue(fixture.copyWorkspace().prepare(fixture.workspace(), pending.copy(), pending.contentDigest()));
            assertTrue(fixture.store().recordAbortIntent(started.runId, "准备期间用户中止").isPresent());
        }
        try (VerificationFixture recovered = new VerificationFixture(folder, Map.of())) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(pending.runId(), Run.Status.ABORTED);
            recovered.awaitMissing(pending.copy().directory());
            assertTrue(recovered.verifications().listActive().isEmpty());
            assertTrue(recovered.verifications().readReports(pending.runId()).isEmpty());
        }
    }

    /**
     * 以当前已持久化的完工回复、目标和 Workspace 摘要登记准备中的候选。
     *
     * @param fixture 验收测试设施
     * @param runId 已提交完工回复的 Run
     * @return 已保存的准备记录
     * @throws Exception 无法读取候选内容
     */
    private VerificationRun prepareRecord(VerificationFixture fixture, String runId) throws Exception {
        var turn = fixture.store().readLatestExecutorTurn(runId).orElseThrow();
        String replyId = turn.reply().orElseThrow().id();
        var goal = fixture.store().readExecutorTurnGoal(turn.request().id()).orElseThrow();
        VerificationRun candidate = new VerificationRun("verification-" + replyId, runId, replyId,
                goal.messageId(), goal.body(), fixture.copyWorkspace().contentDigest(fixture.workspace()),
                fixture.copyWorkspace().location(replyId), 8);
        return fixture.verifications().beginPreparation(candidate).orElseThrow();
    }

    /**
     * run 中止时把在途验收标记为待清理，之后不再作为在途验收返回。
     */
    @Test
    void activeVerificationCanBeMarkedForCleanupWithoutReport() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            fixture.coordinator().checkCompletion(started.runId);
            VerificationRun verification = fixture.verifications().findActive(started.runId).orElseThrow();
            assertTrue(fixture.verifications().findActive(started.runId).isPresent());
            fixture.verifications().markActiveCleanupPending(started.runId);
            assertTrue(fixture.verifications().findActive(started.runId).isEmpty());
            assertEquals(List.of(verification), fixture.verifications().listPendingCleanup());
            fixture.verifications().markCopyCleaned(verification.id());
            assertTrue(fixture.verifications().listPendingCleanup().isEmpty());
            assertFalse(fixture.verifications().listActive().contains(verification));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 副本删除失败时保留待清理记录，恢复路径仍可继续清理。
     */
    @Test
    void failedCopyRemovalKeepsPendingCleanup() throws Exception {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            fixture.coordinator().checkCompletion(started.runId);
            VerificationRun verification = fixture.verifications().findActive(started.runId).orElseThrow();
            fixture.verifications().markActiveCleanupPending(started.runId);
            VerificationWorkspace failing = new VerificationWorkspace() {
                /**
                 * 使用测试 Workspace 的副本位置规则。
                 *
                 * @param replyId 完工回复 ID
                 * @return 副本位置
                 */
                @Override
                public Copy location(String replyId) {
                    return fixture.copyWorkspace().location(replyId);
                }

                /**
                 * 使用真实副本的文件摘要规则。
                 *
                 * @param workspace 候选目录
                 * @return 候选内容摘要
                 * @throws java.io.IOException 目录或文件读取失败
                 * @throws InterruptedException 摘要计算期间线程中断
                 */
                @Override
                public String contentDigest(Path workspace) throws java.io.IOException, InterruptedException {
                    return fixture.copyWorkspace().contentDigest(workspace);
                }

                /**
                 * 通过测试 Workspace 准备副本并对照原摘要。
                 *
                 * @param workspace 工作目录
                 * @param copy 已登记副本
                 * @param expectedDigest 期望的候选摘要
                 * @return 已准备的内容是否符合预期
                 * @throws java.io.IOException 读取或复制目录失败
                 * @throws InterruptedException 准备副本期间线程中断
                 */
                @Override
                public boolean prepare(Path workspace, Copy copy, String expectedDigest)
                        throws java.io.IOException, InterruptedException {
                    return fixture.copyWorkspace().prepare(workspace, copy, expectedDigest);
                }

                /**
                 * 模拟副本暂时无法删除。
                 *
                 * @param copy 待清理的副本
                 * @throws java.io.IOException 每次调用均模拟删除失败
                 */
                @Override
                public void remove(Copy copy) throws java.io.IOException {
                    throw new java.io.IOException("模拟删除失败");
                }

                /**
                 * 测试只处理已经登记的清理记录。
                 *
                 * @param retainedCopyIds 当前需要保留的正式副本 ID
                 */
                @Override
                public void removeOrphans(Set<String> retainedCopyIds) {
                    // 本用例只验证删除失败后的待清理记录，不执行启动清扫
                }
            };
            StandardVerificationCoordinator coordinator = new StandardVerificationCoordinator(fixture.store(),
                    fixture.verifications(), failing, fixture.settings());
            coordinator.cleanupEnded(started.runId);
            assertEquals(List.of(verification), fixture.verifications().listPendingCleanup());
            fixture.coordinator().cleanupEnded(started.runId);
            assertTrue(fixture.verifications().listPendingCleanup().isEmpty());
        }
    }

    /**
     * 在真实存储中创建 run、目标消息和完工回复。
     *
     * @param fixture 测试设施
     * @return 已启动的 run 及首条消息
     */
    private static Started start(VerificationFixture fixture) {
        Session session = fixture.createSession();
        MessageReceipt receipt = (MessageReceipt) fixture.store()
                .acceptUserMessage(session.id(), "request-1", "/goal 实现 notes.txt。", 20);
        assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                fixture.store().tryStartRun(receipt.runId()));
        fixture.write("notes.txt", "hello\n");
        fixture.seedFinalReply(receipt.runId(), List.of(receipt.messageId()), 1, "notes.txt 已交付");
        return new Started(receipt.runId());
    }

    /**
     * 保存一个已启动 run 的身份。
     *
     * @param runId run ID
     */
    private record Started(String runId) {
    }
}
