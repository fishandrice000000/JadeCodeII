package com.jadecode.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.fixture.ContextExecutionFixture.StartedRun;
import com.jadecode.harness.fixture.RecordingSandbox.ExecutionPlan;
import com.jadecode.harness.fixture.RecordingSandbox.WorkerOutcome;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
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
import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.tool.ToolCall;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite、固定模型脚本与可控 Sandbox 核对 Runtime 的压缩接线：
 * 阈值触发与主动请求共用一条路径、重新组装后保存快照继续推进、
 * 摘要生成失败后的回退与超窗中止、旧 Sandbox 未确认停止时保留执行资格，
 * 以及重启后按已提交摘要重建上下文。
 */
class StandardAgentLoopCompactionTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 同一测试方法内依次打开的设施使用不同子目录。 */
    private int fixtureSequence;

    /**
     * 输入达到压缩阈值时先发布摘要，再用摘要与保留历史组装新请求并继续推进。
     */
    @Test
    void thresholdCompactionPublishesSummaryThenSavesAndContinues() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply()),
                "compact-session-1-mr-run-1-t1", List.of(textReply("S1: 已写入配置。")),
                "mr-run-1-t2", List.of(textReply("完成。"))), textReply("默认回复"));
        ModelAdapter counting = new CountingAdapter(script);
        try (ContextExecutionFixture fixture = fixture(new Limits(100000, 30, 40), 0, counting)) {
            StartedRun run = fixture.startRun("写入配置。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            // 摘要与累计覆盖端点在同一事务提交，覆盖首个完整 turn
            var summary = fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).orElseThrow();
            assertEquals("S1: 已写入配置。", summary.body());
            assertEquals("mr-run-1-t1", summary.coveredThroughRequestId());
            assertEquals(List.of("notes.txt"), summary.appendix().writtenFiles());
            // 新的请求快照以摘要开头，被覆盖的消息与工具结果不再出现
            ModelInput input = latestInput(fixture, run.run().id());
            assertEquals(1, input.messages().size());
            assertEquals("上下文摘要:\nS1: 已写入配置。\n\n<modified-files>\nnotes.txt\n</modified-files>",
                    textOf(input.messages().getFirst()));
            assertTrue(input.messages().getFirst().source().isPresent());
            assertEquals(2, fixture.store().countCommittedExecutorReplies(run.run().id()));
            // 同一次组装最多触发一轮压缩
            assertEquals(1, ((CountingAdapter) counting).compactionRequests().size());
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            assertEquals(1, ((CountingAdapter) counting).compactionRequests().size());
        }
    }

    /**
     * 同批前序 Shell 超时后，后续压缩调用标记为未执行，不触发主动压缩；
     * Executor 仍能读取整批结果并继续。
     */
    @Test
    void notExecutedCompactionDoesNotTrigger() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(shellAndCompactionReply()),
                "mr-run-1-t2", List.of(textReply("已读取批次结果。"))), textReply("默认回复"));
        ModelAdapter counting = new CountingAdapter(script);
        try (ContextExecutionFixture fixture = fixture(new Limits(100000, 90000, 40), 2, counting)) {
            StartedRun run = fixture.startRun("运行构建并整理上下文。", 8);
            fixture.sandbox().plan("call-run-1-t1-b0", ExecutionPlan.timeout());

            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            // 首条 Shell 超时按既有规则收尾为未知，后续压缩调用未执行
            var progress = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.OUTCOME_UNKNOWN,
                    progress.get(0).result().orElseThrow().status());
            assertEquals(com.jadecode.harness.tool.ToolResult.Status.NOT_EXECUTED,
                    progress.get(1).result().orElseThrow().status());
            // 未执行的压缩调用不触发摘要请求，Executor 仍读取批次结果继续
            assertEquals(0, ((CountingAdapter) counting).compactionRequests().size());
            String input = latestInput(fixture, run.run().id()).messages().stream()
                    .map(StandardAgentLoopCompactionTest::textOf).reduce("", String::concat);
            assertTrue(input.contains("OUTCOME_UNKNOWN"));
            assertTrue(input.contains("NOT_EXECUTED"));
        }
    }

    /**
     * 主动请求只触发紧邻批次之后的一轮压缩，下一份请求保存后不再重复触发。
     */
    @Test
    void activeCompactionRequestTriggersSingleRound() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply()),
                "mr-run-1-t2", List.of(toolReply()),
                "mr-run-1-t3", List.of(compactionReply()),
                "compact-session-1-mr-run-1-t1", List.of(textReply("S1: 已整理早期要求。")),
                "mr-run-1-t4", List.of(toolReply()),
                "mr-run-1-t5", List.of(textReply("继续执行。"))), textReply("默认回复"));
        ModelAdapter counting = new CountingAdapter(script);
        // 默认保留两个完整 turn，主动请求仍只处理一轮
        try (ContextExecutionFixture fixture = fixture(new Limits(100000, 90000, 40), 2, counting)) {
            StartedRun run = fixture.startRun("先整理上下文。", 8);
            fixture.sandbox().plan("call-run-1-t4-b1",
                    new ExecutionPlan(() -> fixture.appendUserMessage("追加要求"),
                            new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取完成。"))));
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            var summary = fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).orElseThrow();
            assertEquals("mr-run-1-t1", summary.coveredThroughRequestId());
            assertEquals("S1: 已整理早期要求。", summary.body());
            // t4 的组装触发一次压缩，t5 的组装不再触发
            assertEquals(1, ((CountingAdapter) counting).compactionRequests().size());
            assertFalse(fixture.harnessTools().compactionRequested(run.execution()));
            assertTrue(textOf(latestInput(fixture, run.run().id()).messages().getLast())
                    .contains("追加要求"));
        }
    }

    /**
     * 摘要失败后同一主动请求不在后续 turn 重复触发。
     */
    @Test
    void failedActiveCompactionDoesNotRetriggerOnLaterTurns() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply()),
                "mr-run-1-t2", List.of(toolReply()),
                "mr-run-1-t3", List.of(compactionReply()),
                "compact-session-1-mr-run-1-t1", List.of(new Success(
                        new Message(Message.Role.ASSISTANT, List.of(new TextBlock("半截摘要")), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.of("max_tokens"))),
                "mr-run-1-t4", List.of(toolReply()),
                "mr-run-1-t5", List.of(textReply("继续执行。"))), textReply("默认回复"));
        ModelAdapter counting = new CountingAdapter(script);
        try (ContextExecutionFixture fixture = fixture(new Limits(100000, 90000, 40), 2, counting)) {
            StartedRun run = fixture.startRun("先整理上下文。", 8);
            fixture.sandbox().plan("call-run-1-t4-b1",
                    new ExecutionPlan(() -> fixture.appendUserMessage("追加要求"),
                            new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "读取完成。"))));
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            // 截断摘要按失败回退，只尝试一次；t5 的组装不再触发
            assertEquals(1, ((CountingAdapter) counting).compactionRequests().size());
            assertTrue(fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).isEmpty());
            assertFalse(fixture.harnessTools().compactionRequested(run.execution()));
        }
    }

    /**
     * 主动请求下仍按窗口选择能放下的较短前缀，而不是被迫覆盖请求所在的 turn。
     */
    @Test
    void activeCompactionShrinksPrefixWhenWindowRequiresIt() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "compact-session-1-mr-run-1-t1", List.of(textReply("S1: 早期要求。")),
                "mr-run-1-t4", List.of(textReply("完成。"))), textReply("默认回复"));
        ModelAdapter counting = new CountingAdapter(script);
        try (ContextExecutionFixture fixture = fixture(new Limits(1000000, 1000000, 40), 2, counting)) {
            StartedRun run = fixture.startRun("开始工作。", 8);
            String runId = run.run().id();
            // 先用空历史测出工具定义与系统指令占用的固定部分
            int fixed = fixture.estimate(run.execution(), List.of(), new Limits(1000000, 1000000, 40))
                    .estimatedInputTokens();
            int window = fixed + 250;
            seedTextTurn(fixture, runId, 1, "x".repeat(4 * (fixed + 150)), "回复 1");
            seedTextTurn(fixture, runId, 2, "y".repeat(240), "回复 2");
            seedCompactionTurn(fixture, runId, 3, "z".repeat(240));
            fixture.appendUserMessage("w".repeat(100));
            // 摘要只覆盖 t1 时能放进窗口；强制覆盖 t3 会放不下
            fixture.applyLimits(new Limits(window, window, 40));

            assertEquals(StopReason.FINAL_REPLY,
                    fixture.advance(fixture.execution(run.run().id(), run.execution().replyLimit())));
            var summary = fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).orElseThrow();
            assertEquals("mr-run-1-t1", summary.coveredThroughRequestId());
            assertEquals(1, ((CountingAdapter) counting).compactionRequests().size());
        }
    }

    /**
     * 摘要连续失败后沿用旧摘要，重新组装仍超窗时中止 run 并记录原因与估算数值。
     */
    @Test
    void failedCompactionFallsBackAndAbortsWhenStillOverLimit() throws Exception {
        Failure retryable = new Failure(FailureKind.REQUEST_FAILED, true, "摘要服务不可用", Optional.empty());
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply("y".repeat(600))),
                "compact-session-1-mr-run-1-t1", List.of(retryable, retryable)), textReply("默认回复"));
        try (ContextExecutionFixture fixture = fixture(new Limits(1000000, 1000000, 40), 0, script)) {
            StartedRun run = fixture.startRun("读取大结果。", 8);
            fixture.sandbox().plan("call-run-1-t1-b1",
                    ExecutionPlan.success(new WorkerResult(WorkerStatus.SUCCESS, "x".repeat(2000))));
            int firstInput = fixture.estimate(run.execution(),
                    fixture.store().readPendingExecutorMessages(run.run().id()),
                    new Limits(1000000, 1000000, 40)).estimatedInputTokens();
            // 首个请求放得下，工具结果进入后的组装超过窗口
            fixture.applyLimits(new Limits(firstInput + 100, 1, 40));

            assertEquals(StopReason.ABORTED,
                    fixture.advance(fixture.execution(run.run().id(), run.execution().replyLimit())));
            Run aborted = fixture.store().findRun(run.run().id()).orElseThrow().run();
            assertEquals(Run.Status.ABORTED, aborted.status());
            assertTrue(aborted.reason().orElseThrow().contains("上下文超过模型窗口限制"));
            assertTrue(aborted.reason().orElseThrow().contains("估算"));
            assertTrue(fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).isEmpty());
        }
    }

    /**
     * 超窗中止时旧 Sandbox 无法确认停止，run 保持进行中并继续占用 Workspace。
     */
    @Test
    void unconfirmedSandboxStopKeepsRunAndWorkspaceOnOverLimitAbort() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply("y".repeat(600))),
                "compact-session-1-mr-run-1-t1", List.of(
                        new Failure(FailureKind.REQUEST_FAILED, true, "摘要服务不可用", Optional.empty()),
                        new Failure(FailureKind.REQUEST_FAILED, true, "摘要服务不可用", Optional.empty()))),
                textReply("默认回复"));
        try (ContextExecutionFixture fixture = fixture(new Limits(1000000, 1000000, 40), 0, script)) {
            StartedRun run = fixture.startRun("读取大结果。", 8);
            fixture.sandbox().plan("call-run-1-t1-b1",
                    ExecutionPlan.success(new WorkerResult(WorkerStatus.SUCCESS, "x".repeat(2000))));
            int firstInput = fixture.estimate(run.execution(),
                    fixture.store().readPendingExecutorMessages(run.run().id()),
                    new Limits(1000000, 1000000, 40)).estimatedInputTokens();
            fixture.applyLimits(new Limits(firstInput + 100, 1, 40));
            fixture.sandbox().failStops(5);

            assertEquals(StopReason.WAITING_FOR_SANDBOX_STOP,
                    fixture.advance(fixture.execution(run.run().id(), run.execution().replyLimit())));
            Run waiting = fixture.store().findRun(run.run().id()).orElseThrow().run();
            assertEquals(Run.Status.RUNNING, waiting.status());
            assertTrue(waiting.reason().orElseThrow().contains("等待 Sandbox 停止确认"));
            assertEquals(Optional.of(run.run().id()), fixture.store().readExecutionOccupancy(run.run().id())
                    .orElseThrow().workspaceHolderRunId());
        }
    }

    /**
     * 摘要已提交后重启，下一个请求按同一摘要与之后的 History 重建，无遗漏或重复。
     */
    @Test
    void restartReassemblesWithCommittedSummaryWithoutDuplicates() throws Exception {
        ScriptedModelAdapter first = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolReply()),
                "compact-session-1-mr-run-1-t1", List.of(textReply("S1: 已完成写入。")),
                "mr-run-1-t2", List.of(textReply("第一段完成。"))), textReply("默认回复"));
        ContextExecutionFixture fixture = fixture(new Limits(100000, 30, 40), 0, first);
        try (fixture) {
            StartedRun run = fixture.startRun("写入配置。", 8);
            fixture.sandbox().plan("call-run-1-t1-b1",
                    new ExecutionPlan(() -> fixture.appendUserMessage("追加要求 A"),
                            new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "写入完成。"))));
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));

            ScriptedModelAdapter resumed = new ScriptedModelAdapter(Map.of(
                    "mr-run-1-t3", List.of(textReply("第二段完成。"))), textReply("默认回复"));
            fixture.reopen(resumed);
            fixture.applyLimits(new Limits(100000, 90000, 40));
            fixture.appendUserMessage("追加要求 B");
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(fixture.execution(run.run().id(), 8)));

            ModelInput resumedInput = latestInput(fixture, run.run().id());
            assertEquals(List.of("上下文摘要:\nS1: 已完成写入。\n\n<modified-files>\nnotes.txt\n</modified-files>",
                    "追加要求 A", "第一段完成。", "追加要求 B"),
                    resumedInput.messages().stream().map(StandardAgentLoopCompactionTest::textOf).toList());
            assertTrue(fixture.summaries().findLatest(fixture.session().id(), Optional.empty()).isPresent());
        }
    }

    /**
     * 直接写入一个带用户要求与正文回复的模型 turn。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     * @param body 该 turn 纳入的用户消息正文
     * @param replyText 该 turn 的助手正文
     */
    private static void seedTextTurn(ContextExecutionFixture fixture, String runId, long turn, String body,
            String replyText) {
        String messageId = fixture.appendUserMessage(body);
        String requestId = "mr-" + runId + "-t" + turn;
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn,
                new ModelInput(fixture.settings().executor().modelOptions().base(), "固定输入", List.of(), List.of())),
                List.of(messageId), Optional.empty(), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(),
                new StoredModelReply("reply-" + runId + "-t" + turn, requestId,
                        new Message(Message.Role.ASSISTANT, List.of(new TextBlock(replyText)), Optional.empty()),
                        List.of()),
                Optional.empty());
    }

    /**
     * 直接写入一个含已提交压缩回执的模型 turn。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param turn 请求序号
     * @param body 该 turn 纳入的用户消息正文
     */
    private static void seedCompactionTurn(ContextExecutionFixture fixture, String runId, long turn, String body) {
        String messageId = fixture.appendUserMessage(body);
        String requestId = "mr-" + runId + "-t" + turn;
        fixture.store().saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn,
                new ModelInput(fixture.settings().executor().modelOptions().base(), "固定输入", List.of(), List.of())),
                List.of(messageId), Optional.empty(), Optional.empty());
        String replyId = "reply-" + runId + "-t" + turn;
        Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-compact",
                "compact_context", args("{}"))), Optional.empty());
        ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall("call-" + runId + "-t" + turn + "-b0", replyId, 0))), Optional.empty());
        fixture.store().saveToolResult(new com.jadecode.harness.tool.ToolResult(
                "call-" + runId + "-t" + turn + "-b0", com.jadecode.harness.tool.ToolResult.Status.SUCCESS,
                "压缩请求已收到；当前工具批次收尾后、下一次模型请求组装前执行一次上下文压缩。",
                com.jadecode.harness.tool.ToolResult.Source.HARNESS, Optional.empty()));
    }

    /**
     * 用真实摘要存储创建测试设施。
     *
     * @param limits 上下文限制
     * @param retainedCompleteTurns 压缩保留的完整 turn 数
     * @param adapter 模型适配器
     * @return 已装配的测试设施
     */
    private ContextExecutionFixture fixture(Limits limits, int retainedCompleteTurns, ModelAdapter adapter) {
        fixtureSequence += 1;
        return new ContextExecutionFixture(folder.resolve("case-" + fixtureSequence), limits, retainedCompleteTurns,
                SqliteDatabase::contextSummaryStore, adapter);
    }

    /**
     * 读取一个 run 最近一次模型请求的输入。
     *
     * @param fixture 测试设施
     * @param runId run ID
     * @return 已保存的输入快照
     */
    private static ModelInput latestInput(ContextExecutionFixture fixture, String runId) {
        ModelProgress progress = fixture.store().readLatestExecutorTurn(runId).orElseThrow();
        return progress.request().input();
    }

    /**
     * 读取一条消息中正文和工具结果正文的拼接文本。
     *
     * @param message 模型消息
     * @return 按块顺序拼接的正文
     */
    private static String textOf(Message message) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block instanceof TextBlock value) {
                text.append(value.text());
            } else if (block instanceof ToolResultContent result) {
                text.append(result.content());
            }
        }
        return text.toString();
    }

    /**
     * 构造只有正文的助手回复。
     *
     * @param text 回复正文
     * @return 可提交的完整回复
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造一次带写入调用的助手回复。
     *
     * @return 含一个工具调用块的完整回复
     */
    private static Success toolReply() {
        return toolReply("写入配置。");
    }

    /**
     * 构造指定正文后接一次写入调用的助手回复。
     *
     * @param text 调用块之前的正文
     * @return 含一个工具调用块的完整回复
     */
    private static Success toolReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(
                new TextBlock(text),
                new ToolCallBlock("provider-write", "write_file",
                        args("{\"path\":\"notes.txt\",\"content\":\"hello\"}"))),
                Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造一次请求压缩的助手回复。
     *
     * @return 含压缩调用块的完整回复
     */
    private static Success compactionReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(
                new ToolCallBlock("provider-compact", "compact_context", args("{}"))), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造先执行 Shell 再请求压缩的两调用助手回复。
     *
     * @return 含 Shell 与压缩调用块的完整回复
     */
    private static Success shellAndCompactionReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(
                new ToolCallBlock("provider-shell", "shell",
                        args("{\"command\":\"mvn clean verify\"}")),
                new ToolCallBlock("provider-compact", "compact_context", args("{}"))), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 解析测试中写出的 JSON 对象。
     *
     * @param json 完整 JSON 对象文本
     * @return 可用于构造工具调用参数的对象节点
     */
    private static ObjectNode args(String json) {
        try {
            return new JsonMapper().readValue(json, ObjectNode.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid fixture JSON object", invalid);
        }
    }

    /**
     * 记录摘要请求次数并转发到固定脚本适配器的适配器。
     * 摘要请求以合成 ID 前缀标识，其余请求保持原脚本行为。
     */
    private static final class CountingAdapter implements ModelAdapter {

        /** 转发固定脚本结果的目标适配器。 */
        private final ModelAdapter delegate;

        /** 已收到的摘要请求，按调用顺序排列。 */
        private final List<ModelRequest> compactionRequests = new ArrayList<>();

        /**
         * 创建记录摘要请求的适配器。
         *
         * @param delegate 固定脚本适配器
         */
        private CountingAdapter(ModelAdapter delegate) {
            this.delegate = delegate;
        }

        /**
         * 记录摘要请求后转发到目标适配器。
         *
         * @param request 由 Harness 固定的请求位置和输入
         * @param attemptNumber 本次尝试序号
         * @param onUpdate 接收展示片段的回调
         * @return 固定脚本结果
         * @throws InterruptedException 转发期间被中断
         */
        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate)
                throws InterruptedException {
            if (request.id().startsWith("compact-")) {
                compactionRequests.add(request);
            }
            return delegate.complete(request, attemptNumber, onUpdate);
        }

        /**
         * 读取已收到的摘要请求。
         *
         * @return 按调用顺序排列的摘要请求
         */
        private List<ModelRequest> compactionRequests() {
            return compactionRequests;
        }
    }
}
