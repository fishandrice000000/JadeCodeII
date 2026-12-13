package com.jadecode.harness.context;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelInputTokenEstimator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.context.ContextCompactor.Result;
import com.jadecode.harness.context.ContextCompactor.Status;
import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.context.ContextSummaryStore.SummaryAppendix;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.fixture.ContextExecutionFixture.StartedRun;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite 与固定摘要脚本核对增量压缩：
 * 保留最近完整 turn、以完整批次为覆盖端点、残缺 turn 的中止说明、
 * 摘要请求的窗口裁剪、有限重试后的回退以及发布基线冲突。
 */
class StandardContextCompactorTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 摘要请求使用的窗口与片段限制。 */
    private static final Limits LIMITS = new Limits(100000, 90000, 40);

    /** 同一测试方法内依次打开的设施使用不同子目录，避免复用同一数据库文件。 */
    private int fixtureSequence;

    /** 核对清单的路径去重、排序、写入优先及构造后的不可变性。 */
    @Test
    void appendixKeepsImmutableOrderedFileGroups() {
        var reads = new ArrayList<>(List.of("z", "w", "a", "z"));
        var writes = new ArrayList<>(List.of("x", "w", "x"));
        SummaryAppendix appendix = new SummaryAppendix(reads, writes);
        reads.clear();
        writes.clear();

        assertEquals(List.of("a", "z"), appendix.readFiles());
        assertEquals(List.of("w", "x"), appendix.writtenFiles());
        assertThrows(UnsupportedOperationException.class, () -> appendix.readFiles().clear());
        assertThrows(UnsupportedOperationException.class, () -> appendix.writtenFiles().clear());
    }

    /**
     * 核对以上一份摘要和新增完整前缀生成新摘要，覆盖端点与预期基线一致。
     */
    @Test
    void compactsIncrementalPrefixFromPreviousSummary() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S4: 累计摘要。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 2, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 6; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            String sessionId = fixture.session().id();
            assertTrue(fixture.summaries().publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t2", "S2: 前两轮摘要。", SummaryAppendix.EMPTY),
                    Optional.empty()));
            StandardContextCompactor compactor = compactor(fixture, adapter, LIMITS, 2);

            Result result = compactor.compact(run.execution(), 3);
            assertEquals(Status.COMMITTED, result.status());
            ContextSummary committed = result.summary().orElseThrow();
            assertEquals("S4: 累计摘要。", committed.body());
            assertEquals("mr-run-1-t4", committed.coveredThroughRequestId());
            // 摘要输入固定为旧摘要与新增的完整 turn 前缀，保留最近两个完整 turn
            ModelRequest request = adapter.requests().getFirst();
            assertEquals("compact-session-1-mr-run-1-t4", request.id());
            assertEquals(fixture.settings().executor().modelOptions().base().provider(),
                    request.input().options().provider());
            assertEquals(fixture.settings().executor().modelOptions().base().model(),
                    request.input().options().model());
            assertEquals(fixture.settings().executor().modelOptions().base().providerSessionId(),
                    request.input().options().providerSessionId());
            assertEquals(ContextExecutionFixture.SUMMARY_OUTPUT_TOKENS, request.input().options().maxOutputTokens());
            assertTrue(request.input().tools().isEmpty());
            String body = textOf(request.input().messages().getFirst());
            assertTrue(body.contains("S2: 前两轮摘要。"));
            assertTrue(body.contains("要求 3"));
            assertTrue(body.contains("回复 3"));
            assertTrue(body.contains("要求 4"));
            assertTrue(body.indexOf("要求 4") < body.indexOf("<previous-summary>"));
            assertTrue(body.indexOf("</previous-summary>") < body.indexOf("增量更新"));
            assertTrue(body.contains("## 关键上下文"));
            assertFalse(body.contains("回复 2"));
            assertFalse(body.contains("回复 5"));
            // 发布结果与存储一致
            assertEquals(Optional.of(committed), fixture.summaries().findLatest(sessionId, Optional.empty()));
        }
    }

    /** 从持久回执累计文件路径，保留段和未成功的调用留在原历史中。 */
    @Test
    void accumulatesFilesFromTheCoveredPrefixOnly() throws Exception {
        RecordingAdapter first = new RecordingAdapter(List.of(textReply("探针已经检查 A。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 1, first)) {
            StartedRun run = fixture.startRun("检查，然后更新文件。", 12);
            String runId = run.run().id();
            seedFileOperation(fixture, runId, 1, "read_file", "A.java", ToolResult.Status.SUCCESS);
            seedFileOperation(fixture, runId, 2, "write_file", "A.java", ToolResult.Status.SUCCESS);
            Result initial = compactor(fixture, first, LIMITS, 1).compact(run.execution(), 3);
            assertEquals(Status.COMMITTED, initial.status());
            assertEquals(List.of(1), first.attempts());
            assertEquals(new SummaryAppendix(List.of("A.java"), List.of()), initial.summary().orElseThrow().appendix());
            ModelInput input = first.requests().getFirst().input();
            assertTrue(input.systemInstructions().contains("接手当前编码任务的 Executor"));
            String prompt = textOf(input.messages().getFirst());
            assertFalse(prompt.contains("<previous-summary>"));
            assertTrue(prompt.indexOf("</history>") < prompt.indexOf("首次生成"));
            assertTrue(List.of("目标", "约束与偏好", "进展", "关键决策", "下一步", "关键上下文").stream()
                    .allMatch(heading -> prompt.contains("## " + heading)));

            seedFileOperation(fixture, runId, 3, "write_file", "B.java", ToolResult.Status.FAILURE);
            seedFileOperation(fixture, runId, 4, "shell", "shell-only.txt", ToolResult.Status.SUCCESS);
            seedFileOperation(fixture, runId, 5, "read_file", "C.java", ToolResult.Status.SUCCESS);
            RecordingAdapter next = new RecordingAdapter(List.of(textReply("已更新 A。命令示例：`ls`。")), null);
            Result incremental = compactor(fixture, next, LIMITS, 1).compact(run.execution(), 3);
            assertEquals(Status.COMMITTED, incremental.status());
            ContextSummary summary = incremental.summary().orElseThrow();
            assertEquals("mr-run-1-t4", summary.coveredThroughRequestId());
            assertEquals(new SummaryAppendix(List.of(), List.of("A.java")), summary.appendix());
            String update = textOf(next.requests().getFirst().input().messages().getFirst());
            assertTrue(update.contains("探针已经检查 A。"));
            assertFalse(update.contains("<read-files>"));
            assertFalse(update.contains("C.java"));
        }
    }

    /** 空白回复复用同一请求，含真实工具块的回复立即结束，即使同时包含可读正文。 */
    @Test
    void retriesBlankReplyAndRejectsMixedToolReply() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("  \n"), textReply("完整交接正文。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            String runId = run.run().id();
            seedTextTurn(fixture, runId, 1, "要求 1");
            Result first = compactor(fixture, adapter, LIMITS, 0).compact(run.execution(), 3);
            assertEquals(Status.COMMITTED, first.status());
            assertEquals(List.of(1, 2), adapter.attempts());
            assertEquals(adapter.requests().getFirst(), adapter.requests().getLast());
            seedTextTurn(fixture, runId, 2, "要求 2");

            Success mixed = new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("看起来是摘要。"),
                    new ToolCallBlock("provider-call", "read_file",
                            JsonNodeFactory.instance.objectNode().put("path", "notes.txt"))),
                    Optional.empty()),
                    TokenUsage.UNKNOWN, Optional.empty());
            RecordingAdapter mixedAdapter = new RecordingAdapter(List.of(mixed), null);
            Result rejected = compactor(fixture, mixedAdapter, LIMITS, 0).compact(run.execution(), 3);
            assertEquals(Status.FAILED, rejected.status());
            assertEquals(List.of(1), mixedAdapter.attempts());
            assertEquals(first.summary(), rejected.summary());
            assertEquals(first.summary(), fixture.summaries().findLatest(fixture.session().id(), Optional.empty()));
        }
    }

    /**
     * 覆盖区间内的残缺 turn 用中止事实说明，覆盖端点仍落在完整批次末尾。
     */
    @Test
    void describesAbortedGapInsideCoveredRange() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S: 含中止事实。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun first = fixture.startRun("开始工作。", 8);
            seedTextTurn(fixture, first.run().id(), 1, "要求 1");
            seedToolTurn(fixture, first.run().id(), 2, "要求 2");
            seedTextTurn(fixture, first.run().id(), 3, "要求 3");
            fixture.abort(first.run().id(), "用户取消");
            StartedRun second = fixture.startRun("继续工作。", 8);
            seedTextTurn(fixture, second.run().id(), 1, "要求 4");

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(second.execution(), 2);
            assertEquals(Status.COMMITTED, result.status());
            assertEquals("mr-run-2-t1", result.summary().orElseThrow().coveredThroughRequestId());
            String body = textOf(adapter.requests().getFirst().input().messages().getFirst());
            // 当时已纳入的用户要求、已提交回复、缺失结果与中止事实都进入摘要输入
            assertTrue(body.contains("要求 2"));
            assertTrue(body.contains("工具结果 call-run-1-t2-b0】未提交，保持结果未知"));
            assertTrue(body.contains("【中止事实】所属 run 已中止：用户取消"));
        }
    }

    /**
     * 最新批次结果尚未齐备时，覆盖端点停在之前的完整批次末尾。
     */
    @Test
    void keepsIncompleteLatestBatchOutsideBoundary() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S: 完整前缀。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 3; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            seedToolTurn(fixture, run.run().id(), 4, "要求 4");

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(run.execution(), 2);
            assertEquals(Status.COMMITTED, result.status());
            assertEquals("mr-run-1-t3", result.summary().orElseThrow().coveredThroughRequestId());
            String body = textOf(adapter.requests().getFirst().input().messages().getFirst());
            assertFalse(body.contains("要求 4"));
        }
    }

    /**
     * 后续 Run 触发压缩时，会话摘要和审计记录共同指向前一个 Run 的覆盖末尾。
     *
     * @throws Exception 压缩调用或数据库查询失败
     */
    @Test
    void recordsTriggeringRunAndBoundaryFromDifferentRuns() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("第一轮已完成。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun first = fixture.startRun("第一项工作。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            StartedRun second = fixture.startRun("下一项工作。", 8);
            seedToolTurn(fixture, second.run().id(), 1, "工具结果还未提交");

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(second.execution(), 1);
            assertEquals(Status.COMMITTED, result.status());
            assertEquals("mr-run-1-t1", result.summary().orElseThrow().coveredThroughRequestId());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.databaseFile().toUri() + "?mode=ro");
                    var query = db.createStatement();
                    var row = query.executeQuery("""
                            SELECT a.executor_run_id, t.executor_run_id AS covered_run_id, a.executor_turn_id,
                                   a.request_id, a.attempt_no, u.status
                            FROM model_attempts a JOIN executor_turns t ON t.id = a.executor_turn_id
                            JOIN model_attempt_usage u USING(attempt_id) WHERE a.purpose = 'COMPACTION'
                            """)) {
                assertTrue(row.next());
                assertEquals(second.run().id(), row.getString("executor_run_id"));
                assertEquals(first.run().id(), row.getString("covered_run_id"));
                assertEquals(result.summary().orElseThrow().coveredThroughRequestId(),
                        row.getString("executor_turn_id"));
                assertTrue(row.getString("request_id").startsWith("aux-"));
                assertEquals(1, row.getInt("attempt_no"));
                assertEquals("OK", row.getString("status"));
                assertFalse(row.next());
            }
        }
    }

    /**
     * 保留数决定覆盖端点，零表示压缩全部完整 turn。
     */
    @Test
    void retainsConfiguredCompleteTurns() throws Exception {
        RecordingAdapter keepTwo = new RecordingAdapter(List.of(textReply("S: 保留两个。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 2, keepTwo)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 4; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            assertEquals("mr-run-1-t2", compactor(fixture, keepTwo, LIMITS, 2)
                    .compact(run.execution(), 1).summary().orElseThrow().coveredThroughRequestId());
        }
        RecordingAdapter keepNone = new RecordingAdapter(List.of(textReply("S: 全部压缩。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, keepNone)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 4; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            assertEquals("mr-run-1-t4", compactor(fixture, keepNone, LIMITS, 0)
                    .compact(run.execution(), 1).summary().orElseThrow().coveredThroughRequestId());
        }
    }

    /**
     * 摘要请求超出窗口时按完整 turn 缩短覆盖前缀。
     */
    @Test
    void shrinksPrefixToFitSummaryWindow() throws Exception {
        Limits narrow = new Limits(250, 250, 40);
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S: 较短前缀。")), null);
        try (ContextExecutionFixture fixture = fixture(narrow, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 4; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "x".repeat(400) + " 要求 " + turn);
            }
            Result result = compactor(fixture, adapter, narrow, 0).compact(run.execution(), 1);
            assertEquals(Status.COMMITTED, result.status());
            ContextSummary committed = result.summary().orElseThrow();
            assertFalse(committed.coveredThroughRequestId().equals("mr-run-1-t4"));
            ModelInput input = adapter.requests().getFirst().input();
            assertTrue(ModelInputTokenEstimator.estimateInput(input) <= narrow.inputWindowTokens());
            String body = textOf(input.messages().getFirst());
            assertTrue(body.contains("要求 1"));
            assertFalse(body.contains("要求 4"));
        }
    }

    /**
     * 生成失败按允许次数重试，重试耗尽后保留上一份已提交摘要。
     */
    @Test
    void retriesGenerationThenKeepsPreviousSummary() throws Exception {
        Failure retryable = new Failure(FailureKind.REQUEST_FAILED, true, "临时故障", Optional.empty());
        RecordingAdapter adapter = new RecordingAdapter(List.of(retryable, retryable), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 3; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            String sessionId = fixture.session().id();
            ContextSummary previous = new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t1", "S1",
                    SummaryAppendix.EMPTY);
            assertTrue(fixture.summaries().publish(previous, Optional.empty()));

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(run.execution(), 2);
            assertEquals(Status.FAILED, result.status());
            assertEquals(Optional.of(previous), result.summary());
            assertEquals(List.of(1, 2), adapter.attempts());
            assertEquals(Optional.of(previous), fixture.summaries().findLatest(sessionId, Optional.empty()));
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.databaseFile().toUri() + "?mode=ro");
                    var query = db.createStatement();
                    var usage = query.executeQuery("""
                            SELECT count(*), count(DISTINCT a.request_id), min(a.attempt_no), max(a.attempt_no)
                            FROM model_attempts a JOIN model_attempt_usage u USING(attempt_id)
                            WHERE a.purpose = 'COMPACTION' AND a.executor_turn_id = 'mr-run-1-t3'
                                AND a.executor_run_id = 'run-1' AND u.status = 'REQUEST_FAILED'
                            """)) {
                assertTrue(usage.next());
                assertEquals(2, usage.getInt(1));
                assertEquals(1, usage.getInt(2));
                assertEquals(1, usage.getInt(3));
                assertEquals(2, usage.getInt(4));
            }
        }
        RecordingAdapter fatal = new RecordingAdapter(
                List.of(new Failure(FailureKind.INVALID_RESPONSE, false, "不可重试", Optional.empty())), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, fatal)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            seedTextTurn(fixture, run.run().id(), 1, "要求 1");
            assertEquals(Status.FAILED, compactor(fixture, fatal, LIMITS, 0)
                    .compact(run.execution(), 3).status());
            assertEquals(List.of(1), fatal.attempts());
            assertTrue(fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).isEmpty());
        }
    }

    /**
     * 供应商声明输出被额度截断时摘要不可发布，保留上一份已提交摘要且不再用同一输入重试。
     */
    @Test
    void rejectsTruncatedSummaryWithoutPublishing() throws Exception {
        Success truncated = new Success(textMessage("半截摘要"), TokenUsage.UNKNOWN, Optional.of("max_tokens"));
        RecordingAdapter adapter = new RecordingAdapter(List.of(truncated), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 3; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            String sessionId = fixture.session().id();
            ContextSummary previous = new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t1", "S1",
                    SummaryAppendix.EMPTY);
            assertTrue(fixture.summaries().publish(previous, Optional.empty()));

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(run.execution(), 3);
            assertEquals(Status.FAILED, result.status());
            assertEquals(Optional.of(previous), result.summary());
            assertEquals(1, adapter.requests().size());
            assertEquals(Optional.of(previous), fixture.summaries().findLatest(sessionId, Optional.empty()));
        }
    }

    /**
     * 生成期间基线被其他摘要推进时丢弃候选，读取最新已提交摘要。
     */
    @Test
    void discardsCandidateWhenBaselineAdvancesDuringGeneration() throws Exception {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S: 竞态候选。")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            for (long turn = 1; turn <= 4; turn++) {
                seedTextTurn(fixture, run.run().id(), turn, "要求 " + turn);
            }
            String sessionId = fixture.session().id();
            assertTrue(fixture.summaries().publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t1", "S1", SummaryAppendix.EMPTY),
                    Optional.empty()));
            ContextSummary competing = new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t3", "S3",
                    new SummaryAppendix(List.of("winner.txt"), List.of()));
            adapter.beforeReturn(ignored -> assertTrue(fixture.summaries().publish(competing,
                    Optional.of("mr-run-1-t1"))));

            Result result = compactor(fixture, adapter, LIMITS, 0).compact(run.execution(), 2);
            assertEquals(Status.UNCHANGED, result.status());
            assertEquals(Optional.of(competing), result.summary());
            assertEquals(Optional.of(competing), fixture.summaries().findLatest(sessionId, Optional.empty()));
        }
    }

    /**
     * 主动压缩请求只看紧邻的已完成批次：摘要覆盖不改变判断，下一份请求保存后触发退出。
     */
    @Test
    void detectsCompactionRequestInLatestBatchOnly() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(), textReply("默认回复"));
        fixtureSequence += 1;
        try (ContextExecutionFixture fixture = new ContextExecutionFixture(folder.resolve("case-request"),
                LIMITS, 0, SqliteDatabase::contextSummaryStore, script)) {
            StartedRun run = fixture.startRun("先压缩上下文。", 8);
            String runId = run.run().id();
            assertFalse(fixture.harnessTools().compactionRequested(run.execution()));
            assertEquals(2, fixture.harnessTools().definitions().size());
            assertTrue(fixture.harnessTools().definitions().stream()
                    .anyMatch(tool -> HarnessContextTools.COMPACT_CONTEXT.equals(tool.name())));
            seedCompactionTurn(fixture, runId);
            // 已提交回执的压缩调用使请求进入待执行状态
            assertTrue(fixture.history().readToolResult("call-run-1-t1-b0").orElseThrow().output()
                    .contains("压缩请求已收到"));
            assertTrue(fixture.harnessTools().compactionRequested(run.execution()));
            // 摘要是否覆盖该 turn 不参与判断
            assertTrue(fixture.summaries().publish(new ContextSummary(fixture.session().id(), Optional.empty(),
                    "mr-run-1-t1", "S", SummaryAppendix.EMPTY), Optional.empty()));
            assertTrue(fixture.harnessTools().compactionRequested(run.execution()));
            // 下一份模型请求保存后，紧邻批次不再是压缩请求所在的 turn
            seedRequest(fixture, runId, 2);
            assertFalse(fixture.harnessTools().compactionRequested(run.execution()));
            fixture.reopen(script);
            assertFalse(fixture.harnessTools().compactionRequested(run.execution()));
        }
    }

    /**
     * 拒绝非法的尝试次数与尚未支持的 Verifier 压缩。
     */
    @Test
    void rejectsInvalidArgumentsAndVerifierExecution() {
        RecordingAdapter adapter = new RecordingAdapter(List.of(textReply("S")), null);
        try (ContextExecutionFixture fixture = fixture(LIMITS, 0, adapter)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            StandardContextCompactor compactor = compactor(fixture, adapter, LIMITS, 0);
            assertThrows(IllegalArgumentException.class, () -> compactor.compact(run.execution(), 0));
            Execution verifier = new Execution(run.execution().sessionId(), run.run().id(),
                    Optional.of("verification-1"), fixture.workspace(), 8, fixture.workspace(),
                    fixture.settings().verifier());
            assertThrows(NoSuchElementException.class, () -> compactor.compact(verifier, 1));
            assertThrows(IllegalArgumentException.class,
                    () -> new StandardContextCompactor(fixture.history(), fixture.summaries(),
                            new ModelCalls(adapter, fixture.database().modelAttemptStore()),
                            ContextExecutionFixture.SUMMARY_OUTPUT_TOKENS,
                            "压缩", LIMITS, -1));
        }
    }

    /**
     * 用真实摘要存储与指定保留数创建测试设施。
     *
     * @param limits 上下文限制
     * @param retainedCompleteTurns 压缩保留的完整 turn 数
     * @param adapter 摘要模型适配器
     * @return 已装配的测试设施
     */
    private ContextExecutionFixture fixture(Limits limits, int retainedCompleteTurns, ModelAdapter adapter) {
        fixtureSequence += 1;
        return new ContextExecutionFixture(folder.resolve("case-" + fixtureSequence), limits, retainedCompleteTurns,
                SqliteDatabase::contextSummaryStore, adapter);
    }

    /**
     * 用测试设施中的真实存储创建压缩器。
     *
     * @param fixture 测试设施
     * @param adapter 摘要模型适配器
     * @param limits 上下文限制
     * @param retainedCompleteTurns 压缩保留的完整 turn 数
     * @return 待验证的压缩器
     */
    private static StandardContextCompactor compactor(ContextExecutionFixture fixture, ModelAdapter adapter,
            Limits limits, int retainedCompleteTurns) {
        return new StandardContextCompactor(fixture.history(), fixture.summaries(),
                new ModelCalls(adapter, fixture.database().modelAttemptStore()),
                ContextExecutionFixture.SUMMARY_OUTPUT_TOKENS,
                ContextExecutionFixture.SUMMARY_INSTRUCTIONS, limits, retainedCompleteTurns);
    }

    /**
     * 直接写入一个带用户要求与正文回复的模型 turn。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     * @param body 该 turn 纳入的用户消息正文
     */
    private static void seedTextTurn(ContextExecutionFixture fixture, String runId, long turn, String body) {
        String messageId = fixture.appendUserMessage(body);
        String requestId = "mr-" + runId + "-t" + turn;
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn,
                emptyInput()), List.of(messageId), Optional.empty(), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(),
                new StoredModelReply("reply-" + runId + "-t" + turn, requestId,
                        textMessage("回复 " + turn), List.of()),
                Optional.empty());
    }

    /**
     * 直接写入一个带工具调用但缺少结果的模型 turn。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     * @param body 该 turn 纳入的用户消息正文
     */
    private static void seedToolTurn(ContextExecutionFixture fixture, String runId, long turn, String body) {
        String messageId = fixture.appendUserMessage(body);
        String requestId = "mr-" + runId + "-t" + turn;
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn,
                emptyInput()), List.of(messageId), Optional.empty(), Optional.empty());
        String replyId = "reply-" + runId + "-t" + turn;
        Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-tool",
                "read_file", JsonNodeFactory.instance.objectNode().put("path", "notes.txt"))), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall("call-" + runId + "-t" + turn + "-b0", replyId, 0))), Optional.empty());
    }

    /**
     * 写入一次带持久调用 ID、原参数和最终回执的工具轮次。Shell 只在命令和回执里带路径。
     *
     * @param fixture 测试设施
     * @param runId 目标 Run ID
     * @param turn 轮次序号
     * @param tool 工具名
     * @param path 本轮操作的路径
     * @param status 最终回执状态
     */
    private static void seedFileOperation(ContextExecutionFixture fixture, String runId, long turn, String tool,
            String path, ToolResult.Status status) {
        seedRequest(fixture, runId, turn);
        String requestId = "mr-" + runId + "-t" + turn;
        String replyId = "reply-" + requestId;
        String callId = "call-" + requestId;
        var arguments = JsonNodeFactory.instance.objectNode();
        switch (tool) {
            case "shell" -> arguments.put("command", "cat " + path);
            case "write_file" -> arguments.put("path", path).put("content", "updated");
            default -> arguments.put("path", path);
        }
        Message reply = new Message(Message.Role.ASSISTANT,
                List.of(new TextBlock("操作文件"), new ToolCallBlock("provider-" + turn, tool, arguments)),
                Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply(replyId, requestId, reply,
                List.of(new ToolCall(callId, replyId, 1))), Optional.empty());
        fixture.store().saveToolResult(new ToolResult(callId, status, "工具观察 " + path,
                ToolResult.Source.HARNESS, Optional.empty()));
    }

    /**
     * 直接写入一个含已提交压缩回执的模型 turn。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     */
    private static void seedCompactionTurn(ContextExecutionFixture fixture, String runId) {
        String messageId = fixture.appendUserMessage("先压缩上下文。");
        String requestId = "mr-" + runId + "-t1";
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1,
                emptyInput()), List.of(messageId), Optional.empty(), Optional.empty());
        String replyId = "reply-" + runId + "-t1";
        Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-compact",
                "compact_context", JsonNodeFactory.instance.objectNode())), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall("call-" + runId + "-t1-b0", replyId, 0))), Optional.empty());
        fixture.store().saveToolResult(new com.jadecode.harness.tool.ToolResult("call-" + runId + "-t1-b0",
                com.jadecode.harness.tool.ToolResult.Status.SUCCESS, "压缩请求已收到。",
                com.jadecode.harness.tool.ToolResult.Source.HARNESS, Optional.empty()));
    }

    /**
     * 直接写入一个尚未取得回复的模型请求。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     */
    private static void seedRequest(ContextExecutionFixture fixture, String runId, long turn) {
        fixture.store().saveExecutorTurn(new ModelRequest("mr-" + runId + "-t" + turn, runId,
                Optional.empty(), turn, emptyInput()), List.of(), Optional.empty(), Optional.empty());
    }

    /**
     * 构造没有消息的固定输入。
     *
     * @return 可用于保存请求的最小输入
     */
    private static ModelInput emptyInput() {
        return new ModelInput(ContextExecutionFixture.SUMMARY_OPTIONS, "固定输入", List.of(), List.of());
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
     * 构造一条消息中正文块的拼接文本。
     *
     * @param message 模型消息
     * @return 按块顺序拼接的正文
     */
    private static String textOf(Message message) {
        StringBuilder text = new StringBuilder();
        for (com.jadecode.harness.model.ContentBlock block : message.content()) {
            if (block instanceof TextBlock value) {
                text.append(value.text());
            }
        }
        return text.toString();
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

    /**
     * 按尝试序号返回固定结果并记录请求的摘要模型适配器。
     * 每次调用记录请求与尝试序号，可在返回前执行一次测试注入的副作用。
     */
    private static final class RecordingAdapter implements ModelAdapter {

        /** 按尝试序号排列的固定结果，超出序列后重复最后一项。 */
        private final List<AttemptResult> results;

        /** 已接收的请求，按调用顺序排列。 */
        private final List<ModelRequest> requests = new ArrayList<>();

        /** 已接收的尝试序号，按调用顺序排列。 */
        private final List<Integer> attempts = new ArrayList<>();

        /** 返回结果前执行的注入动作。 */
        private Consumer<ModelRequest> beforeReturn;

        /**
         * 创建固定结果适配器。
         *
         * @param results 按尝试序号排列的固定结果
         * @param beforeReturn 返回结果前执行的注入动作，可以为空
         */
        private RecordingAdapter(List<AttemptResult> results, Consumer<ModelRequest> beforeReturn) {
            this.results = List.copyOf(results);
            this.beforeReturn = beforeReturn;
        }

        /**
         * 设置返回结果前执行的注入动作。
         *
         * @param action 注入动作
         */
        private void beforeReturn(Consumer<ModelRequest> action) {
            this.beforeReturn = action;
        }

        /**
         * 记录请求并按尝试序号返回固定结果。
         *
         * @param request 由 Harness 固定的摘要请求
         * @param attemptNumber 本次尝试序号
         * @param onUpdate 摘要请求不交付展示片段
         * @return 固定的尝试结果
         */
        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate) {
            requests.add(request);
            attempts.add(attemptNumber);
            if (beforeReturn != null) {
                beforeReturn.accept(request);
            }
            return results.get(Math.min(attemptNumber, results.size()) - 1);
        }

        /**
         * 读取已接收的请求。
         *
         * @return 按调用顺序排列的请求
         */
        private List<ModelRequest> requests() {
            return requests;
        }

        /**
         * 读取已接收的尝试序号。
         *
         * @return 按调用顺序排列的尝试序号
         */
        private List<Integer> attempts() {
            return attempts;
        }
    }
}
