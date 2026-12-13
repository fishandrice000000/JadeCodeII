package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.fixture.RecordingSandbox.ExecutionPlan;
import com.jadecode.harness.fixture.RecordingSandbox.WorkerOutcome;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 用真实临时 SQLite、真实 Workspace 副本、固定模型回复和可控 Sandbox 验证 SPEC 06 的
 * 咨询完成、完工自动送验、独立验收、额度、副本隔离与清理。
 */
class VerificationFlowTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 普通咨询没有显式目标，最终答复后直接完成。
     */
    @Test
    void consultationCompletesWithoutVerification() {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.text("这是一个学习项目。")));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下这个项目。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            assertTrue(fixture.store().readRunGoal(runId).isEmpty());
            assertTrue(fixture.verifications().listActive().isEmpty());
            assertTrue(fixture.verifications().readReports(runId).isEmpty());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Executor 写入原 Workspace 后提交验收。Verifier 从最新断点取得工具回复，
     * 在副本中按原顺序读取两次并报告通过。核对挂载、缓存重映射、独立额度、报告和清理。
     */
    @Test
    void finalReplyPassesInIndependentCopyWithFixedQuota() {
        String submitCall = "reply-run-1-t2";
        String verificationId = "verification-" + submitCall;
        String executorWrite = "call-run-1-t1-b0";
        String verifierRead = "vcall-" + verificationId + "-t1-b0";
        String verifierSecondRead = "vcall-" + verificationId + "-t1-b1";
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "hello\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.text("实现 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.calls(
                        new ToolCallBlock("provider-read-1", "read_file",
                                VerificationFixture.pathArguments("notes.txt")),
                        new ToolCallBlock("provider-read-2", "read_file",
                                VerificationFixture.pathArguments("verification-artifact.txt")))),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().plan(executorWrite, new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf(executorWrite).workingDirectory(), "notes.txt",
                            "hello\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入完成。"))));
            fixture.sandbox().plan(verifierRead, new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf(verifierRead).workingDirectory(),
                            "verification-artifact.txt", "built\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取完成。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 实现 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            VerificationRun verification = fixture.verifications().findLatest(runId).orElseThrow();
            assertEquals(10, verification.replyLimit());
            assertEquals(fixture.store().readRunGoal(runId).orElseThrow().messageId(), verification.goalMessageId());
            assertEquals(2, fixture.store().countCommittedExecutorReplies(runId));
            assertEquals(2, fixture.verifications().countCommittedReplies(verification.id()));
            List<Evidence<VerificationReport>> reports = fixture.verifications().readReports(runId);
            assertEquals(1, reports.size());
            assertTrue(reports.getFirst().value().passed());

            Sandbox.Environment verifierEnvironment = fixture.sandbox().environmentOf(verifierRead);
            assertEquals(verification.copy().directory(), verifierEnvironment.workingDirectory());
            assertEquals(verification.copy().directory().resolve("cache"),
                    verifierEnvironment.cacheMounts().getFirst().source());
            assertTrue(Files.exists(fixture.workspace().resolve("notes.txt")));
            assertFalse(Files.exists(fixture.workspace().resolve("verification-artifact.txt")));
            fixture.awaitMissing(verification.copy().directory());
            assertEquals(0, countChildren(fixture.copyRoot()));

            ModelInput verifierInput = fixture.store()
                    .readTurnProgress("vr-" + verification.id() + "-t1").orElseThrow().request().input();
            assertTrue(verifierInput.tools().stream().noneMatch(tool -> tool.name().equals("write_file")));
            assertTrue(verifierInput.tools().stream()
                    .anyMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION_REPORT)));
            assertTrue(textOf(verifierInput).contains("实现 notes.txt。"));
            List<ModelTurn> verifierHistory = fixture.history().readVerifierHistory(verification.id());
            assertEquals(2, verifierHistory.size());
            assertEquals(List.of(verifierRead, verifierSecondRead), verifierHistory.getFirst().results().stream()
                    .map(result -> result.value().toolCallId()).toList());
            assertEquals(List.of(verifierRead, verifierSecondRead), fixture.sandbox().events().stream()
                    .filter(event -> event.startsWith("execute:vcall-")).map(event -> event.split(":")[1]).toList());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 首次验收失败后回到 WORK，Executor 根据报告修复并再次提交；第二次验收使用新副本和新额度并通过。
     */
    @Test
    void failedVerificationReturnsToWorkAndRepairPassesNewVerification() {
        String firstSubmit = "reply-run-1-t2";
        String firstVerification = "verification-" + firstSubmit;
        String repairWrite = "call-run-1-t3-b0";
        String secondSubmit = "reply-run-1-t4";
        String secondVerification = "verification-" + secondSubmit;
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "v1\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.text("交付 notes.txt")),
                "vr-" + firstVerification + "-t1", List.of(VerificationFixture.report(false)),
                "mr-run-1-t3", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "v2\n"))),
                "mr-run-1-t4", List.of(VerificationFixture.text("交付修复后的 notes.txt")),
                "vr-" + secondVerification + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().plan("call-run-1-t1-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t1-b0").workingDirectory(),
                            "notes.txt", "v1\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 v1。"))));
            fixture.sandbox().plan(repairWrite, new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf(repairWrite).workingDirectory(),
                            "notes.txt", "v2\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 v2。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 实现 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            List<Evidence<VerificationReport>> reports = fixture.verifications().readReports(runId);
            assertEquals(2, reports.size());
            assertFalse(reports.get(0).value().passed());
            assertTrue(reports.get(1).value().passed());
            VerificationRun first = fixture.verifications().findByReply(firstSubmit).orElseThrow();
            VerificationRun second = fixture.verifications().findByReply(secondSubmit).orElseThrow();
            assertFalse(first.copy().directory().equals(second.copy().directory()));
            assertEquals(10, first.replyLimit());
            assertEquals(10, second.replyLimit());
            assertEquals(first.goalMessageId(), second.goalMessageId());
            assertEquals(4, fixture.store().countCommittedExecutorReplies(runId));
            assertEquals(1, fixture.verifications().countCommittedReplies(first.id()));
            assertEquals(1, fixture.verifications().countCommittedReplies(second.id()));
            String repairInput = textOf(fixture.store().readTurnProgress("mr-run-1-t3").orElseThrow()
                    .request().input());
            assertTrue(repairInput.contains("验收报告 " + firstVerification));
            assertTrue(repairInput.contains("验收未通过"));
            assertTrue(Files.readString(fixture.workspace().resolve("notes.txt")).contains("v2"));
            fixture.awaitMissing(first.copy().directory());
            fixture.awaitMissing(second.copy().directory());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Executor 发出旧工具名时得到目录缺项回执，同批其他工具照常执行。
     */
    @Test
    void removedSubmissionToolCannotStartVerification() {
        String secondSubmit = "reply-run-1-t2";
        String verificationId = "verification-" + secondSubmit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var submit = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-submit",
                "submit_verification", JsonNodeFactory.instance.objectNode());
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(new com.jadecode.harness.model.ModelAdapter.Success(
                        new com.jadecode.harness.model.Message(com.jadecode.harness.model.Message.Role.ASSISTANT,
                                List.of(read, submit), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty())),
                "mr-run-1-t2", List.of(VerificationFixture.text("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 读取并交付。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            var firstBatch = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(2, firstBatch.size());
            assertTrue(firstBatch.get(0).result().isPresent());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    firstBatch.get(1).result().orElseThrow().status());
            assertTrue(firstBatch.get(1).result().orElseThrow().output().contains("当前工具目录没有"));
            assertTrue(fixture.verifications().findByReply("call-run-1-t1-b1").isEmpty());
            assertTrue(fixture.verifications().findByReply(secondSubmit).isPresent());
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 完整副本发布前后分别重启，原工作目录已变化；仅完整发布的原候选可以继续受理。
     *
     * @param published 是否已发布与准备记录相符的完整副本
     * @throws Exception 打开数据库、读写副本或恢复失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void recoveryChecksThePreparedCandidateInsteadOfRebindingItsReply(boolean published) throws Exception {
        String runId;
        String oldReply;
        String originalDigest;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            first.write("notes.txt", "v1");
            var session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "request", "/goal 发布 notes.txt", 20);
            runId = receipt.runId();
            first.store().tryStartRun(runId);
            oldReply = first.seedFinalReply(runId, List.of(receipt.messageId()), 1, "v1 完工");
            var copies = first.copyWorkspace();
            originalDigest = copies.contentDigest(first.workspace());
            var copy = copies.location(oldReply);
            VerificationRun candidate = new VerificationRun("verification-" + oldReply, runId, oldReply,
                    receipt.messageId(), "发布 notes.txt", originalDigest, copy, 7);
            assertTrue(first.verifications().beginPreparation(candidate).isPresent());
            if (published) {
                assertTrue(copies.prepare(first.workspace(), copy, originalDigest));
            }
            first.write("notes.txt", "v2");
        }
        String expectedReply = published ? oldReply : "reply-" + runId + "-t2";
        String verificationId = "verification-" + expectedReply;
        var script = Map.<String, List<AttemptResult>>of(
                "mr-" + runId + "-t2", List.of(VerificationFixture.text("已复核 v2")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture recovered = new VerificationFixture(folder, script)) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            var last = recovered.verifications().findLatest(runId).orElseThrow();
            assertEquals(expectedReply, last.executorFinalReplyId());
            assertEquals(published ? 7 : 10, last.replyLimit());
            assertEquals(published, originalDigest.equals(last.contentDigest()));
            assertEquals(published ? 1 : 2, recovered.store().countCommittedExecutorReplies(runId));
            assertEquals(1, recovered.verifications().readReports(runId).size());
            recovered.awaitMissing(last.copy().directory());
        }
    }

    /**
     * 验收期间变更目标后，旧 Verifier 的回复额度耗尽只结束旧验收。原 Run 继续按新目标完工送验。
     *
     * @throws Exception 准备已耗尽额度的验收断点或恢复失败
     */
    @Test
    void supersededVerifierQuotaCannotAbortTheNewGoal() throws Exception {
        String runId;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            var session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "first", "/goal 目标一", 20);
            runId = receipt.runId();
            first.store().tryStartRun(runId);
            first.seedFinalReply(runId, List.of(receipt.messageId()), 1, "第一次完工");
            first.coordinator().checkCompletion(runId);
            var old = first.verifications().findActive(runId).orElseThrow();
            for (int turn = 1; turn <= old.replyLimit(); turn++) {
                first.seedVerifierText(runId, old.id(), turn, "仍在检查");
            }
            first.store().acceptUserMessage(session.id(), "update", "/goal 目标二", 20);
        }
        String newId = "verification-reply-" + runId + "-t2";
        var script = Map.<String, List<AttemptResult>>of(
                "mr-" + runId + "-t2", List.of(VerificationFixture.text("第二次完工")),
                "vr-" + newId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture recovered = new VerificationFixture(folder, script)) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            assertEquals(List.of(newId), recovered.verifications().readReports(runId).stream()
                    .map(value -> value.value().verificationId()).toList());
            var last = recovered.verifications().findLatest(runId).orElseThrow();
            assertEquals("目标二", last.goal());
            recovered.awaitMissing(last.copy().directory());
        }
    }

    /**
     * Executor 的最后一条回复可以送验，Verifier 的最后一条回复可以提交通过报告。
     *
     * @throws Exception 固定模型推进或恢复失败
     */
    @Test
    void finalRepliesAtBothQuotaLimitsStillComplete() throws Exception {
        String runId;
        String verificationId;
        int verifierLimit;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            var session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "first", "/goal 目标", 1);
            runId = receipt.runId();
            first.store().tryStartRun(runId);
            first.seedFinalReply(runId, List.of(receipt.messageId()), 1, "在最后一条回复完工");
            first.coordinator().checkCompletion(runId);
            var candidate = first.verifications().findActive(runId).orElseThrow();
            verificationId = candidate.id();
            verifierLimit = candidate.replyLimit();
            for (int turn = 1; turn < verifierLimit; turn++) {
                first.seedVerifierText(runId, candidate.id(), turn, "仍在检查");
            }
        }
        var script = Map.<String, List<AttemptResult>>of("vr-" + verificationId + "-t" + verifierLimit,
                List.of(VerificationFixture.report(true)));
        try (VerificationFixture recovered = new VerificationFixture(folder, script)) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            assertEquals(1, recovered.store().countCommittedExecutorReplies(runId));
            assertEquals(verifierLimit, recovered.verifications().countCommittedReplies(verificationId));
            recovered.awaitMissing(recovered.verifications().findLatest(runId).orElseThrow().copy().directory());
        }
    }

    /**
     * 正式受理后中断时复用同一验收 ID、副本和额度，确认旧 Sandbox 停止后从工具断点续接。
     */
    @Test
    void postAcceptRecoveryReusesVerificationCopyQuotaAndToolBreakpoint() {
        String callId = "reply-run-1-t1";
        String verificationId = "verification-" + callId;
        String verifierCall = "vcall-" + verificationId + "-t1-b0";
        String runId;
        Path copyPath;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            first.write("notes.txt", "v1\n");
            Session session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "request-1", "/goal 实现 notes.txt。", 20);
            runId = receipt.runId();
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    first.store().tryStartRun(runId));
            first.seedFinalReply(runId, List.of(receipt.messageId()), 1, "候选已完成");
            first.coordinator().checkCompletion(runId);
            VerificationRun verification = first.verifications().findActive(runId).orElseThrow();
            copyPath = verification.copy().directory();
            first.seedVerifierTool(runId, verificationId, 1, verifierCall, "read_file",
                    VerificationFixture.pathArguments("notes.txt"));
            Sandbox.Environment environment = first.registerVerifierSandbox(runId, verification);
            first.recordVerifierStart(verifierCall, environment.registration().id(), 1);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        Map<String, List<AttemptResult>> script = Map.of(
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture recovered = new VerificationFixture(folder, script)) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            VerificationRun verification = recovered.verifications().findLatest(runId).orElseThrow();
            assertEquals(verificationId, verification.id());
            assertEquals(copyPath, verification.copy().directory());
            assertEquals(10, verification.replyLimit());
            assertEquals(2, recovered.verifications().countCommittedReplies(verificationId));
            var readProgress = recovered.store().readToolProgress("vreply-" + verificationId + "-t1").getFirst();
            assertEquals(2, readProgress.attempts().size());
            assertTrue(readProgress.result().isPresent());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.SUCCESS,
                    readProgress.result().orElseThrow().status());
            recovered.awaitMissing(copyPath);
            assertEquals(1, recovered.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Verifier 缺镜像时由 Harness 保存失败报告，Executor 在同一 run 收到故障说明。
     *
     * @throws Exception 测试 Workspace 或等待失败
     */
    @Test
    void missingVerifierImageReportsFailureAndReturnsToExecutor() throws Exception {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.text("交付 notes.txt")),
                "mr-run-1-t2", List.of(new Failure(FailureKind.REQUEST_FAILED, false, "测试到此结束", Optional.empty())),
                "vr-verification-reply-run-1-t1-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().reportImageMissing();
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 验收 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.ABORTED);
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t2").isPresent());
            VerificationReport report = fixture.verifications().readReports(runId).getFirst().value();
            assertFalse(report.passed());
            assertTrue(report.summary().contains("缺少 Sandbox 镜像: test-image"));
            assertEquals(Run.Phase.WORK, fixture.run(runId).phase().orElseThrow());
            assertTrue(fixture.verifications().findActive(runId).isEmpty());
        }
    }

    /**
     * 创建失败且停止未确认时保留副本和资格，确认后提交环境故障报告。
     *
     * @throws Exception 测试 Workspace 或恢复失败
     */
    @Test
    void failedVerifierCreationWaitsForStopConfirmationBeforeReporting() throws Exception {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.text("交付 notes.txt")),
                "mr-run-1-t2", List.of(new Failure(FailureKind.REQUEST_FAILED, false, "测试到此结束", Optional.empty())),
                "vr-verification-reply-run-1-t1-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().failCreation("Docker 创建拒绝");
            fixture.sandbox().failStops(50);
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 验收 notes.txt。");
            fixture.await(() -> fixture.run(runId).reason().orElse("").contains("等待 Sandbox 停止确认"));
            VerificationRun pending = fixture.verifications().findActive(runId).orElseThrow();
            assertTrue(Files.isDirectory(pending.copy().directory()));
            assertTrue(fixture.verifications().readReports(runId).isEmpty());
            assertEquals(Optional.of(runId), fixture.store().readExecutionOccupancy(runId).orElseThrow()
                    .workspaceHolderRunId());
            fixture.sandbox().failStops(0);
            fixture.runtime().recoverAfterRestart();
            fixture.awaitStatus(runId, Run.Status.ABORTED);
            fixture.awaitMissing(pending.copy().directory());
            VerificationReport report = fixture.verifications().readReports(runId).getFirst().value();
            assertEquals(pending.id(), report.verificationId());
            assertFalse(report.passed());
            assertTrue(report.summary().contains("Docker 创建拒绝"));
        }
    }

    /**
     * Verifier 报告前旧环境无法确认停止时保留验收阶段、副本和执行资格；恢复后继续提交报告。
     */
    @Test
    void unconfirmedVerifierStopKeepsVerificationAndWorkspaceUntilRecovery() {
        String submit = "reply-run-1-t2";
        String verificationId = "verification-" + submit;
        String verifierRead = "vcall-" + verificationId + "-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "hello\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.text("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            fixture.sandbox().plan("call-run-1-t1-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t1-b0").workingDirectory(),
                            "notes.txt", "hello\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入完成。"))));
            fixture.sandbox().plan(verifierRead, ExecutionPlan.blocked(release,
                    new WorkerResult(WorkerStatus.SUCCESS, "读取完成。")));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 实现 notes.txt。");
            fixture.awaitVerification(runId);
            fixture.await(() -> fixture.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:" + verifierRead)));
            fixture.sandbox().failStops(50);
            release.countDown();
            fixture.await(() -> fixture.store().findRun(runId).orElseThrow().run().reason()
                    .filter(reason -> reason.contains("等待 Sandbox 停止确认")).isPresent());
            Run waiting = fixture.run(runId);
            assertEquals(Run.Status.RUNNING, waiting.status());
            assertEquals(Run.Phase.VERIFICATION, waiting.phase().orElseThrow());
            VerificationRun verification = fixture.verifications().findActive(runId).orElseThrow();
            assertTrue(Files.exists(verification.copy().directory()));
            assertEquals(Optional.of(runId), fixture.store().readExecutionOccupancy(runId).orElseThrow()
                    .workspaceHolderRunId());
            fixture.sandbox().failStops(0);
            fixture.runtime().recoverAfterRestart();
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            fixture.awaitMissing(verification.copy().directory());
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 首条消息为咨询，运行中追加 /goal 后，原 Run 自动送验。
     */
    @Test
    void consultationThenAppendedDeliveryRequirementEnablesGateInSameRun() {
        String submit = "reply-run-1-t2";
        String verificationId = "verification-" + submit;
        String readCall = "call-run-1-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))),
                "mr-run-1-t2", List.of(VerificationFixture.text("实现说明文档")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            fixture.sandbox().plan(readCall, new ExecutionPlan(
                    () -> fixture.store().acceptUserMessage(fixture.session("session-1").id(), "request-2",
                            "/goal 请实现说明文档。", 20),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取完成。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            assertTrue(fixture.store().readExecutorTurnGoal("mr-run-1-t1").isEmpty());
            assertTrue(fixture.store().readExecutorTurnGoal("mr-run-1-t2").isPresent());
            assertEquals(1, fixture.store().readRunGoal(runId).orElseThrow().revision());
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 验收期间修改目标，旧报告仅归档，须等新目标的候选通过才完成 Run。
     */
    @Test
    void deliveryRequirementDuringVerificationRequiresNewPassingReport() {
        String firstSubmit = "reply-run-1-t2";
        String firstVerification = "verification-" + firstSubmit;
        String verifierRead = "vcall-" + firstVerification + "-t1-b0";
        String secondSubmit = "reply-run-1-t4";
        String secondVerification = "verification-" + secondSubmit;
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("a.txt", "a\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.text("交付 A")),
                "vr-" + firstVerification + "-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("a.txt"))),
                "vr-" + firstVerification + "-t2", List.of(VerificationFixture.report(true)),
                "mr-run-1-t3", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("b.txt", "b\n"))),
                "mr-run-1-t4", List.of(VerificationFixture.text("交付 B")),
                "vr-" + secondVerification + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().plan("call-run-1-t1-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t1-b0").workingDirectory(),
                            "a.txt", "a\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 A。"))));
            fixture.sandbox().plan(verifierRead, new ExecutionPlan(
                    () -> fixture.store().acceptUserMessage(fixture.session("session-1").id(), "request-2",
                            "/goal 再实现 B。", 20),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取 A。"))));
            fixture.sandbox().plan("call-run-1-t3-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t3-b0").workingDirectory(),
                            "b.txt", "b\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 B。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 实现 A。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            assertEquals(2, fixture.store().readRunGoal(runId).orElseThrow().revision());
            VerificationRun first = fixture.verifications().findByReply(firstSubmit).orElseThrow();
            VerificationRun second = fixture.verifications().findByReply(secondSubmit).orElseThrow();
            assertEquals("实现 A。", first.goal());
            assertEquals("再实现 B。", second.goal());
            assertFalse(first.goalMessageId().equals(second.goalMessageId()));
            assertEquals(2, fixture.verifications().readReports(runId).size());
            assertTrue(fixture.verifications().readReports(runId).stream().allMatch(report -> report.value().passed()));
            assertTrue(Files.exists(fixture.workspace().resolve("a.txt")));
            assertTrue(Files.exists(fixture.workspace().resolve("b.txt")));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Verifier 的 Shell 预授权按原 Workspace 匹配，实际挂载目录仍为验收副本。
     */
    @Test
    void verifierShellUsesOriginalWorkspacePreapprovalAndCopyMount() {
        String submit = "reply-run-1-t1";
        String verificationId = "verification-" + submit;
        String verifierShell = "vcall-" + verificationId + "-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.text("交付测试")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.toolReply("shell",
                        VerificationFixture.shellArguments("touch evidence.txt"))),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script,
                List.of("touch evidence.txt"))) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 运行测试。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            Sandbox.Environment environment = fixture.sandbox().environmentOf(verifierShell);
            VerificationRun verification = fixture.verifications().findLatest(runId).orElseThrow();
            assertEquals(verification.copy().directory(), environment.workingDirectory());
            assertFalse(fixture.workspace().equals(environment.workingDirectory()));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Executor 误发报告动作时，目录缺项保存失败结果，同批普通调用继续，下一次请求仍会发出。
     */
    @Test
    void executorWrongReportActionGetsCatalogFailureAndContinuesBatch() {
        String submit = "reply-run-1-t2";
        String verificationId = "verification-" + submit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var wrongReport = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-report",
                VerificationTools.SUBMIT_VERIFICATION_REPORT, VerificationFixture.reportArguments(true));
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.calls(read, wrongReport)),
                "mr-run-1-t2", List.of(VerificationFixture.text("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 读取并交付。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            var batch = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(2, batch.size());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.SUCCESS,
                    batch.get(0).result().orElseThrow().status());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    batch.get(1).result().orElseThrow().status());
            assertTrue(batch.get(1).result().orElseThrow().output()
                    .contains("当前工具目录没有 `" + VerificationTools.SUBMIT_VERIFICATION_REPORT + "`"));
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t2").isPresent());
            ModelInput input = fixture.store().readTurnProgress("mr-run-1-t1").orElseThrow().request().input();
            assertTrue(input.tools().stream()
                    .noneMatch(tool -> tool.name().equals("submit_verification")));
            assertTrue(input.tools().stream()
                    .noneMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION_REPORT)));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Verifier 误发写文件动作时，目录缺项保存失败结果，同批读取继续，下一次 Verifier 请求仍会发出。
     */
    @Test
    void verifierWrongWriteActionGetsCatalogFailureAndContinuesBatch() {
        String submit = "reply-run-1-t1";
        String verificationId = "verification-" + submit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var wrongWrite = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-write", "write_file",
                VerificationFixture.writeArguments("x.txt", "x\n"));
        var wrongSubmit = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-submit",
                "submit_verification", JsonNodeFactory.instance.objectNode());
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(VerificationFixture.text("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.calls(read, wrongWrite, wrongSubmit)),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "/goal 读取并交付。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            var firstTurn = fixture.history().readVerifierHistory(verificationId).getFirst();
            assertEquals(3, firstTurn.results().size());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.SUCCESS,
                    firstTurn.results().get(0).value().status());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    firstTurn.results().get(1).value().status());
            assertTrue(firstTurn.results().get(1).value().output()
                    .contains("当前工具目录没有 `write_file`"));
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    firstTurn.results().get(2).value().status());
            assertTrue(firstTurn.results().get(2).value().output()
                    .contains("当前工具目录没有 `submit_verification`"));
            assertTrue(fixture.store().readTurnProgress("vr-" + verificationId + "-t2").isPresent());
            ModelInput input = fixture.store().readTurnProgress("vr-" + verificationId + "-t1").orElseThrow()
                    .request().input();
            assertTrue(input.tools().stream()
                    .anyMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION_REPORT)));
            assertTrue(input.tools().stream().noneMatch(tool -> tool.name().equals("write_file")));
            assertTrue(input.tools().stream()
                    .noneMatch(tool -> tool.name().equals("submit_verification")));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 从已保存但尚未执行的错误验收动作恢复时，仍按目录缺项保存失败结果并发出下一次请求。
     */
    @Test
    void savedWrongActionRecoversToSameCatalogFailure() {
        String runId;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            Session session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "request-1", "读取并交付。", 20);
            runId = receipt.runId();
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    first.store().tryStartRun(runId));
            first.write("notes.txt", "hello\n");
            first.seedExecutorTool(runId, List.of(receipt.messageId()), 1, "call-run-1-t1-b0",
                    VerificationTools.SUBMIT_VERIFICATION_REPORT, VerificationFixture.reportArguments(true));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t2", List.of(VerificationFixture.text("已完成。")));
        try (VerificationFixture recovered = new VerificationFixture(folder, script)) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            var progress = recovered.store().readToolProgress("reply-run-1-t1").getFirst();
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    progress.result().orElseThrow().status());
            assertTrue(progress.result().orElseThrow().output()
                    .contains("当前工具目录没有 `" + VerificationTools.SUBMIT_VERIFICATION_REPORT + "`"));
            assertTrue(recovered.store().readTurnProgress("mr-run-1-t2").isPresent());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 在调用执行前把指定正文写入当前 Sandbox 的挂载目录。
     *
     * @param directory 目标目录
     * @param relative 相对文件路径
     * @param content 文件正文
     */
    private static void write(Path directory, String relative, String content) {
        try {
            Path target = directory.resolve(relative);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * 拼接模型输入中的文本和工具结果正文。
     *
     * @param input 模型输入
     * @return 拼接后的文本
     */
    private static String textOf(ModelInput input) {
        StringBuilder text = new StringBuilder();
        for (com.jadecode.harness.model.Message message : input.messages()) {
            for (var block : message.content()) {
                if (block instanceof com.jadecode.harness.model.ContentBlock.TextBlock value) {
                    text.append(value.text()).append('\n');
                } else if (block instanceof com.jadecode.harness.model.ContentBlock.ToolResultContent value) {
                    text.append(value.content()).append('\n');
                }
            }
        }
        return text.toString();
    }

    /**
     * 统计目录下直接子项数量。
     *
     * @param directory 目录
     * @return 子项数量，目录不存在时为零
     */
    private static long countChildren(Path directory) throws java.io.IOException {
        if (!Files.isDirectory(directory)) {
            return 0;
        }
        try (var children = Files.list(directory)) {
            return children.count();
        }
    }
}
