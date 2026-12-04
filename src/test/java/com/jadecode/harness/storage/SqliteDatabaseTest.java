package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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

/**
 * 用新建的临时数据库核对当前 SQLite 结构与重新打开后的读取结果。
 */
class SqliteDatabaseTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 新建数据库包含 Run 目标版本、Executor 输入目标归属、Sandbox 验收归属及查询索引。
     *
     * @throws Exception 建库或读取结构失败
     */
    @Test
    void freshDatabaseCreatesCurrentSchema() throws Exception {
        Path databaseFile = folder.resolve("store.db");
        try (SqliteDatabase database = SqliteDatabase.open(databaseFile)) {
            assertTrue(database.executionStore().listSessions().isEmpty());
        }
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
     * 拒绝打开未标版本的旧结构及上一版数据库，保留其中所有原始记录。
     *
     * @param oldVersion 旧数据库记录的结构版本
     * @throws Exception 临时数据库创建或查询失败
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = { 0, 10 })
    void rejectsPreviousSchemaWithoutChangingItsContents(int oldVersion) throws Exception {
        Path databaseFile = folder.resolve("old.db");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE runs (id TEXT PRIMARY KEY)");
            statement.execute("INSERT INTO runs VALUES ('original-run')");
            statement.execute("PRAGMA user_version = " + oldVersion);
        }
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> SqliteDatabase.open(databaseFile));
        assertTrue(failure.getCause().getMessage().contains("版本"));
        if (oldVersion > 0) {
            assertTrue(failure.getCause().getMessage().contains("版本为 " + oldVersion + "，本服务需要版本 11"));
        }
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                Statement statement = db.createStatement();
                ResultSet rows = statement.executeQuery("SELECT id FROM runs")) {
            assertTrue(rows.next());
            assertEquals("original-run", rows.getString(1));
        }
        assertTrue(tableColumns(databaseFile, "executor_runs").isEmpty());
    }

    /**
     * 同一版本重新打开数据库后，已提交的 run、输入快照、模型回复和工具断点仍可读取。
     *
     * @throws Exception 建库、写入或重新打开失败
     */
    @Test
    void reopenedDatabaseReadsCommittedRunSnapshotsAndBreakpoints() throws Exception {
        Path databaseFile = folder.resolve("store.db");
        Path workspace = folder.resolve("workspace");
        Files.createDirectories(workspace);
        ModelInput input = new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "固定输入", List.of(), List.of());
        String sessionId;
        String runId;
        try (SqliteDatabase database = SqliteDatabase.open(databaseFile)) {
            ExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, workspace);
            sessionId = session.id();
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1",
                    "读取 notes.txt。", 8);
            runId = receipt.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, store.tryStartRun(runId));
            SessionMessage message = store.readPendingExecutorMessages(runId).getFirst();
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1, input),
                    List.of(message.id()), Optional.empty(), Optional.empty());
            Message reply = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-read", "read_file",
                    JsonNodeFactory.instance.objectNode().put("path", "notes.txt"))), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-run-1-t1", "mr-run-1-t1", reply,
                    List.of(new ToolCall("call-run-1-t1-b0", "reply-run-1-t1", 0))), Optional.empty());
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(databaseFile)) {
            ExecutionStore store = reopened.executionStore();
            assertEquals(Run.Status.RUNNING, store.findRun(runId).orElseThrow().run().status());
            ModelProgress progress = store.readTurnProgress("mr-run-1-t1").orElseThrow();
            assertEquals(1, progress.request().turnNumber());
            assertEquals(input, progress.request().input());
            assertEquals(1, progress.reply().orElseThrow().toolCalls().size());
            List<ToolProgress> tools = store.readToolProgress("reply-run-1-t1");
            assertEquals(1, tools.size());
            assertEquals("call-run-1-t1-b0", tools.getFirst().call().id());
            assertTrue(tools.getFirst().attempts().isEmpty());
            assertTrue(tools.getFirst().result().isEmpty());
            SessionHistory history = reopened.historyReader().readHistory(sessionId).orElseThrow();
            assertEquals(1, history.runs().size());
            assertEquals(1, history.turns().size());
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
