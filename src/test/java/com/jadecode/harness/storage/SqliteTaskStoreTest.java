package com.jadecode.harness.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.tool.ToolCall;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对 Task 创建、Session 固定绑定、rollout 摘要、不可变版本和原子发布。
 */
class SqliteTaskStoreTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 创建 Session 时必须选择已有 Task 或原子新建 Task，同一 Task 可以对应多个 Session。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void createsSessionsWithNewOrExistingTask() throws Exception {
        Path workspace = folder.resolve("workspace");
        Files.createDirectories(workspace);
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            TaskStore store = database.taskStore();
            Session first = store.createSession(workspace,
                    new NewTask(new TaskDefinition("共享目标", List.of("约束一"))));
            assertEquals("task-1", first.taskId());
            TaskSnapshot created = store.findLatest(first.taskId()).orElseThrow();
            assertEquals(1, created.version());
            assertEquals(1, created.contentVersion());
            assertEquals("共享目标", created.definition().goal());
            assertEquals(List.of("约束一"), created.definition().constraints());
            assertTrue(created.memory().isEmpty());
            assertTrue(created.coveredHistory().isEmpty());
            assertEquals(1, store.readChanges(first.taskId()).size());
            assertTrue(store.readChanges(first.taskId()).getFirst().definitionChanged());
            assertTrue(store.readChanges(first.taskId()).getFirst().contentChanged());
            assertEquals(created, store.findVersion(first.taskId(), 1).orElseThrow());
            Session second = store.createSession(folder.resolve("workspace-2"), new ExistingTask(first.taskId()));
            assertEquals(first.taskId(), second.taskId());
            assertEquals(List.of(first.id(), second.id()),
                    store.findSessionsByTask(first.taskId()).stream().map(Session::id).toList());
            assertThrows(NoSuchElementException.class,
                    () -> store.createSession(workspace, new ExistingTask("task-missing")));
        }
    }

    /**
     * 超长记忆发布失败后保留候选材料，读取提示单独更新时产生新内容版本，旧版提示仍可精读。
     *
     * @throws Exception 创建测试工作区或数据库失败
     */
    @Test
    void rejectedBudgetPreservesNoteAndCueUpdatePublishesANewContentVersion() throws Exception {
        Seed seed = seedNoteTurn();
        try (SqliteDatabase database = seed.database()) {
            TaskStore store = database.taskStore();
            Scope scope = Scope.of(seed.workspace());
            String task = seed.session().taskId();
            MemoryNote note = store.saveMemoryNote(seed.noteCallId(),
                    new MemoryFact("回滚", scope, "撤销全部变更", List.of()));
            List<Long> evidence = note.candidate().evidenceSequences();
            List<String> sources = List.of("note:" + note.toolCallId());
            String excessive = "😀".repeat(100_001);
            MemoryItem tooLong = new MemoryItem("回滚", scope, "修改事务时读", excessive, evidence);
            assertThrows(IllegalArgumentException.class, () -> store.publish(new Publication(task, 1,
                    List.of(tooLong),
                    List.of(MemoryEdit.add("回滚", scope, tooLong.readWhen(), excessive, evidence, sources)),
                    List.of(), List.of(note.toolCallId()), List.of(), "提交超限正文")));
            assertEquals(1, store.findLatest(task).orElseThrow().version());
            assertEquals(List.of(note), store.readPendingMaintenance(task).notes());

            MemoryItem original = new MemoryItem("回滚", scope, tooLong.readWhen(), "撤销全部变更", evidence);
            store.publish(new Publication(task, 1, List.of(original),
                    List.of(MemoryEdit.add("回滚", scope, original.readWhen(), original.text(), evidence, sources)),
                    List.of(), List.of(note.toolCallId()), List.of(), "采用笔记")).orElseThrow();
            MemoryItem revised = new MemoryItem("回滚", scope, "复查失败后的数据库时读", original.text(), evidence);
            TaskSnapshot next = store.publish(new Publication(task, 2, List.of(revised),
                    List.of(MemoryEdit.update("回滚", scope, revised.readWhen(), revised.text(), evidence, List.of())),
                    List.of(), List.of(), List.of(), "更新读取提示")).orElseThrow();
            assertEquals(3, next.contentVersion());
            assertEquals(List.of(original), store.findVersion(task, 2).orElseThrow().memory());
            assertEquals(List.of(revised), store.findLatest(task).orElseThrow().memory());
            assertEquals(revised.readWhen(), store.readChanges(task).getLast().memoryEdits().getFirst().readWhen());
        }
    }

    /**
     * Task 摘要按创建顺序返回当前版本，用户编辑后立即反映新版本。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void listsLatestSummariesInCreationOrder() throws Exception {
        Path firstWorkspace = Files.createDirectories(folder.resolve("first"));
        Path secondWorkspace = Files.createDirectories(folder.resolve("second"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            TaskStore store = database.taskStore();
            Session first = store.createSession(firstWorkspace,
                    new NewTask(new TaskDefinition("第一个目标", List.of())));
            Session second = store.createSession(secondWorkspace,
                    new NewTask(new TaskDefinition("第二个目标", List.of())));
            store.updateDefinition(second.taskId(), new TaskDefinition("更新后的目标", List.of("约束")));

            List<TaskSummary> summaries = store.listSummaries();
            assertEquals(2, summaries.size());
            assertEquals(first.taskId(), summaries.get(0).taskId());
            assertEquals("第一个目标", summaries.get(0).goal());
            assertEquals(1, summaries.get(0).version());
            assertEquals(second.taskId(), summaries.get(1).taskId());
            assertEquals("更新后的目标", summaries.get(1).goal());
            assertEquals(2, summaries.get(1).version());
        }
    }

    /**
     * rollout 组按连续证据区间登记，发布后覆盖范围保存在版本快照中，覆盖-only 版本不改变内容版本。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void registersRolloutGroupsIdempotentlyAndPublishesCoverage() throws Exception {
        Seed seed = seedTextTurns(3, "已完成第 ");
        TaskStore store = seed.store();
        List<HistoryRange> groups = List.of(new HistoryRange(seed.session().id(), 0, 2),
                new HistoryRange(seed.session().id(), 2, 4), new HistoryRange(seed.session().id(), 4, 6));
        List<RolloutRequest> requests = store.registerRolloutGroups(seed.session().id(), groups, 1, 200);
        assertEquals(3, requests.size());
        assertEquals(requests, store.registerRolloutGroups(seed.session().id(), groups, 1, 200));
        assertEquals(6, store.readRolloutState(seed.session().id()).registeredThrough());
        for (RolloutRequest request : requests) {
            store.saveRolloutSummary(request.id(), List.of());
        }
        // 中间组保持待处理时，发布首尾组形成覆盖缺口
        MemoryItem item = new MemoryItem("进度", Scope.shared(), "检查当前进度时读", "首尾组已完成", List.of(2L, 6L));
        Optional<TaskSnapshot> published = store.publish(new Publication(seed.session().taskId(), 1,
                List.of(item), List.of(MemoryEdit.add("进度", Scope.shared(), "检查当前进度时读", "首尾组已完成", List.of(2L, 6L),
                        List.of())),
                List.of(requests.get(0).id(), requests.get(2).id()), List.of(), List.of(), "发布首尾组"));
        assertTrue(published.isPresent());
        assertEquals(2, published.orElseThrow().version());
        assertEquals(2, published.orElseThrow().contentVersion());
        assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2),
                new HistoryRange(seed.session().id(), 4, 6)), published.orElseThrow().coveredHistory());
        assertEquals(List.of(requests.get(1)), store.readPendingMaintenance(seed.session().taskId()).requests());
        Optional<TaskSnapshot> completed = store.publish(new Publication(seed.session().taskId(), 2,
                published.orElseThrow().memory(), List.of(), List.of(requests.get(1).id()), List.of(), List.of(),
                "补齐中间组"));
        assertTrue(completed.isPresent());
        assertEquals(3, completed.orElseThrow().version());
        assertEquals(2, completed.orElseThrow().contentVersion());
        assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 6)),
                completed.orElseThrow().coveredHistory());
        assertTrue(store.readPendingMaintenance(seed.session().taskId()).requests().isEmpty());
        assertFalse(store.readChanges(seed.session().taskId()).getLast().contentChanged());
        // 旧版本仍保留发布时的覆盖缺口
        assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2),
                new HistoryRange(seed.session().id(), 4, 6)),
                store.findVersion(seed.session().taskId(), 2).orElseThrow().coveredHistory());
        seed.database().close();
    }

    /**
     * 发布事务失败时版本、变更记录和完成标记一起回滚，待处理请求可以再次发布。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void failedPublishRollsBackVersionAndCompletionMarkers() throws Exception {
        Seed seed = seedTextTurns(1, "已完成。");
        TaskStore store = seed.store();
        RolloutRequest request = store.registerRolloutGroups(seed.session().id(),
                List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
        store.saveRolloutSummary(request.id(), List.of());
        MemoryItem item = new MemoryItem("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L));
        Publication publication = new Publication(seed.session().taskId(), 1, List.of(item),
                List.of(MemoryEdit.add("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L), List.of())),
                List.of(request.id()), List.of(), List.of(), "发布");
        seed.database().armCommitInterceptor(() -> {
            throw new IllegalStateException("注入发布失败");
        });
        assertThrows(IllegalStateException.class, () -> store.publish(publication));
        TaskSnapshot afterFailure = store.findLatest(seed.session().taskId()).orElseThrow();
        assertEquals(1, afterFailure.version());
        assertTrue(afterFailure.memory().isEmpty());
        assertTrue(afterFailure.coveredHistory().isEmpty());
        assertEquals(1, store.readChanges(seed.session().taskId()).size());
        assertEquals(List.of(request), store.readPendingMaintenance(seed.session().taskId()).requests());
        Optional<TaskSnapshot> published = store.publish(publication);
        assertTrue(published.isPresent());
        assertEquals(2, store.readChanges(seed.session().taskId()).size());
        seed.database().close();
    }

    /**
     * 用户编辑共享定义立即发布新版本，记忆和覆盖范围保持不变，历史版本保留旧定义。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void updateDefinitionPublishesNewVersionAndPreservesMemory() throws Exception {
        Seed seed = seedTextTurns(1, "已完成。");
        TaskStore store = seed.store();
        RolloutRequest request = store.registerRolloutGroups(seed.session().id(),
                List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
        store.saveRolloutSummary(request.id(), List.of());
        MemoryItem item = new MemoryItem("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L));
        TaskSnapshot published = store.publish(new Publication(seed.session().taskId(), 1, List.of(item),
                List.of(MemoryEdit.add("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L), List.of())),
                List.of(request.id()), List.of(), List.of(), "发布")).orElseThrow();
        TaskSnapshot edited = store.updateDefinition(seed.session().taskId(),
                new TaskDefinition("新目标", List.of("新约束")));
        assertEquals(published.version() + 1, edited.version());
        assertEquals(edited.version(), edited.contentVersion());
        assertEquals("新目标", edited.definition().goal());
        assertEquals(published.memory(), edited.memory());
        assertEquals(published.coveredHistory(), edited.coveredHistory());
        assertEquals(3, store.readChanges(seed.session().taskId()).size());
        assertTrue(store.readChanges(seed.session().taskId()).getLast().definitionChanged());
        assertEquals("测试目标", store.findVersion(seed.session().taskId(), published.version())
                .orElseThrow().definition().goal());
        seed.database().close();
    }

    /**
     * memory_note 按原 Tool Call 保存候选、补入回复证据并保证重复登记幂等。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void savesMemoryNotesIdempotentlyAndValidatesWorkspace() throws Exception {
        Seed seed = seedNoteTurn();
        TaskStore store = seed.store();
        MemoryFact candidate = new MemoryFact("阻塞", Scope.of(seed.workspace()), "等待依赖", List.of());
        TaskStore.MemoryNote note = store.saveMemoryNote(seed.noteCallId(), candidate);
        assertEquals(List.of(seed.noteReplySequence()), note.candidate().evidenceSequences());
        assertEquals(note, store.saveMemoryNote(seed.noteCallId(), candidate));
        assertThrows(IllegalStateException.class, () -> store.saveMemoryNote(seed.noteCallId(),
                new MemoryFact("阻塞", Scope.of(seed.workspace()), "另一内容", List.of())));
        assertThrows(IllegalArgumentException.class, () -> store.saveMemoryNote(seed.noteCallId(),
                new MemoryFact("阻塞", Scope.of(folder.resolve("other")), "等待依赖", List.of())));
        assertEquals(1, store.readPendingMaintenance(seed.session().taskId()).notes().size());
        assertTrue(store.markNotesReviewed(seed.session().taskId(), 1, List.of(seed.noteCallId())));
        assertTrue(store.readPendingMaintenance(seed.session().taskId()).notes().isEmpty());
        seed.database().close();
    }

    /**
     * 发布采用笔记时在版本变更中记录来源，并移除待处理状态。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void publishIncorporatesNotesAndRecordsSource() throws Exception {
        Seed seed = seedNoteTurn();
        TaskStore store = seed.store();
        TaskStore.MemoryNote note = store.saveMemoryNote(seed.noteCallId(),
                new MemoryFact("阻塞", Scope.of(seed.workspace()), "等待依赖", List.of()));
        Optional<TaskSnapshot> published = store.publish(new Publication(seed.session().taskId(), 1,
                List.of(new MemoryItem("阻塞", Scope.of(seed.workspace()), "检查依赖时读", "等待依赖",
                        note.candidate().evidenceSequences())),
                List.of(MemoryEdit.add("阻塞", Scope.of(seed.workspace()), "检查依赖时读", "等待依赖",
                        note.candidate().evidenceSequences(), List.of("note:" + note.toolCallId()))),
                List.of(), List.of(note.toolCallId()), List.of(), "采用笔记"));
        assertTrue(published.isPresent());
        assertTrue(store.readPendingMaintenance(seed.session().taskId()).notes().isEmpty());
        assertEquals(List.of(note.toolCallId()),
                store.readChanges(seed.session().taskId()).getLast().incorporatedNoteIds());
        seed.database().close();
    }

    /**
     * 笔记审阅标记只在当前版本仍等于基线时提交。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void markNotesReviewedRequiresCurrentBaseline() throws Exception {
        Seed seed = seedNoteTurn();
        TaskStore store = seed.store();
        store.saveMemoryNote(seed.noteCallId(), new MemoryFact("阻塞", Scope.of(seed.workspace()), "等待依赖", List.of()));
        store.updateDefinition(seed.session().taskId(), new TaskDefinition("新目标", List.of()));
        assertFalse(store.markNotesReviewed(seed.session().taskId(), 1, List.of(seed.noteCallId())));
        assertEquals(1, store.readPendingMaintenance(seed.session().taskId()).notes().size());
        assertTrue(store.markNotesReviewed(seed.session().taskId(), 2, List.of(seed.noteCallId())));
        assertTrue(store.readPendingMaintenance(seed.session().taskId()).notes().isEmpty());
        seed.database().close();
    }

    /**
     * 摘要按请求保存并保持幂等，不同内容被拒绝；空摘要仍可推进覆盖。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void savesRolloutSummaryIdempotently() throws Exception {
        Seed seed = seedTextTurns(1, "已完成。");
        TaskStore store = seed.store();
        RolloutRequest request = store.registerRolloutGroups(seed.session().id(),
                List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
        store.saveRolloutSummary(request.id(), List.of());
        assertEquals(1, store.readPendingMaintenance(seed.session().taskId()).summaries().size());
        assertEquals(List.of(), store.readPendingMaintenance(seed.session().taskId()).summaries().getFirst().items());
        assertEquals(List.of(), store.saveRolloutSummary(request.id(), List.of()).items());
        assertThrows(IllegalStateException.class, () -> store.saveRolloutSummary(request.id(),
                List.of(new MemoryFact("状态", Scope.shared(), "完成", List.of(1L)))));
        seed.database().close();
    }

    /**
     * 发布要求最终记忆与显式改动一致，且完成的请求已有摘要。
     *
     * @throws Exception 创建工作目录失败
     */
    @Test
    void publishValidatesEditsAndSummary() throws Exception {
        Seed seed = seedTextTurns(1, "已完成。");
        TaskStore store = seed.store();
        RolloutRequest request = store.registerRolloutGroups(seed.session().id(),
                List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
        MemoryItem item = new MemoryItem("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L));
        assertThrows(IllegalArgumentException.class, () -> store.publish(new Publication(seed.session().taskId(),
                1, List.of(item),
                List.of(MemoryEdit.add("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L), List.of())),
                List.of(request.id()), List.of(), List.of(), "无摘要发布")));
        store.saveRolloutSummary(request.id(), List.of());
        assertThrows(IllegalArgumentException.class, () -> store.publish(new Publication(seed.session().taskId(),
                1, List.of(), List.of(MemoryEdit.add("进度", Scope.shared(), "检查当前进度时读", "完成", List.of(2L), List.of())),
                List.of(request.id()), List.of(), List.of(), "不一致发布")));
        assertEquals(1, store.findLatest(seed.session().taskId()).orElseThrow().version());
        seed.database().close();
    }

    /**
     * 创建指定轮数的文本 turn，返回测试所需的持久身份。
     *
     * @param turns 轮数
     * @param prefix 助手正文前缀
     * @return 种子数据
     * @throws Exception 创建工作目录失败
     */
    private Seed seedTextTurns(int turns, String prefix) throws Exception {
        Path workspace = folder.resolve("workspace");
        Files.createDirectories(workspace);
        SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"));
        SqliteExecutionStore executions = database.executionStore();
        TaskStore store = database.taskStore();
        Session session = store.createSession(workspace, new TaskStore.NewTask(
                new TaskDefinition("测试目标", List.of("测试约束"))));
        MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                "开始工作。", 32);
        String runId = first.runId();
        assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
        for (int turn = 1; turn <= turns; turn++) {
            List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
            String requestId = "mr-" + runId + "-t" + turn;
            ModelInput input = new ModelInput(options(), "固定输入", List.of(), List.of());
            executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn, input),
                    pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
            Message reply = new Message(Message.Role.ASSISTANT,
                    List.of(new TextBlock(prefix + turn + " 轮。")), Optional.empty());
            StoredModelReply stored = new StoredModelReply("reply-" + runId + "-t" + turn, requestId, reply,
                    List.of());
            ModelAttemptFixture.saveReply(database, stored, Optional.empty());
            if (turn < turns) {
                executions.acceptUserMessage(session.id(), "request-" + (turn + 1), "继续第 " + (turn + 1) + " 轮。",
                        32);
            }
        }
        return new Seed(database, store, executions, session, runId, null, 0, 0, workspace);
    }

    /**
     * 创建一条带 memory_note 调用的回复。
     *
     * @return 种子数据
     * @throws Exception 创建工作目录失败
     */
    private Seed seedNoteTurn() throws Exception {
        Path workspace = folder.resolve("workspace");
        Files.createDirectories(workspace);
        SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"));
        SqliteExecutionStore executions = database.executionStore();
        TaskStore store = database.taskStore();
        Session session = store.createSession(workspace, new TaskStore.NewTask(
                new TaskDefinition("测试目标", List.of())));
        MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                "记录阻塞。", 32);
        String runId = first.runId();
        assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
        List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
        String requestId = "mr-" + runId + "-t1";
        executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1, input()),
                pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("topic", "阻塞").put("text", "等待依赖");
        Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-note",
                "memory_note", arguments)), Optional.empty());
        String callId = "call-" + runId + "-t1-b0";
        ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-" + runId + "-t1", requestId, message,
                List.of(new ToolCall(callId, "reply-" + runId + "-t1", 0))), Optional.empty());
        long replySequence = database.read(db -> {
            try (var statement = db.jdbc().prepareStatement(
                    "SELECT evidence_sequence FROM model_replies WHERE id = ?")) {
                statement.setString(1, "reply-" + runId + "-t1");
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        });
        return new Seed(database, store, executions, session, runId, callId, replySequence, 2, workspace);
    }

    /**
     * 返回测试模型配置。
     *
     * @return 模型配置
     */
    private static ModelInput.Options options() {
        return new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty());
    }

    /**
     * 返回测试输入。
     *
     * @return 模型输入
     */
    private static ModelInput input() {
        return new ModelInput(options(), "固定输入", List.of(), List.of());
    }

    /**
     * 保存测试种子数据。
     *
     * @param database 数据库
     * @param store Task 存储
     * @param executions 执行存储
     * @param session 会话
     * @param runId run ID
     * @param noteCallId memory_note 调用 ID
     * @param noteReplySequence 原回复证据序号
     * @param latestEvidence 最新证据序号
     * @param workspace Workspace
     */
    private record Seed(SqliteDatabase database, TaskStore store, SqliteExecutionStore executions, Session session,
            String runId, String noteCallId, long noteReplySequence, long latestEvidence, Path workspace) {
    }
}
