package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.context.ContextAssembler.Limits;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite 核对 memory_note 与 read_task_memory 的工具契约。
 */
class TaskToolsTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * memory_note 保存候选并补入回复证据，按主题精读返回已发布正文与证据。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void savesNoteAndReadsPublishedTask() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            ToolResult saved = fixture.tools().execute(fixture.noteCallId(), noteCall(JsonNodeFactory.instance
                    .objectNode().put("topic", "阻塞").put("text", "等待依赖").put("scope", "workspace")),
                    fixture.execution(), 4000, OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, saved.status());
            assertEquals(1, fixture.store().readPendingMaintenance(fixture.session().taskId()).notes().size());
            TaskStore.MemoryNote note = fixture.store().readPendingMaintenance(fixture.session().taskId())
                    .notes().getFirst();
            fixture.store()
                    .publish(new Publication(fixture.session().taskId(), 1,
                            List.of(new TaskStore.MemoryItem(note.candidate().topic(), note.candidate().scope(),
                                    "核对当前阻塞时读", note.candidate().text(), note.candidate().evidenceSequences())),
                            List.of(MemoryEdit.add("阻塞", note.candidate().scope(), "核对当前阻塞时读", "等待依赖",
                                    note.candidate().evidenceSequences(), List.of("note:" + note.toolCallId()))),
                            List.of(), List.of(note.toolCallId()), List.of(), "采用笔记"))
                    .orElseThrow();
            ToolResult read = fixture.tools().execute("call-read", readCall(2, fixture.workspace().toString(), "阻塞"),
                    fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, read.status());
            assertTrue(read.output().contains("版本 2"));
            assertTrue(read.output().contains("证据: #"));
            assertTrue(read.output().contains("阻塞"));
            assertTrue(read.output().contains("等待依赖"));
        }
    }

    /**
     * 同一 memory_note 调用重复执行保持幂等，非法 scope 返回失败结果。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void duplicateNoteIsIdempotentAndInvalidScopeFails() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            ToolCallBlock note = noteCall(JsonNodeFactory.instance.objectNode().put("topic", "进展")
                    .put("text", "第一步完成"));
            ToolResult first = fixture.tools().execute(fixture.noteCallId(), note, fixture.execution(), 4000,
                    OptionalLong.empty());
            ToolResult second = fixture.tools().execute(fixture.noteCallId(), note, fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, first.status());
            assertEquals(ToolResult.Status.SUCCESS, second.status());
            assertEquals(1, fixture.store().readPendingMaintenance(fixture.session().taskId()).notes().size());
            ToolResult invalid = fixture.tools().execute("call-other",
                    noteCall(JsonNodeFactory.instance.objectNode().put("topic", "进展").put("text", "第二步")
                            .put("scope", "other")),
                    fixture.execution(), 4000, OptionalLong.empty());
            assertEquals(ToolResult.Status.FAILURE, invalid.status());
        }
    }

    /**
     * 删除整版读取后，无参、仅版本、旧游标和非具体作用域均返回失败。
     *
     * @throws Exception 创建测试会话失败
     */
    @Test
    void rejectsWholeVersionReads() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            var nodes = JsonNodeFactory.instance;
            for (ObjectNode args : List.of(nodes.objectNode(), nodes.objectNode().put("version", 1),
                    nodes.objectNode().put("cursor", "old"), nodes.objectNode().put("version", 1)
                            .put("topic", "主题").put("scope", "all"))) {
                ToolResult read = fixture.tools().execute("read", new ToolCallBlock("read",
                        TaskToolNames.READ_TASK_MEMORY, args), fixture.execution(), 4000, OptionalLong.of(1));
                assertEquals(ToolResult.Status.FAILURE, read.status());
            }
        }
    }

    /**
     * Verifier 执行不能读写 Task；未发布 Task 的读取返回失败。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void verifierCannotUseTaskTools() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Execution verifier = new Execution(fixture.session().id(), fixture.runId(),
                    Optional.of("verification-1"), fixture.workspace(), 8, fixture.workspace(),
                    roleWithoutTools());
            ToolResult result = fixture.tools().execute("call-read", readCall(1, "shared", "主题"), verifier, 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.FAILURE, result.status());
            assertTrue(result.output().contains("Verifier"));
        }
    }

    /**
     * 目录版本决定默认搜索范围；命中的精读参数与分页游标在后来发布新版后仍指向原文。
     *
     * @throws Exception 创建数据库、解析定位或写入版本失败
     */
    @Test
    void searchesTheVisibleVersionAndReadsThePinnedRollbackEntry() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            String oldTopic = "rollback-multi-version-atomicity";
            TaskStore.Scope here = TaskStore.Scope.of(fixture.workspace());
            TaskStore.Scope elsewhere = TaskStore.Scope.of(folder.resolve("elsewhere"));
            var rollback = new TaskStore.MemoryItem(oldTopic, here, "核对批量回滚时读",
                    "v4 外键恢复，_migrations 仍含 1–4。" + "😀".repeat(450), List.of(2223L));
            var remote = new TaskStore.MemoryItem("另一工作区", elsewhere, "诊断时读", "该工作区回滚步骤", List.of(1L));
            List<TaskStore.MemoryItem> items = List.of(rollback, remote);
            List<MemoryEdit> adds = items.stream().map(item -> MemoryEdit.add(item.topic(), item.scope(),
                    item.readWhen(), item.text(), item.evidenceSequences(), List.of())).toList();
            String taskId = fixture.session().taskId();
            fixture.store().publish(new Publication(taskId, 1, items, adds, List.of(), List.of(), List.of(), "新增回滚记忆"))
                    .orElseThrow();

            ObjectNode query = JsonNodeFactory.instance.objectNode().put("query", "回滚");
            ToolResult first = search(fixture, query, OptionalLong.of(2));
            assertEquals(ToolResult.Status.SUCCESS, first.status());
            assertTrue(first.output().contains("- [" + oldTopic + "] 核对批量回滚时读"), first.output());
            assertFalse(first.output().contains("另一工作区"));
            assertFalse(first.output().contains("_migrations"));
            assertTrue(search(fixture, query.deepCopy().put("scope", "all"), OptionalLong.of(2)).output()
                    .contains("另一工作区"));
            assertEquals(ToolResult.Status.FAILURE, search(fixture, query, OptionalLong.empty()).status());

            ObjectNode locator = JsonNodeFactory.instance.objectNode().put("version", 2)
                    .put("scope", fixture.workspace().toString()).put("topic", oldTopic);
            ToolResult page = fixture.tools().execute("read-old",
                    new ToolCallBlock("read-old", TaskToolNames.READ_TASK_MEMORY, locator),
                    fixture.execution(), 520, OptionalLong.of(2));
            assertEquals(ToolResult.Status.SUCCESS, page.status(), page.output());
            ObjectNode missingTopic = locator.deepCopy().put("topic", "😀".repeat(500));
            ToolResult diagnostic = fixture.tools().execute("missing-topic",
                    new ToolCallBlock("missing-topic", TaskToolNames.READ_TASK_MEMORY, missingTopic),
                    fixture.execution(), 100, OptionalLong.of(2));
            assertEquals(ToolResult.Status.FAILURE, diagnostic.status());
            assertTrue(diagnostic.output().length() <= 100);
            assertTrue(diagnostic.output().contains("topic"));
            assertTrue(page.output().contains("_migrations"));
            var position = java.util.regex.Pattern.compile("charOffset=(\\d+)");
            var match = position.matcher(page.output());
            assertTrue(match.find(), page.output());
            fixture.store().publish(new Publication(taskId, 2, List.of(remote),
                    List.of(MemoryEdit.remove(oldTopic, here, "主题合并", List.of(2223L), List.of())),
                    List.of(), List.of(), List.of(), "条目移除")).orElseThrow();
            assertEquals(first.output(), search(fixture, query, OptionalLong.of(2)).output());
            assertEquals(page.output(), fixture.tools().execute("read-old-again",
                    new ToolCallBlock("read-old-again", TaskToolNames.READ_TASK_MEMORY, locator),
                    fixture.execution(), 520, OptionalLong.of(3)).output());
            StringBuilder body = new StringBuilder(page.output());
            do {
                ObjectNode next = locator.deepCopy().put("charOffset", Integer.parseInt(match.group(1)));
                page = fixture.tools().execute("read-next",
                        new ToolCallBlock("read-next", TaskToolNames.READ_TASK_MEMORY, next),
                        fixture.execution(), 520, OptionalLong.of(3));
                assertEquals(ToolResult.Status.SUCCESS, page.status(), page.output());
                assertTrue(page.output().contains("版本 2"));
                assertTrue(page.output().length() <= 520);
                body.append(page.output());
                match = position.matcher(page.output());
            } while (match.find());
            assertTrue(body.toString().contains("2223"));
            assertFalse(search(fixture, query, OptionalLong.of(3)).output().contains(oldTopic));
            assertTrue(search(fixture, query, OptionalLong.of(2)).output().contains(oldTopic));
            assertEquals(ToolResult.Status.FAILURE, fixture.tools().execute("missing",
                    new ToolCallBlock("missing", TaskToolNames.READ_TASK_MEMORY, locator.deepCopy().put("version", 3)),
                    fixture.execution(), 520, OptionalLong.of(3)).status());
        }
    }

    /**
     * 在 Curator 已经落盘的草稿上查目录、精读并恢复删除项，同时通过 Executor 分发验证正式版本隔离。
     *
     * @throws Exception 创建会话、调用固定模型或读取数据库失败
     */
    @Test
    void executorAndCuratorReadDifferentViewsOfTheSameVersion() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            String topic = "回滚范围";
            var published = new TaskStore.MemoryItem(topic, TaskStore.Scope.shared(), "原提示", "原正文", List.of(1L));
            var added = MemoryEdit.add(topic, published.scope(), published.readWhen(), published.text(), List.of(1L),
                    List.of());
            var base = fixture.store().publish(new Publication(fixture.session().taskId(), 1, List.of(published),
                    List.of(added), List.of(), List.of(), List.of(), "建立基线")).orElseThrow();
            var context = new MemoryCurator.CurationContext(base, List.of(), List.of());
            var original = new AtomicReference<Message>();
            var args = JsonNodeFactory.instance.objectNode().put("scope", "shared").put("kind", "add")
                    .put("topic", topic).put("readWhen", "新提示").put("text", "私有正文");
            args.putArray("evidenceSequences").add(1);
            var remove = JsonNodeFactory.instance.objectNode().put("scope", "shared").put("kind", "remove")
                    .put("topic", topic).put("reason", "更正范围");
            remove.putArray("evidenceSequences").add(1);
            var query = JsonNodeFactory.instance.objectNode().put("query", ".").put("scope", "all");
            ModelAdapter model = (request, attempt, updates) -> {
                Message directory = request.input().messages().getFirst();
                if (request.turnNumber() == 1) {
                    original.set(directory);
                    String text = ((TextBlock) directory.content().getFirst()).text();
                    assertTrue(text.contains("- [回滚范围] 原提示"));
                    assertFalse(text.contains("原正文"));
                    var calls = List.of(
                            new ToolCallBlock("temporary", "edit_task_memory", args.deepCopy().put("topic", "临时")),
                            new ToolCallBlock("cancel", "edit_task_memory", remove.deepCopy().put("topic", "临时")),
                            new ToolCallBlock("remove", "edit_task_memory", remove),
                            new ToolCallBlock("restore", "edit_task_memory", args),
                            new ToolCallBlock("directory", "search_task_memory", query),
                            readCall(2, "shared", topic));
                    return new ModelAdapter.Success(new Message(Message.Role.ASSISTANT, List.copyOf(calls),
                            Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
                }
                assertEquals(original.get(), directory);
                var receipts = request.input().messages().stream().flatMap(m -> m.content().stream())
                        .filter(ToolResultContent.class::isInstance).map(ToolResultContent.class::cast).toList();
                assertEquals(6, receipts.size());
                assertTrue(receipts.get(3).content().contains("draftRevision=4"));
                assertTrue(receipts.get(4).content().contains("- [回滚范围] 新提示"));
                assertFalse(receipts.get(4).content().contains("临时"));
                assertTrue(receipts.get(5).content().contains("私有正文"));
                for (var params : List.of(JsonNodeFactory.instance.objectNode().put("query", "私有正文"),
                        query.deepCopy().put("query", "私有正文").put("version", 2))) {
                    assertTrue(search(fixture, params, OptionalLong.of(2)).output().contains("无匹配"));
                }
                var read = fixture.tools().execute("published", readCall(2, "shared", topic),
                        fixture.execution(), 4000, OptionalLong.of(2));
                assertTrue(read.output().contains("原正文"));
                assertFalse(read.output().contains("私有正文"));
                var submit = JsonNodeFactory.instance.objectNode().put("baselineVersion", 2).put("draftRevision", 4);
                submit.putArray("reviewedMaterials");
                var call = new ToolCallBlock("submit", "submit_task_memory", submit);
                return new ModelAdapter.Success(new Message(Message.Role.ASSISTANT, List.of(call), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            };
            var settings = new TaskMaintenanceSettings.CurationSettings(5, 1, 100_000, 0, 0, 0, "整理", options());
            var curator = new StandardMemoryCurator(new ModelCalls(model, fixture.database.modelAttemptStore()),
                    settings, fixture.database.curatorRunStore());
            var edits = curator.curate(context).orElseThrow().edits();
            assertEquals(1, edits.size());
            assertEquals(MemoryEdit.Kind.UPDATE, edits.getFirst().kind());
        }
    }

    /**
     * 通过 Executor 工具入口查找当前 Task 的记忆。
     *
     * @param fixture 当前测试会话
     * @param args 搜索条件
     * @param visible 输入中的目录版本
     * @return 包含成功或失败状态的工具回执
     */
    private static ToolResult search(Fixture fixture, ObjectNode args, OptionalLong visible) {
        return fixture.tools().execute("search", new ToolCallBlock("search", TaskToolNames.SEARCH_TASK_MEMORY, args),
                fixture.execution(), 4_000, visible);
    }

    /**
     * 构造 memory_note 调用块。
     *
     * @param arguments 参数
     * @return 调用块
     */
    private static ToolCallBlock noteCall(ObjectNode arguments) {
        return new ToolCallBlock("provider-note", TaskToolNames.MEMORY_NOTE, arguments);
    }

    /**
     * 构造定向精读调用。
     *
     * @param version 目标版本
     * @param scope 目标作用域
     * @param topic 完整主题名
     * @return 模型调用块
     */
    private static ToolCallBlock readCall(long version, String scope, String topic) {
        return new ToolCallBlock("provider-read", TaskToolNames.READ_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode().put("version", version).put("scope", scope).put("topic", topic));
    }

    /** 测试数据库与工具。 */
    private static final class Fixture implements AutoCloseable {

        /** 数据库文件。 */
        private final Path databaseFile;

        /** Workspace。 */
        private final Path workspace;

        /** 数据库。 */
        private final SqliteDatabase database;

        /** Task 存储。 */
        private final SqliteTaskStore store;

        /** 执行存储。 */
        private final SqliteExecutionStore executions;

        /** 会话。 */
        private final Session session;

        /** run ID。 */
        private final String runId;

        /** memory_note 调用 ID。 */
        private final String noteCallId;

        /** Task 工具。 */
        private final TaskTools tools;

        /**
         * 创建测试数据。
         *
         * @param folder 临时目录
         * @throws Exception 创建目录或写入数据失败
         */
        private Fixture(Path folder) throws Exception {
            this.workspace = folder.resolve("workspace");
            Files.createDirectories(workspace);
            this.databaseFile = folder.resolve("store.db");
            this.database = SqliteDatabase.open(databaseFile);
            this.store = database.taskStore();
            this.executions = database.executionStore();
            this.session = store.createSession(workspace,
                    new NewTask(new TaskDefinition("共享目标", List.of("共享约束"))));
            MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                    "记录进展。", 32);
            this.runId = first.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
            List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
            executions.saveExecutorTurn(new ModelRequest("mr-" + runId + "-t1", runId, Optional.empty(), 1,
                    new ModelInput(options(), "固定输入", List.of(), List.of())),
                    pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
            ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("topic", "进展").put("text", "第一步完成");
            this.noteCallId = "call-" + runId + "-t1-b0";
            Message reply = new Message(Message.Role.ASSISTANT,
                    List.of(new ToolCallBlock("provider-note", TaskToolNames.MEMORY_NOTE, arguments)),
                    Optional.empty());
            ModelAttemptFixture.saveReply(database,
                    new StoredModelReply("reply-" + runId + "-t1", "mr-" + runId + "-t1", reply,
                            List.of(new ToolCall(noteCallId, "reply-" + runId + "-t1", 0))),
                    Optional.empty());
            this.tools = new TaskTools(store, new StoreMaintainer(store, executions));
        }

        /**
         * 返回当前 Executor 执行描述。
         *
         * @return 执行描述
         */
        private Execution execution() {
            return new Execution(session.id(), runId, Optional.empty(), workspace, 8, workspace,
                    roleWithoutTools());
        }

        /**
         * 返回 Task 存储。
         *
         * @return Task 存储
         */
        private SqliteTaskStore store() {
            return store;
        }

        /**
         * 返回 Task 工具。
         *
         * @return Task 工具
         */
        private TaskTools tools() {
            return tools;
        }

        /**
         * 返回会话。
         *
         * @return 会话
         */
        private Session session() {
            return session;
        }

        /**
         * 返回 run ID。
         *
         * @return run ID
         */
        private String runId() {
            return runId;
        }

        /**
         * 返回 memory_note 调用 ID。
         *
         * @return 调用 ID
         */
        private String noteCallId() {
            return noteCallId;
        }

        /**
         * 返回 Workspace。
         *
         * @return Workspace
         */
        private Path workspace() {
            return workspace;
        }

        /**
         * 关闭数据库。
         */
        @Override
        public void close() {
            database.close();
        }
    }

    /** 直接读取 TaskStore 的维护器。 */
    private static final class StoreMaintainer implements TaskMaintainer {

        /** Task 存储。 */
        private final TaskStore store;

        /** 执行存储。 */
        private final ExecutionStore executions;

        /**
         * 创建维护器。
         *
         * @param store Task 存储
         * @param executions 执行存储
         */
        private StoreMaintainer(TaskStore store, ExecutionStore executions) {
            this.store = store;
            this.executions = executions;
        }

        /**
         * 读取 Session 绑定 Task 的最新版本。
         *
         * @param sessionId Session ID
         * @param maxWait 最长等待时间
         * @return 测试使用的立即刷新结果
         */
        @Override
        public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
            var snapshot = readForSession(sessionId);
            return new ContextRefresh(snapshot.orElseThrow().taskId(), 0,
                    maxWait.isZero() ? WaitOutcome.SKIPPED : WaitOutcome.ROUND_FINISHED, snapshot);
        }

        /**
         * 读取 Session 绑定 Task 的最新版本。
         *
         * @param sessionId Session ID
         * @return 最新版本
         */
        @Override
        public Optional<TaskSnapshot> readForSession(String sessionId) {
            Session session = executions.findSession(sessionId).orElseThrow();
            return store.findLatest(session.taskId());
        }

        /**
         * 读取指定历史版本。
         *
         * @param sessionId Session ID
         * @param version 版本号
         * @return 历史版本
         */
        @Override
        public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
            Session session = executions.findSession(sessionId).orElseThrow();
            return store.findVersion(session.taskId(), version);
        }

        /**
         * 直接返回最新版本。
         *
         * @param taskId Task ID
         * @return 已完成结果
         */
        @Override
        public CompletionStage<TaskSnapshot> maintain(String taskId) {
            return CompletableFuture.completedFuture(store.findLatest(taskId).orElseThrow());
        }
    }

    /**
     * 为直接调用 Task 工具的夹具提供空目录的角色设置。
     *
     * @return 固定的指令、模型选项和输入限制
     */
    private static RoleSettings roleWithoutTools() {
        return new RoleSettings("处理测试请求。", new Limits(1000, 800, 400),
                new ExecutionModelOptions(options(), "test-database"), new ToolCatalog(List.of()));
    }

    /**
     * 返回测试模型配置。
     *
     * @return 模型配置
     */
    private static ModelInput.Options options() {
        return new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty());
    }
}
