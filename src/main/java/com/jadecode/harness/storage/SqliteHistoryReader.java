package com.jadecode.harness.storage;

import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.CommitLogJson.TurnView;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.VerificationRequested;
import com.jadecode.harness.storage.RunTimelineEvents.VerificationResult;
import com.jadecode.harness.storage.SqliteDatabase.ReplyRow;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.LineReadWindow;
import com.jadecode.harness.tool.ShellLogText;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;

/**
 * 基于 Xerial JDBC 的历史读取器，从已提交的 SQLite 记录组装 Session History、
 * 原始证据区间和快照游标，并按提交日志补读游标之后的已提交更新。
 * 每次读取使用互斥锁串行化的已提交视图。各方法的完整行为契约见 {@link HistoryReader}。
 */
public final class SqliteHistoryReader implements HistoryReader {

    /** 读取使用的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的历史读取器。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteHistoryReader(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 按 run、会话消息序号、模型请求位置和工具调用位置组织已提交的历史记录。
     *
     * @param sessionId 需要读取的会话 ID
     * @return 会话历史，会话不存在时为空
     */
    @Override
    public Optional<SessionHistory> readHistory(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            if (db.findSession(jdbc, sessionId).isEmpty()) {
                return Optional.<SessionHistory>empty();
            }
            return Optional.of(buildHistory(db, jdbc, sessionId, 0, Long.MAX_VALUE, false));
        });
    }

    /**
     * 按正式验收 ID 读取 Verifier 的独立模型历史。
     *
     * @param verificationId 正式验收 ID
     * @return 按请求位置排列的 Verifier 模型 turn
     * @throws NoSuchElementException 验收不存在
     */
    @Override
    public List<ModelTurn> readVerifierHistory(String verificationId) {
        Objects.requireNonNull(verificationId, "verificationId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement check = jdbc
                    .prepareStatement("SELECT COUNT(*) FROM verifier_runs WHERE id = ?")) {
                check.setString(1, verificationId);
                try (ResultSet rows = check.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) == 0) {
                        throw new NoSuchElementException("Verification " + verificationId);
                    }
                }
            }
            List<RequestFrame> frames = new ArrayList<>();
            try (PreparedStatement list = jdbc.prepareStatement(
                    "SELECT id AS request_id, run_id AS frame_run_id, turn_no AS frame_turn "
                            + "FROM " + SqliteDatabase.SESSION_TURNS + " WHERE verification_id = ? ORDER BY turn_no")) {
                list.setString(1, verificationId);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        frames.add(new RequestFrame(rows.getString("request_id"), rows.getString("frame_run_id"),
                                rows.getLong("frame_turn")));
                    }
                }
            }
            List<ModelTurn> turns = new ArrayList<>();
            for (RequestFrame frame : frames) {
                Optional<Evidence<StoredModelReply>> reply = db.findReply(jdbc, frame.requestId())
                        .map(row -> new Evidence<>(row.evidenceSequence(), row.reply()));
                List<Evidence<ToolResult>> results = resultsInRange(jdbc, frame.requestId(), 0, Long.MAX_VALUE);
                turns.add(new ModelTurn(frame.runId(), Optional.of(verificationId), frame.requestId(),
                        frame.turnNumber(), reply, results));
            }
            return turns;
        });
    }

    /**
     * 按历史顺序读取摘要覆盖端点之后登记的自动快照，只从各输入中提取对应消息。
     * 内容版本取自注入所关联的不可变 Task 版本。
     *
     * @param sessionId 自动注入所属的会话 ID
     * @param coveredThroughTurnId 排除的摘要覆盖端点，无摘要时为空
     * @return 以 Executor Turn ID 索引的已提交自动注入
     * @throws IllegalStateException 定位的快照消息不存在或读取失败
     */
    @Override
    public SequencedMap<String, TaskContextSnapshot> readTaskContextInjections(String sessionId,
            Optional<String> coveredThroughTurnId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(coveredThroughTurnId, "coveredThroughTurnId");
        return database.read(db -> {
            SequencedMap<String, TaskContextSnapshot> injections = new LinkedHashMap<>();
            try (PreparedStatement find = db.jdbc().prepareStatement("""
                    SELECT t.id, v.task_id, v.version AS task_version, v.content_version,
                        json_extract(t.input_snapshot,
                            '$.messages[' || json_extract(t.input_snapshot, '$.taskInjectionIndex') || ']') AS message
                    FROM executor_turns t
                    JOIN executor_runs r ON r.id = t.executor_run_id
                    JOIN task_versions v ON v.task_id = json_extract(message, '$.taskInjection.taskId')
                        AND v.version = json_extract(message, '$.taskInjection.version')
                    WHERE json_extract(t.input_snapshot, '$.taskInjectionIndex') IS NOT NULL
                        AND r.session_id = ? AND (? IS NULL OR (r.run_no, t.turn_no) > (
                        SELECT br.run_no, b.turn_no FROM executor_turns b
                        JOIN executor_runs br ON br.id = b.executor_run_id
                        WHERE b.id = ? AND br.session_id = r.session_id
                    ))
                    ORDER BY r.run_no, t.turn_no
                    """)) {
                find.setString(1, sessionId);
                find.setString(2, coveredThroughTurnId.orElse(null));
                find.setString(3, coveredThroughTurnId.orElse(null));
                try (ResultSet rows = find.executeQuery()) {
                    while (rows.next()) {
                        String turnId = rows.getString("id");
                        String message = rows.getString("message");
                        if (message == null) {
                            throw new IllegalStateException("Task 注入定位的消息不存在: " + turnId);
                        }
                        injections.put(turnId, new TaskContextSnapshot(rows.getString("task_id"),
                                rows.getLong("task_version"), rows.getLong("content_version"),
                                ModelJson.readMessage(message)));
                    }
                }
            }
            return Collections.unmodifiableSequencedMap(injections);
        });
    }

    /**
     * 读取同一会话中证据序号大于下界且小于等于上界的原始证据。
     *
     * @param sessionId 证据所属的会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界，零表示从首条证据开始
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 区间内的历史，会话不存在时为空，区间内无证据时返回空历史
     * @throws IllegalArgumentException 下界小于零，或上界小于下界
     */
    @Override
    public Optional<SessionHistory> readHistoryRange(String sessionId, long afterEvidenceSequence,
            long throughEvidenceSequence) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (afterEvidenceSequence < 0 || throughEvidenceSequence < afterEvidenceSequence) {
            throw new IllegalArgumentException("证据区间无效: " + afterEvidenceSequence + " " + throughEvidenceSequence);
        }
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            if (db.findSession(jdbc, sessionId).isEmpty()) {
                return Optional.<SessionHistory>empty();
            }
            return Optional.of(buildHistory(db, jdbc, sessionId, afterEvidenceSequence, throughEvidenceSequence,
                    true));
        });
    }

    /**
     * 读取一次模型请求的输入快照与已保存的实测输入量。
     *
     * @param requestId 模型请求 ID
     * @return 输入快照与可用的实测用量，请求不存在时为空
     */
    @Override
    public Optional<MeasuredInput> readMeasuredInput(String requestId) {
        Objects.requireNonNull(requestId, "requestId");
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc().prepareStatement(
                    """
                            WITH turn_input(id, input_snapshot) AS (
                                SELECT id, input_snapshot FROM executor_turns WHERE id = ?
                                UNION ALL SELECT id, input_snapshot FROM verifier_turns WHERE id = ?
                                UNION ALL SELECT id, input_snapshot FROM curator_turns WHERE id = ?
                            )
                            SELECT q.input_snapshot, v.input_tokens FROM turn_input q LEFT JOIN model_replies v
                                ON v.executor_turn_id = q.id OR v.verifier_turn_id = q.id OR v.curator_turn_id = q.id
                            """)) {
                find.setString(1, requestId);
                find.setString(2, requestId);
                find.setString(3, requestId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    Optional<Integer> inputTokens = Optional.empty();
                    int tokens = rows.getInt("input_tokens");
                    if (!rows.wasNull()) {
                        inputTokens = Optional.of(tokens);
                    }
                    return Optional.of(new MeasuredInput(ModelJson.readInput(rows.getString("input_snapshot")),
                            inputTokens));
                }
            }
        });
    }

    /**
     * 根据原 Tool Call 的持久 ID 读取已经保存的完整结果。
     *
     * @param toolCallId Harness 分配的持久 Tool Call ID
     * @return 完整结果，调用尚无已提交结果或调用不存在时为空
     */
    @Override
    public Optional<ToolResult> readToolResult(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return database.read(db -> db.findToolResult(db.jdbc(), toolCallId));
    }

    /**
     * 在同一 SQLite 视图校验 Shell 结果的来源和所属历史，再按实际日志行生成一页。
     *
     * @param sessionId 当前 Executor 的 Session，Verifier 同时校验验收所属 Session
     * @param verificationId 当前验收标识，Executor 为空
     * @param logId Shell 持久调用标识
     * @param window 读取位置和行数
     * @param excerptChars 单页回执字符额度
     * @return 日志页，日志不存在或超出角色历史时为空
     */
    @Override
    public Optional<String> readPage(String sessionId, Optional<String> verificationId, String logId,
            LineReadWindow window, int excerptChars) {
        return database.read(db -> {
            try (PreparedStatement query = db.jdbc().prepareStatement("""
                    SELECT t.output FROM agent_tool_results t
                    JOIN agent_tool_calls c ON c.id=t.tool_call_id
                    JOIN model_replies r ON r.id=c.model_reply_id
                    LEFT JOIN executor_turns et ON et.id=r.executor_turn_id
                    LEFT JOIN executor_runs er ON er.id=et.executor_run_id
                    LEFT JOIN verifier_turns vt ON vt.id=r.verifier_turn_id
                    LEFT JOIN verifier_runs vr ON vr.id=vt.verifier_run_id
                    WHERE t.tool_call_id=? AND c.tool_name='shell' AND t.exit_code IS NOT NULL
                      AND ((? IS NULL AND er.session_id=?) OR (vr.id=? AND vr.session_id=?))
                    """)) {
                query.setString(1, logId);
                query.setString(2, verificationId.orElse(null));
                query.setString(3, sessionId);
                query.setString(4, verificationId.orElse(null));
                query.setString(5, sessionId);
                try (ResultSet rows = query.executeQuery()) {
                    return rows.next()
                            ? Optional.of(ShellLogText.readPage(logId, rows.getString(1), window, excerptChars))
                            : Optional.empty();
                }
            }
        });
    }

    /**
     * 在同一个已提交的读取位置上取得 History、最近受理 run 的状态和回放游标。
     *
     * @param sessionId 需要创建快照的会话 ID
     * @return 一致快照，会话不存在时为空
     */
    @Override
    public Optional<HistorySnapshot> readSnapshot(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            if (db.findSession(jdbc, sessionId).isEmpty()) {
                return Optional.<HistorySnapshot>empty();
            }
            SessionHistory history = buildHistory(db, jdbc, sessionId, 0, Long.MAX_VALUE, false);
            Optional<Run> latestRun = Optional.empty();
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT * FROM executor_runs WHERE session_id = ? ORDER BY run_no DESC LIMIT 1")) {
                find.setString(1, sessionId);
                try (ResultSet rows = find.executeQuery()) {
                    if (rows.next()) {
                        latestRun = Optional.of(SqliteDatabase.mapRun(rows));
                    }
                }
            }
            ReplayCursor cursor = new ReplayCursor(sessionId, db.currentSessionCommitPosition(jdbc, sessionId));
            return Optional.of(new HistorySnapshot(readTimelineEvents(jdbc, cursor, history), latestRun, cursor));
        });
    }

    /**
     * 读取快照游标覆盖的运行节点，保持与随后补读的范围衔接。
     *
     * @param jdbc 快照正在使用的连接
     * @param cursor 快照覆盖的最后提交位置
     * @param history 同一位置上的 run、消息和 Executor turn
     * @return 同一位置上的完整运行时间线
     * @throws SQLException 查询提交日志失败
     */
    private RunTimelineEvents readTimelineEvents(Connection jdbc, ReplayCursor cursor, SessionHistory history)
            throws SQLException {
        TimelineEventGroup group = new TimelineEventGroup();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT record_kind, record_json FROM session_replay_entries WHERE session_id = ?"
                        + " AND commit_position <= ? AND record_kind IN (?, ?, ?) ORDER BY commit_position")) {
            list.setString(1, cursor.sessionId());
            list.setLong(2, cursor.commitPosition());
            list.setString(3, CommitLogJson.TASK_CONTEXT_WAIT_KIND);
            list.setString(4, CommitLogJson.VERIFICATION_REQUESTED_KIND);
            list.setString(5, CommitLogJson.VERIFICATION_RESULT_KIND);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    group.add(rows.getString("record_kind"), rows.getString("record_json"));
                }
            }
        }
        return group.view(history.runs(), history.messages(), history.turns());
    }

    /**
     * 补读指定游标之后已经提交的会话更新，直到本次读取的提交位置。
     *
     * @param after 该会话的快照或前一次更新提供的排他游标
     * @return 游标之后的已提交更新，尚无新更新时返回空列表
     * @throws NoSuchElementException 游标对应的会话不存在
     * @throws IllegalArgumentException 游标位置超出该会话当前可读的范围
     */
    @Override
    public List<CommittedUpdate> readUpdatesAfter(ReplayCursor after) {
        Objects.requireNonNull(after, "after");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            String sessionId = after.sessionId();
            if (db.findSession(jdbc, sessionId).isEmpty()) {
                throw new NoSuchElementException("Session " + sessionId);
            }
            long current = db.currentSessionCommitPosition(jdbc, sessionId);
            if (after.commitPosition() < 0 || after.commitPosition() > current) {
                throw new IllegalArgumentException("游标位置超出该会话当前可读的范围: " + after.commitPosition());
            }
            Map<Long, UpdateGroup> groups = new LinkedHashMap<>();
            try (PreparedStatement list = jdbc.prepareStatement(
                    "SELECT commit_position, record_kind, record_id, record_json FROM session_replay_entries "
                            + "WHERE session_id = ? AND commit_position > ? "
                            + "ORDER BY commit_position, record_kind, record_id")) {
                list.setString(1, sessionId);
                list.setLong(2, after.commitPosition());
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        long position = rows.getLong("commit_position");
                        UpdateGroup group = groups.computeIfAbsent(position, key -> new UpdateGroup());
                        String kind = rows.getString("record_kind");
                        String json = rows.getString("record_json");
                        if (CommitLogJson.RUN_KIND.equals(kind)) {
                            group.runs.add(CommitLogJson.readRunView(json));
                        } else if (CommitLogJson.MESSAGE_KIND.equals(kind)) {
                            group.messages.add(CommitLogJson.readMessageView(json));
                        } else if (CommitLogJson.MODEL_TURN_KIND.equals(kind)) {
                            group.turns.add(CommitLogJson.readTurnView(json));
                        } else {
                            group.timelineEvents.add(kind, json);
                        }
                    }
                }
            }
            List<CommittedUpdate> updates = new ArrayList<>();
            for (Map.Entry<Long, UpdateGroup> entry : groups.entrySet()) {
                UpdateGroup group = entry.getValue();
                group.runs.sort(Comparator.comparingLong(Run::number));
                group.messages.sort(Comparator.comparingLong(message -> message.value().number()));
                group.turns.sort(Comparator.comparingLong(TurnView::runNumber)
                        .thenComparingLong(view -> view.turn().turnNumber()));
                RunTimelineEvents changes = group.timelineEvents.view(group.runs, group.messages,
                        group.turns.stream().map(TurnView::turn).toList());
                updates.add(new CommittedUpdate(new ReplayCursor(sessionId, entry.getKey()), changes));
            }
            return updates;
        });
    }

    /**
     * 按证据范围组装会话历史。
     *
     * @param db 提供共享查询设施的数据句柄
     * @param jdbc 读取使用的连接
     * @param sessionId 读取的会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @param evidenceScoped 为 true 时只返回区间内证据所属的 run 和 turn，否则返回会话全部 run 和 turn
     * @return 组装完成的会话历史
     * @throws SQLException 查询失败
     */
    private SessionHistory buildHistory(SqliteDatabase db, Connection jdbc, String sessionId,
            long afterEvidenceSequence, long throughEvidenceSequence, boolean evidenceScoped) throws SQLException {
        List<Run> runs = evidenceScoped
                ? runsOwningEvidence(jdbc, sessionId, afterEvidenceSequence, throughEvidenceSequence)
                : runsOfSession(jdbc, sessionId);
        List<Evidence<SessionMessage>> messages = messagesInRange(jdbc, sessionId, afterEvidenceSequence,
                throughEvidenceSequence);
        List<ModelTurn> turns = executorTurns(db, jdbc, sessionId, afterEvidenceSequence, throughEvidenceSequence,
                evidenceScoped);
        return new SessionHistory(runs, messages, turns);
    }

    /**
     * 读取会话的全部已提交 run，按 run 序号排列。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @return 该会话全部 run 的状态
     * @throws SQLException 查询失败
     */
    private List<Run> runsOfSession(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement list = jdbc
                .prepareStatement("SELECT * FROM executor_runs WHERE session_id = ? ORDER BY run_no")) {
            list.setString(1, sessionId);
            try (ResultSet rows = list.executeQuery()) {
                List<Run> runs = new ArrayList<>();
                while (rows.next()) {
                    runs.add(SqliteDatabase.mapRun(rows));
                }
                return runs;
            }
        }
    }

    /**
     * 读取在区间内拥有会话消息或 Executor 执行证据的 run，按 run 序号排列。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 区间内证据所属 run 的状态
     * @throws SQLException 查询失败
     */
    private List<Run> runsOwningEvidence(Connection jdbc, String sessionId, long afterEvidenceSequence,
            long throughEvidenceSequence) throws SQLException {
        String query = "SELECT DISTINCT r.* FROM executor_runs r WHERE r.session_id = ? AND r.id IN ("
                + "SELECT m.original_executor_run_id FROM session_input_messages m "
                + "WHERE m.session_id = ? AND m.evidence_sequence > ? AND m.evidence_sequence <= ? "
                + "UNION SELECT q.run_id FROM model_replies v "
                + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                + " = q.id JOIN executor_runs rq ON q.run_id = rq.id "
                + "WHERE rq.session_id = ? AND q.verification_id IS NULL "
                + "AND v.evidence_sequence > ? AND v.evidence_sequence <= ? "
                + "UNION SELECT q.run_id FROM agent_tool_results t "
                + "JOIN agent_tool_calls c ON t.tool_call_id = c.id "
                + "JOIN model_replies v ON c.model_reply_id = v.id "
                + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID
                + " = q.id JOIN executor_runs rr ON q.run_id = rr.id "
                + "WHERE rr.session_id = ? AND q.verification_id IS NULL "
                + "AND t.evidence_sequence > ? AND t.evidence_sequence <= ?) "
                + "ORDER BY r.run_no";
        try (PreparedStatement list = jdbc.prepareStatement(query)) {
            list.setString(1, sessionId);
            list.setString(2, sessionId);
            list.setLong(3, afterEvidenceSequence);
            list.setLong(4, throughEvidenceSequence);
            list.setString(5, sessionId);
            list.setLong(6, afterEvidenceSequence);
            list.setLong(7, throughEvidenceSequence);
            list.setString(8, sessionId);
            list.setLong(9, afterEvidenceSequence);
            list.setLong(10, throughEvidenceSequence);
            try (ResultSet rows = list.executeQuery()) {
                List<Run> runs = new ArrayList<>();
                while (rows.next()) {
                    runs.add(SqliteDatabase.mapRun(rows));
                }
                return runs;
            }
        }
    }

    /**
     * 读取证据区间内的会话消息，按会话消息序号排列。
     *
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 区间内的消息及其证据序号
     * @throws SQLException 查询失败
     */
    private List<Evidence<SessionMessage>> messagesInRange(Connection jdbc, String sessionId,
            long afterEvidenceSequence, long throughEvidenceSequence) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT * FROM session_input_messages WHERE session_id = ? AND evidence_sequence > ? "
                        + "AND evidence_sequence <= ? ORDER BY message_no")) {
            list.setString(1, sessionId);
            list.setLong(2, afterEvidenceSequence);
            list.setLong(3, throughEvidenceSequence);
            try (ResultSet rows = list.executeQuery()) {
                List<Evidence<SessionMessage>> messages = new ArrayList<>();
                while (rows.next()) {
                    SqliteDatabase.MessageRow row = SqliteDatabase.mapMessageRow(rows);
                    messages.add(new Evidence<>(row.evidenceSequence(), row.message()));
                }
                return messages;
            }
        }
    }

    /**
     * 组装会话的 Executor 模型 turn，按 run 序号和请求位置排列。
     *
     * @param db 提供共享查询设施的数据句柄
     * @param jdbc 读取使用的连接
     * @param sessionId 会话 ID
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @param evidenceScoped 为 true 时只返回区间内拥有证据的 turn，否则返回全部 turn
     * @return 组装完成的模型 turn 列表
     * @throws SQLException 查询失败
     */
    private List<ModelTurn> executorTurns(SqliteDatabase db, Connection jdbc, String sessionId,
            long afterEvidenceSequence, long throughEvidenceSequence, boolean evidenceScoped) throws SQLException {
        List<RequestFrame> frames = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT q.id AS request_id, q.run_id AS frame_run_id, q.turn_no AS frame_turn "
                        + "FROM " + SqliteDatabase.SESSION_TURNS + " q JOIN executor_runs r ON q.run_id = r.id "
                        + "WHERE r.session_id = ? AND q.verification_id IS NULL ORDER BY r.run_no, q.turn_no")) {
            list.setString(1, sessionId);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    frames.add(new RequestFrame(rows.getString("request_id"), rows.getString("frame_run_id"),
                            rows.getLong("frame_turn")));
                }
            }
        }
        List<ModelTurn> turns = new ArrayList<>();
        for (RequestFrame frame : frames) {
            Optional<Evidence<StoredModelReply>> reply = Optional.empty();
            Optional<ReplyRow> replyRow = db.findReply(jdbc, frame.requestId());
            if (replyRow.isPresent()
                    && inRange(replyRow.get().evidenceSequence(), afterEvidenceSequence, throughEvidenceSequence)) {
                ReplyRow row = replyRow.get();
                reply = Optional.of(new Evidence<>(row.evidenceSequence(), row.reply()));
            }
            List<Evidence<ToolResult>> results = resultsInRange(jdbc, frame.requestId(), afterEvidenceSequence,
                    throughEvidenceSequence);
            if (evidenceScoped && reply.isEmpty() && results.isEmpty()) {
                continue;
            }
            turns.add(new ModelTurn(frame.runId(), Optional.empty(), frame.requestId(), frame.turnNumber(), reply,
                    results));
        }
        return turns;
    }

    /**
     * 读取一个模型请求在证据区间内的工具结果，按原批次中的调用位置排列。
     *
     * @param jdbc 读取使用的连接
     * @param requestId 模型请求 ID
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 区间内的工具结果及其证据序号
     * @throws SQLException 查询失败
     */
    private List<Evidence<ToolResult>> resultsInRange(Connection jdbc, String requestId,
            long afterEvidenceSequence, long throughEvidenceSequence) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT t.* FROM agent_tool_results t JOIN agent_tool_calls c ON t.tool_call_id = c.id "
                        + "JOIN model_replies v ON c.model_reply_id = v.id "
                        + "WHERE " + SqliteDatabase.REPLY_TURN_ID
                        + " = ? AND t.evidence_sequence > ? AND t.evidence_sequence <= ? "
                        + "ORDER BY c.block_index")) {
            list.setString(1, requestId);
            list.setLong(2, afterEvidenceSequence);
            list.setLong(3, throughEvidenceSequence);
            try (ResultSet rows = list.executeQuery()) {
                List<Evidence<ToolResult>> results = new ArrayList<>();
                while (rows.next()) {
                    results.add(new Evidence<>(rows.getLong("evidence_sequence"),
                            SqliteDatabase.mapToolResult(rows)));
                }
                return results;
            }
        }
    }

    /**
     * 判断证据序号是否落在读取区间内。
     *
     * @param sequence 待检查的证据序号
     * @param afterEvidenceSequence 排除的证据序号下界
     * @param throughEvidenceSequence 包含的证据序号上界
     * @return 序号大于下界且不超过上界时为 true
     */
    private boolean inRange(long sequence, long afterEvidenceSequence, long throughEvidenceSequence) {
        return sequence > afterEvidenceSequence && sequence <= throughEvidenceSequence;
    }

    /**
     * 保存一个 Executor 模型请求的读取位置。
     *
     * @param requestId 模型请求 ID
     * @param runId 请求归属的 run ID
     * @param turnNumber 模型请求在该 run 内的位置
     */
    private record RequestFrame(String requestId, String runId, long turnNumber) {
    }

    /**
     * 按提交位置暂存一次提交的各记录视图。
     */
    private static final class UpdateGroup {

        /** 该次提交新增或更新的 run 视图。 */
        private final List<Run> runs = new ArrayList<>();

        /** 该次提交新增或更新的会话消息视图。 */
        private final List<Evidence<SessionMessage>> messages = new ArrayList<>();

        /** 该次提交新增或更新的模型 turn 视图。 */
        private final List<TurnView> turns = new ArrayList<>();

        /** 该次提交新增的运行节点。 */
        private final TimelineEventGroup timelineEvents = new TimelineEventGroup();
    }

    /** 收集同一读取范围中的 Task 等待及验收节点。 */
    private static final class TimelineEventGroup {

        /** 已解码的等待结果。 */
        private final List<TaskContextWait> waits = new ArrayList<>();

        /** 已解码的验收请求。 */
        private final List<VerificationRequested> requested = new ArrayList<>();

        /** 已解码的验收结果。 */
        private final List<VerificationResult> results = new ArrayList<>();

        /**
         * 按日志记录种类将一条数据加入对应列表。
         *
         * @param kind 日志中的记录种类
         * @param json 已提交的节点 JSON
         * @throws IllegalStateException 记录种类未知或 JSON 无法解析
         */
        private void add(String kind, String json) {
            switch (kind) {
                case CommitLogJson.TASK_CONTEXT_WAIT_KIND ->
                    waits.add(CommitLogJson.readTimelineEvent(json, TaskContextWait.class));
                case CommitLogJson.VERIFICATION_REQUESTED_KIND ->
                    requested.add(CommitLogJson.readTimelineEvent(json, VerificationRequested.class));
                case CommitLogJson.VERIFICATION_RESULT_KIND ->
                    results.add(CommitLogJson.readTimelineEvent(json, VerificationResult.class));
                default -> throw new IllegalStateException("提交日志含未知记录种类: " + kind);
            }
        }

        /**
         * 将已读取的 Task 等待和验收节点与业务 History 视图放入同一时间线。
         *
         * @param runs 同一范围的 run 视图
         * @param messages 同一范围的消息
         * @param turns 同一范围的 Executor 模型 turn
         * @return 按记录种类保存的不可变回放内容
         */
        private RunTimelineEvents view(List<Run> runs, List<Evidence<SessionMessage>> messages, List<ModelTurn> turns) {
            return new RunTimelineEvents(runs, messages, turns, waits, requested, results);
        }
    }
}
