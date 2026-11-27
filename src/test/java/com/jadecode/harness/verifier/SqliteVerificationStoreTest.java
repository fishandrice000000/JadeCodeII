package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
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
     * 同一个提交动作重复提交时返回原验收和原工具结果，并保持单条在途记录。
     */
    @Test
    void acceptIsIdempotentForSameSubmission() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            VerificationCoordinator.Submission submission = submission(started, "call-run-1-t1-b0", "交付 notes.txt");
            var first = fixture.coordinator().submit(submission);
            var second = fixture.coordinator().submit(submission);
            assertTrue(first.verification().isPresent());
            assertEquals(first.verification().orElseThrow(), second.verification().orElseThrow());
            assertEquals(first.toolResult(), second.toolResult());
            assertEquals(1, fixture.verifications().listActive().size());
            assertEquals(Optional.of(started.runId), fixture.verifications().findActive(started.runId)
                    .map(VerificationRun::runId));
            String requestId = "mr-run-1-t2";
            assertThrows(IllegalStateException.class,
                    () -> fixture.store().saveExecutorTurn(new com.jadecode.harness.model.ModelRequest(requestId,
                            started.runId, Optional.empty(), 2,
                            new com.jadecode.harness.model.ModelInput(fixture.settings().modelOptions().base(), "固定输入",
                                    List.of(), List.of())),
                            List.of(), Optional.empty(), Optional.empty()));
            assertThrows(NoSuchElementException.class,
                    () -> fixture.verifications().readHistory("verification-missing"));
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
            VerificationRun verification = fixture.coordinator().submit(
                    submission(started, "call-run-1-t1-b0", "交付 notes.txt")).verification().orElseThrow();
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
     * run 中止时把在途验收标记为待清理，之后不再作为在途验收返回。
     */
    @Test
    void activeVerificationCanBeMarkedForCleanupWithoutReport() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Started started = start(fixture);
            VerificationRun verification = fixture.coordinator().submit(
                    submission(started, "call-run-1-t1-b0", "交付 notes.txt")).verification().orElseThrow();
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
            VerificationRun verification = fixture.coordinator().submit(
                    submission(started, "call-run-1-t1-b0", "交付 notes.txt")).verification().orElseThrow();
            fixture.verifications().markActiveCleanupPending(started.runId);
            VerificationWorkspace failing = new VerificationWorkspace() {
                @Override
                public Copy prepare(Path workspace, String submissionToolCallId) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void remove(Copy copy) throws java.io.IOException {
                    throw new java.io.IOException("模拟删除失败");
                }

                @Override
                public void removeOrphans(Set<String> retainedCopyIds) {
                    // 本用例只验证删除失败后的待清理记录，不执行启动清扫
                }
            };
            StandardVerificationCoordinator coordinator = new StandardVerificationCoordinator(fixture.store(),
                    fixture.verifications(), fixture.history(), failing, fixture.settings());
            coordinator.cleanupEnded(started.runId);
            assertEquals(List.of(verification), fixture.verifications().listPendingCleanup());
            fixture.coordinator().cleanupEnded(started.runId);
            assertTrue(fixture.verifications().listPendingCleanup().isEmpty());
        }
    }

    /**
     * 在真实存储中创建 run、首条消息和提交动作。
     *
     * @param fixture 测试设施
     * @return 已启动的 run 及首条消息
     */
    private static Started start(VerificationFixture fixture) {
        Session session = fixture.createSession();
        MessageReceipt receipt = (MessageReceipt) fixture.store()
                .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
        assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                fixture.store().tryStartRun(receipt.runId()));
        fixture.write("notes.txt", "hello\n");
        fixture.seedExecutorSubmission(receipt.runId(), List.of(receipt.messageId()), 1,
                "call-run-1-t1-b0", "交付 notes.txt");
        return new Started(receipt.runId());
    }

    /**
     * 构造指定提交动作的协调器请求。
     *
     * @param started 已启动的 run
     * @param callId 提交动作 ID
     * @param goal 交付目标
     * @return 协调器提交请求
     */
    private static VerificationCoordinator.Submission submission(Started started, String callId, String goal) {
        return new VerificationCoordinator.Submission(started.runId, "reply-run-1-t1", callId,
                new VerificationStore.Delivery(goal, List.of("测试通过")));
    }

    /**
     * 保存一个已启动 run 的身份。
     *
     * @param runId run ID
     */
    private record Started(String runId) {
    }
}
