package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.context.ContextSummaryStore;
import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.context.ContextSummaryStore.SummaryAppendix;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.tool.ToolCall;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对上下文摘要的发布与读取：
 * 基线核对、作用域隔离、覆盖端点归属与单调推进、完整工具批次约束和重启后的持久化。
 */
class SqliteContextSummaryStoreTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /**
     * 核对首次发布、增量发布、基线冲突与重启后的读取。
     */
    @Test
    void publishesIncrementalSummariesAndSurvivesReopen() {
        ContextExecutionFixture fixture = fixture();
        try (fixture) {
            String runId = fixture.startRun("开始工作。", 8).run().id();
            String sessionId = fixture.session().id();
            seedTextTurn(fixture.database(), runId, 1);
            seedTextTurn(fixture.database(), runId, 2);
            ContextSummaryStore store = fixture.database().contextSummaryStore();
            assertTrue(store.findLatest(sessionId, Optional.empty()).isEmpty());
            // 首次发布以空基线为条件
            ContextSummary first = new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t1", "S1",
                    new SummaryAppendix(List.of("notes.txt"), List.of()));
            assertTrue(store.publish(first, Optional.empty()));
            assertEquals(Optional.of(first), store.findLatest(sessionId, Optional.empty()));
            // 增量发布以上一份端点为条件，读取到新的累计覆盖
            ContextSummary second = new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t2", "S2",
                    new SummaryAppendix(List.of("README.md"), List.of("notes.txt")));
            assertTrue(store.publish(second, Optional.of("mr-" + runId + "-t1")));
            assertEquals(Optional.of(second), store.findLatest(sessionId, Optional.empty()));
            // 基线已被推进时丢弃候选，读取仍返回最新已提交摘要
            ContextSummary stale = new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t2", "S3",
                    SummaryAppendix.EMPTY);
            assertFalse(store.publish(stale, Optional.empty()));
            assertEquals(Optional.of(second), store.findLatest(sessionId, Optional.empty()));
            // 重启后仍使用同一份摘要与覆盖端点
            fixture.reopen(new ScriptedModelAdapter(Map.of(), textReply("默认回复")));
            assertEquals(Optional.of(second), fixture.database().contextSummaryStore()
                    .findLatest(sessionId, Optional.empty()));
        }
    }

    /**
     * 增量摘要在实际提交边界失败时，正文、文件清单和覆盖端点一起回滚。
     * 关闭并重开同一 SQLite 文件后，仍可以用原基线发布同一候选摘要。
     */
    @Test
    void summaryCommitFaultPreservesPreviousSummaryAndAllowsRetryAfterReopen() {
        Path file = folder.resolve("summary-recovery.db");
        ContextSummary previous;
        ContextSummary candidate;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            var store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt accepted = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1",
                    "开始工作。", 8);
            String runId = accepted.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            seedTextTurn(database, runId, 1);
            seedTextTurn(database, runId, 2);
            previous = new ContextSummary(session.id(), Optional.empty(), "mr-" + runId + "-t1",
                    "旧摘要正文", new SummaryAppendix(List.of("notes.txt"), List.of()));
            candidate = new ContextSummary(session.id(), Optional.empty(), "mr-" + runId + "-t2",
                    "新的累计摘要正文", new SummaryAppendix(List.of("notes.txt", "README.md"), List.of("report.txt")));
            assertTrue(database.contextSummaryStore().publish(previous, Optional.empty()));
        }
        Optional<String> baseline = Optional.of(previous.coveredThroughRequestId());
        IllegalStateException failure = new IllegalStateException("摘要提交前故障");
        try (SqliteDatabase database = SqliteDatabase.open(file, (point, subjectId) -> {
            if (point == CrashPoint.BEFORE_CONTEXT_SUMMARY_COMMIT) {
                assertEquals(candidate.coveredThroughRequestId(), subjectId);
                throw failure;
            }
        })) {
            var summaries = database.contextSummaryStore();
            assertSame(failure,
                    assertThrows(IllegalStateException.class, () -> summaries.publish(candidate, baseline)));
            assertEquals(Optional.of(previous), summaries.findLatest(previous.sessionId(), previous.verificationId()));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            var summaries = reopened.contextSummaryStore();
            assertEquals(Optional.of(previous), summaries.findLatest(previous.sessionId(), previous.verificationId()));
            assertTrue(summaries.publish(candidate, baseline));
            assertEquals(Optional.of(candidate),
                    summaries.findLatest(candidate.sessionId(), candidate.verificationId()));
        }
    }

    /**
     * 核对覆盖端点的归属、推进顺序与批次完整性约束。
     */
    @Test
    void rejectsBoundariesOutsideHistoryOrWithoutCompleteBatch() {
        ContextExecutionFixture fixture = fixture();
        try (fixture) {
            String runId = fixture.startRun("开始工作。", 8).run().id();
            String sessionId = fixture.session().id();
            seedTextTurn(fixture.database(), runId, 1);
            seedTextTurn(fixture.database(), runId, 2);
            ContextSummaryStore store = fixture.database().contextSummaryStore();
            // 不在该会话历史中的端点
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-missing-t1", "S", SummaryAppendix.EMPTY),
                    Optional.empty()));
            // 端点属于其他会话
            Session other = TaskSessions.create(fixture.database(), folder.resolve("other-workspace"));
            MessageReceipt receipt = (MessageReceipt) fixture.store().acceptUserMessage(other.id(), "other-1",
                    "另一会话。", 8);
            assertTrue(fixture.store().tryStartRun(receipt.runId()) == ExecutionStore.StartResult.STARTED);
            seedTextTurn(fixture.database(), receipt.runId(), 1);
            assertThrows(IllegalArgumentException.class, () -> store.publish(new ContextSummary(sessionId,
                    Optional.empty(), "mr-" + receipt.runId() + "-t1", "S", SummaryAppendix.EMPTY), Optional.empty()));
            // 位置必须严格推进
            assertTrue(store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t2", "S2", SummaryAppendix.EMPTY),
                    Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t2", "S2", SummaryAppendix.EMPTY),
                    Optional.of("mr-"
                            + runId + "-t2")));
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t1", "S1", SummaryAppendix.EMPTY),
                    Optional.of("mr-" + runId + "-t2")));
            // 尚无完整回复或仍有调用缺少结果的端点不能作为覆盖边界
            seedRequest(fixture.database(), runId, 3);
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t3", "S3", SummaryAppendix.EMPTY),
                    Optional.of("mr-" + runId + "-t2")));
            seedToolReply(fixture, runId, 3);
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t3", "S3", SummaryAppendix.EMPTY),
                    Optional.of("mr-" + runId + "-t2")));
            // 空白摘要与未知会话
            assertThrows(IllegalArgumentException.class, () -> store.publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t2", " ", SummaryAppendix.EMPTY),
                    Optional.of("mr-" + runId + "-t2")));
            assertThrows(NoSuchElementException.class, () -> store.publish(
                    new ContextSummary("session-missing", Optional.empty(), "mr-" + runId + "-t2", "S",
                            SummaryAppendix.EMPTY),
                    Optional.empty()));
        }
    }

    /**
     * 核对 Executor 会话历史与独立验收历史各自保存摘要。
     */
    @Test
    void separatesExecutorAndVerificationScopes() {
        ContextExecutionFixture fixture = fixture();
        try (fixture) {
            String runId = fixture.startRun("开始工作。", 8).run().id();
            String sessionId = fixture.session().id();
            seedTextTurn(fixture.database(), runId, 1);
            fixture.store().acceptUserMessage(sessionId, "goal", "/goal 交付文件", 8);
            var pending = fixture.store().readPendingExecutorMessages(runId);
            fixture.store().saveExecutorTurn(new ModelRequest("mr-" + runId + "-t2", runId,
                    Optional.empty(), 2, emptyInput()), pending.stream().map(message -> message.id()).toList(),
                    fixture.store().readRunGoal(runId), Optional.empty());
            StorageStory.acceptVerification(fixture.database(), runId, "mr-" + runId + "-t2", folder.resolve("copy"));
            fixture.store().saveVerifierTurn(new ModelRequest("vr-1", runId, Optional.of("verification-1"),
                    1, emptyInput()));
            ModelAttemptFixture.saveReply(fixture.database(),
                    new StoredModelReply("reply-vr-1", "vr-1", textMessage("验收完成。"),
                            List.of()),
                    Optional.empty());
            ContextSummaryStore store = fixture.database().contextSummaryStore();
            // 验收作用域独立发布，不影响 Executor 摘要
            ContextSummary verification = new ContextSummary(sessionId, Optional.of("verification-1"), "vr-1",
                    "验收摘要", new SummaryAppendix(List.of("验收.md"), List.of()));
            assertTrue(store.publish(verification, Optional.empty()));
            assertEquals(Optional.of(verification), store.findLatest(sessionId, Optional.of("verification-1")));
            assertTrue(store.findLatest(sessionId, Optional.empty()).isEmpty());
            // Executor 摘要的端点也可以位于允许发布的位置
            ContextSummary executor = new ContextSummary(sessionId, Optional.empty(), "mr-" + runId + "-t1",
                    "会话摘要", new SummaryAppendix(List.of(), List.of("notes.txt")));
            assertTrue(store.publish(executor, Optional.empty()));
            fixture.reopen(new ScriptedModelAdapter(Map.of(), textReply("默认回复")));
            ContextSummaryStore reopened = fixture.database().contextSummaryStore();
            assertEquals(Optional.of(executor), reopened.findLatest(sessionId, Optional.empty()));
            assertEquals(Optional.of(verification), reopened.findLatest(sessionId, Optional.of("verification-1")));
        }
    }

    /**
     * 创建使用真实摘要存储的测试设施。
     *
     * @return 已装配的测试设施
     */
    private ContextExecutionFixture fixture() {
        return new ContextExecutionFixture(folder, new Limits(100000, 90000, 4000), 2,
                SqliteDatabase::contextSummaryStore,
                new ScriptedModelAdapter(Map.of(), textReply("默认回复")));
    }

    /**
     * 直接写入一个只有正文回复的模型 turn。
     *
     * @param database 测试数据库
     * @param runId 目标 run ID
     * @param turn 请求序号
     */
    private static void seedTextTurn(SqliteDatabase database, String runId, long turn) {
        seedRequest(database, runId, turn);
        ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-" + runId + "-t" + turn,
                "mr-" + runId + "-t" + turn, textMessage("回复 " + turn), List.of()), Optional.empty());
    }

    /**
     * 直接写入一个尚无回复的模型请求。
     *
     * @param database 测试数据库
     * @param runId 目标 run ID
     * @param turn 请求序号
     */
    private static void seedRequest(SqliteDatabase database, String runId, long turn) {
        database.executionStore().saveExecutorTurn(new ModelRequest("mr-" + runId + "-t" + turn, runId,
                Optional.empty(), turn, emptyInput()), List.of(), Optional.empty(), Optional.empty());
    }

    /**
     * 直接写入一个带工具调用但缺少结果的完整回复。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     */
    private static void seedToolReply(ContextExecutionFixture fixture, String runId, long turn) {
        String replyId = "reply-" + runId + "-t" + turn;
        Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-call",
                "read_file", JsonNodeFactory.instance.objectNode().put("path", "notes.txt"))), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(),
                new StoredModelReply(replyId, "mr-" + runId + "-t" + turn, message,
                        List.of(new ToolCall("call-" + runId + "-t" + turn + "-b0", replyId, 0))),
                Optional.empty());
    }

    /**
     * 构造没有消息的固定输入。
     *
     * @return 可用于保存请求的最小输入
     */
    private static ModelInput emptyInput() {
        return new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()), "固定输入",
                List.of(), List.of());
    }

    /**
     * 构造只有正文的助手消息。
     *
     * @param text 回复正文
     * @return 助手角色消息
     */
    private static Message textMessage(String text) {
        return new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty());
    }

    /**
     * 构造只有正文的固定模型结果。
     *
     * @param text 回复正文
     * @return 可提交的完整回复
     */
    private static Success textReply(String text) {
        return new Success(textMessage(text), TokenUsage.UNKNOWN, Optional.empty());
    }
}
