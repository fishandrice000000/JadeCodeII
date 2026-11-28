package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.ContextSummaryStore.SummaryAppendix;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.context.StandardContextCompactor;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentRole;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationCoordinator.CompletionDecision;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 直接核对 SPEC 06 的冻结要求、验收期间待处理消息、交付代次和 Q130 带入边界。
 */
class VerificationContractTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 报告的证据归一化保留原顺序、换行和有效文本，错误指出原下标。
     */
    @Test
    void normalizesEvidenceBeforeCheckingTheReport() {
        var parser = new StandardVerificationEvidenceParser();
        var nodes = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        assertEquals(List.of("编译通过", "测试通过"), parser.parse(nodes.arrayNode()
                .add("编译通过").add(" ").add("测试通过")));
        assertEquals(List.of("第一行\n第二行"), parser.parse(nodes.textNode("第一行\n第二行")));
        assertEquals(List.of("通过"), parser.parse(nodes.textNode("[\"通过\", \" \"]")));
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> parser.parse(nodes.arrayNode().add("通过").add(3))).getMessage().contains("evidence[1]"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> parser.parse(nodes.arrayNode().add(" ").add("\n")));
    }

    /**
     * 验收期间追加的用户消息不进入当前 Verifier 输入；报告通过后回到 WORK，交由 Executor 纳入。
     */
    @Test
    void messageDuringVerificationKeepsFrozenInputAndReturnsToExecutor() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt first = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            fixture.write("notes.txt", "hello\n");
            fixture.seedExecutorSubmission(first.runId(), List.of(first.messageId()), 1,
                    "call-run-1-t1-b0", "交付 notes.txt");
            VerificationRun verification = fixture.coordinator().submit(new VerificationCoordinator.Submission(
                    first.runId(), "reply-run-1-t1", "call-run-1-t1-b0",
                    new VerificationStore.Delivery("交付 notes.txt", List.of("测试通过"))))
                    .verification().orElseThrow();

            fixture.store().acceptUserMessage(session.id(), "request-2", "补充：还需要说明文档。", 20);
            List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(first.runId());
            assertEquals(1, pending.size());
            assertTrue(pending.getFirst().body().contains("说明文档"));

            StandardContextAssembler assembler = new StandardContextAssembler(fixture.history(),
                    fixture.database().contextSummaryStore());
            Execution verifierExecution = new Execution(session.id(), first.runId(),
                    Optional.of(verification.id()), verification.copy().directory(), verification.replyLimit(),
                    session.workspace(), fixture.settings().toolCatalog(AgentRole.VERIFIER));
            ContextAssembler.Assembly verifierAssembly = assembler.assemble(new ContextAssembler.Request(
                    verifierExecution, fixture.settings().modelOptions().base(),
                    fixture.settings().verifierSystemInstructions(),
                    fixture.settings().toolCatalog(AgentRole.VERIFIER).definitions(), List.of(),
                    Optional.empty(), fixture.settings().contextLimits(), Optional.of(verification)));
            String verifierText = textOf(verifierAssembly.input());
            assertTrue(verifierText.contains("实现 notes.txt。"));
            assertFalse(verifierText.contains("说明文档"));

            String reportCall = "vcall-" + verification.id() + "-t1-b0";
            fixture.seedVerifierReport(first.runId(), verification.id(), 1, reportCall, true);
            VerificationReport report = new VerificationReport(verification.id(), true, "验收通过",
                    List.of("测试通过"));
            ToolResult reportResult = new ToolResult(reportCall, ToolResult.Status.SUCCESS, "报告已提交",
                    ToolResult.Source.HARNESS, Optional.empty());
            VerificationStore.ReportCommit commit = fixture.verifications().commitReport(report, reportResult);
            assertEquals(Run.Status.RUNNING, commit.run().status());
            assertEquals(Run.Phase.WORK, commit.run().phase().orElseThrow());
            assertEquals(CompletionDecision.USER_MESSAGES_PENDING,
                    fixture.coordinator().checkCompletion(first.runId()));

            Execution executorExecution = new Execution(session.id(), first.runId(), Optional.empty(),
                    session.workspace(), 20, session.workspace(),
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR));
            List<SessionMessage> next = fixture.store().readPendingExecutorMessages(first.runId());
            ContextAssembler.Assembly executorAssembly = assembler.assemble(new ContextAssembler.Request(
                    executorExecution, fixture.settings().modelOptions().base(),
                    fixture.settings().executorSystemInstructions(),
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR).definitions(), next,
                    Optional.empty(), fixture.settings().contextLimits(), Optional.empty()));
            String executorText = textOf(executorAssembly.input());
            assertTrue(executorText.contains("说明文档"));
            assertTrue(executorText.contains("验收报告 " + verification.id()));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 通过后出现新的交付要求会递增交付代次并作废旧报告；咨询判定保持代次，旧报告仍可用。
     */
    @Test
    void newDeliveryRequirementInvalidatesPassWhileConsultationReusesIt() {
        assertCompletionAfterJudgement(true, CompletionDecision.SUBMISSION_REQUIRED);
        assertCompletionAfterJudgement(false, CompletionDecision.READY);
    }

    /**
     * 构造“通过但仍有补充”的状态，再按指定判定纳入补充并核对完成条件。
     *
     * @param newDeliveryRequired 补充是否要求新的交付
     * @param expected 期望的完成判断
     */
    private void assertCompletionAfterJudgement(boolean newDeliveryRequired, CompletionDecision expected) {
        Path caseFolder = folder.resolve(newDeliveryRequired ? "delivery" : "consultation");
        try (VerificationFixture fixture = new VerificationFixture(caseFolder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt first = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            fixture.write("notes.txt", "hello\n");
            fixture.seedExecutorSubmission(first.runId(), List.of(first.messageId()), 1,
                    "call-run-1-t1-b0", "交付 notes.txt");
            VerificationRun verification = fixture.coordinator().submit(new VerificationCoordinator.Submission(
                    first.runId(), "reply-run-1-t1", "call-run-1-t1-b0",
                    new VerificationStore.Delivery("交付 notes.txt", List.of("测试通过"))))
                    .verification().orElseThrow();
            fixture.store().acceptUserMessage(session.id(), "request-2",
                    newDeliveryRequired ? "再实现一个功能。" : "为什么这样实现？", 20);
            String reportCall = "vcall-" + verification.id() + "-t1-b0";
            fixture.seedVerifierReport(first.runId(), verification.id(), 1, reportCall, true);
            fixture.verifications().commitReport(new VerificationReport(verification.id(), true, "验收通过",
                    List.of("测试通过")),
                    new ToolResult(reportCall, ToolResult.Status.SUCCESS, "报告已提交",
                            ToolResult.Source.HARNESS, Optional.empty()));

            List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(first.runId());
            List<String> pendingIds = pending.stream().map(SessionMessage::id).toList();
            ModelInput input = new ModelInput(fixture.settings().modelOptions().base(), "固定输入", List.of(),
                    List.of());
            fixture.store().saveExecutorTurn(new ModelRequest("mr-run-1-t2", first.runId(),
                    Optional.empty(), 2, input), pendingIds,
                    Optional.of(new DeliveryJudgement(newDeliveryRequired, "测试判定", 1)), Optional.empty());
            assertEquals(newDeliveryRequired ? 2 : 1, fixture.store().readDeliveryState(first.runId()).generation());
            assertEquals(expected, fixture.coordinator().checkCompletion(first.runId()));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Q130 只把旧中止 run 未处理的追加消息带入新 run，旧 run 未被纳入的首条消息仍归旧 run。
     */
    @Test
    void q130CarriesOnlyAppendedMessagesFromAbortedRun() {
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt first = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-1", "旧 run 首条消息。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            MessageReceipt appended = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-2", "旧 run 未处理的追加消息。", 20);
            assertTrue(fixture.store().recordAbortIntent(first.runId(), "测试中止").isPresent());
            fixture.store().commitAbortedRun(first.runId());

            MessageReceipt next = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-3", "新 run 首条消息。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(next.runId()));
            List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(next.runId());
            assertEquals(List.of(appended.messageId(), next.messageId()),
                    pending.stream().map(SessionMessage::id).toList());
            assertFalse(pending.stream().anyMatch(message -> message.id().equals(first.messageId())));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * Verifier 从独立历史生成摘要，重启后正式请求仍在冻结题面之后使用已提交的文件清单。
     *
     * @throws InterruptedException 启动恢复时测试线程被中断
     */
    @Test
    void verifierCompactionUsesIndependentSummaryScope() throws InterruptedException {
        String runId;
        String verificationId;
        Path verificationCopy;
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt first = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "request-1", "实现 notes.txt。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            fixture.write("notes.txt", "hello\n");
            fixture.seedExecutorSubmission(first.runId(), List.of(first.messageId()), 1,
                    "call-run-1-t1-b0", "交付 notes.txt");
            VerificationRun verification = fixture.coordinator().submit(new VerificationCoordinator.Submission(
                    first.runId(), "reply-run-1-t1", "call-run-1-t1-b0",
                    new VerificationStore.Delivery("交付 notes.txt", List.of("测试通过"))))
                    .verification().orElseThrow();
            runId = first.runId();
            verificationId = verification.id();
            verificationCopy = verification.copy().directory();
            fixture.seedVerifierTool(runId, verificationId, 1, "verifier-read", "read_file",
                    VerificationFixture.pathArguments("notes.txt"));
            fixture.store().saveToolResult(new ToolResult("verifier-read", ToolResult.Status.SUCCESS, "读到 hello",
                    ToolResult.Source.HARNESS, Optional.empty()));
            fixture.seedVerifierText(runId, verificationId, 2, "验收第二轮");
            ModelAdapter summaryAdapter = (request, attempt, onUpdate) -> {
                assertTrue(request.input().systemInstructions().contains("接手本次独立验收的 Verifier"));
                assertTrue(request.input().tools().isEmpty());
                assertTrue(textOf(request.input()).contains("哪些验收条件已核对"));
                return new Success(new Message(
                        Message.Role.ASSISTANT, List.of(new TextBlock("验收摘要")), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            };
            StandardContextCompactor compactor = new StandardContextCompactor(fixture.history(),
                    fixture.database().contextSummaryStore(),
                    new ModelCalls(summaryAdapter, fixture.database().modelAttemptStore()),
                    fixture.settings().modelOptions(),
                    128, "压缩验收历史", fixture.settings().contextLimits(), 0);
            Execution execution = new Execution(session.id(), first.runId(), Optional.of(verification.id()),
                    verification.copy().directory(), verification.replyLimit(), session.workspace(),
                    fixture.settings().toolCatalog(AgentRole.VERIFIER));
            ContextCompactor.Result result = compactor.compact(execution, 1);
            assertEquals(ContextCompactor.Status.COMMITTED, result.status());
            var summary = fixture.database().contextSummaryStore()
                    .findLatest(session.id(), Optional.of(verification.id())).orElseThrow();
            assertEquals("验收摘要", summary.body());
            assertEquals(new SummaryAppendix(List.of("notes.txt"), List.of()), summary.appendix());
            assertEquals("vr-" + verification.id() + "-t2", summary.coveredThroughRequestId());
            assertTrue(fixture.database().contextSummaryStore()
                    .findLatest(session.id(), Optional.empty()).isEmpty());

        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        String nextTurn = "vr-" + verificationId + "-t3";
        try (VerificationFixture recovered = new VerificationFixture(folder,
                Map.of(nextTurn, List.of(VerificationFixture.report(true))))) {
            recovered.runtime().recoverAfterRestart();
            recovered.awaitStatus(runId, Run.Status.COMPLETED);
            recovered.awaitMissing(verificationCopy);
            var progress = recovered.store().readTurnProgress(nextTurn).orElseThrow();
            assertTrue(progress.reply().isPresent());
            List<Message> messages = progress.request().input().messages();
            assertEquals(2, messages.size());
            assertTrue(((TextBlock) messages.getFirst().content().getFirst()).text().contains("测试通过"));
            assertEquals(Message.Role.USER, messages.get(1).role());
            assertEquals(Optional.of(SessionMessage.Source.HARNESS), messages.get(1).source());
            assertEquals("上下文摘要:\n验收摘要\n\n<read-files>\nnotes.txt\n</read-files>",
                    ((TextBlock) messages.get(1).content().getFirst()).text());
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
}
