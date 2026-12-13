package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelCalls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteHistoryReader;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite 和固定模型脚本核对提炼证据校验。
 */
class StandardTaskMemoryExtractorTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 引用其他 Session 的证据序号时提炼失败，引用本区间证据时成功。两次模型调用各自关联同一个 rollout 请求。
     *
     * @throws Exception 创建目录、调用模型或查询审计记录失败
     */
    @Test
    void rejectsEvidenceFromOtherSessionAndAcceptsPresentedEvidence() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            RolloutRequest request = fixture.requestA();
            RolloutContext context = fixture.contextA();
            StandardTaskMemoryExtractor extractor = new StandardTaskMemoryExtractor(
                    new ModelCalls(adapter(recordItem("状态", "shared", "失败", 2L)), fixture.database.modelAttemptStore()),
                    fixture.settings());
            assertTrue(extractor.summarize(request, context).isEmpty());
            StandardTaskMemoryExtractor valid = new StandardTaskMemoryExtractor(
                    new ModelCalls(adapter(recordItem("状态", "shared", "完成", 1L)), fixture.database.modelAttemptStore()),
                    fixture.settings());
            Optional<RolloutSummary> summary = valid.summarize(request, context);
            assertTrue(summary.isPresent());
            assertEquals(List.of(1L), summary.orElseThrow().items().getFirst().evidenceSequences());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("store.db").toUri() + "?mode=ro");
                    var query = db.prepareStatement("""
                            SELECT count(*), count(DISTINCT a.request_id) FROM model_attempts a
                            JOIN model_attempt_usage u USING(attempt_id)
                            WHERE a.purpose = 'ROLLOUT' AND a.rollout_request_id = ? AND a.attempt_no = 1
                                AND a.request_id LIKE 'aux-%' AND a.executor_run_id IS NULL AND u.status = 'OK'
                            """)) {
                query.setString(1, request.id());
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(2, rows.getInt(1));
                    assertEquals(2, rows.getInt(2));
                }
            }
        }
    }

    /**
     * 缺少证据或引用被过滤的内部工具回执时失败，空数组仍可发布覆盖。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void rejectsMissingEvidenceAndInternalToolReceipt() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            StandardTaskMemoryExtractor missing = new StandardTaskMemoryExtractor(
                    new ModelCalls(adapter(recordItem("状态", "shared", "完成")), fixture.database.modelAttemptStore()),
                    fixture.settings());
            assertTrue(missing.summarize(fixture.requestA(), fixture.contextA()).isEmpty());
            try (Fixture internal = new Fixture(folder.resolve("internal"))) {
                StandardTaskMemoryExtractor filtered = new StandardTaskMemoryExtractor(
                        new ModelCalls(adapter(recordItem("状态", "shared", "完成", 3L)),
                                internal.database.modelAttemptStore()),
                        internal.settings());
                assertTrue(filtered.summarize(internal.internalRequest(), internal.internalContext()).isEmpty());
                StandardTaskMemoryExtractor empty = new StandardTaskMemoryExtractor(
                        new ModelCalls(adapter(emptyItems()), internal.database.modelAttemptStore()),
                        internal.settings());
                Optional<RolloutSummary> summary = empty.summarize(internal.internalRequest(),
                        internal.internalContext());
                assertTrue(summary.isPresent());
                assertTrue(summary.orElseThrow().items().isEmpty());
            }
        }
    }

    /**
     * 模型收到事实条数上限。Schema 要求每条事实至少引用一个证据序号，外层空数组仍合法。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void recordSchemaRequiresEvidencePerItem() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            ModelInput input = TaskRolloutPrompts
                    .prepare(fixture.contextA(), fixture.settings(), fixture.settings().existingTopicBudgetTokens())
                    .input();
            assertTrue(input.systemInstructions().contains("最多记录 " + fixture.settings().maxSummaryItems() + " 条事实"));
            ObjectNode schema = input.tools().getFirst().inputSchema();
            JsonNode item = schema.path("properties").path("items").path("items");
            List<String> required = new ArrayList<>();
            item.path("required").forEach(node -> required.add(node.asText()));
            assertTrue(required.contains("evidenceSequences"));
            assertEquals(1, item.path("properties").path("evidenceSequences").path("minItems").asInt());
            assertFalse(schema.path("properties").path("items").has("minItems"));
        }
    }

    /**
     * 验证主题按作用域分组、预算边界和省略数，并确认固定开销取实际清单长度。
     *
     * @throws Exception 建库或读取会话材料失败
     */
    @Test
    void groupsTopicsAndCountsOnlyRenderedText() throws Exception {
        Path path = folder.resolve("workspace-name-that-exceeds-the-smallest-topic-budget");
        Scope workspace = Scope.of(path);
        List<MemoryItem> topics = List.of(
                new MemoryItem("a", workspace, "读提示", "条目机密正文", List.of(1L)),
                new MemoryItem("回滚", Scope.shared(), "查事务", "共享正文", List.of(2L)),
                new MemoryItem("b", workspace, "核对局部规则", "其他正文", List.of(3L)));
        String full = TaskRolloutPrompts.topics(topics, 16_000);
        assertEquals("已有主题（共3，已列3，省略0）\n" + path + ":\n- a\n- b\n共享:\n- 回滚\n", full);
        int exact = com.jadecode.harness.model.ModelInputTokenEstimator.estimateText(full);
        assertEquals(full, TaskRolloutPrompts.topics(topics, exact));
        String partial = TaskRolloutPrompts.topics(topics, TaskMaintenanceSettings.MIN_TOPIC_BUDGET_TOKENS);
        assertEquals("已有主题（共3，已列1，省略2）\n共享:\n- 回滚\n", partial);
        try (Fixture fixture = new Fixture(folder)) {
            var narrow = fixture.settings();
            var wide = new TaskMaintenanceSettings.ExtractionSettings(narrow.attemptLimit(), narrow.inputWindowTokens(),
                    narrow.toolResultExcerptChars(), 16_000, narrow.maxSummaryItems(), narrow.instructions(),
                    narrow.modelOptions());
            assertEquals(TaskRolloutPrompts.fixedTokens(fixture.contextA(), narrow),
                    TaskRolloutPrompts.fixedTokens(fixture.contextA(), wide));
        }
    }

    /**
     * 用同批混合工具调用核对写入参数、乱序回执的证据号、失败、截断和缺失结果。
     */
    @Test
    void pairsWriteOperationsWithTheirActualReceipts() {
        var nodes = JsonNodeFactory.instance;
        var write = new ToolCallBlock("w", "write_file",
                nodes.objectNode().put("path", "A").put("content", "new-file"));
        ObjectNode editArgs = nodes.objectNode().put("path", "B");
        editArgs.putArray("edits").addObject().put("oldText", "before").put("newText", "after");
        var edit = new ToolCallBlock("e", "edit_file", editArgs);
        var pending = new ToolCallBlock("p", "write_file",
                nodes.objectNode().put("path", "C").put("content", "pending"));
        var search = new ToolCallBlock("s", "search_task_memory",
                nodes.objectNode().put("query", "hidden-search-term"));
        var reply = new StoredModelReply("r", "mr", new Message(Message.Role.ASSISTANT,
                List.of(write, edit, pending, search), Optional.empty()),
                List.of(new ToolCall("w-call", "r", 0), new ToolCall("e-call", "r", 1),
                        new ToolCall("p-call", "r", 2), new ToolCall("s-call", "r", 3)));
        var succeeded = new ToolResult("w-call", ToolResult.Status.SUCCESS, "written", ToolResult.Source.WORKER,
                Optional.empty());
        var failed = new ToolResult("e-call", ToolResult.Status.FAILURE, "edit failed", ToolResult.Source.WORKER,
                Optional.empty());
        var searched = new ToolResult("s-call", ToolResult.Status.SUCCESS, "hidden-result", ToolResult.Source.HARNESS,
                Optional.empty());
        var turn = new ModelTurn("run", Optional.empty(), "mr", 1, Optional.of(new Evidence<>(1L, reply)),
                List.of(new Evidence<>(4L, searched), new Evidence<>(3L, failed), new Evidence<>(2L, succeeded)));
        Set<Long> presented = new HashSet<>();
        String text = TaskRolloutPrompts.turnBlock(turn, List.of(), Map.of(), 7, presented);
        assertTrue(text.contains(write.arguments() + "（回执 #2）"));
        assertTrue(text.contains(edit.arguments() + "（回执 #3）"));
        assertTrue(text.contains(pending.arguments() + "（尚未提交结果）"));
        assertTrue(text.contains("[#2] 结果 write_file 状态 SUCCESS"));
        assertTrue(text.contains("[#3] 结果 edit_file 状态 FAILURE"));
        assertTrue(text.contains("提炼片段已截断"));
        assertFalse(text.contains("hidden"));
        assertEquals(Set.of(1L, 2L, 3L), presented);
    }

    /**
     * 构造带一条事实的 record_task_memory 调用。
     *
     * @param topic 主题
     * @param scope 适用范围
     * @param text 正文
     * @param evidence 证据序号
     * @return 工具调用块
     */
    private static ToolCallBlock recordItem(String topic, String scope, String text, Long... evidence) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode items = root.putArray("items");
        ObjectNode item = items.addObject();
        item.put("topic", topic);
        item.put("scope", scope);
        item.put("text", text);
        ArrayNode sequences = item.putArray("evidenceSequences");
        for (Long sequence : evidence) {
            sequences.add(sequence);
        }
        return new ToolCallBlock("provider-record", TaskRolloutPrompts.RECORD_TOOL, root);
    }

    /**
     * 构造合法的空事实数组调用。
     *
     * @return 工具调用块
     */
    private static ToolCallBlock emptyItems() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putArray("items");
        return new ToolCallBlock("provider-record", TaskRolloutPrompts.RECORD_TOOL, root);
    }

    /**
     * 构造只返回指定工具调用的模型适配器。
     *
     * @param call 工具调用块
     * @return 模型适配器
     */
    private static ModelAdapter adapter(ToolCallBlock call) {
        return (request, attemptNumber, onUpdate) -> new Success(new Message(Message.Role.ASSISTANT,
                List.of(call), Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
    }

    /** 测试数据库与两个交错的 Session。 */
    private static final class Fixture implements AutoCloseable {

        /** 数据库。 */
        private final SqliteDatabase database;

        /** Task 存储。 */
        private final SqliteTaskStore tasks;

        /** 执行存储。 */
        private final SqliteExecutionStore executions;

        /** 历史读取器。 */
        private final SqliteHistoryReader history;

        /** Session A。 */
        private final Session sessionA;

        /** Session B。 */
        private final Session sessionB;

        /** A 的 run ID。 */
        private final String runA;

        /** C 的 Session，用于内部工具回执。 */
        private final Session sessionC;

        /** C 的 run ID。 */
        private final String runC;

        /**
         * 创建交错证据。
         *
         * @param folder 临时目录
         * @throws Exception 创建目录或写入数据失败
         */
        private Fixture(Path folder) throws Exception {
            Files.createDirectories(folder);
            this.database = SqliteDatabase.open(folder.resolve("store.db"));
            this.tasks = database.taskStore();
            this.executions = database.executionStore();
            this.history = database.historyReader();
            Path workspaceA = folder.resolve("workspace-a");
            Path workspaceB = folder.resolve("workspace-b");
            Files.createDirectories(workspaceA);
            Files.createDirectories(workspaceB);
            this.sessionA = tasks.createSession(workspaceA,
                    new NewTask(new TaskDefinition("测试目标", List.of("测试约束"))));
            MessageReceipt a = (MessageReceipt) executions.acceptUserMessage(sessionA.id(), "request-a", "A 请求。",
                    8);
            this.runA = a.runId();
            assertEquals(StartResult.STARTED, executions.tryStartRun(runA));
            this.sessionB = tasks.createSession(workspaceB,
                    new TaskStore.ExistingTask(sessionA.taskId()));
            executions.acceptUserMessage(sessionB.id(), "request-b", "B 请求。", 8);
            saveTextTurn(runA, "mr-" + runA + "-t1", "A 完成。");
            this.sessionC = tasks.createSession(folder.resolve("workspace-c"),
                    new NewTask(new TaskDefinition("内部工具", List.of())));
            MessageReceipt c = (MessageReceipt) executions.acceptUserMessage(sessionC.id(), "request-c", "C 请求。",
                    8);
            this.runC = c.runId();
            assertEquals(StartResult.STARTED, executions.tryStartRun(runC));
            saveInternalToolTurn(runC);
        }

        /**
         * 保存一个文本 turn。
         *
         * @param runId run ID
         * @param requestId 请求 ID
         * @param text 助手正文
         */
        private void saveTextTurn(String runId, String requestId, String text) {
            List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
            executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, input()),
                    pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-" + runId + "-t1", requestId,
                    new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                    List.of()), Optional.empty());
        }

        /**
         * 保存一个仅含 read_task_memory 调用和结果的 turn。
         *
         * @param runId run ID
         */
        private void saveInternalToolTurn(String runId) {
            List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
            String requestId = "mr-" + runId + "-t1";
            executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, input()),
                    pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
            String callId = "call-" + runId + "-t1-b0";
            ToolCallBlock call = new ToolCallBlock("provider-read", TaskToolNames.READ_TASK_MEMORY,
                    JsonNodeFactory.instance.objectNode());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-" + runId + "-t1", requestId,
                    new Message(Message.Role.ASSISTANT, List.of(call), Optional.empty()),
                    List.of(new ToolCall(callId, "reply-" + runId + "-t1", 0))), Optional.empty());
            executions.saveToolResult(new ToolResult(callId, ToolResult.Status.SUCCESS, "内部回执",
                    ToolResult.Source.HARNESS, Optional.empty()));
        }

        /**
         * 返回 A 的请求。
         *
         * @return rollout 请求
         */
        private RolloutRequest requestA() {
            return tasks.registerRolloutGroups(sessionA.id(), List.of(new HistoryRange(sessionA.id(), 0, 3)), 1, 200)
                    .getFirst();
        }

        /**
         * 返回 A 的提炼上下文。
         *
         * @return 提炼上下文
         */
        private RolloutContext contextA() {
            SessionHistory range = history.readHistoryRange(sessionA.id(), 0, 3).orElseThrow();
            return new RolloutContext(tasks.findLatest(sessionA.taskId()).orElseThrow(), sessionA.workspace(),
                    range, List.of());
        }

        /**
         * 返回内部工具回执的请求。
         *
         * @return rollout 请求
         */
        private RolloutRequest internalRequest() {
            return tasks.registerRolloutGroups(sessionC.id(), List.of(new HistoryRange(sessionC.id(), 0, 3)), 1, 200)
                    .getFirst();
        }

        /**
         * 返回内部工具回执的上下文。
         *
         * @return 提炼上下文
         */
        private RolloutContext internalContext() {
            SessionHistory range = history.readHistoryRange(sessionC.id(), 0, 3).orElseThrow();
            return new RolloutContext(tasks.findLatest(sessionC.taskId()).orElseThrow(), sessionC.workspace(),
                    range, List.of());
        }

        /**
         * 返回提炼配置。
         *
         * @return 配置
         */
        private TaskMaintenanceSettings.ExtractionSettings settings() {
            return new TaskMaintenanceSettings.ExtractionSettings(1, 100000, 4000, 200, 20,
                    "提炼 Task 记忆。",
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()));
        }

        /**
         * 返回固定输入。
         *
         * @return 模型输入
         */
        private static ModelInput input() {
            return new ModelInput(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "固定输入", List.of(), List.of());
        }

        /**
         * 关闭数据库。
         */
        @Override
        public void close() {
            database.close();
        }
    }

}
