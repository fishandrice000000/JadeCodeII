package com.jadecode.harness.storage;

import com.jadecode.harness.session.Session;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MaintenanceBatch;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutState;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.VersionChange;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 Xerial JDBC 的 Task 存储实现，把 Task 版本、Session 固定归属、rollout 分组和候选笔记写入本地 SQLite。
 * 每个写操作是短事务。覆盖范围由已完成请求的区间并集计算，登记游标与请求在同一次提交中推进。
 * 各方法的完整行为契约见 {@link TaskStore}。
 */
public final class SqliteTaskStore implements TaskStore {

    /** 待处理笔记状态。 */
    private static final String NOTE_PENDING = "PENDING";

    /** 已纳入版本发布的笔记状态。 */
    private static final String NOTE_INCORPORATED = "INCORPORATED";

    /** 已审阅但未采用的笔记状态。 */
    private static final String NOTE_DISCARDED = "DISCARDED";

    /** 存储写入的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的 Task 存储。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteTaskStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 创建 Session 并原子保存创建时选定的 Task。
     *
     * @param workspace 新 Session 的 Workspace
     * @param target 用户选择的已有 Task 或新 Task 定义
     * @return 已提交且绑定归属固定的 Session
     * @throws NoSuchElementException 所选已有 Task 不存在
     */
    @Override
    public Session createSession(Path workspace, BindingTarget target) {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(target, "target");
        Path identity = workspace.toAbsolutePath().normalize();
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            String taskId;
            if (target instanceof ExistingTask existing) {
                requireTask(jdbc, existing.taskId());
                taskId = existing.taskId();
            } else if (target instanceof NewTask created) {
                taskId = insertTask(db, jdbc, created.definition());
            } else {
                throw new IllegalArgumentException("未知的 Task 选择: " + target);
            }
            String sessionId = "session-" + db.nextCounter(jdbc, "session");
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO sessions(id, workspace_path, task_id) VALUES(?, ?, ?)")) {
                insert.setString(1, sessionId);
                insert.setString(2, identity.toString());
                insert.setString(3, taskId);
                insert.executeUpdate();
            }
            return new Session(sessionId, identity, taskId);
        });
    }

    /**
     * 在同一事务发布用户明确设定的新目标和约束及对应变更历史。
     *
     * @param taskId 用户明确要编辑的 Task ID
     * @param definition 新的共享目标和约束
     * @return 已发布的版本，内容与当前版本相同时返回当前版本
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public TaskSnapshot updateDefinition(String taskId, TaskDefinition definition) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(definition, "definition");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            TaskRow current = requireTask(jdbc, taskId);
            if (current.definition().equals(definition)) {
                return snapshot(jdbc, current);
            }
            long version = current.version() + 1;
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE tasks SET version = ?, goal = ?, constraints = ? WHERE id = ?")) {
                update.setLong(1, version);
                update.setString(2, definition.goal());
                update.setString(3, TaskJson.writeStrings(definition.constraints()));
                update.setString(4, taskId);
                update.executeUpdate();
            }
            insertChange(db, jdbc, taskId, version, "用户更新共享目标与约束", List.of(), List.of());
            return snapshot(jdbc, requireTask(jdbc, taskId));
        });
    }

    /**
     * 读取最新已发布的 Task 版本及其实际覆盖范围。
     *
     * @param taskId Task ID
     * @return 已发布的快照，Task 不存在时为空
     */
    @Override
    public Optional<TaskSnapshot> findLatest(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            Optional<TaskRow> row = findTask(db.jdbc(), taskId);
            if (row.isEmpty()) {
                return Optional.<TaskSnapshot>empty();
            }
            return Optional.of(snapshot(db.jdbc(), row.orElseThrow()));
        });
    }

    /**
     * 按版本顺序读取 Task 的轻量变更历史。
     *
     * @param taskId Task ID
     * @return 已提交的各版本变更及其来源
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public List<VersionChange> readChanges(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            requireTask(jdbc, taskId);
            List<VersionChange> changes = new ArrayList<>();
            try (PreparedStatement list = jdbc.prepareStatement(
                    "SELECT version, description, source_history, note_tool_call_ids FROM task_changes "
                            + "WHERE task_id = ? ORDER BY version")) {
                list.setString(1, taskId);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        changes.add(new VersionChange(rows.getLong("version"), rows.getString("description"),
                                TaskJson.readRanges(rows.getString("source_history")),
                                TaskJson.readStrings(rows.getString("note_tool_call_ids"))));
                    }
                }
            }
            return List.copyOf(changes);
        });
    }

    /**
     * 为原 {@code memory_note} 调用保存候选记忆。
     *
     * @param toolCallId 原 {@code memory_note} 工具调用的持久 ID
     * @param candidate Agent 提出的候选记忆和依据
     * @return 已提交的候选笔记，证据序号已补入原调用来源
     * @throws NoSuchElementException 工具调用不存在
     * @throws IllegalArgumentException 候选内容不合法，或候选 Workspace 与来源 Session 不一致
     * @throws IllegalStateException 同一调用已保存不同内容
     */
    @Override
    public MemoryNote saveMemoryNote(String toolCallId, MemoryItem candidate) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(candidate, "candidate");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            NoteSource source;
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT s.id AS session_id, s.task_id AS task_id, s.workspace_path AS workspace_path, "
                            + "v.evidence_sequence AS source_sequence "
                            + "FROM tool_calls c JOIN model_responses v ON c.model_response_id = v.id "
                            + "JOIN model_requests q ON v.model_request_id = q.id "
                            + "JOIN runs r ON q.run_id = r.id JOIN sessions s ON r.session_id = s.id "
                            + "WHERE c.id = ?")) {
                find.setString(1, toolCallId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchElementException("Tool call " + toolCallId);
                    }
                    source = new NoteSource(rows.getString("session_id"), rows.getString("task_id"),
                            Path.of(rows.getString("workspace_path")), rows.getLong("source_sequence"));
                }
            }
            MemoryItem normalized = normalizeNote(candidate, source.workspace(), source.sourceSequence());
            Optional<MemoryNote> existing = findNote(jdbc, toolCallId);
            if (existing.isPresent()) {
                if (!existing.orElseThrow().candidate().equals(normalized)) {
                    throw new IllegalStateException("同一 memory_note 调用已保存不同内容: " + toolCallId);
                }
                return existing.orElseThrow();
            }
            long createdOrder = db.nextCounter(jdbc, "task-note");
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO task_memory_notes(tool_call_id, task_id, session_id, topic, workspace_path, text, "
                            + "evidence_sequences, source_evidence_sequence, status, reviewed_version, created_order) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)")) {
                insert.setString(1, toolCallId);
                insert.setString(2, source.taskId());
                insert.setString(3, source.sessionId());
                insert.setString(4, normalized.topic());
                insert.setString(5, normalized.scope().workspace().map(Path::toString).orElse(null));
                insert.setString(6, normalized.text());
                insert.setString(7, TaskJson.writeStrings(longStrings(normalized.evidenceSequences())));
                insert.setLong(8, source.sourceSequence());
                insert.setString(9, NOTE_PENDING);
                insert.setLong(10, createdOrder);
                insert.executeUpdate();
            }
            return new MemoryNote(toolCallId, source.sessionId(), normalized);
        });
    }

    /**
     * 读取 Session 的 rollout 登记游标和当前最大原始证据序号。
     *
     * @param sessionId 需要登记的 Session ID
     * @return 已绑定的 Task、已登记位置和当前最大证据序号
     * @throws NoSuchElementException Session 不存在
     */
    @Override
    public RolloutState readRolloutState(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            RolloutState state;
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT task_id, rollout_registered_through FROM sessions WHERE id = ?")) {
                find.setString(1, sessionId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchElementException("Session " + sessionId);
                    }
                    state = new RolloutState(rows.getString("task_id"), rows.getLong("rollout_registered_through"),
                            latestEvidence(jdbc, sessionId));
                }
            }
            return state;
        });
    }

    /**
     * 在同一事务登记一组按证据序号连续排列的 rollout 请求，并推进 Session 的登记游标。
     *
     * @param sessionId 来源 Session ID
     * @param groups 按证据序号从旧到新排列的非空区间组
     * @return 按登记顺序排列的请求，空列表入参返回空列表
     * @throws NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 区间不连续、超出证据范围或与已登记位置冲突
     */
    @Override
    public List<RolloutRequest> registerRolloutGroups(String sessionId, List<HistoryRange> groups) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(groups, "groups");
        List<HistoryRange> requested = List.copyOf(groups);
        if (requested.isEmpty()) {
            return List.of();
        }
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            Session session = requireSession(jdbc, sessionId);
            validateGroups(requested, sessionId);
            List<RolloutRequest> existing = findRequests(jdbc, sessionId, requested);
            if (existing.size() == requested.size()) {
                return existing;
            }
            long cursor = registeredThrough(jdbc, sessionId);
            long latest = latestEvidence(jdbc, sessionId);
            if (requested.getFirst().afterEvidenceSequence() != cursor) {
                throw new IllegalArgumentException("rollout 组必须从当前登记游标开始: " + cursor);
            }
            long previous = cursor;
            for (HistoryRange group : requested) {
                if (group.afterEvidenceSequence() != previous) {
                    throw new IllegalArgumentException("rollout 组不连续: " + group);
                }
                previous = group.throughEvidenceSequence();
            }
            if (previous > latest) {
                throw new IllegalArgumentException("rollout 组超出当前证据: " + previous + " > " + latest);
            }
            List<RolloutRequest> saved = new ArrayList<>();
            for (HistoryRange group : requested) {
                Optional<RolloutRequest> found = findRequest(jdbc, sessionId, group);
                if (found.isPresent()) {
                    RolloutRequest request = found.orElseThrow();
                    if (!request.taskId().equals(session.taskId())) {
                        throw new IllegalArgumentException("rollout 请求不属于当前 Task: " + request.id());
                    }
                    saved.add(request);
                    continue;
                }
                long order = db.nextCounter(jdbc, "task-rollout");
                String requestId = "rollout-" + order;
                try (PreparedStatement insert = jdbc.prepareStatement(
                        "INSERT INTO task_rollout_requests(id, task_id, session_id, after_evidence_sequence, "
                                + "through_evidence_sequence, completed, completed_version, created_order) "
                                + "VALUES(?, ?, ?, ?, ?, 0, NULL, ?)")) {
                    insert.setString(1, requestId);
                    insert.setString(2, session.taskId());
                    insert.setString(3, sessionId);
                    insert.setLong(4, group.afterEvidenceSequence());
                    insert.setLong(5, group.throughEvidenceSequence());
                    insert.setLong(6, order);
                    insert.executeUpdate();
                }
                saved.add(new RolloutRequest(requestId, session.taskId(), group, false));
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE sessions SET rollout_registered_through = ? WHERE id = ?")) {
                update.setLong(1, previous);
                update.setString(2, sessionId);
                update.executeUpdate();
            }
            return List.copyOf(saved);
        });
    }

    /**
     * 列出绑定到同一 Task 的全部 Session。
     *
     * @param taskId Task ID
     * @return 按 Session ID 排列的会话，Task 不存在时返回空列表
     */
    @Override
    public List<Session> findSessionsByTask(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            List<Session> sessions = new ArrayList<>();
            try (PreparedStatement list = db.jdbc()
                    .prepareStatement("SELECT * FROM sessions WHERE task_id = ? ORDER BY id")) {
                list.setString(1, taskId);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        sessions.add(SqliteDatabase.mapSession(rows));
                    }
                }
            }
            return List.copyOf(sessions);
        });
    }

    /**
     * 按登记顺序读取 Task 的全部 rollout 请求。
     *
     * @param taskId Task ID
     * @return 全部请求，尚无请求时返回空列表
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public List<RolloutRequest> readRolloutRequests(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            requireTask(db.jdbc(), taskId);
            return allRequests(db.jdbc(), taskId);
        });
    }

    /**
     * 在同一个已提交视图中读取维护基线、待处理 rollout 请求和可用笔记。
     *
     * @param taskId 本轮整理对应的 Task ID
     * @return 本轮维护所需的已发布基线和材料
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public MaintenanceBatch readPendingMaintenance(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            TaskRow row = requireTask(jdbc, taskId);
            return new MaintenanceBatch(snapshot(jdbc, row), pendingRequests(jdbc, taskId),
                    pendingNotes(jdbc, taskId));
        });
    }

    /**
     * 在同一事务校验基线版本、保存合并后的记忆与变更历史，并标记本次已纳入的 rollout 请求。
     *
     * @param publication 基线、整理结果及本次实际采用的来源
     * @return 已发布的新版本，基线版本已经变化时为空
     * @throws NoSuchElementException Task、请求或笔记不存在
     * @throws IllegalArgumentException 采用的来源不属于当前 Task，或内容不合法
     * @throws IllegalStateException 声明纳入的 rollout 请求已完成或笔记已处理
     */
    @Override
    public Optional<TaskSnapshot> publish(Publication publication) {
        Objects.requireNonNull(publication, "publication");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            TaskRow current = requireTask(jdbc, publication.taskId());
            if (current.version() != publication.expectedVersion()) {
                return Optional.<TaskSnapshot>empty();
            }
            List<String> requestIds = distinct(publication.incorporatedRolloutIds(), "rollout 请求");
            List<String> noteIds = distinct(publication.noteToolCallIds(), "笔记");
            List<RolloutRequest> requests = new ArrayList<>();
            for (String requestId : requestIds) {
                RolloutRequest request = requireRequest(jdbc, requestId);
                if (!request.taskId().equals(publication.taskId())) {
                    throw new IllegalArgumentException("rollout 请求不属于当前 Task: " + requestId);
                }
                if (request.completed()) {
                    throw new IllegalStateException("rollout 请求已完成: " + requestId);
                }
                requests.add(request);
            }
            for (String noteId : noteIds) {
                NoteRow note = requireNote(jdbc, noteId);
                if (!note.taskId().equals(publication.taskId())) {
                    throw new IllegalArgumentException("笔记不属于当前 Task: " + noteId);
                }
                if (!NOTE_PENDING.equals(note.status())) {
                    throw new IllegalStateException("笔记已处理: " + noteId);
                }
            }
            long version = current.version() + 1;
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE tasks SET version = ?, memory = ? WHERE id = ? AND version = ?")) {
                update.setLong(1, version);
                update.setString(2, TaskJson.writeMemory(publication.memory()));
                update.setString(3, publication.taskId());
                update.setLong(4, publication.expectedVersion());
                if (update.executeUpdate() == 0) {
                    return Optional.<TaskSnapshot>empty();
                }
            }
            List<HistoryRange> sources = requests.stream().map(RolloutRequest::range).toList();
            insertChange(db, jdbc, publication.taskId(), version, publication.description(), sources, noteIds);
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE task_rollout_requests SET completed = 1, completed_version = ? "
                            + "WHERE id = ? AND completed = 0")) {
                for (RolloutRequest request : requests) {
                    update.setLong(1, version);
                    update.setString(2, request.id());
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("rollout 请求未能完成: " + request.id());
                    }
                }
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE task_memory_notes SET status = ?, reviewed_version = ? "
                            + "WHERE tool_call_id = ? AND status = ?")) {
                for (String noteId : noteIds) {
                    update.setString(1, NOTE_INCORPORATED);
                    update.setLong(2, version);
                    update.setString(3, noteId);
                    update.setString(4, NOTE_PENDING);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("笔记未能纳入版本: " + noteId);
                    }
                }
            }
            return Optional.of(snapshot(jdbc, requireTask(jdbc, publication.taskId())));
        });
    }

    /**
     * 在维护轮结束后把未采用的待处理笔记标为已审阅。
     *
     * @param taskId 笔记所属 Task ID
     * @param noteToolCallIds 本轮已审阅但未采用的笔记调用 ID
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public void markNotesReviewed(String taskId, List<String> noteToolCallIds) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(noteToolCallIds, "noteToolCallIds");
        List<String> ids = distinct(noteToolCallIds, "笔记");
        if (ids.isEmpty()) {
            return;
        }
        database.write(db -> {
            Connection jdbc = db.jdbc();
            TaskRow task = requireTask(jdbc, taskId);
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE task_memory_notes SET status = ?, reviewed_version = ? "
                            + "WHERE tool_call_id = ? AND task_id = ? AND status = ?")) {
                for (String noteId : ids) {
                    update.setString(1, NOTE_DISCARDED);
                    update.setLong(2, task.version());
                    update.setString(3, noteId);
                    update.setString(4, taskId);
                    update.setString(5, NOTE_PENDING);
                    update.executeUpdate();
                }
            }
            return null;
        });
    }

    /**
     * 在当前事务中创建 Task 初始版本。
     *
     * @param db 提供计数器的数据库句柄
     * @param jdbc 事务连接
     * @param definition 用户给出的 Task 定义
     * @return 新 Task ID
     * @throws SQLException 写入失败
     */
    private static String insertTask(SqliteDatabase db, Connection jdbc, TaskDefinition definition)
            throws SQLException {
        long order = db.nextCounter(jdbc, "task");
        String taskId = "task-" + order;
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO tasks(id, version, goal, constraints, memory, created_order) VALUES(?, 1, ?, ?, '[]', ?)")) {
            insert.setString(1, taskId);
            insert.setString(2, definition.goal());
            insert.setString(3, TaskJson.writeStrings(definition.constraints()));
            insert.setLong(4, order);
            insert.executeUpdate();
        }
        insertChange(db, jdbc, taskId, 1, "创建 Task", List.of(), List.of());
        return taskId;
    }

    /**
     * 写入一条版本变更记录。
     *
     * @param db 提供计数器的数据库句柄
     * @param jdbc 事务连接
     * @param taskId Task ID
     * @param version 版本号
     * @param description 变更说明
     * @param sources 本版本纳入的来源区间
     * @param noteIds 本版本采用的笔记调用 ID
     * @throws SQLException 写入失败
     */
    private static void insertChange(SqliteDatabase db, Connection jdbc, String taskId, long version,
            String description, List<HistoryRange> sources, List<String> noteIds) throws SQLException {
        long order = db.nextCounter(jdbc, "task-change");
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO task_changes(task_id, version, description, source_history, note_tool_call_ids, "
                        + "created_order) VALUES(?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, taskId);
            insert.setLong(2, version);
            insert.setString(3, description);
            insert.setString(4, TaskJson.writeRanges(sources));
            insert.setString(5, TaskJson.writeStrings(noteIds));
            insert.setLong(6, order);
            insert.executeUpdate();
        }
    }

    /**
     * 查询 Task 当前行。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 当前版本行
     * @throws SQLException 查询失败
     * @throws NoSuchElementException Task 不存在
     */
    private static TaskRow requireTask(Connection jdbc, String taskId) throws SQLException {
        return findTask(jdbc, taskId).orElseThrow(() -> new NoSuchElementException("Task " + taskId));
    }

    /**
     * 查询 Task 当前行。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 当前版本行，Task 不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<TaskRow> findTask(Connection jdbc, String taskId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT id, version, goal, constraints, memory, created_order FROM tasks WHERE id = ?")) {
            find.setString(1, taskId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TaskRow(rows.getString("id"), rows.getLong("version"),
                        new TaskDefinition(rows.getString("goal"),
                                TaskJson.readStrings(rows.getString("constraints"))),
                        TaskJson.readMemory(rows.getString("memory")), rows.getLong("created_order")));
            }
        }
    }

    /**
     * 组装 Task 快照。
     *
     * @param jdbc 读取连接
     * @param row 当前 Task 行
     * @return 当前已发布快照
     * @throws SQLException 查询失败
     */
    private static TaskSnapshot snapshot(Connection jdbc, TaskRow row) throws SQLException {
        return new TaskSnapshot(row.id(), row.version(), row.definition(), row.memory(),
                coveredHistory(jdbc, row.id()));
    }

    /**
     * 计算当前 Task 的已覆盖区间，按 Session 合并相邻或重叠范围。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按 Session 和证据序号排列的覆盖范围
     * @throws SQLException 查询失败
     */
    private static List<HistoryRange> coveredHistory(Connection jdbc, String taskId) throws SQLException {
        Map<String, List<HistoryRange>> bySession = new LinkedHashMap<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT session_id, after_evidence_sequence, through_evidence_sequence FROM task_rollout_requests "
                        + "WHERE task_id = ? AND completed = 1 ORDER BY session_id, after_evidence_sequence, "
                        + "through_evidence_sequence")) {
            list.setString(1, taskId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    String sessionId = rows.getString("session_id");
                    long after = rows.getLong("after_evidence_sequence");
                    long through = rows.getLong("through_evidence_sequence");
                    List<HistoryRange> ranges = bySession.computeIfAbsent(sessionId, ignored -> new ArrayList<>());
                    if (ranges.isEmpty()) {
                        ranges.add(new HistoryRange(sessionId, after, through));
                        continue;
                    }
                    HistoryRange last = ranges.getLast();
                    if (after <= last.throughEvidenceSequence()) {
                        ranges.set(ranges.size() - 1, new HistoryRange(sessionId, last.afterEvidenceSequence(),
                                Math.max(last.throughEvidenceSequence(), through)));
                    } else {
                        ranges.add(new HistoryRange(sessionId, after, through));
                    }
                }
            }
        }
        List<HistoryRange> merged = new ArrayList<>();
        for (List<HistoryRange> ranges : bySession.values()) {
            merged.addAll(ranges);
        }
        return List.copyOf(merged);
    }

    /**
     * 读取待处理的 rollout 请求。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按登记顺序排列的请求
     * @throws SQLException 查询失败
     */
    private static List<RolloutRequest> pendingRequests(Connection jdbc, String taskId) throws SQLException {
        List<RolloutRequest> requests = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT id, task_id, session_id, after_evidence_sequence, through_evidence_sequence, completed "
                        + "FROM task_rollout_requests WHERE task_id = ? AND completed = 0 ORDER BY created_order")) {
            list.setString(1, taskId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    requests.add(mapRequest(rows));
                }
            }
        }
        return List.copyOf(requests);
    }

    /**
     * 读取某个 Task 的全部 rollout 请求。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按登记顺序排列的请求
     * @throws SQLException 查询失败
     */
    private static List<RolloutRequest> allRequests(Connection jdbc, String taskId) throws SQLException {
        List<RolloutRequest> requests = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT id, task_id, session_id, after_evidence_sequence, through_evidence_sequence, completed "
                        + "FROM task_rollout_requests WHERE task_id = ? ORDER BY created_order")) {
            list.setString(1, taskId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    requests.add(mapRequest(rows));
                }
            }
        }
        return List.copyOf(requests);
    }

    /**
     * 从结果集还原 rollout 请求。
     *
     * @param rows 当前行
     * @return 请求记录
     * @throws SQLException 列读取失败
     */
    private static RolloutRequest mapRequest(ResultSet rows) throws SQLException {
        return new RolloutRequest(rows.getString("id"), rows.getString("task_id"),
                new HistoryRange(rows.getString("session_id"), rows.getLong("after_evidence_sequence"),
                        rows.getLong("through_evidence_sequence")),
                rows.getInt("completed") != 0);
    }

    /**
     * 按精确区间查找一组请求。
     *
     * @param jdbc 读取连接
     * @param sessionId Session ID
     * @param groups 待查找的区间
     * @return 已存在的请求，缺失项不返回
     * @throws SQLException 查询失败
     */
    private static List<RolloutRequest> findRequests(Connection jdbc, String sessionId, List<HistoryRange> groups)
            throws SQLException {
        List<RolloutRequest> found = new ArrayList<>();
        for (HistoryRange group : groups) {
            Optional<RolloutRequest> request = findRequest(jdbc, sessionId, group);
            if (request.isEmpty()) {
                return List.of();
            }
            found.add(request.orElseThrow());
        }
        return List.copyOf(found);
    }

    /**
     * 按精确区间查找一条请求。
     *
     * @param jdbc 读取连接
     * @param sessionId Session ID
     * @param group 证据区间
     * @return 已存在的请求，不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<RolloutRequest> findRequest(Connection jdbc, String sessionId, HistoryRange group)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT id, task_id, session_id, after_evidence_sequence, through_evidence_sequence, completed "
                        + "FROM task_rollout_requests WHERE session_id = ? AND after_evidence_sequence = ? "
                        + "AND through_evidence_sequence = ?")) {
            find.setString(1, sessionId);
            find.setLong(2, group.afterEvidenceSequence());
            find.setLong(3, group.throughEvidenceSequence());
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapRequest(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按 ID 查询 rollout 请求。
     *
     * @param jdbc 读取连接
     * @param requestId 请求 ID
     * @return 请求记录
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 请求不存在
     */
    private static RolloutRequest requireRequest(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT id, task_id, session_id, after_evidence_sequence, through_evidence_sequence, completed "
                        + "FROM task_rollout_requests WHERE id = ?")) {
            find.setString(1, requestId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Rollout request " + requestId);
                }
                return mapRequest(rows);
            }
        }
    }

    /**
     * 读取待处理笔记。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按登记顺序排列的笔记
     * @throws SQLException 查询失败
     */
    private static List<MemoryNote> pendingNotes(Connection jdbc, String taskId) throws SQLException {
        List<MemoryNote> notes = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT tool_call_id, session_id, topic, workspace_path, text, evidence_sequences "
                        + "FROM task_memory_notes WHERE task_id = ? AND status = ? ORDER BY created_order")) {
            list.setString(1, taskId);
            list.setString(2, NOTE_PENDING);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    notes.add(mapNote(rows));
                }
            }
        }
        return List.copyOf(notes);
    }

    /**
     * 从结果集还原笔记。
     *
     * @param rows 当前行
     * @return 笔记记录
     * @throws SQLException 列读取失败
     */
    private static MemoryNote mapNote(ResultSet rows) throws SQLException {
        String workspace = rows.getString("workspace_path");
        Scope scope = workspace == null ? Scope.shared() : Scope.of(Path.of(workspace));
        List<Long> evidence = TaskJson.readStrings(rows.getString("evidence_sequences")).stream()
                .map(Long::parseLong).toList();
        return new MemoryNote(rows.getString("tool_call_id"), rows.getString("session_id"),
                new MemoryItem(rows.getString("topic"), scope, rows.getString("text"), evidence));
    }

    /**
     * 按 Tool Call ID 查询已保存笔记。
     *
     * @param jdbc 读取连接
     * @param toolCallId 调用 ID
     * @return 已保存笔记，尚不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<MemoryNote> findNote(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT tool_call_id, session_id, topic, workspace_path, text, evidence_sequences "
                        + "FROM task_memory_notes WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapNote(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按 Tool Call ID 查询笔记状态。
     *
     * @param jdbc 读取连接
     * @param toolCallId 调用 ID
     * @return 笔记状态行
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 笔记不存在
     */
    private static NoteRow requireNote(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT task_id, status FROM task_memory_notes WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Memory note " + toolCallId);
                }
                return new NoteRow(rows.getString("task_id"), rows.getString("status"));
            }
        }
    }

    /**
     * 读取 Session 的登记游标。
     *
     * @param jdbc 读取连接
     * @param sessionId Session ID
     * @return 已登记位置
     * @throws SQLException 查询失败
     * @throws NoSuchElementException Session 不存在
     */
    private static long registeredThrough(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT rollout_registered_through FROM sessions WHERE id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Session " + sessionId);
                }
                return rows.getLong(1);
            }
        }
    }

    /**
     * 读取 Session 当前最大原始证据序号。
     *
     * @param jdbc 读取连接
     * @param sessionId Session ID
     * @return 最大证据序号，尚无证据时为零
     * @throws SQLException 查询失败
     */
    private static long latestEvidence(Connection jdbc, String sessionId) throws SQLException {
        String query = "SELECT COALESCE(MAX(sequence), 0) FROM ("
                + "SELECT evidence_sequence AS sequence FROM session_messages WHERE session_id = ? "
                + "UNION ALL SELECT v.evidence_sequence FROM model_responses v "
                + "JOIN model_requests q ON v.model_request_id = q.id JOIN runs r ON q.run_id = r.id "
                + "WHERE r.session_id = ? AND q.verification_id IS NULL "
                + "UNION ALL SELECT t.evidence_sequence FROM tool_results t "
                + "JOIN tool_calls c ON t.tool_call_id = c.id "
                + "JOIN model_responses v ON c.model_response_id = v.id "
                + "JOIN model_requests q ON v.model_request_id = q.id JOIN runs r ON q.run_id = r.id "
                + "WHERE r.session_id = ? AND q.verification_id IS NULL "
                + "UNION ALL SELECT p.evidence_sequence FROM verification_reports p "
                + "JOIN verifications v ON p.verification_id = v.id JOIN runs r ON v.run_id = r.id "
                + "WHERE r.session_id = ?)";
        try (PreparedStatement find = jdbc.prepareStatement(query)) {
            find.setString(1, sessionId);
            find.setString(2, sessionId);
            find.setString(3, sessionId);
            find.setString(4, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 查询 Session。
     *
     * @param jdbc 读取连接
     * @param sessionId Session ID
     * @return 会话
     * @throws SQLException 查询失败
     * @throws NoSuchElementException Session 不存在
     */
    private static Session requireSession(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM sessions WHERE id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Session " + sessionId);
                }
                return SqliteDatabase.mapSession(rows);
            }
        }
    }

    /**
     * 校验一组 rollout 区间。
     *
     * @param groups 待校验区间
     * @param sessionId 期望的 Session ID
     * @throws IllegalArgumentException 区间不属于该 Session 或未按顺序推进
     */
    private static void validateGroups(List<HistoryRange> groups, String sessionId) {
        long previous = -1;
        for (HistoryRange group : groups) {
            if (!group.sessionId().equals(sessionId)) {
                throw new IllegalArgumentException("rollout 组不属于 Session: " + group.sessionId());
            }
            if (previous >= 0 && group.afterEvidenceSequence() != previous) {
                throw new IllegalArgumentException("rollout 组不连续: " + group);
            }
            previous = group.throughEvidenceSequence();
        }
    }

    /**
     * 规范化候选笔记，补入来源回复的证据序号，并限制 Workspace 归属。
     *
     * @param candidate 用户或 Agent 提出的候选
     * @param sessionWorkspace 来源 Session 的 Workspace
     * @param sourceSequence 包含原调用的助手回复证据序号
     * @return 已规范化的候选
     * @throws IllegalArgumentException Workspace 不属于来源 Session
     */
    private static MemoryItem normalizeNote(MemoryItem candidate, Path sessionWorkspace, long sourceSequence) {
        Optional<Path> workspace = candidate.scope().workspace().map(path -> {
            Path normalized = path.isAbsolute() ? path.normalize() : sessionWorkspace.resolve(path).normalize();
            if (!normalized.equals(sessionWorkspace)) {
                throw new IllegalArgumentException("笔记 Workspace 必须等于来源 Session 的 Workspace");
            }
            return normalized;
        });
        List<Long> evidence = new ArrayList<>(candidate.evidenceSequences());
        evidence.add(sourceSequence);
        return new MemoryItem(candidate.topic(), new Scope(workspace), candidate.text(), evidence);
    }

    /**
     * 将证据序号转为字符串列表，供 JSON 存储。
     *
     * @param sequences 证据序号
     * @return 按原顺序排列的文本
     */
    private static List<String> longStrings(List<Long> sequences) {
        return sequences.stream().map(String::valueOf).toList();
    }

    /**
     * 校验并去重一组持久 ID。
     *
     * @param values 待处理 ID
     * @param label 用于错误信息的对象名称
     * @return 按原顺序去重后的 ID
     * @throws IllegalArgumentException 存在空白或重复项
     */
    private static List<String> distinct(List<String> values, String label) {
        Set<String> seen = new HashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(label + " ID 不能为空白");
            }
            if (!seen.add(value)) {
                throw new IllegalArgumentException(label + " ID 重复: " + value);
            }
        }
        return List.copyOf(values);
    }

    /**
     * 保存 Task 当前行。
     *
     * @param id Task ID
     * @param version 当前版本
     * @param definition 当前共享定义
     * @param memory 当前语义记忆
     * @param createdOrder 创建顺序
     */
    private record TaskRow(String id, long version, TaskDefinition definition, List<MemoryItem> memory,
            long createdOrder) {
    }

    /**
     * 保存一条记忆笔记的来源。
     *
     * @param sessionId 来源 Session ID
     * @param taskId 来源 Session 的 Task ID
     * @param workspace 来源 Session 的 Workspace
     * @param sourceSequence 包含原调用的助手回复证据序号
     */
    private record NoteSource(String sessionId, String taskId, Path workspace, long sourceSequence) {
    }

    /**
     * 保存笔记状态行。
     *
     * @param taskId 笔记所属 Task ID
     * @param status 处理状态
     */
    private record NoteRow(String taskId, String status) {
    }
}
