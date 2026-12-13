package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.tool.ToolCall;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 用新建的临时数据库核对当前 SQLite 结构与重新打开后的读取结果。
 */
class SqliteDatabaseTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 新建 v12 数据库包含当前表和索引，模型审计仅保留已使用的关联列。
     *
     * @throws Exception 建库或读取结构失败
     */
    @Test
    void freshDatabaseCreatesCurrentSchema() throws Exception {
        Path databaseFile = folder.resolve("store.db");
        try (SqliteDatabase database = SqliteDatabase.open(databaseFile)) {
            assertTrue(database.executionStore().listSessions().isEmpty());
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("PRAGMA user_version")) {
            assertTrue(rows.next());
            assertEquals(12, rows.getInt(1));
        }
        assertTrue(tableColumns(databaseFile, "model_attempts").containsAll(
                Set.of("executor_turn_id", "verifier_turn_id", "curator_turn_id", "executor_run_id",
                        "rollout_request_id")));
        assertFalse(tableColumns(databaseFile, "model_attempts").contains("candidate_turn_no"));
        assertTrue(tableColumns(databaseFile, "session_input_messages").containsAll(
                Set.of("goal_revision", "goal_body")));
        assertTrue(tableColumns(databaseFile, "executor_turns").contains("goal_message_id"));
        assertTrue(indexNames(databaseFile, "session_input_messages").contains("session_input_messages_run_goal"));
        assertTrue(tableColumns(databaseFile, "sandbox_registrations").contains("verifier_run_id"));
        assertTrue(indexNames(databaseFile, "sandbox_registrations").contains("sandbox_registrations_verifier"));
        assertTrue(tableColumns(databaseFile, "sessions").containsAll(
                Set.of("task_id", "rollout_registered_through")));
        assertTrue(tableColumns(databaseFile, "curator_runs").containsAll(Set.of("draft_revision", "draft_edits")));
        assertTrue(tableColumns(databaseFile, "tasks").containsAll(
                Set.of("current_version", "created_order")));
        assertTrue(tableColumns(databaseFile, "task_versions").containsAll(
                Set.of("version", "content_version", "goal", "constraints", "memory", "covered_history",
                        "description", "edits", "definition_changed", "content_changed")));
        assertTrue(tableColumns(databaseFile, "task_rollout_requests").containsAll(
                Set.of("after_evidence_sequence", "through_evidence_sequence", "baseline_version",
                        "topic_budget_tokens", "completed")));
        assertTrue(tableColumns(databaseFile, "task_rollout_summaries").containsAll(
                Set.of("request_id", "items")));
        assertTrue(tableColumns(databaseFile, "task_memory_notes").containsAll(
                Set.of("status", "source_evidence_sequence", "reviewed_version")));
    }

    /**
     * 拒绝打开非空的未标版本数据库及不匹配的版本，保留原始数据库内容。
     *
     * @param version 临时数据库记录的结构版本
     * @throws Exception 临时数据库创建或查询失败
     */
    @ParameterizedTest
    @ValueSource(ints = { 0, 11, 13 })
    void rejectsForeignSchemaWithoutChangingItsContents(int version) throws Exception {
        Path databaseFile = folder.resolve("foreign.db");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE runs (id TEXT PRIMARY KEY)");
            statement.execute("INSERT INTO runs VALUES ('original-run')");
            statement.execute("PRAGMA user_version = " + version);
        }
        byte[] original = Files.readAllBytes(databaseFile);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> SqliteDatabase.open(databaseFile));
        assertTrue(failure.getCause().getMessage().contains("版本"));
        if (version > 0) {
            assertTrue(failure.getCause().getMessage().contains("版本为 " + version + "，本服务需要版本 12"));
        }
        assertArrayEquals(original, Files.readAllBytes(databaseFile));
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = db.createStatement();
                ResultSet rows = statement.executeQuery("SELECT id FROM runs")) {
            assertTrue(rows.next());
            assertEquals("original-run", rows.getString(1));
        }
        assertTrue(tableColumns(databaseFile, "executor_runs").isEmpty());
    }

    /**
     * 未标版本的数据库已有视图时拒绝初始化，保留原始文件。
     *
     * @throws Exception 临时数据库创建或读取失败
     */
    @Test
    void rejectsUnversionedDatabaseWithOnlyAView() throws Exception {
        Path databaseFile = folder.resolve("view.db");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = db.createStatement()) {
            statement.execute("CREATE VIEW existing_view AS SELECT 'original' AS value");
        }
        byte[] original = Files.readAllBytes(databaseFile);
        assertThrows(IllegalStateException.class, () -> SqliteDatabase.open(databaseFile));
        assertArrayEquals(original, Files.readAllBytes(databaseFile));
    }

    /**
     * 核对回复和工具断点重开后仍保留内容、证据以及原块下标，尚未回复的请求保持为空。
     *
     * @throws Exception 建库、写入或重新打开失败
     */
    @Test
    void reopenedDatabaseReadsCommittedRunSnapshotsAndBreakpoints() throws Exception {
        Path databaseFile = folder.resolve("store.db");
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        ModelInput input = new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "固定输入", List.of(), List.of());
        var nodes = JsonNodeFactory.instance;
        String replyId = "reply-run-1-t2";
        var text = new StoredModelReply("reply-run-1-t1", "mr-run-1-t1",
                new Message(Message.Role.ASSISTANT, List.of(new TextBlock("开始检查")), Optional.empty()), List.of());
        var mixed = new StoredModelReply(replyId, "mr-run-1-t2", new Message(Message.Role.ASSISTANT,
                List.of(new ThinkingBlock(nodes.objectNode().put("text", "先读取文件")),
                        new ToolCallBlock("provider-read", "read_file", nodes.objectNode().put("path", "notes.txt")),
                        new TextBlock("继续检查"),
                        new ToolCallBlock("provider-list", "list_files", nodes.objectNode().put("path", "."))),
                Optional.empty()),
                List.of(new ToolCall("stored-read", replyId, 1),
                        new ToolCall("stored-list", replyId, 3)));
        String sessionId;
        String runId;
        List<Evidence<StoredModelReply>> committed;
        try (SqliteDatabase database = SqliteDatabase.open(databaseFile)) {
            ExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            sessionId = session.id();
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(sessionId, "request-1",
                    "读取 notes.txt。", 8);
            runId = receipt.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, store.tryStartRun(runId));
            SessionMessage message = store.readPendingExecutorMessages(runId).getFirst();
            store.saveExecutorTurn(new ModelRequest(text.requestId(), runId, Optional.empty(), 1, input),
                    List.of(message.id()), Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, text, Optional.empty());
            store.saveExecutorTurn(new ModelRequest(mixed.requestId(), runId, Optional.empty(), 2, input),
                    List.of(), Optional.empty(), Optional.empty());
            ModelAttemptFixture.saveReply(database, mixed, Optional.empty());
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t3", runId, Optional.empty(), 3, input),
                    List.of(), Optional.empty(), Optional.empty());
            assertTrue(store.readTurnProgress("mr-run-1-t3").orElseThrow().reply().isEmpty());
            var turns = database.historyReader().readHistory(sessionId).orElseThrow().turns();
            committed = List.of(turns.get(0).reply().orElseThrow(), turns.get(1).reply().orElseThrow());
            assertEquals(List.of(text, mixed), committed.stream().map(Evidence::value).toList());
            assertTrue(committed.get(0).sequence() < committed.get(1).sequence());
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(databaseFile)) {
            ExecutionStore store = reopened.executionStore();
            assertEquals(Run.Status.RUNNING, store.findRun(runId).orElseThrow().run().status());
            ModelProgress progress = store.readTurnProgress(mixed.requestId()).orElseThrow();
            assertEquals(2, progress.request().turnNumber());
            assertEquals(input, progress.request().input());
            assertEquals(mixed, progress.reply().orElseThrow());
            assertTrue(store.readToolProgress(text.id()).isEmpty());
            List<ToolProgress> tools = store.readToolProgress(replyId);
            assertEquals(mixed.toolCalls(), tools.stream().map(ToolProgress::call).toList());
            assertTrue(tools.stream().allMatch(tool -> tool.attempts().isEmpty() && tool.result().isEmpty()));
            SessionHistory history = reopened.historyReader().readHistory(sessionId).orElseThrow();
            assertEquals(1, history.runs().size());
            assertEquals(3, history.turns().size());
            assertEquals(committed, List.of(history.turns().get(0).reply().orElseThrow(),
                    history.turns().get(1).reply().orElseThrow()));
            assertTrue(history.turns().getLast().reply().isEmpty());
            assertTrue(store.readTurnProgress("mr-run-1-t3").orElseThrow().reply().isEmpty());
        }
    }

    /**
     * 直接损坏已提交的调用表，确认重开后原回复的参数解析错误和缺失占位指令仍可区分。
     *
     * @throws Exception 写入或重开测试数据库失败
     */
    @Test
    void reopenedReplyRejectsMalformedArgumentsAndMissingPlaceholderTarget() throws Exception {
        Path databaseFile = folder.resolve("corrupt.db");
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        String requestId = "request-with-tool";
        String replyId = "reply-with-tool";
        try (SqliteDatabase database = SqliteDatabase.open(databaseFile)) {
            ExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request", "读取文件", 8);
            assertEquals(ExecutionStore.StartResult.STARTED, store.tryStartRun(receipt.runId()));
            ModelInput input = new ModelInput(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "固定输入", List.of(), List.of());
            store.saveExecutorTurn(new ModelRequest(requestId, receipt.runId(), Optional.empty(), 1, input),
                    List.of(receipt.messageId()), Optional.empty(), Optional.empty());
            var arguments = JsonNodeFactory.instance.objectNode().put("path", "notes.txt");
            Message message = new Message(Message.Role.ASSISTANT,
                    List.of(new ToolCallBlock("provider-read", "read_file", arguments)), Optional.empty());
            ModelAttemptFixture.saveReply(database,
                    new StoredModelReply(replyId, requestId, message, List.of(new ToolCall("stored-read", replyId, 0))),
                    Optional.empty());
        }
        try (Connection jdbc = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = jdbc.createStatement()) {
            assertEquals(1, statement.executeUpdate("UPDATE agent_tool_calls SET arguments_json = '{'"));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(databaseFile)) {
            assertEquals(new ToolCall("stored-read", replyId, 0),
                    reopened.executionStore().readToolProgress(replyId).getFirst().call());
            StorageException failure = assertThrows(StorageException.class,
                    () -> reopened.executionStore().readTurnProgress(requestId));
            assertEquals("工具调用参数无法读取 " + replyId, failure.getCause().getMessage());
        }
        try (Connection jdbc = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = jdbc.createStatement()) {
            assertEquals(1, statement.executeUpdate("DELETE FROM agent_tool_calls"));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(databaseFile)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> reopened.executionStore().readTurnProgress(requestId));
            assertEquals("回复工具占位缺少对应记录", failure.getMessage());
        }
    }

    /**
     * 数据库关闭后的读取失败使用可区分的存储故障类型。
     *
     * @throws Exception 建库失败
     */
    @Test
    void closedDatabaseRaisesStorageException() throws Exception {
        SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"));
        database.close();
        assertThrows(StorageException.class, () -> database.executionStore().listSessions());
    }

    /**
     * 读取指定表的列名。
     *
     * @param databaseFile 数据库文件
     * @param table 目标表名
     * @return 当前表包含的列名
     * @throws SQLException 查询结构失败
     */
    private static Set<String> tableColumns(Path databaseFile, String table) throws SQLException {
        Set<String> columns = new HashSet<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath());
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) {
                columns.add(rows.getString("name"));
            }
        }
        return columns;
    }

    /**
     * 读取指定表的索引名。
     *
     * @param databaseFile 数据库文件
     * @param table 目标表名
     * @return 当前表包含的索引名
     * @throws SQLException 查询结构失败
     */
    private static Set<String> indexNames(Path databaseFile, String table) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath());
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("PRAGMA index_list(" + table + ")")) {
            while (rows.next()) {
                names.add(rows.getString("name"));
            }
        }
        return names;
    }
}
