package com.jadecode.harness.context;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelInputTokenEstimator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextAssembler.Assembly;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.context.ContextAssembler.Request;
import com.jadecode.harness.context.ContextAssembler.WindowStatus;
import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.fixture.ContextExecutionFixture.StartedRun;
import com.jadecode.harness.fixture.InMemoryContextSummaryStore;
import com.jadecode.harness.fixture.RecordingSandbox.ExecutionPlan;
import com.jadecode.harness.fixture.RecordingSandbox.WorkerOutcome;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.runtime.AgentRole;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite、固定模型脚本与可控 Sandbox 核对上下文组装：
 * 摘要与摘要后 History 的顺序、消息来源、工具结果配对、大结果片段与按 ID 回读、
 * 中止 run 的残缺 turn 说明和窗口状态判定。
 */
class StandardContextAssemblerTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 工具结果进入输入的片段上限。 */
    private static final int EXCERPT_CHARS = 40;

    /**
     * 核对摘要、摘要覆盖边界之后的 turn 与本次待纳入消息的组装顺序和来源。
     */
    @Test
    void placesSummaryThenHistoryAfterBoundaryAndAppendsPendingMessages() throws Exception {
        String largeOutput = "起始-" + "x".repeat(200);
        try (ContextExecutionFixture fixture = fixture(Map.of(
                "mr-run-1-t1", List.of(toolBatchReply()),
                "mr-run-1-t2", List.of(textReply("已完成。")),
                "mr-run-2-t1", List.of(textReply("好的。"))), textReply("默认回复"))) {
            // 工具执行期间到达的用户补充在批次收尾后的下一次请求中纳入
            fixture.sandbox().plan("call-run-1-t1-b1",
                    new ExecutionPlan(() -> fixture.appendUserMessage("继续优化。"),
                            new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, largeOutput))));
            StartedRun first = fixture.startRun("创建 notes.txt。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());

            StartedRun second = fixture.startRun("再检查一次。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));
            ModelInput input = latestInput(fixture, second.run().id());
            // 消息按首次进入模型请求的位置排列：用户消息、助手回复、配对的工具结果、追加消息
            assertEquals(6, input.messages().size());
            Message firstMessage = input.messages().get(0);
            assertEquals(Optional.of(SessionMessage.Source.USER), firstMessage.source());
            assertEquals("创建 notes.txt。", textOf(firstMessage));
            Message assistant = input.messages().get(1);
            assertEquals(Message.Role.ASSISTANT, assistant.role());
            assertEquals(4, assistant.content().size());
            assertInstanceOf(TextBlock.class, assistant.content().get(0));
            assertInstanceOf(ToolCallBlock.class, assistant.content().get(1));
            assertEquals("provider-read", ((ToolCallBlock) assistant.content().get(3)).providerCallId());
            // 工具结果按原调用顺序和供应商调用 ID 配对，正文为片段并给出持久调用 ID
            Message results = input.messages().get(2);
            assertEquals(Message.Role.USER, results.role());
            assertTrue(results.source().isEmpty());
            List<ToolResultContent> blocks = results.content().stream()
                    .map(ToolResultContent.class::cast).toList();
            assertEquals(List.of("provider-write", "provider-read"),
                    blocks.stream().map(ToolResultContent::providerCallId).toList());
            assertTrue(blocks.get(0).content().contains("起始-"));
            assertTrue(blocks.get(0).content().contains("片段已截断"));
            assertTrue(blocks.get(0).content().contains("call-run-1-t1-b1"));
            assertTrue(blocks.get(0).content().length() < largeOutput.length());
            assertEquals("继续优化。", textOf(input.messages().get(3)));
            assertEquals("已完成。", textOf(input.messages().get(4)));
            assertEquals("再检查一次。", textOf(input.messages().get(5)));
            // 完整结果仍保存在 History 中
            assertEquals(largeOutput, fixture.history().readToolResult("call-run-1-t1-b1").orElseThrow().output());

            // 摘要覆盖首个 turn 后，只拼接覆盖边界之后的 History 与本次待纳入消息
            fixture.complete(second.run().id());
            String sessionId = fixture.session().id();
            assertTrue(fixture.summaries().publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t1", "S1: 已创建 notes.txt。"),
                    Optional.empty()));
            StartedRun third = fixture.startRun("再补充一行。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(third.execution()));
            ModelInput summarized = latestInput(fixture, third.run().id());
            Message summary = summarized.messages().get(0);
            assertEquals(Optional.of(SessionMessage.Source.HARNESS), summary.source());
            assertEquals("上下文摘要:\nS1: 已创建 notes.txt。", textOf(summary));
            assertEquals(List.of("继续优化。", "已完成。", "再检查一次。", "好的。", "再补充一行。"),
                    summarized.messages().stream().skip(1).map(StandardContextAssemblerTest::textOf).toList());
            // 被摘要覆盖的消息与结果不再出现在输入中
            assertEquals(6, summarized.messages().size());
            assertFalse(summarized.messages().stream().map(StandardContextAssemblerTest::textOf)
                    .anyMatch(text -> text.equals("创建 notes.txt。")));
            assertTrue(summarized.messages().stream().flatMap(message -> message.content().stream())
                    .noneMatch(ToolResultContent.class::isInstance));
        }
    }

    /**
     * 中止 run 留下的完整回复与缺失结果按原文保留，缺失结果标记为未确定。
     */
    @Test
    void keepsUnfinishedToolBatchVisibleAsUnknownResult() throws Exception {
        try (ContextExecutionFixture fixture = fixture(Map.of(
                "mr-run-2-t1", List.of(textReply("先检查现场。"))), textReply("默认回复"))) {
            StartedRun first = fixture.startRun("写入配置。", 8);
            seedReplyWithoutExecuting(fixture, first.run().id(), storedToolBatch(first.run().id()));
            fixture.abort(first.run().id(), "用户取消");

            StartedRun second = fixture.startRun("继续。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));
            List<String> texts = latestInput(fixture, second.run().id()).messages().stream()
                    .map(StandardContextAssemblerTest::textOf).toList();
            // 原始要求与已提交回复保留，缺失结果说明保持未确定并给出调用 ID
            assertEquals("写入配置。", texts.get(0));
            assertEquals("写入并读取。写入后读取。", texts.get(1));
            assertTrue(texts.get(2).contains("状态: 未确定"));
            assertTrue(texts.get(2).contains("call-run-1-t1-b1"));
            assertTrue(texts.get(2).contains("call-run-1-t1-b3"));
            // 残缺批次随后说明所属 run 的中止事实
            assertEquals("所属 run 已中止：用户取消。缺失的工具结果保持未知。", texts.get(3));
            assertEquals("继续。", texts.get(4));
        }
    }

    /**
     * 中止 run 中未取得完整回复的模型请求写入 Harness 说明，并携带持久中止原因。
     */
    @Test
    void notesAbortedRequestWithoutReply() throws Exception {
        try (ContextExecutionFixture fixture = fixture(Map.of(
                "mr-run-2-t1", List.of(textReply("收到。"))), textReply("默认回复"))) {
            StartedRun first = fixture.startRun("先看日志。", 8);
            seedRequestWithoutReply(fixture, first.run().id());
            fixture.abort(first.run().id(), "模型服务不可用");

            StartedRun second = fixture.startRun("继续。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));
            List<String> texts = latestInput(fixture, second.run().id()).messages().stream()
                    .map(StandardContextAssemblerTest::textOf).toList();
            assertEquals("先看日志。", texts.get(0));
            assertTrue(texts.get(1).contains("未提交完整回复"));
            assertTrue(texts.get(1).contains("所属 run 已中止：模型服务不可用"));
            assertEquals("继续。", texts.get(2));
        }
    }

    /**
     * 按估算占用给出窗口状态，并拒绝不合法的限制与尚未支持的 Verifier 请求。
     */
    @Test
    void reportsWindowStatusAndRejectsInvalidRequests() {
        try (ContextExecutionFixture fixture = fixture(Map.of(), textReply("默认回复"))) {
            StartedRun started = fixture.startRun("检查窗口。", 8);
            List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(started.run().id());
            Limits wide = new Limits(100000, 90000, EXCERPT_CHARS);
            Assembly within = assemble(fixture, started.execution(), pending, wide);
            assertEquals(WindowStatus.WITHIN_THRESHOLD, within.windowStatus());
            assertEquals(pending.stream().map(SessionMessage::id).toList(), within.includedMessageIds());
            assertEquals(ModelInputTokenEstimator.estimateInput(within.input()), within.estimatedInputTokens());

            int estimated = within.estimatedInputTokens();
            Assembly recommended = assemble(fixture, started.execution(), pending,
                    new Limits(estimated, estimated, EXCERPT_CHARS));
            assertEquals(WindowStatus.COMPACTION_RECOMMENDED, recommended.windowStatus());
            Assembly over = assemble(fixture, started.execution(), pending,
                    new Limits(estimated - 1, estimated - 1, EXCERPT_CHARS));
            assertEquals(WindowStatus.OVER_LIMIT, over.windowStatus());

            assertThrows(IllegalArgumentException.class,
                    () -> assemble(fixture, started.execution(), pending, new Limits(100, 101, EXCERPT_CHARS)));
            assertThrows(IllegalArgumentException.class,
                    () -> assemble(fixture, started.execution(), pending, new Limits(100, 50, 0)));
            Execution verifier = new Execution(started.execution().sessionId(), started.run().id(),
                    Optional.of("verification-1"), fixture.workspace(), 8, fixture.workspace(),
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR));
            assertThrows(IllegalArgumentException.class,
                    () -> assemble(fixture, verifier, pending, wide));
            Execution unknownSession = new Execution("session-missing", started.run().id(), Optional.empty(),
                    fixture.workspace(), 8, fixture.workspace(),
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR));
            assertThrows(NoSuchElementException.class,
                    () -> assemble(fixture, unknownSession, List.of(), wide));
        }
    }

    /**
     * 固定模型发起 read_tool_result 调用后，可读取初始片段之外的正文；越界与未知 ID 返回失败结果。
     */
    @Test
    void readsToolResultFragmentsThroughHarnessTool() throws Exception {
        String largeOutput = "前缀" + "y".repeat(600) + "尾部";
        try (ContextExecutionFixture fixture = fixture(Map.of(
                "mr-run-1-t1", List.of(toolBatchReply()),
                "mr-run-1-t2", List.of(textReply("已完成。")),
                "mr-run-2-t1", List.of(readResultReply()),
                "mr-run-2-t2", List.of(textReply("已读取。"))), textReply("默认回复"), 200)) {
            fixture.sandbox().plan("call-run-1-t1-b1",
                    ExecutionPlan.success(new WorkerResult(WorkerStatus.SUCCESS, largeOutput)));
            StartedRun first = fixture.startRun("生成大结果。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());

            StartedRun second = fixture.startRun("读取大结果。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));
            // 第一次读取越过片段末尾，返回初始片段之外的正文
            ToolResult fragment = fixture.history().readToolResult("call-run-2-t1-b0").orElseThrow();
            assertEquals(ToolResult.Status.SUCCESS, fragment.status());
            assertTrue(fragment.output().contains(largeOutput.substring(500, 560)));
            assertTrue(fragment.output().contains("共 " + largeOutput.length() + " 字符"));
            // 第二次读取使用不属于当前 History 的调用 ID
            ToolResult unknown = fixture.history().readToolResult("call-run-2-t1-b1").orElseThrow();
            assertEquals(ToolResult.Status.FAILURE, unknown.status());
            assertTrue(unknown.output().contains("不属于当前 History"));
            // 读取结果随下一次模型请求进入上下文
            String rendered = latestInput(fixture, second.run().id()).messages().stream()
                    .map(StandardContextAssemblerTest::textOf).reduce("", String::concat);
            assertTrue(rendered.contains(largeOutput.substring(500, 560)));
            // 越界偏移返回失败结果，不中断批次
            ToolResult outOfRange = fixture.harnessTools().execute("call-out-of-range",
                    new ToolCallBlock("provider-over", "read_tool_result", args("""
                            {"toolCallId":"call-run-1-t1-b1","offset":100000,"length":10}
                            """)), second.execution(), EXCERPT_CHARS);
            assertEquals(ToolResult.Status.FAILURE, outOfRange.status());
            assertTrue(outOfRange.output().contains("offset 超出结果长度"));
        }
    }

    /**
     * 回读页按片段额度裁剪，范围说明的终点即模型下一次输入实际收到的末字符，续读从该位置衔接。
     */
    @Test
    void readToolResultPageFitsExcerptAndReportsVisibleRange() throws Exception {
        String largeOutput = "前缀" + "0123456789".repeat(120) + "尾部";
        int excerpt = 250;
        ScriptedModelAdapter firstScript = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolBatchReply()),
                "mr-run-1-t2", List.of(textReply("已完成。"))), textReply("默认回复"));
        try (ContextExecutionFixture fixture = fixture(Map.of(
                "mr-run-1-t1", List.of(toolBatchReply()),
                "mr-run-1-t2", List.of(textReply("已完成。"))), textReply("默认回复"), excerpt)) {
            fixture.sandbox().plan("call-run-1-t1-b1",
                    ExecutionPlan.success(new WorkerResult(WorkerStatus.SUCCESS, largeOutput)));
            StartedRun first = fixture.startRun("生成大结果。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());

            // 先计算第一页的实际终点，再据此构造第二次续读
            ToolResult probe = fixture.harnessTools().execute("probe",
                    readBlock("call-run-1-t1-b1", 200, 4000), first.execution(), excerpt);
            assertEquals(ToolResult.Status.SUCCESS, probe.status());
            int end = pageEnd(probe.output());
            assertTrue(end > 200);
            assertTrue(probe.output().length() <= excerpt);
            assertEquals(largeOutput.substring(200, end), pageContent(probe.output()));

            fixture.reopen(new ScriptedModelAdapter(Map.of(
                    "mr-run-2-t1", List.of(new Success(new Message(Message.Role.ASSISTANT, List.of(
                            readBlock("call-run-1-t1-b1", 200, 4000),
                            readBlock("call-run-1-t1-b1", end, 4000)), Optional.empty()),
                            TokenUsage.UNKNOWN, Optional.empty())),
                    "mr-run-2-t2", List.of(textReply("已读取。"))), textReply("默认回复")));
            StartedRun second = fixture.startRun("续读大结果。", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));

            ToolResult firstPage = fixture.history().readToolResult("call-run-2-t1-b0").orElseThrow();
            ToolResult secondPage = fixture.history().readToolResult("call-run-2-t1-b1").orElseThrow();
            assertTrue(firstPage.output().length() <= excerpt);
            assertTrue(secondPage.output().length() <= excerpt);
            // 第二页从第一页声明的终点开始，中间没有跳过的字符
            assertEquals(end, pageStart(secondPage.output()));
            assertEquals(largeOutput.substring(200, end), pageContent(firstPage.output()));
            assertEquals(largeOutput.charAt(end), pageContent(secondPage.output()).charAt(0));
            // 下一次模型输入完整呈现两条回执，未因片段额度再次截断
            List<ToolResultContent> results = latestInput(fixture, second.run().id()).messages().stream()
                    .flatMap(message -> message.content().stream())
                    .filter(ToolResultContent.class::isInstance).map(ToolResultContent.class::cast)
                    .filter(block -> block.content().contains("工具结果 call-run-1-t1-b1（")).toList();
            assertEquals(2, results.size());
            assertTrue(results.get(0).content().contains(firstPage.output()));
            assertTrue(results.get(1).content().contains(secondPage.output()));
            assertTrue(results.stream().noneMatch(block -> block.content().contains("片段已截断")));
            assertTrue(results.get(0).content().contains(largeOutput.substring(end - 10, end)));
            assertTrue(results.get(1).content().contains(largeOutput.substring(end, end + 10)));
        }
    }

    /**
     * 构造按偏移与长度读取结果的调用块。
     *
     * @param resultId 目标工具结果 ID
     * @param offset 读取起点
     * @param length 读取长度
     * @return 回读调用块
     */
    private static ToolCallBlock readBlock(String resultId, int offset, int length) {
        return new ToolCallBlock("provider-read-" + offset, "read_tool_result",
                args("{\"toolCallId\":\"" + resultId + "\",\"offset\":" + offset + ",\"length\":" + length + "}"));
    }

    /**
     * 解析回执声明的读取终点。
     *
     * @param receipt 回执正文
     * @return 声明的结束位置，不含
     */
    private static int pageEnd(String receipt) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("第 (\\d+) 至 (\\d+) 字符").matcher(receipt);
        assertTrue(matcher.find(), receipt);
        return Integer.parseInt(matcher.group(2));
    }

    /**
     * 解析回执声明的读取起点。
     *
     * @param receipt 回执正文
     * @return 声明的起始位置
     */
    private static int pageStart(String receipt) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("第 (\\d+) 至 (\\d+) 字符").matcher(receipt);
        assertTrue(matcher.find(), receipt);
        return Integer.parseInt(matcher.group(1));
    }

    /**
     * 读取回执中的正文片段。
     *
     * @param receipt 回执正文
     * @return 页头之后的正文
     */
    private static String pageContent(String receipt) {
        int index = receipt.indexOf("字符:\n");
        assertTrue(index > 0, receipt);
        return receipt.substring(index + 4);
    }

    /**
     * 调用组装器组装一次请求。
     *
     * @param fixture 测试设施
     * @param execution 本次使用的执行描述
     * @param pending 本次待纳入的会话消息
     * @param limits 本次使用的限制
     * @return 组装结果
     */
    private static Assembly assemble(ContextExecutionFixture fixture, Execution execution,
            List<SessionMessage> pending, Limits limits) {
        return fixture.assembler().assemble(new Request(execution, fixture.settings().modelOptions().base(),
                fixture.settings().executorSystemInstructions(),
                fixture.settings().toolCatalog(AgentRole.EXECUTOR).definitions(), pending,
                Optional.empty(), limits, Optional.empty()));
    }

    /**
     * 上一份输入原样保留在开头时使用实测输入量加新增内容估算，配置变化或摘要替换前缀时重新估算整份输入。
     */
    @Test
    void estimatesFromMeasuredUsageWhenPrefixIsPreserved() {
        try (ContextExecutionFixture fixture = fixture(Map.of(), textReply("默认回复"))) {
            StartedRun run = fixture.startRun("读取文件。", 8);
            String runId = run.run().id();
            String messageId = fixture.store().readPendingExecutorMessages(runId).getFirst().id();
            SessionMessage message = fixture.store().readPendingExecutorMessages(runId).getFirst();
            String requestId = "mr-" + runId + "-t1";
            ModelInput seededInput = new ModelInput(fixture.settings().modelOptions().base(),
                    fixture.settings().executorSystemInstructions(),
                    List.of(new Message(Message.Role.USER, List.of(new TextBlock(message.body())),
                            Optional.of(SessionMessage.Source.USER))),
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR).definitions());
            fixture.store().saveExecutorTurn(
                    new ModelRequest(requestId, runId, Optional.empty(), 1, seededInput), List.of(messageId),
                    Optional.empty());
            String replyId = "reply-" + runId + "-t1";
            Message reply = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-call",
                    "read_file", args("{\"path\":\"notes.txt\"}"))), Optional.empty());
            ModelAttemptFixture.saveReply(fixture.database(), new StoredModelReply(replyId, requestId, reply,
                    List.of(new ToolCall("call-" + runId + "-t1-b0", replyId, 0))), Optional.of(1000));
            fixture.store().saveToolResult(new ToolResult("call-" + runId + "-t1-b0", ToolResult.Status.SUCCESS,
                    "读取完成。", ToolResult.Source.WORKER, Optional.empty()));

            Limits wide = new Limits(100000, 90000, EXCERPT_CHARS);
            Assembly assembly = assemble(fixture, run.execution(), List.of(), wide);
            List<Message> previous = fixture.history().readMeasuredInput(requestId).orElseThrow().input().messages();
            assertEquals(Optional.of(1000), fixture.history().readMeasuredInput(requestId).orElseThrow()
                    .inputTokens());
            int added = ModelInputTokenEstimator.estimateMessages(
                    assembly.input().messages().subList(previous.size(), assembly.input().messages().size()));
            assertEquals(1000 + added, assembly.estimatedInputTokens());

            // 系统指令变化时对整份新输入重新估算
            Assembly changed = fixture.assembler().assemble(new Request(run.execution(),
                    fixture.settings().modelOptions().base(), "另一套指令",
                    fixture.settings().toolCatalog(AgentRole.EXECUTOR).definitions(), List.of(),
                    Optional.empty(), wide, Optional.empty()));
            assertEquals(ModelInputTokenEstimator.estimateInput(changed.input()), changed.estimatedInputTokens());
            // 摘要替换历史前缀后同样重新估算整份输入
            assertTrue(fixture.summaries().publish(new ContextSummary(fixture.session().id(), Optional.empty(),
                    requestId, "S"), Optional.empty()));
            Assembly compacted = assemble(fixture, run.execution(), List.of(), wide);
            assertEquals(ModelInputTokenEstimator.estimateInput(compacted.input()), compacted.estimatedInputTokens());
        }
    }

    /**
     * 用固定窗口与摘要存储替身创建测试设施。
     *
     * @param script 按请求 ID 排列的固定模型结果
     * @param fallback 未登记请求使用的默认结果
     * @return 已装配的测试设施
     */
    private ContextExecutionFixture fixture(Map<String, List<AttemptResult>> script, AttemptResult fallback) {
        return fixture(script, fallback, EXCERPT_CHARS);
    }

    /**
     * 用指定的工具结果片段上限创建测试设施。
     *
     * @param script 按请求 ID 排列的固定模型结果
     * @param fallback 未登记请求使用的默认结果
     * @param excerptChars 单条工具结果的片段字符上限
     * @return 已装配的测试设施
     */
    private ContextExecutionFixture fixture(Map<String, List<AttemptResult>> script, AttemptResult fallback,
            int excerptChars) {
        return new ContextExecutionFixture(folder, new Limits(100000, 90000, excerptChars), 2,
                database -> new InMemoryContextSummaryStore(), new ScriptedModelAdapter(script, fallback));
    }

    /**
     * 直接保存一个工具批次回复，不经过执行循环，用于构造中断断点。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     * @param reply 待保存的完整回复
     */
    private static void seedReplyWithoutExecuting(ContextExecutionFixture fixture, String runId,
            StoredModelReply reply) {
        seedRequestWithoutReply(fixture, runId);
        ModelAttemptFixture.saveReply(fixture.database(), reply, Optional.empty());
    }

    /**
     * 直接保存一个尚未取得回复的模型请求，不经过执行循环。
     *
     * @param fixture 测试设施
     * @param runId 目标 run ID
     */
    private static void seedRequestWithoutReply(ContextExecutionFixture fixture, String runId) {
        List<SessionMessage> pending = fixture.store().readPendingExecutorMessages(runId);
        String inputBody = pending.isEmpty() ? "" : pending.getFirst().body();
        ModelInput input = new ModelInput(fixture.settings().modelOptions().base(), "固定输入",
                List.of(new Message(Message.Role.USER, List.of(new TextBlock(inputBody)),
                        Optional.of(SessionMessage.Source.USER))),
                List.of());
        fixture.store().saveExecutorTurn(
                new ModelRequest("mr-" + runId + "-t1", runId, Optional.empty(), 1, input),
                pending.stream().map(SessionMessage::id).toList(), Optional.empty());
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
     * 读取一条消息中全部正文块的拼接文本。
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
     * 构造含写入与读取两个调用的模型脚本回复。
     *
     * @return 含工具调用块的完整回复
     */
    private static Success toolBatchReply() {
        return new Success(toolBatchMessage(), TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造可单独保存的两调用工具批次回复，持久调用 ID 与执行循环的分配规则一致。
     *
     * @param runId 回复归属的 run ID
     * @return 可直接保存到存储的完整回复
     */
    private static StoredModelReply storedToolBatch(String runId) {
        String replyId = "reply-" + runId + "-t1";
        return new StoredModelReply(replyId, "mr-" + runId + "-t1", toolBatchMessage(),
                List.of(new ToolCall("call-" + runId + "-t1-b1", replyId, 1),
                        new ToolCall("call-" + runId + "-t1-b3", replyId, 3)));
    }

    /**
     * 构造共享执行案例中的两调用助手消息。
     *
     * @return 含正文与两个工具调用块的消息
     */
    private static Message toolBatchMessage() {
        return new Message(Message.Role.ASSISTANT, List.of(
                new TextBlock("写入并读取。"),
                new ToolCallBlock("provider-write", "write_file",
                        args("{\"path\":\"notes.txt\",\"content\":\"hello\"}")),
                new TextBlock("写入后读取。"),
                new ToolCallBlock("provider-read", "read_file", args("{\"path\":\"notes.txt\"}"))),
                Optional.empty());
    }

    /**
     * 构造读取大结果片段与未知调用 ID 的两条 Harness 工具调用。
     *
     * @return 含两条读取调用的模型脚本回复
     */
    private static Success readResultReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(
                new ToolCallBlock("provider-read-1", "read_tool_result", args("""
                        {"toolCallId":"call-run-1-t1-b1","offset":500,"length":60}
                        """)),
                new ToolCallBlock("provider-read-2", "read_tool_result", args("""
                        {"toolCallId":"call-missing","offset":0,"length":10}
                        """))), Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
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
}
