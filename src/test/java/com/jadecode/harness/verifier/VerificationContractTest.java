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
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.SqliteDatabase;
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
 * 直接核对 SPEC 06 的用户目标原文、验收期间待处理消息、目标版本和 Q130 带入边界。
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
                    .acceptUserMessage(session.id(), "request-1", "/goal 实现 notes.txt。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            fixture.write("notes.txt", "hello\n");
            fixture.seedFinalReply(first.runId(), List.of(first.messageId()), 1, "Executor 自拟条件 EX_ONLY");
            fixture.coordinator().checkCompletion(first.runId());
            VerificationRun verification = fixture.verifications().findActive(first.runId()).orElseThrow();

            fixture.store().acceptUserMessage(session.id(), "request-2", "补充：还需要说明文档。", 20);
            List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(first.runId());
            assertEquals(1, pending.size());
            assertTrue(pending.getFirst().body().contains("说明文档"));

            StandardContextAssembler assembler = new StandardContextAssembler(fixture.history(),
                    fixture.database().contextSummaryStore());
            Execution verifierExecution = new Execution(session.id(), first.runId(),
                    Optional.of(verification.id()), verification.copy().directory(), verification.replyLimit(),
                    session.workspace(), fixture.settings().verifier());
            ContextAssembler.Assembly verifierAssembly = assembler.assemble(new ContextAssembler.Request(
                    verifierExecution, fixture.settings().verifier().modelOptions().base(),
                    fixture.settings().verifier().systemInstructions(),
                    fixture.settings().verifier().toolCatalog().definitions(), List.of(),
                    Optional.empty(), fixture.settings().verifier().contextLimits(), Optional.of(verification),
                    Optional.empty()));
            String verifierText = textOf(verifierAssembly.input());
            assertTrue(verifierText.contains("实现 notes.txt。"));
            assertFalse(verifierText.contains("说明文档"));
            assertFalse(verifierText.contains("EX_ONLY"));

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
                    fixture.settings().executor());
            List<SessionMessage> next = fixture.store().readPendingExecutorMessages(first.runId());
            ContextAssembler.Assembly executorAssembly = assembler.assemble(new ContextAssembler.Request(
                    executorExecution, fixture.settings().executor().modelOptions().base(),
                    fixture.settings().executor().systemInstructions(),
                    fixture.settings().executor().toolCatalog().definitions(), next,
                    Optional.empty(), fixture.settings().verifier().contextLimits(), Optional.empty(),
                    fixture.store().readRunGoal(first.runId())));
            String executorText = textOf(executorAssembly.input());
            assertTrue(executorText.contains("说明文档"));
            assertTrue(executorText.contains("验收报告 " + verification.id()));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    /**
     * 验收期间替换目标时归档旧报告。重开数据库后，同一 Run 两次验收的历史仍按验收 ID 隔离。
     *
     * @param passed 旧目标验收是否通过
     * @throws Exception 测试目录、执行调度或数据库操作失败
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { true, false })
    void changedGoalArchivesOldReportAndVerifiesTheNextReply(boolean passed) throws Exception {
        String oldId;
        String currentId;
        List<ModelTurn> oldHistory;
        List<ModelTurn> currentHistory;
        try (VerificationFixture fixture = new VerificationFixture(folder, Map.of())) {
            Session session = fixture.createSession();
            MessageReceipt first = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "goal-one", "/goal 旧目标", 20);
            String run = first.runId();
            fixture.store().tryStartRun(run);
            fixture.seedFinalReply(run, List.of(first.messageId()), 1, "已完工");
            fixture.coordinator().checkCompletion(run);
            VerificationRun old = fixture.verifications().findActive(run).orElseThrow();
            MessageReceipt second = (MessageReceipt) fixture.store()
                    .acceptUserMessage(session.id(), "goal-two", "/goal 新目标", 20);
            String reportCall = "report-old";
            fixture.seedVerifierReport(run, old.id(), 1, reportCall, passed);
            VerificationReport report = new VerificationReport(old.id(), passed, "旧报告", List.of("旧证据"));
            ToolResult result = new ToolResult(reportCall, ToolResult.Status.SUCCESS, "已记录",
                    ToolResult.Source.HARNESS, Optional.empty());
            var commit = fixture.verifications().commitReport(report, result);
            assertEquals(Run.Status.RUNNING, commit.run().status());
            assertEquals(Run.Phase.WORK, commit.run().phase().orElseThrow());
            assertEquals(report, fixture.verifications().readReports(run).getFirst().value());
            assertEquals(List.of(second.messageId()), fixture.store().readPendingExecutorMessages(run)
                    .stream().map(SessionMessage::id).toList());
            String replyId = fixture.seedFinalReply(run, List.of(second.messageId()), 2, "检查新目标后完工");
            assertEquals(CompletionDecision.VERIFICATION_IN_PROGRESS, fixture.coordinator().checkCompletion(run));
            VerificationRun current = fixture.verifications().findActive(run).orElseThrow();
            assertEquals(replyId, current.executorFinalReplyId());
            assertEquals(second.messageId(), current.goalMessageId());
            assertEquals("新目标", current.goal());
            oldId = old.id();
            currentId = current.id();
            oldHistory = fixture.history().readVerifierHistory(oldId);
            assertEquals(1, oldHistory.size());
            assertEquals(Optional.of(oldId), oldHistory.getFirst().verificationId());
            assertEquals(result, oldHistory.getFirst().results().getFirst().value());
            assertTrue(fixture.history().readVerifierHistory(currentId).isEmpty());
            fixture.seedVerifierReport(run, currentId, 1, "report-new-first", true);
            fixture.seedVerifierReport(run, currentId, 2, "report-new-second", true);
            currentHistory = fixture.history().readVerifierHistory(currentId);
            assertEquals(List.of(1L, 2L), currentHistory.stream().map(ModelTurn::turnNumber).toList());
            assertTrue(currentHistory.stream().allMatch(turn -> turn.verificationId().equals(Optional.of(currentId))));
            assertTrue(currentHistory.stream().allMatch(turn -> turn.results().isEmpty()));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(folder.resolve("store.db"))) {
            assertEquals(oldHistory, reopened.historyReader().readVerifierHistory(oldId));
            assertEquals(currentHistory, reopened.historyReader().readVerifierHistory(currentId));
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
     * Verifier 沿用本角色的供应商会话身份，从独立历史生成摘要。重启后正式请求在冻结题面之后使用已提交的文件清单。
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
                    .acceptUserMessage(session.id(), "request-1", "/goal 实现 notes.txt。", 20);
            assertEquals(com.jadecode.harness.storage.ExecutionStore.StartResult.STARTED,
                    fixture.store().tryStartRun(first.runId()));
            fixture.write("notes.txt", "hello\n");
            fixture.seedFinalReply(first.runId(), List.of(first.messageId()), 1, "Executor 自拟条件 EX_ONLY");
            fixture.coordinator().checkCompletion(first.runId());
            VerificationRun verification = fixture.verifications().findActive(first.runId()).orElseThrow();
            runId = first.runId();
            verificationId = verification.id();
            verificationCopy = verification.copy().directory();
            fixture.seedVerifierTool(runId, verificationId, 1, "verifier-read", "read_file",
                    VerificationFixture.pathArguments("notes.txt"));
            fixture.store().saveToolResult(new ToolResult("verifier-read", ToolResult.Status.SUCCESS, "读到 hello",
                    ToolResult.Source.HARNESS, Optional.empty()));
            fixture.seedVerifierText(runId, verificationId, 2, "验收第二轮");
            ModelInput.Options verifierRoute = new ModelInput.Options("opencode-go", "deepseek-v4.1-flash",
                    Optional.empty(), 512, Optional.of("high"));
            String databaseId = fixture.database().databaseId();
            RoleSettings verifier = fixture.settings().verifier();
            RoleSettings goVerifier = new RoleSettings(verifier.systemInstructions(), verifier.contextLimits(),
                    new ExecutionModelOptions(verifierRoute, databaseId), verifier.toolCatalog());
            ModelAdapter summaryAdapter = (request, attempt, onUpdate) -> {
                assertEquals(new ModelInput.Options("opencode-go", "deepseek-v4.1-flash",
                        Optional.of("jadecodeii-" + databaseId + "-verification-" + verification.id()),
                        128, Optional.of("high")), request.input().options());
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
                    128, "压缩验收历史", verifier.contextLimits(), 0);
            Execution execution = new Execution(session.id(), first.runId(), Optional.of(verification.id()),
                    verification.copy().directory(), verification.replyLimit(), session.workspace(), goVerifier);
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
            String task = ((TextBlock) messages.getFirst().content().getFirst()).text();
            assertTrue(task.contains("实现 notes.txt。"));
            assertFalse(task.contains("EX_ONLY"));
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
