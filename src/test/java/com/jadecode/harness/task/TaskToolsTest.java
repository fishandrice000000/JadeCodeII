package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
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
     * memory_note 保存候选并补入回复证据，read_task_memory 返回最新版本和覆盖范围。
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
            ToolResult read = fixture.tools().execute("call-read", readCall(), fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, read.status());
            assertTrue(read.output().contains("版本 2"));
            assertTrue(read.output().contains("共享目标"));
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
     * read_task_memory 默认读最新版，显式 version 读取历史版本并明确标记。
     *
     * @throws Exception 创建目录或写入数据失败
     */
    @Test
    void readsHistoricalVersionExplicitly() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            fixture.store().publish(new Publication(fixture.session().taskId(), 1,
                    List.of(new TaskStore.MemoryItem("进展", TaskStore.Scope.shared(), "接续工作时读", "第一步完成", List.of(1L))),
                    List.of(MemoryEdit.add("进展", TaskStore.Scope.shared(), "接续工作时读", "第一步完成", List.of(1L), List.of())),
                    List.of(), List.of(), List.of(), "初始记忆")).orElseThrow();
            fixture.store().updateDefinition(fixture.session().taskId(),
                    new TaskDefinition("新目标", List.of("新约束")));
            ToolResult latest = fixture.tools().execute("call-latest", readCall(), fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, latest.status());
            assertTrue(latest.output().contains("新目标"));
            assertTrue(latest.output().contains("版本 3"));
            ToolResult historical = fixture.tools().execute("call-history", readCall(2), fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, historical.status());
            assertTrue(historical.output().contains("历史版本"));
            assertTrue(historical.output().contains("共享目标"));
            assertTrue(historical.output().contains("第一步完成"));
            ToolResult missing = fixture.tools().execute("call-missing", readCall(9), fixture.execution(), 4000,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.FAILURE, missing.status());
        }
    }

    /**
     * 按游标读取旧版本，即使两页之间已有新版本。
     *
     * @throws Exception 文件或数据库操作失败
     */
    @Test
    void continuesReadingTheVersionInTheCursor() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            String task = fixture.session().taskId();
            fixture.store().updateDefinition(task, new TaskDefinition("旧目标" + "😀".repeat(320), List.of("旧约束")));
            ToolResult page = fixture.tools().execute("call-page-1", readCall(), fixture.execution(), 200,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, page.status());
            assertTrue(page.output().length() <= 200);
            var token = java.util.regex.Pattern.compile("\"cursor\":\"([^\"]+)\"").matcher(page.output());
            assertTrue(token.find(), page.output());
            fixture.store().updateDefinition(task, new TaskDefinition("新目标", List.of("新约束")));
            ToolCallBlock continuation = new ToolCallBlock("provider-next", TaskToolNames.READ_TASK_MEMORY,
                    JsonNodeFactory.instance.objectNode().put("cursor", token.group(1)));
            ToolResult next = fixture.tools().execute("call-page-2", continuation, fixture.execution(), 200,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.SUCCESS, next.status());
            assertTrue(next.output().contains("版本 2"));
            assertTrue(next.output().length() <= 200);
            assertTrue(next.output().contains("😀"));
            assertFalse(next.output().contains("新目标"));
            assertTrue(
                    fixture.tools().execute("call-latest", readCall(), fixture.execution(), 200, OptionalLong.empty())
                            .output().contains("新目标"));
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
                    new ToolCatalog(List.of()));
            ToolResult result = fixture.tools().execute("call-read", readCall(), verifier, 4000, OptionalLong.empty());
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
            assertTrue(first.output().contains("读取提示："), first.output());
            assertFalse(first.output().contains("另一工作区"));
            assertFalse(first.output().contains("_migrations"));
            assertTrue(search(fixture, query.deepCopy().put("scope", "all"), OptionalLong.of(2)).output()
                    .contains("另一工作区"));
            assertEquals(ToolResult.Status.FAILURE, search(fixture, query, OptionalLong.empty()).status());

            var parser = new com.fasterxml.jackson.databind.ObjectMapper();
            String command = first.output().lines().filter(line -> line.stripLeading().startsWith("read_task_memory("))
                    .findFirst().orElseThrow().strip();
            ObjectNode locator = (ObjectNode) parser
                    .readTree(command.substring(command.indexOf('(') + 1, command.length() - 1));
            assertEquals(2, locator.path("version").asInt());
            assertEquals(here.workspace().orElseThrow().toString(), locator.path("scope").asText());
            assertEquals(oldTopic, locator.path("topic").asText());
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
            var match = java.util.regex.Pattern.compile("\"cursor\":\"([^\"]+)\"").matcher(page.output());
            assertTrue(match.find(), page.output());
            ObjectNode next = JsonNodeFactory.instance.objectNode().put("cursor", match.group(1));
            fixture.store().publish(new Publication(taskId, 2, List.of(remote),
                    List.of(MemoryEdit.remove(oldTopic, here, "主题合并", List.of(2223L), List.of())),
                    List.of(), List.of(), List.of(), "条目移除")).orElseThrow();
            StringBuilder body = new StringBuilder(page.output());
            while (next.has("cursor")) {
                page = fixture.tools().execute("read-next",
                        new ToolCallBlock("read-next", TaskToolNames.READ_TASK_MEMORY, next),
                        fixture.execution(), 520, OptionalLong.of(3));
                assertEquals(ToolResult.Status.SUCCESS, page.status(), page.output());
                assertTrue(page.output().contains("版本 2"));
                assertTrue(page.output().length() <= 520);
                body.append(page.output());
                match = java.util.regex.Pattern.compile("\"cursor\":\"([^\"]+)\"").matcher(page.output());
                next = JsonNodeFactory.instance.objectNode();
                if (match.find()) {
                    next.put("cursor", match.group(1));
                }
            }
            assertTrue(body.toString().contains("2223"));
            assertFalse(search(fixture, query, OptionalLong.of(3)).output().contains(oldTopic));
            assertTrue(search(fixture, query, OptionalLong.of(2)).output().contains(oldTopic));
            assertEquals(ToolResult.Status.FAILURE, fixture.tools().execute("missing",
                    new ToolCallBlock("missing", TaskToolNames.READ_TASK_MEMORY, locator.deepCopy().put("version", 3)),
                    fixture.execution(), 520, OptionalLong.of(3)).status());
        }
    }

    /**
     * 通过 Executor 工具入口查找当前 Task 的记忆。
     *
     * @param fixture 当前测试会话
     * @param args 搜索或续页条件
     * @param visible 输入中的目录版本
     * @return 包含成功或失败状态的工具回执
     */
    private static ToolResult search(Fixture fixture, ObjectNode args, OptionalLong visible) {
        return fixture.tools().execute("search", new ToolCallBlock("search", TaskToolNames.TASK_MEMORY_SEARCH, args),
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
     * 构造 read_task_memory 调用块。
     *
     * @return 调用块
     */
    private static ToolCallBlock readCall() {
        return new ToolCallBlock("provider-read", TaskToolNames.READ_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode());
    }

    /**
     * 构造带历史版本参数的 read_task_memory 调用块。
     *
     * @param version 版本号
     * @return 调用块
     */
    private static ToolCallBlock readCall(long version) {
        return new ToolCallBlock("provider-read-history", TaskToolNames.READ_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode().put("version", version));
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
                    new ToolCatalog(List.of()));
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
     * 返回测试模型配置。
     *
     * @return 模型配置
     */
    private static ModelInput.Options options() {
        return new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty());
    }
}
