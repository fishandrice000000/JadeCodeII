package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.fixture.RecordingSandbox.ExecutionPlan;
import com.jadecode.harness.fixture.RecordingSandbox.WorkerOutcome;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.ToolResult;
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

/**
 * 用真实临时 SQLite、真实 Workspace 副本、固定模型回复和可控 Sandbox 验证 SPEC 06 的
 * 咨询完成、显式提交、独立验收、额度、副本隔离与清理。
 */
class VerificationFlowTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 普通咨询由 Harness 判定为不要求交付，最终答复后直接完成。
     */
    @Test
    void consultationCompletesWithoutVerification() {
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(false)),
                "mr-run-1-t1", List.of(VerificationFixture.text("这是一个学习项目。")));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下这个项目。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            assertEquals(Optional.of(false),
                    fixture.store().readDeliveryJudgement("mr-run-1-t1").map(DeliveryJudgement::required));
            assertTrue(fixture.verifications().listActive().isEmpty());
            assertTrue(fixture.verifications().readReports(runId).isEmpty());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 同一逻辑模型请求重试沿用已提交的交付判定，不重新发起判定请求。
     */
    @Test
    void retryReusesCommittedDeliveryJudgement() {
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(false)),
                "mr-run-1-t1", List.of(new Failure(FailureKind.REQUEST_FAILED, true, "临时失败", Optional.empty()),
                        VerificationFixture.text("已完成。")));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下这个项目。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            DeliveryJudgement judgement = fixture.store().readDeliveryJudgement("mr-run-1-t1").orElseThrow();
            assertFalse(judgement.required());
            assertEquals(1, judgement.attemptCount());
            assertEquals(2, fixture.store().readTurnProgress("mr-run-1-t1").orElseThrow().attemptCount());
            assertTrue(fixture.verifications().readReports(runId).isEmpty());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 咨询判定不要求交付，但 Executor 主动提交且报告失败时，完成门槛继续生效。
     */
    @Test
    void consultationWithFailedVoluntarySubmissionKeepsCompletionGate() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt receipt = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-1", "介绍一下这个项目。", 20);
            String runId = receipt.runId();
            assertEquals(StartResult.STARTED, fixture.store().tryStartRun(runId));
            fixture.seedConsultationSubmission(runId, List.of(receipt.messageId()), 1, "call-run-1-t1-b0",
                    "咨询交付");
            VerificationRun verification = fixture.coordinator().submit(new VerificationCoordinator.Submission(
                    runId, "reply-run-1-t1", "call-run-1-t1-b0",
                    new VerificationStore.Delivery("咨询交付", List.of("测试通过"))))
                    .verification().orElseThrow();
            String reportCall = "vcall-" + verification.id() + "-t1-b0";
            fixture.seedVerifierReport(runId, verification.id(), 1, reportCall, false);
            VerificationReport report = new VerificationReport(verification.id(), false, "未通过",
                    List.of("测试失败"));
            ToolResult reportResult = new ToolResult(reportCall, ToolResult.Status.SUCCESS, "报告已提交",
                    ToolResult.Source.HARNESS, Optional.empty());
            fixture.verifications().commitReport(report, reportResult);
            assertFalse(fixture.store().readDeliveryState(runId).required());
            assertEquals(VerificationCoordinator.CompletionDecision.SUBMISSION_REQUIRED,
                    fixture.coordinator().checkCompletion(runId));
            assertEquals(Run.Status.RUNNING, fixture.store().findRun(runId).orElseThrow().run().status());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 无效的结构化判定即使附带文本 false 也不被接受，后续有效结构化结论才生效。
     */
    @Test
    void invalidStructuredDecisionWithTextFalseIsRejected() {
        ObjectNode invalid = JsonNodeFactory.instance.objectNode().put("requiresDelivery", "false");
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decisionWithText(invalid, "false"),
                        VerificationFixture.decision(false)),
                "mr-run-1-t1", List.of(VerificationFixture.text("这是一个学习项目。")));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下这个项目。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            DeliveryJudgement judgement = fixture.store().readDeliveryJudgement("mr-run-1-t1").orElseThrow();
            assertFalse(judgement.required());
            assertEquals(2, judgement.attemptCount());
            assertEquals("测试判定", judgement.reason());
            assertTrue(fixture.verifications().readReports(runId).isEmpty());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 纯文本 false 不再被视为判定；重试耗尽后回退要求交付并完成验收。
     */
    @Test
    void textOnlyFalseFallsBackToVerification() {
        String submit = "call-run-1-t1-b0";
        String verificationId = "verification-" + submit;
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.text("false"),
                        VerificationFixture.text("false")),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付功能")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "按上次说的做。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            DeliveryJudgement judgement = fixture.store().readDeliveryJudgement("mr-run-1-t1").orElseThrow();
            assertTrue(judgement.required());
            assertEquals(2, judgement.attemptCount());
            assertTrue(judgement.reason().contains("判定失败"));
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Executor 写入原 Workspace 后提交验收；Verifier 在副本中读取并报告通过。
     * 核对副本挂载、缓存重映射、独立额度、报告和清理。
     */
    @Test
    void submissionPassesInIndependentCopyWithFixedQuota() {
        String submitCall = "call-run-1-t2-b0";
        String verificationId = "verification-" + submitCall;
        String executorWrite = "call-run-1-t1-b0";
        String verifierRead = "vcall-" + verificationId + "-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "hello\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.submission("实现 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))),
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
            String runId = fixture.submit(session, "request-1", "实现 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            VerificationRun verification = fixture.verifications().findLatest(runId).orElseThrow();
            assertEquals(10, verification.replyLimit());
            assertEquals(1, verification.deliveryGeneration());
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
            assertFalse(Files.exists(verification.copy().directory()));
            assertEquals(0, countChildren(fixture.copyRoot()));

            ModelInput verifierInput = fixture.store()
                    .readTurnProgress("vr-" + verification.id() + "-t1").orElseThrow().request().input();
            assertTrue(verifierInput.tools().stream().noneMatch(tool -> tool.name().equals("write_file")));
            assertTrue(verifierInput.tools().stream()
                    .anyMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION_REPORT)));
            assertTrue(textOf(verifierInput).contains("实现 notes.txt。"));
            List<ModelTurn> verifierHistory = fixture.history().readVerifierHistory(verification.id());
            assertEquals(2, verifierHistory.size());
            assertEquals(1, verifierHistory.getFirst().results().size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 首次验收失败后回到 WORK，Executor 根据报告修复并再次提交；第二次验收使用新副本和新额度并通过。
     */
    @Test
    void failedVerificationReturnsToWorkAndRepairPassesNewVerification() {
        String firstSubmit = "call-run-1-t2-b0";
        String firstVerification = "verification-" + firstSubmit;
        String repairWrite = "call-run-1-t3-b0";
        String secondSubmit = "call-run-1-t4-b0";
        String secondVerification = "verification-" + secondSubmit;
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "v1\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.submission("交付 notes.txt")),
                "vr-" + firstVerification + "-t1", List.of(VerificationFixture.report(false)),
                "mr-run-1-t3", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "v2\n"))),
                "mr-run-1-t4", List.of(VerificationFixture.submission("交付修复后的 notes.txt")),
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
            String runId = fixture.submit(session, "request-1", "实现 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            List<Evidence<VerificationReport>> reports = fixture.verifications().readReports(runId);
            assertEquals(2, reports.size());
            assertFalse(reports.get(0).value().passed());
            assertTrue(reports.get(1).value().passed());
            VerificationRun first = fixture.verifications().findBySubmission(firstSubmit).orElseThrow();
            VerificationRun second = fixture.verifications().findBySubmission(secondSubmit).orElseThrow();
            assertFalse(first.copy().directory().equals(second.copy().directory()));
            assertEquals(10, first.replyLimit());
            assertEquals(10, second.replyLimit());
            assertEquals(1, first.deliveryGeneration());
            assertEquals(1, second.deliveryGeneration());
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
     * 提交动作与普通工具混在同一批时，普通工具照常执行，提交动作返回单独提交提示。
     */
    @Test
    void mixedSubmissionBatchRunsOrdinaryToolAndReturnsHint() {
        String secondSubmit = "call-run-1-t2-b0";
        String verificationId = "verification-" + secondSubmit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var submit = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-submit",
                VerificationTools.SUBMIT_VERIFICATION, VerificationFixture.deliveryArguments("交付 notes.txt"));
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(new com.jadecode.harness.model.ModelAdapter.Success(
                        new com.jadecode.harness.model.Message(com.jadecode.harness.model.Message.Role.ASSISTANT,
                                List.of(read, submit), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty())),
                "mr-run-1-t2", List.of(VerificationFixture.submission("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "读取并交付。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            var firstBatch = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(2, firstBatch.size());
            assertTrue(firstBatch.get(0).result().isPresent());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.FAILURE,
                    firstBatch.get(1).result().orElseThrow().status());
            assertTrue(firstBatch.get(1).result().orElseThrow().output().contains("独占工具批次"));
            assertTrue(fixture.verifications().findBySubmission("call-run-1-t1-b1").isEmpty());
            assertTrue(fixture.verifications().findBySubmission(secondSubmit).isPresent());
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 交付判定在有限重试后仍无有效结论时回退为要求验收，run 继续推进并最终验收通过。
     */
    @Test
    void invalidDeliveryJudgementFallsBackToVerification() {
        String submit = "call-run-1-t1-b0";
        String verificationId = "verification-" + submit;
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.text("无法判断"),
                        VerificationFixture.text("仍无法判断")),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付功能")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "按上次说的做。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            DeliveryJudgement judgement = fixture.store().readDeliveryJudgement("mr-run-1-t1").orElseThrow();
            assertTrue(judgement.required());
            assertEquals(2, judgement.attemptCount());
            assertTrue(judgement.reason().contains("判定失败"));
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 正式受理前中断留下的不完整副本在恢复时按当时 Workspace 重建，再继续原提交动作。
     */
    @Test
    void preAcceptResidualCopyIsRebuiltFromRecoveredWorkspace() {
        String callId = "call-run-1-t1-b0";
        Path residual;
        String runId;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            Session session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
            runId = receipt.runId();
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    first.store().tryStartRun(runId));
            first.seedExecutorSubmission(runId, List.of(receipt.messageId()), 1, callId, "交付 notes.txt");
            first.write("notes.txt", "v1\n");
            residual = first.copyWorkspace().prepare(first.workspace(), callId).directory();
            assertEquals("v1\n", Files.readString(residual.resolve("notes.txt")));
            first.write("notes.txt", "v2\n");
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        try (VerificationFixture recovered = new VerificationFixture(folder, Map.of())) {
            VerificationRun verification = recovered.coordinator().submit(new VerificationCoordinator.Submission(
                    runId, "reply-run-1-t1", callId,
                    new VerificationStore.Delivery("交付 notes.txt", List.of("测试通过"))))
                    .verification().orElseThrow();
            assertEquals(residual, verification.copy().directory());
            assertEquals("v2\n", Files.readString(verification.copy().directory().resolve("notes.txt")));
            assertEquals(Run.Phase.VERIFICATION, recovered.run(runId).phase().orElseThrow());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 正式受理后中断时复用同一验收 ID、副本和额度，确认旧 Sandbox 停止后从工具断点续接。
     */
    @Test
    void postAcceptRecoveryReusesVerificationCopyQuotaAndToolBreakpoint() {
        String callId = "call-run-1-t1-b0";
        String verificationId = "verification-" + callId;
        String verifierCall = "vcall-" + verificationId + "-t1-b0";
        String runId;
        Path copyPath;
        try (VerificationFixture first = new VerificationFixture(folder, Map.of())) {
            first.write("notes.txt", "v1\n");
            Session session = first.createSession();
            var receipt = (com.jadecode.harness.storage.ExecutionStore.MessageReceipt) first.store()
                    .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
            runId = receipt.runId();
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    first.store().tryStartRun(runId));
            first.seedExecutorSubmission(runId, List.of(receipt.messageId()), 1, callId, "交付 notes.txt");
            VerificationRun verification = first.coordinator().submit(new VerificationCoordinator.Submission(
                    runId, "reply-run-1-t1", callId,
                    new VerificationStore.Delivery("交付 notes.txt", List.of("测试通过"))))
                    .verification().orElseThrow();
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
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付 notes.txt")),
                "mr-run-1-t2", List.of(new Failure(FailureKind.REQUEST_FAILED, false, "测试到此结束", Optional.empty())),
                "vr-verification-call-run-1-t1-b0-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().reportImageMissing();
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "验收 notes.txt。");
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
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付 notes.txt")),
                "mr-run-1-t2", List.of(new Failure(FailureKind.REQUEST_FAILED, false, "测试到此结束", Optional.empty())),
                "vr-verification-call-run-1-t1-b0-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().failCreation("Docker 创建拒绝");
            fixture.sandbox().failStops(50);
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "验收 notes.txt。");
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
        String submit = "call-run-1-t2-b0";
        String verificationId = "verification-" + submit;
        String verifierRead = "vcall-" + verificationId + "-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("notes.txt", "hello\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.submission("交付 notes.txt")),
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
            String runId = fixture.submit(session, "request-1", "实现 notes.txt。");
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
     * 首条消息为咨询时判定不要求交付；运行中追加明确交付要求后，同一 run 启用交付门槛并完成验收。
     */
    @Test
    void consultationThenAppendedDeliveryRequirementEnablesGateInSameRun() {
        String submit = "call-run-1-t2-b0";
        String verificationId = "verification-" + submit;
        String readCall = "call-run-1-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(false)),
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("notes.txt"))),
                "delivery-run-1-t2", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t2", List.of(VerificationFixture.submission("实现说明文档")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            fixture.sandbox().plan(readCall, new ExecutionPlan(
                    () -> fixture.store().acceptUserMessage(fixture.session("session-1").id(), "request-2",
                            "请实现说明文档。", 20),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取完成。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "介绍一下 notes.txt。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);
            assertFalse(fixture.store().readDeliveryJudgement("mr-run-1-t1").orElseThrow().required());
            assertTrue(fixture.store().readDeliveryJudgement("mr-run-1-t2").orElseThrow().required());
            assertEquals(1, fixture.store().readDeliveryState(runId).generation());
            assertEquals(1, fixture.verifications().readReports(runId).size());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 验收期间追加新的交付要求时，当前验收先完成并回到 WORK；随后新的交付要求递增代次，
     * Executor 重新提交，第二次通过报告覆盖新代次后才能完成。
     */
    @Test
    void deliveryRequirementDuringVerificationRequiresNewPassingReport() {
        String firstSubmit = "call-run-1-t2-b0";
        String firstVerification = "verification-" + firstSubmit;
        String verifierRead = "vcall-" + firstVerification + "-t1-b0";
        String secondSubmit = "call-run-1-t4-b0";
        String secondVerification = "verification-" + secondSubmit;
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("a.txt", "a\n"))),
                "mr-run-1-t2", List.of(VerificationFixture.submission("交付 A")),
                "vr-" + firstVerification + "-t1", List.of(VerificationFixture.toolReply("read_file",
                        VerificationFixture.pathArguments("a.txt"))),
                "vr-" + firstVerification + "-t2", List.of(VerificationFixture.report(true)),
                "delivery-run-1-t3", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t3", List.of(VerificationFixture.toolReply("write_file",
                        VerificationFixture.writeArguments("b.txt", "b\n"))),
                "mr-run-1-t4", List.of(VerificationFixture.submission("交付 B")),
                "vr-" + secondVerification + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.sandbox().plan("call-run-1-t1-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t1-b0").workingDirectory(),
                            "a.txt", "a\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 A。"))));
            fixture.sandbox().plan(verifierRead, new ExecutionPlan(
                    () -> fixture.store().acceptUserMessage(fixture.session("session-1").id(), "request-2",
                            "再实现 B。", 20),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取 A。"))));
            fixture.sandbox().plan("call-run-1-t3-b0", new ExecutionPlan(
                    () -> write(fixture.sandbox().environmentOf("call-run-1-t3-b0").workingDirectory(),
                            "b.txt", "b\n"),
                    new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入 B。"))));
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "实现 A。");
            fixture.awaitStatus(runId, Run.Status.COMPLETED);

            assertEquals(2, fixture.store().readDeliveryState(runId).generation());
            VerificationRun first = fixture.verifications().findBySubmission(firstSubmit).orElseThrow();
            VerificationRun second = fixture.verifications().findBySubmission(secondSubmit).orElseThrow();
            assertEquals(1, first.deliveryGeneration());
            assertEquals(2, second.deliveryGeneration());
            assertEquals(2, fixture.verifications().readReports(runId).size());
            assertTrue(fixture.verifications().readReports(runId).stream().allMatch(report -> report.value().passed()));
            assertTrue(fixture.verifications().findBySubmission(secondSubmit).orElseThrow()
                    .requirementMessageIds().size() >= 2);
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
        String submit = "call-run-1-t1-b0";
        String verificationId = "verification-" + submit;
        String verifierShell = "vcall-" + verificationId + "-t1-b0";
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付测试")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.toolReply("shell",
                        VerificationFixture.shellArguments("touch evidence.txt"))),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script,
                List.of("touch evidence.txt"))) {
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "运行测试。");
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
        String submit = "call-run-1-t2-b0";
        String verificationId = "verification-" + submit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var wrongReport = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-report",
                VerificationTools.SUBMIT_VERIFICATION_REPORT, VerificationFixture.reportArguments(true));
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.calls(read, wrongReport)),
                "mr-run-1-t2", List.of(VerificationFixture.submission("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "读取并交付。");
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
                    .anyMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION)));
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
        String submit = "call-run-1-t1-b0";
        String verificationId = "verification-" + submit;
        var read = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-read", "read_file",
                VerificationFixture.pathArguments("notes.txt"));
        var wrongWrite = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-write", "write_file",
                VerificationFixture.writeArguments("x.txt", "x\n"));
        var wrongSubmit = new com.jadecode.harness.model.ContentBlock.ToolCallBlock("provider-submit",
                VerificationTools.SUBMIT_VERIFICATION, VerificationFixture.deliveryArguments("交付功能"));
        Map<String, List<AttemptResult>> script = Map.of(
                "delivery-run-1-t1", List.of(VerificationFixture.decision(true)),
                "mr-run-1-t1", List.of(VerificationFixture.submission("交付 notes.txt")),
                "vr-" + verificationId + "-t1", List.of(VerificationFixture.calls(read, wrongWrite, wrongSubmit)),
                "vr-" + verificationId + "-t2", List.of(VerificationFixture.report(true)));
        try (VerificationFixture fixture = new VerificationFixture(folder, script)) {
            fixture.write("notes.txt", "hello\n");
            Session session = fixture.createSession();
            String runId = fixture.submit(session, "request-1", "读取并交付。");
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
                    .contains("当前工具目录没有 `" + VerificationTools.SUBMIT_VERIFICATION + "`"));
            assertTrue(fixture.store().readTurnProgress("vr-" + verificationId + "-t2").isPresent());
            ModelInput input = fixture.store().readTurnProgress("vr-" + verificationId + "-t1").orElseThrow()
                    .request().input();
            assertTrue(input.tools().stream()
                    .anyMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION_REPORT)));
            assertTrue(input.tools().stream().noneMatch(tool -> tool.name().equals("write_file")));
            assertTrue(input.tools().stream()
                    .noneMatch(tool -> tool.name().equals(VerificationTools.SUBMIT_VERIFICATION)));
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
