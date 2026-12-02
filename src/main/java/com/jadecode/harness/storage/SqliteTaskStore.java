package com.jadecode.harness.storage;

import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.task.TaskMemoryEditor;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MaintenanceBatch;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutState;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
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
 * 基于 Xerial JDBC 的 Task 存储实现，把不可变 Task 版本、Session 固定归属、
 * rollout 请求与摘要、候选笔记写入本地 SQLite。
 * 每个写操作是短事务。覆盖范围由已完成请求的区间并集计算，登记游标与请求在同一次提交中推进。
 * 各方法的完整行为契约见 {@link TaskStore}。
 */
public final class SqliteTaskStore implements TaskStore {

    /** 待处理笔记状态。 */
    private static final String NOTE_PENDING = "PENDING";

    /** 已纳入版本发布的笔记状态。 */
    private static final String NOTE_INCORPORATED = "INCORPORATED";

    /** 已审阅但未采用的笔记状态。 */
    private static final String NOTE_REVIEWED = "REVIEWED";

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
     * 在同一事务发布用户明确设定的新目标和约束及对应版本。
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
            TaskVersionRow base = requireVersion(jdbc, taskId, current.currentVersion());
            if (base.definition().equals(definition)) {
                return snapshot(base);
            }
            long version = base.version() + 1;
            long order = db.nextCounter(jdbc, "task-version");
            insertVersion(db, jdbc, taskId, version, version, definition, base.memory(), base.coveredHistory(),
                    "用户更新共享目标与约束", List.of(), true, true, order);
            advanceCurrentVersion(jdbc, taskId, base.version(), version);
            return snapshot(requireVersion(jdbc, taskId, version));
        });
    }

    /**
     * 按 Task 创建顺序读取当前版本摘要。
     * 查询只读取身份、共享目标和当前版本，不加载记忆与覆盖范围。
     *
     * @return 按创建顺序排列的 Task 摘要，没有 Task 时返回空列表
     */
    @Override
    public List<TaskSummary> listSummaries() {
        return database.read(db -> {
            List<TaskSummary> summaries = new ArrayList<>();
            try (PreparedStatement list = db.jdbc().prepareStatement(
                    "SELECT t.id AS task_id, v.goal AS goal, v.version AS version "
                            + "FROM tasks t JOIN task_versions v "
                            + "ON v.task_id = t.id AND v.version = t.current_version "
                            + "ORDER BY t.created_order")) {
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        summaries.add(new TaskSummary(rows.getString("task_id"), rows.getString("goal"),
                                rows.getLong("version")));
                    }
                }
            }
            return summaries;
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
            return Optional.of(snapshot(requireVersion(db.jdbc(), taskId, row.orElseThrow().currentVersion())));
        });
    }

    /**
     * 按版本号读取不可变快照。
     *
     * @param taskId Task ID
     * @param version 要读取的版本号
     * @return 该版本快照，Task 或版本不存在时为空
     */
    @Override
    public Optional<TaskSnapshot> findVersion(String taskId, long version) {
        Objects.requireNonNull(taskId, "taskId");
        if (version < 1) {
            throw new IllegalArgumentException("Task version starts at one");
        }
        return database.read(db -> findVersionRow(db.jdbc(), taskId, version).map(SqliteTaskStore::snapshot));
    }

    /**
     * 按版本顺序读取 Task 的变更历史。
     *
     * @param taskId Task ID
     * @return 已提交的各版本变更
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public List<VersionChange> readChanges(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            requireTask(jdbc, taskId);
            List<VersionChange> changes = new ArrayList<>();
            for (TaskVersionRow version : allVersions(jdbc, taskId)) {
                List<RolloutRequest> completed = completedRequestsForVersion(jdbc, taskId, version.version());
                List<String> incorporated = incorporatedNotesForVersion(jdbc, taskId, version.version());
                changes.add(new VersionChange(version.version(), version.description(),
                        completed.stream().map(RolloutRequest::range).toList(),
                        completed.stream().map(RolloutRequest::id).toList(), incorporated, version.edits(),
                        version.definitionChanged(), version.contentChanged()));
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
    public MemoryNote saveMemoryNote(String toolCallId, MemoryFact candidate) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(candidate, "candidate");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            NoteSource source;
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT s.id AS session_id, s.task_id AS task_id, s.workspace_path AS workspace_path, "
                            + "v.evidence_sequence AS source_sequence "
                            + "FROM agent_tool_calls c JOIN model_replies v ON c.model_reply_id = v.id "
                            + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                            + " = q.id "
                            + "JOIN executor_runs r ON q.run_id = r.id JOIN sessions s ON r.session_id = s.id "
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
            MemoryFact normalized = normalizeNote(candidate, source.workspace(), source.sourceSequence());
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
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT task_id, rollout_registered_through FROM sessions WHERE id = ?")) {
                find.setString(1, sessionId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchElementException("Session " + sessionId);
                    }
                    return new RolloutState(rows.getString("task_id"), rows.getLong("rollout_registered_through"),
                            latestEvidence(jdbc, sessionId));
                }
            }
        });
    }

    /**
     * 在同一事务登记一组按证据序号连续排列的 rollout 请求，并推进 Session 的登记游标。
     *
     * @param sessionId 来源 Session ID
     * @param groups 按证据序号从旧到新排列的非空区间组
     * @param baselineVersion 规划本批分组时使用的 Task 版本
     * @param topicBudgetTokens 登记时渲染主题清单使用的估算 token 上限
     * @return 按登记顺序排列的请求，空列表入参返回空列表
     * @throws NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 区间不连续、超出证据范围或与已登记位置冲突
     */
    @Override
    public List<RolloutRequest> registerRolloutGroups(String sessionId, List<HistoryRange> groups, long baselineVersion,
            int topicBudgetTokens) {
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
                                + "through_evidence_sequence, baseline_version, topic_budget_tokens, completed, completed_version, created_order) "
                                + "VALUES(?, ?, ?, ?, ?, ?, ?, 0, NULL, ?)")) {
                    insert.setString(1, requestId);
                    insert.setString(2, session.taskId());
                    insert.setString(3, sessionId);
                    insert.setLong(4, group.afterEvidenceSequence());
                    insert.setLong(5, group.throughEvidenceSequence());
                    insert.setLong(6, baselineVersion);
                    insert.setInt(7, topicBudgetTokens);
                    insert.setLong(8, order);
                    insert.executeUpdate();
                }
                saved.add(new RolloutRequest(requestId, session.taskId(), group, baselineVersion, topicBudgetTokens,
                        false));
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
     * 在同一个已提交视图中读取维护基线、待处理请求、已保存摘要和可用笔记。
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
            TaskVersionRow base = requireVersion(jdbc, taskId, row.currentVersion());
            return new MaintenanceBatch(snapshot(base), pendingRequests(jdbc, taskId),
                    pendingSummaries(jdbc, taskId), pendingNotes(jdbc, taskId));
        });
    }

    /**
     * 为一条尚未完成的 rollout 请求保存提炼结果。
     *
     * @param requestId 摘要对应的 rollout 请求 ID
     * @param items 候选事实，可以为空列表
     * @return 已保存的摘要
     * @throws NoSuchElementException 请求不存在
     * @throws IllegalStateException 请求已经完成，或同一请求已保存不同摘要
     */
    @Override
    public RolloutSummary saveRolloutSummary(String requestId, List<MemoryFact> items) {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(items, "items");
        List<MemoryFact> summaryItems = List.copyOf(items);
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RolloutRequest request = requireRequest(jdbc, requestId);
            if (request.completed()) {
                throw new IllegalStateException("rollout 请求已完成: " + requestId);
            }
            Optional<RolloutSummary> existing = findSummary(jdbc, requestId);
            if (existing.isPresent()) {
                if (!existing.orElseThrow().items().equals(summaryItems)) {
                    throw new IllegalStateException("同一 rollout 请求已保存不同摘要: " + requestId);
                }
                return existing.orElseThrow();
            }
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO task_rollout_summaries(request_id, items) VALUES(?, ?)")) {
                insert.setString(1, requestId);
                insert.setString(2, TaskJson.writeFacts(summaryItems));
                insert.executeUpdate();
            }
            return new RolloutSummary(requestId, summaryItems);
        });
    }

    /**
     * 合并尚未完成的 rollout 请求、待审阅笔记以及在途或待发布的整理轮，供服务启动时安排维护。
     *
     * @return 按 Task ID 排序的去重列表
     */
    @Override
    public List<String> tasksWithPendingMaintenance() {
        return database.read(db -> {
            List<String> result = new ArrayList<>();
            try (PreparedStatement list = db.jdbc().prepareStatement("""
                    SELECT task_id FROM task_rollout_requests WHERE completed = 0
                    UNION
                    SELECT task_id FROM task_memory_notes WHERE status = ?
                    UNION
                    SELECT task_id FROM curator_runs WHERE %s
                    ORDER BY task_id
                    """.formatted(SqliteCuratorRunStore.UNFINISHED))) {
                list.setString(1, NOTE_PENDING);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        result.add(rows.getString(1));
                    }
                }
            }
            return List.copyOf(result);
        });
    }

    /**
     * 根据冻结版本和材料清单重建整理上下文。
     *
     * @param taskId 所属 Task
     * @return 可续接的整理上下文，没有在途记录时为空
     */
    @Override
    public Optional<CurationContext> readUnfinishedCuration(String taskId) {
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT base_version, frozen_materials FROM curator_runs WHERE task_id = ? AND "
                            + SqliteCuratorRunStore.UNFINISHED)) {
                find.setString(1, taskId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    TaskSnapshot base = snapshot(requireVersion(jdbc, taskId, rows.getLong("base_version")));
                    var materials = SqliteCuratorRunStore.readMaterials(rows.getString("frozen_materials"));
                    var summaries = new ArrayList<SummaryMaterial>();
                    for (String id : materials.rolloutRequestIds()) {
                        RolloutRequest request = requireRequest(jdbc, id);
                        var workspace = db.requireSession(jdbc, request.range().sessionId()).workspace();
                        summaries.add(new SummaryMaterial(
                                request, workspace, findSummary(jdbc, id).orElseThrow()));
                    }
                    List<MemoryNote> notes = new ArrayList<>();
                    for (String id : materials.noteToolCallIds()) {
                        notes.add(findNote(jdbc, id).orElseThrow());
                    }
                    return Optional.of(new CurationContext(base, summaries, notes));
                }
            }
        });
    }

    /**
     * 读取待发布整理轮冻结的修改额度和已随请求呈现的材料。
     *
     * @param taskId 所属 Task
     * @param baselineVersion 整理基线版本
     * @return 发布校验依据，没有待发布整理时为空
     */
    @Override
    public Optional<CurationReview> pendingCurationReview(String taskId, long baselineVersion) {
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc().prepareStatement(
                    "SELECT settings_snapshot,review_progress FROM curator_runs WHERE task_id = ? AND base_version = ?"
                            + " AND publication_status = 'PENDING'")) {
                find.setString(1, taskId);
                find.setLong(2, baselineVersion);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(SqliteCuratorRunStore.readReview(rows.getString(1), rows.getString(2)));
                }
            }
        });
    }

    /**
     * 写入失败或无变化的发布结果。
     *
     * @param taskId 所属 Task
     * @param baselineVersion 整理基线版本
     * @param outcome 发布结局
     * @param reason 可用的原因
     */
    @Override
    public void endCurationPublication(String taskId, long baselineVersion, CurationPublicationOutcome outcome,
            String reason) {
        database.write(db -> {
            SqliteCuratorRunStore.finishPublication(db.jdbc(), taskId, baselineVersion, outcome.name(), reason, null);
            return null;
        });
    }

    /**
     * 在同一事务校验基线版本、保存完整快照与变更记录、推进当前版本，并更新材料标记。
     *
     * @param publication 基线、最终记忆、实际改动及本次处理的材料
     * @return 已发布的新版本，基线版本已经变化时为空
     * @throws NoSuchElementException Task、请求或笔记不存在
     * @throws IllegalArgumentException 最终记忆与改动不一致、材料不属于当前 Task 或内容不合法
     * @throws IllegalStateException 声明完成的 rollout 或笔记已处理
     */
    @Override
    public Optional<TaskSnapshot> publish(Publication publication) {
        Objects.requireNonNull(publication, "publication");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            TaskRow current = requireTask(jdbc, publication.taskId());
            if (current.currentVersion() != publication.expectedVersion()) {
                SqliteCuratorRunStore.finishPublication(jdbc, publication.taskId(), publication.expectedVersion(),
                        "STALE_BASE", null, null);
                return Optional.<TaskSnapshot>empty();
            }
            TaskVersionRow base = requireVersion(jdbc, publication.taskId(), current.currentVersion());
            List<String> requestIds = distinct(publication.completedRolloutIds(), "rollout 请求");
            List<RolloutRequest> requests = new ArrayList<>();
            for (String requestId : requestIds) {
                RolloutRequest request = requireRequest(jdbc, requestId);
                if (!request.taskId().equals(publication.taskId())) {
                    throw new IllegalArgumentException("rollout 请求不属于当前 Task: " + requestId);
                }
                if (request.completed()) {
                    throw new IllegalStateException("rollout 请求已完成: " + requestId);
                }
                if (findSummary(jdbc, requestId).isEmpty()) {
                    throw new IllegalArgumentException("rollout 请求尚无摘要: " + requestId);
                }
                requests.add(request);
            }
            List<String> incorporated = distinct(publication.incorporatedNoteIds(), "采用笔记");
            List<String> reviewed = distinct(publication.reviewedNoteIds(), "审阅笔记");
            Set<String> overlap = new HashSet<>(incorporated);
            overlap.retainAll(reviewed);
            if (!overlap.isEmpty()) {
                throw new IllegalArgumentException("笔记不能同时标记为采用和仅审阅: " + overlap);
            }
            for (String noteId : incorporated) {
                requirePendingNote(jdbc, publication.taskId(), noteId);
            }
            for (String noteId : reviewed) {
                requirePendingNote(jdbc, publication.taskId(), noteId);
            }
            validateMemory(publication.memory());
            List<MemoryItem> applied = TaskMemoryEditor.apply(base.memory(), publication.edits());
            if (!applied.equals(publication.memory())) {
                throw new IllegalArgumentException("发布记忆与显式改动不一致");
            }
            long version = base.version() + 1;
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
            List<HistoryRange> covered = coveredHistory(jdbc, publication.taskId());
            boolean contentChanged = !publication.memory().equals(base.memory());
            long contentVersion = contentChanged ? version : base.contentVersion();
            long order = db.nextCounter(jdbc, "task-version");
            insertVersion(db, jdbc, publication.taskId(), version, contentVersion, base.definition(),
                    publication.memory(), covered, publication.description(), publication.edits(), false,
                    contentChanged, order);
            advanceCurrentVersion(jdbc, publication.taskId(), base.version(), version);
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE task_memory_notes SET status = ?, reviewed_version = ? "
                            + "WHERE tool_call_id = ? AND task_id = ? AND status = ?")) {
                for (String noteId : incorporated) {
                    update.setString(1, NOTE_INCORPORATED);
                    update.setLong(2, version);
                    update.setString(3, noteId);
                    update.setString(4, publication.taskId());
                    update.setString(5, NOTE_PENDING);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("笔记未能纳入版本: " + noteId);
                    }
                }
                for (String noteId : reviewed) {
                    update.setString(1, NOTE_REVIEWED);
                    update.setLong(2, version);
                    update.setString(3, noteId);
                    update.setString(4, publication.taskId());
                    update.setString(5, NOTE_PENDING);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("笔记未能标记已审阅: " + noteId);
                    }
                }
            }
            SqliteCuratorRunStore.finishPublication(jdbc, publication.taskId(), publication.expectedVersion(),
                    "PUBLISHED", null, version);
            TaskSnapshot published = snapshot(requireVersion(jdbc, publication.taskId(), version));
            db.reachFault(CrashPoint.BEFORE_TASK_PUBLICATION_COMMIT, publication.taskId());
            return Optional.of(published);
        });
    }

    /**
     * 在没有新版本可发布时把已审阅但未采用的笔记标为已审阅。
     *
     * @param taskId 笔记所属 Task ID
     * @param expectedVersion 本轮冻结的基线版本
     * @param noteToolCallIds 本轮已审阅但未采用的笔记调用 ID
     * @return 当前版本仍等于基线且标记已提交时为 true
     */
    @Override
    public boolean markNotesReviewed(String taskId, long expectedVersion, List<String> noteToolCallIds) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(noteToolCallIds, "noteToolCallIds");
        List<String> ids = distinct(noteToolCallIds, "笔记");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            TaskRow current = requireTask(jdbc, taskId);
            if (current.currentVersion() != expectedVersion) {
                SqliteCuratorRunStore.finishPublication(jdbc, taskId, expectedVersion, "STALE_BASE", null, null);
                return false;
            }
            for (String noteId : ids) {
                requirePendingNote(jdbc, taskId, noteId);
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE task_memory_notes SET status = ?, reviewed_version = ? "
                            + "WHERE tool_call_id = ? AND task_id = ? AND status = ?")) {
                for (String noteId : ids) {
                    update.setString(1, NOTE_REVIEWED);
                    update.setLong(2, current.currentVersion());
                    update.setString(3, noteId);
                    update.setString(4, taskId);
                    update.setString(5, NOTE_PENDING);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalStateException("笔记未能标记已审阅: " + noteId);
                    }
                }
            }
            SqliteCuratorRunStore.finishPublication(jdbc, taskId, expectedVersion, "NO_CHANGE", null, null);
            return true;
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
                "INSERT INTO tasks(id, current_version, created_order) VALUES(?, 1, ?)")) {
            insert.setString(1, taskId);
            insert.setLong(2, order);
            insert.executeUpdate();
        }
        long versionOrder = db.nextCounter(jdbc, "task-version");
        insertVersion(db, jdbc, taskId, 1, 1, definition, List.of(), List.of(), "创建 Task", List.of(), true, true,
                versionOrder);
        return taskId;
    }

    /**
     * 写入一条不可变版本快照。
     *
     * @param db 提供计数器的数据库句柄
     * @param jdbc 事务连接
     * @param taskId Task ID
     * @param version 版本号
     * @param contentVersion 最近一次内容变化的版本号
     * @param definition 该版本冻结的定义
     * @param memory 该版本冻结的记忆
     * @param coveredHistory 该版本冻结的覆盖范围
     * @param description 变更说明
     * @param edits 实际改动
     * @param definitionChanged 是否修改定义
     * @param contentChanged 是否修改定义或记忆内容
     * @param order 创建顺序
     * @throws SQLException 写入失败
     */
    private static void insertVersion(SqliteDatabase db, Connection jdbc, String taskId, long version,
            long contentVersion, TaskDefinition definition, List<MemoryItem> memory,
            List<HistoryRange> coveredHistory, String description, List<MemoryEdit> edits,
            boolean definitionChanged, boolean contentChanged, long order) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO task_versions(task_id, version, content_version, goal, constraints, memory, "
                        + "covered_history, description, edits, definition_changed, content_changed, created_order) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, taskId);
            insert.setLong(2, version);
            insert.setLong(3, contentVersion);
            insert.setString(4, definition.goal());
            insert.setString(5, TaskJson.writeStrings(definition.constraints()));
            insert.setString(6, TaskJson.writeMemory(memory));
            insert.setString(7, TaskJson.writeRanges(coveredHistory));
            insert.setString(8, description);
            insert.setString(9, TaskJson.writeEdits(edits));
            insert.setInt(10, definitionChanged ? 1 : 0);
            insert.setInt(11, contentChanged ? 1 : 0);
            insert.setLong(12, order);
            insert.executeUpdate();
        }
    }

    /**
     * 推进 Task 当前版本指针。
     *
     * @param jdbc 事务连接
     * @param taskId Task ID
     * @param expected 期望的当前版本
     * @param version 新版本
     * @throws SQLException 更新失败
     */
    private static void advanceCurrentVersion(Connection jdbc, String taskId, long expected, long version)
            throws SQLException {
        try (PreparedStatement update = jdbc.prepareStatement(
                "UPDATE tasks SET current_version = ? WHERE id = ? AND current_version = ?")) {
            update.setLong(1, version);
            update.setString(2, taskId);
            update.setLong(3, expected);
            if (update.executeUpdate() != 1) {
                throw new IllegalStateException("Task 当前版本已经变化: " + taskId);
            }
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
                "SELECT id, current_version, created_order FROM tasks WHERE id = ?")) {
            find.setString(1, taskId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TaskRow(rows.getString("id"), rows.getLong("current_version"),
                        rows.getLong("created_order")));
            }
        }
    }

    /**
     * 按版本号查询不可变快照行。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @param version 版本号
     * @return 版本行
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 版本不存在
     */
    private static TaskVersionRow requireVersion(Connection jdbc, String taskId, long version) throws SQLException {
        return findVersionRow(jdbc, taskId, version)
                .orElseThrow(() -> new NoSuchElementException("Task " + taskId + " version " + version));
    }

    /**
     * 按版本号查询不可变快照行。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @param version 版本号
     * @return 版本行，不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<TaskVersionRow> findVersionRow(Connection jdbc, String taskId, long version)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM task_versions "
                + "WHERE task_id = ? AND version = ?")) {
            find.setString(1, taskId);
            find.setLong(2, version);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapVersion(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 读取 Task 的全部版本行。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按版本升序排列的版本行
     * @throws SQLException 查询失败
     */
    private static List<TaskVersionRow> allVersions(Connection jdbc, String taskId) throws SQLException {
        List<TaskVersionRow> versions = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT * FROM task_versions WHERE task_id = ? ORDER BY version")) {
            list.setString(1, taskId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    versions.add(mapVersion(rows));
                }
            }
        }
        return List.copyOf(versions);
    }

    /**
     * 从结果集还原版本行。
     *
     * @param rows 当前行
     * @return 版本行
     * @throws SQLException 列读取失败
     */
    private static TaskVersionRow mapVersion(ResultSet rows) throws SQLException {
        return new TaskVersionRow(rows.getString("task_id"), rows.getLong("version"),
                rows.getLong("content_version"),
                new TaskDefinition(rows.getString("goal"),
                        TaskJson.readStrings(rows.getString("constraints"))),
                TaskJson.readMemory(rows.getString("memory")),
                TaskJson.readRanges(rows.getString("covered_history")), rows.getString("description"),
                TaskJson.readEdits(rows.getString("edits")),
                rows.getInt("definition_changed") != 0, rows.getInt("content_changed") != 0);
    }

    /**
     * 组装 Task 快照。
     *
     * @param row 版本行
     * @return 已发布快照
     */
    private static TaskSnapshot snapshot(TaskVersionRow row) {
        return new TaskSnapshot(row.taskId(), row.version(), row.contentVersion(), row.definition(), row.memory(),
                row.coveredHistory());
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
                "SELECT * FROM task_rollout_requests WHERE task_id = ? AND completed = 0 ORDER BY created_order")) {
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
                "SELECT * FROM task_rollout_requests WHERE task_id = ? ORDER BY created_order")) {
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
     * 读取某个版本实际完成的 rollout 请求。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @param version 完成标记对应的版本
     * @return 按登记顺序排列的请求
     * @throws SQLException 查询失败
     */
    private static List<RolloutRequest> completedRequestsForVersion(Connection jdbc, String taskId, long version)
            throws SQLException {
        List<RolloutRequest> requests = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT * FROM task_rollout_requests WHERE task_id = ? AND completed = 1 AND completed_version = ? "
                        + "ORDER BY created_order")) {
            list.setString(1, taskId);
            list.setLong(2, version);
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
                rows.getLong("baseline_version"), rows.getInt("topic_budget_tokens"),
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
                "SELECT * FROM task_rollout_requests WHERE session_id = ? AND after_evidence_sequence = ? "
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
                "SELECT * FROM task_rollout_requests WHERE id = ?")) {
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
     * 读取待处理请求已保存的摘要。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @return 按请求登记顺序排列的摘要
     * @throws SQLException 查询失败
     */
    private static List<RolloutSummary> pendingSummaries(Connection jdbc, String taskId) throws SQLException {
        List<RolloutSummary> summaries = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT s.request_id AS request_id, s.items AS items FROM task_rollout_summaries s "
                        + "JOIN task_rollout_requests r ON s.request_id = r.id "
                        + "WHERE r.task_id = ? AND r.completed = 0 ORDER BY r.created_order")) {
            list.setString(1, taskId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    summaries.add(new RolloutSummary(rows.getString("request_id"),
                            TaskJson.readFacts(rows.getString("items"))));
                }
            }
        }
        return List.copyOf(summaries);
    }

    /**
     * 按请求 ID 查询摘要。
     *
     * @param jdbc 读取连接
     * @param requestId 请求 ID
     * @return 已保存摘要，尚不存在时为空
     * @throws SQLException 查询失败
     */
    private static Optional<RolloutSummary> findSummary(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT request_id, items FROM task_rollout_summaries WHERE request_id = ?")) {
            find.setString(1, requestId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RolloutSummary(rows.getString("request_id"),
                        TaskJson.readFacts(rows.getString("items"))));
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
                new MemoryFact(rows.getString("topic"), scope, rows.getString("text"), evidence));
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
     * 校验笔记属于当前 Task 且仍待处理。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @param toolCallId 笔记调用 ID
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 笔记不存在
     * @throws IllegalArgumentException 笔记不属于当前 Task
     * @throws IllegalStateException 笔记已处理
     */
    private static void requirePendingNote(Connection jdbc, String taskId, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT task_id, status FROM task_memory_notes WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Memory note " + toolCallId);
                }
                if (!rows.getString("task_id").equals(taskId)) {
                    throw new IllegalArgumentException("笔记不属于当前 Task: " + toolCallId);
                }
                if (!NOTE_PENDING.equals(rows.getString("status"))) {
                    throw new IllegalStateException("笔记已处理: " + toolCallId);
                }
            }
        }
    }

    /**
     * 读取某个版本实际采用的笔记调用 ID。
     *
     * @param jdbc 读取连接
     * @param taskId Task ID
     * @param version 版本号
     * @return 按处理顺序排列的笔记调用 ID
     * @throws SQLException 查询失败
     */
    private static List<String> incorporatedNotesForVersion(Connection jdbc, String taskId, long version)
            throws SQLException {
        List<String> notes = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT tool_call_id FROM task_memory_notes WHERE task_id = ? AND status = ? "
                        + "AND reviewed_version = ? ORDER BY created_order")) {
            list.setString(1, taskId);
            list.setString(2, NOTE_INCORPORATED);
            list.setLong(3, version);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    notes.add(rows.getString("tool_call_id"));
                }
            }
        }
        return List.copyOf(notes);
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
                + "SELECT evidence_sequence AS sequence FROM session_input_messages WHERE session_id = ? "
                + "UNION ALL SELECT v.evidence_sequence FROM model_replies v "
                + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                + " = q.id JOIN executor_runs r ON q.run_id = r.id "
                + "WHERE r.session_id = ? AND q.verification_id IS NULL "
                + "UNION ALL SELECT t.evidence_sequence FROM agent_tool_results t "
                + "JOIN agent_tool_calls c ON t.tool_call_id = c.id "
                + "JOIN model_replies v ON c.model_reply_id = v.id "
                + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                + " = q.id JOIN executor_runs r ON q.run_id = r.id "
                + "WHERE r.session_id = ? AND q.verification_id IS NULL "
                + "UNION ALL SELECT p.evidence_sequence FROM verifier_reports p "
                + "JOIN verifier_runs v ON p.verifier_run_id = v.id JOIN executor_runs r ON v.executor_run_id = r.id "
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
    private static MemoryFact normalizeNote(MemoryFact candidate, Path sessionWorkspace, long sourceSequence) {
        Optional<Path> workspace = candidate.scope().workspace().map(path -> {
            Path normalized = path.isAbsolute() ? path.normalize() : sessionWorkspace.resolve(path).normalize();
            if (!normalized.equals(sessionWorkspace)) {
                throw new IllegalArgumentException("笔记 Workspace 必须等于来源 Session 的 Workspace");
            }
            return normalized;
        });
        List<Long> evidence = new ArrayList<>(candidate.evidenceSequences());
        evidence.add(sourceSequence);
        return new MemoryFact(candidate.topic(), new Scope(workspace), candidate.text(), evidence);
    }

    /**
     * 校验最终记忆中的条目身份唯一。
     *
     * @param memory 最终记忆
     * @throws IllegalArgumentException 存在重复的主题和适用范围
     */
    private static void validateMemory(List<MemoryItem> memory) {
        Set<String> keys = new HashSet<>();
        for (MemoryItem item : memory) {
            String key = item.topic() + "\u0000" + item.scope();
            if (!keys.add(key)) {
                throw new IllegalArgumentException("Task 记忆存在重复条目: " + item.topic());
            }
        }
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
     * 保存 Task 当前指针。
     *
     * @param id Task ID
     * @param currentVersion 当前版本
     * @param createdOrder 创建顺序
     */
    private record TaskRow(String id, long currentVersion, long createdOrder) {
    }

    /**
     * 保存一个不可变版本。
     *
     * @param taskId Task ID
     * @param version 版本号
     * @param contentVersion 最近一次内容变化的版本号
     * @param definition 该版本定义
     * @param memory 该版本记忆
     * @param coveredHistory 该版本覆盖范围
     * @param description 变更说明
     * @param edits 实际改动
     * @param definitionChanged 是否修改定义
     * @param contentChanged 是否修改内容
     */
    private record TaskVersionRow(String taskId, long version, long contentVersion, TaskDefinition definition,
            List<MemoryItem> memory, List<HistoryRange> coveredHistory, String description, List<MemoryEdit> edits,
            boolean definitionChanged, boolean contentChanged) {
    }

    /**
     * 保存一条记忆笔记的来源。
     *
     * @param sessionId 来源 Session ID
     * @param taskId 来源 Session 的 Task ID
     * @param workspace 来源 Workspace
     * @param sourceSequence 原调用的助手回复证据序号
     */
    private record NoteSource(String sessionId, String taskId, Path workspace, long sourceSequence) {
    }
}
