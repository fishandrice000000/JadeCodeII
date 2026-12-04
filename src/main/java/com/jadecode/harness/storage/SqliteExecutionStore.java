package com.jadecode.harness.storage;

import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.SqliteDatabase.MessageRow;
import com.jadecode.harness.storage.SqliteDatabase.RunRow;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskContextSnapshot.Injection;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 基于 Xerial JDBC 的执行存储实现，把受理、资格、模型断点和工具断点写入本地 SQLite。
 * 会话、run 和会话消息的持久身份由存储按递增计数器分配，模型请求、回复、调用和 Sandbox 的身份由调用方提供并复核唯一。
 * 每个写操作是一个短事务；改动回放记录的提交同时追加该会话的提交位置与记录视图，
 * 供 {@link SqliteHistoryReader} 按游标补读。各方法的完整行为契约见 {@link ExecutionStore}。
 */
public final class SqliteExecutionStore implements ExecutionStore {

    /** 存储写入的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的执行存储。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteExecutionStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 将已匹配的编辑计划写入调用对应的 SQLite 行，保留首次提交的摘要。
     *
     * @param toolCallId 编辑调用标识
     * @param intent 当前编辑计划
     * @throws IllegalStateException 存储失败或同一调用已关联不同计划
     */
    @Override
    public void save(String toolCallId, Intent intent) {
        database.write(db -> {
            try (PreparedStatement insert = db.jdbc().prepareStatement("""
                    INSERT INTO file_edit_intents(tool_call_id, path, original_sha256, result_sha256)
                    VALUES (?, ?, ?, ?) ON CONFLICT(tool_call_id) DO NOTHING
                    """)) {
                insert.setString(1, toolCallId);
                insert.setString(2, intent.path());
                insert.setString(3, intent.originalSha256());
                insert.setString(4, intent.resultSha256());
                if (insert.executeUpdate() == 0 && !findEdit(db.jdbc(), toolCallId).orElseThrow().equals(intent)) {
                    throw new IllegalStateException("编辑计划与已提交记录不同: " + toolCallId);
                }
            }
            return null;
        });
    }

    /**
     * 读取编辑调用在写盘前已提交的计划。
     *
     * @param toolCallId 编辑调用标识
     * @return 已提交的计划，尚未登记时为空
     */
    @Override
    public Optional<Intent> find(String toolCallId) {
        return database.read(db -> findEdit(db.jdbc(), toolCallId));
    }

    /**
     * 在当前事务读取同一调用的计划。
     *
     * @param jdbc 当前数据库连接
     * @param toolCallId 编辑调用标识
     * @return 已提交的计划，缺少记录时为空
     * @throws SQLException 查询或读取字段失败
     */
    private static Optional<Intent> findEdit(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement query = jdbc.prepareStatement(
                "SELECT path, original_sha256, result_sha256 FROM file_edit_intents WHERE tool_call_id=?")) {
            query.setString(1, toolCallId);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(new Intent(rows.getString(1), rows.getString(2), rows.getString(3)))
                        : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询 Session。
     *
     * @param sessionId 会话 ID
     * @return 已提交的 Session，找不到该 ID 时为空
     */
    @Override
    public Optional<Session> findSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return database.read(db -> db.findSession(db.jdbc(), sessionId));
    }

    /**
     * 列出已有会话及其当前 Task 归属，按会话 ID 升序排列。
     *
     * @return 已提交的会话列表，没有会话时返回空列表
     */
    @Override
    public List<Session> listSessions() {
        return database.read(db -> {
            List<Session> sessions = new ArrayList<>();
            try (PreparedStatement list = db.jdbc().prepareStatement("SELECT * FROM sessions ORDER BY id");
                    ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    sessions.add(SqliteDatabase.mapSession(rows));
                }
            }
            return sessions;
        });
    }

    /**
     * 读取同一提交位置的 run 状态、Executor 回复额度和待处理的中止意图。
     *
     * @param runId run ID
     * @return 当前进度，找不到该 ID 时为空
     */
    @Override
    public Optional<RunProgress> findRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> db.findRunRow(db.jdbc(), runId)
                .map(row -> new RunProgress(row.run(), row.replyLimit(), row.abortIntent())));
    }

    /**
     * 按会话和客户端请求 ID 去重，在同一事务保存所属 run、原消息、用户指定的目标版本和回执。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端分配的消息请求 ID
     * @param body 用户提交的正文
     * @param executorReplyLimit 新建 run 时使用的正数回复额度
     * @return 已受理的回执或请求 ID 冲突
     * @throws NoSuchElementException 会话不存在
     * @throws IllegalArgumentException 目标命令缺少正文，或需要新建 run 且回复额度小于一
     */
    @Override
    public MessageAcceptance acceptUserMessage(String sessionId, String requestId, String body,
            int executorReplyLimit) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(body, "body");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            db.requireSession(jdbc, sessionId);
            Optional<SessionMessage> known = db.findUserMessageByRequest(jdbc, sessionId, requestId);
            if (known.isPresent()) {
                SessionMessage original = known.get();
                if (original.body().equals(body)) {
                    return new MessageReceipt(original.id(), original.originalRunId());
                }
                return new RequestConflict();
            }
            Optional<String> goalBody = goalBody(body);
            Optional<Run> unfinished = db.findUnfinishedRun(jdbc, sessionId);
            String runId;
            Run createdRun = null;
            if (unfinished.isPresent()) {
                runId = unfinished.get().id();
            } else {
                if (executorReplyLimit < 1) {
                    throw new IllegalArgumentException("Executor reply limit must be positive");
                }
                runId = "run-" + db.nextCounter(jdbc, "run");
                createdRun = insertQueuedRun(db, jdbc, sessionId, runId, executorReplyLimit);
            }
            String messageId = "message-" + db.nextCounter(jdbc, "message");
            long evidenceSequence = db.nextCounter(jdbc, "evidence-sequence");
            SessionMessage message = insertMessage(jdbc, messageId, sessionId, runId,
                    nextMessageNumber(jdbc, sessionId), SessionMessage.Source.USER, body, Optional.of(requestId),
                    Optional.empty(), evidenceSequence);
            if (goalBody.isPresent()) {
                try (PreparedStatement update = jdbc.prepareStatement("""
                        UPDATE session_input_messages
                        SET goal_revision = (SELECT coalesce(max(goal_revision), 0) + 1
                            FROM session_input_messages WHERE original_executor_run_id = ?), goal_body = ?
                        WHERE id = ?
                        """)) {
                    update.setString(1, runId);
                    update.setString(2, goalBody.orElseThrow());
                    update.setString(3, messageId);
                    update.executeUpdate();
                }
            }
            long position = db.nextSessionCommitPosition(jdbc, sessionId);
            if (createdRun != null) {
                db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.RUN_KIND, runId,
                        CommitLogJson.writeRunView(createdRun));
            }
            db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MESSAGE_KIND, message.id(),
                    CommitLogJson.writeMessageView(evidenceSequence, message));
            return new MessageReceipt(messageId, runId);
        });
    }

    /**
     * 识别从消息开头独立出现的 /goal，移除命令和一个分隔空白，保留余下的多行正文。
     *
     * @param body 用户提交的完整消息
     * @return 目标正文，普通消息返回空值
     * @throws IllegalArgumentException 目标命令没有非空白正文
     */
    private static Optional<String> goalBody(String body) {
        String command = "/goal";
        if (!body.startsWith(command)) {
            return Optional.empty();
        }
        int end = command.length();
        if (body.length() == end) {
            throw new IllegalArgumentException("/goal 需要目标正文");
        }
        if (!Character.isWhitespace(body.charAt(end))) {
            return Optional.empty();
        }
        // CRLF 是一个换行分隔符，正文中其余换行和缩进原样保存。
        int start = body.startsWith("\r\n", end) ? end + 2 : end + 1;
        String goal = body.substring(start);
        if (goal.isBlank()) {
            throw new IllegalArgumentException("/goal 需要目标正文");
        }
        return Optional.of(goal);
    }

    /**
     * 将 Harness 生成的输入保存到指定的未结束 run。
     *
     * @param runId 输入指向的 run ID
     * @param body Harness 提供的正文
     * @return 已提交的消息，run 已终结时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<SessionMessage> appendHarnessMessage(String runId, String body) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(body, "body");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run.Status status = row.run().status();
            if (status != Run.Status.QUEUED && status != Run.Status.RUNNING) {
                return Optional.<SessionMessage>empty();
            }
            return Optional.of(appendHarnessMessage(db, jdbc, row, body));
        });
    }

    /**
     * 在当前事务中追加一条 Harness 消息，并登记 Session 回放视图。
     * 调用方负责确认 run 允许接收消息；本方法不自行开始事务。
     *
     * @param db 提供共享设施的数据句柄
     * @param jdbc 事务使用的连接
     * @param row 消息所属 run 的持久化行
     * @param body Harness 提供的正文
     * @return 已提交的消息
     * @throws SQLException 消息写入失败
     */
    static SessionMessage appendHarnessMessage(SqliteDatabase db, Connection jdbc, RunRow row, String body)
            throws SQLException {
        String runId = row.run().id();
        String sessionId = row.run().sessionId();
        String messageId = "message-" + db.nextCounter(jdbc, "message");
        long evidenceSequence = db.nextCounter(jdbc, "evidence-sequence");
        SessionMessage message = insertMessage(jdbc, messageId, sessionId, runId,
                nextMessageNumber(jdbc, sessionId), SessionMessage.Source.HARNESS, body, Optional.empty(),
                Optional.empty(), evidenceSequence);
        long position = db.nextSessionCommitPosition(jdbc, sessionId);
        db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MESSAGE_KIND, message.id(),
                CommitLogJson.writeMessageView(evidenceSequence, message));
        return message;
    }

    /**
     * 按会话消息序号读取 Executor 下一次新模型请求可纳入的消息。
     *
     * @param runId Executor 正在组装新模型请求的 run ID
     * @return 仍待纳入的消息，保留各自的原始归属
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public List<SessionMessage> readPendingExecutorMessages(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            List<SessionMessage> pending = new ArrayList<>();
            try (PreparedStatement current = jdbc.prepareStatement(
                    "SELECT * FROM session_input_messages WHERE original_executor_run_id = ? "
                            + "AND included_executor_turn_id IS NULL ORDER BY message_no")) {
                current.setString(1, runId);
                try (ResultSet rows = current.executeQuery()) {
                    while (rows.next()) {
                        pending.add(SqliteDatabase.mapMessage(rows));
                    }
                }
            }
            try (PreparedStatement carried = jdbc.prepareStatement(
                    "SELECT m.* FROM session_input_messages m JOIN executor_runs r ON m.original_executor_run_id = r.id "
                            + "WHERE m.session_id = ? AND m.source = 'USER' "
                            + "AND m.goal_revision IS NULL AND m.included_executor_turn_id IS NULL AND r.status = 'ABORTED' "
                            + "AND m.original_executor_run_id <> ? AND m.message_no > (SELECT MIN(c.message_no) "
                            + "FROM session_input_messages c WHERE c.original_executor_run_id = m.original_executor_run_id) "
                            + "ORDER BY m.message_no")) {
                carried.setString(1, row.run().sessionId());
                carried.setString(2, runId);
                try (ResultSet rows = carried.executeQuery()) {
                    while (rows.next()) {
                        pending.add(SqliteDatabase.mapMessage(rows));
                    }
                }
            }
            pending.sort(Comparator.comparingLong(SessionMessage::number));
            return pending;
        });
    }

    /**
     * 统计仍应由当前 run 处理的用户消息。
     * 包含当前 run 尚未纳入的消息，以及同一 Session 较早中止 run 中按 Q130 带入的普通追加消息。
     * 旧 run 的首条消息和目标修订保留原归属。
     *
     * @param jdbc 读取使用的连接
     * @param runId 当前 run ID
     * @param sessionId 当前 run 所属会话 ID
     * @return 待处理用户消息数量
     * @throws SQLException 查询失败
     */
    static long pendingUserMessageCount(Connection jdbc, String runId, String sessionId) throws SQLException {
        long count = 0;
        try (PreparedStatement pending = jdbc.prepareStatement(
                "SELECT COUNT(*) FROM session_input_messages WHERE original_executor_run_id = ? AND source = 'USER' "
                        + "AND included_executor_turn_id IS NULL")) {
            pending.setString(1, runId);
            try (ResultSet rows = pending.executeQuery()) {
                rows.next();
                count += rows.getLong(1);
            }
        }
        try (PreparedStatement carried = jdbc.prepareStatement(
                "SELECT COUNT(*) FROM session_input_messages m JOIN executor_runs r ON m.original_executor_run_id = r.id "
                        + "WHERE m.session_id = ? AND m.source = 'USER' "
                        + "AND m.goal_revision IS NULL AND m.included_executor_turn_id IS NULL AND r.status = 'ABORTED' "
                        + "AND m.original_executor_run_id <> ? AND m.message_no > (SELECT MIN(c.message_no) "
                        + "FROM session_input_messages c WHERE c.original_executor_run_id = m.original_executor_run_id)")) {
            carried.setString(1, sessionId);
            carried.setString(2, runId);
            try (ResultSet rows = carried.executeQuery()) {
                rows.next();
                count += rows.getLong(1);
            }
        }
        return count;
    }

    /**
     * 按跨 Session 的受理顺序读取待启动候选。
     *
     * @return 尚未启动且未提出中止的排队 run
     */
    @Override
    public List<Run> listQueuedRuns() {
        return database.read(db -> {
            List<Run> queued = new ArrayList<>();
            try (PreparedStatement list = db.jdbc().prepareStatement(
                    "SELECT * FROM executor_runs WHERE status = 'QUEUED' AND abort_intent IS NULL ORDER BY accepted_order");
                    ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    queued.add(SqliteDatabase.mapRun(rows));
                }
            }
            return queued;
        });
    }

    /**
     * 读取目标 run 对应的 Workspace 和 Task 在同一提交位置的占用情况。
     *
     * @param runId 用于定位 Workspace 和已绑定 Task 的 run ID
     * @return 两项资格的占用者，run 不存在时为空
     */
    @Override
    public Optional<ExecutionOccupancy> readExecutionOccupancy(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            Optional<RunRow> row = db.findRunRow(jdbc, runId);
            if (row.isEmpty()) {
                return Optional.<ExecutionOccupancy>empty();
            }
            Session session = db.requireSession(jdbc, row.get().run().sessionId());
            Optional<String> workspaceHolder = runningHolder(jdbc, "s.workspace_path = ?",
                    List.of(session.workspace().toString()));
            Optional<String> taskHolder = runningHolder(jdbc, "s.task_id = ?", List.of(session.taskId()));
            return Optional.of(new ExecutionOccupancy(workspaceHolder, taskHolder));
        });
    }

    /**
     * 将 Runtime 选中的排队候选启动为进行中状态并复核全部资格。
     *
     * @param runId 待启动的 run ID
     * @return 启动结果或需要重新检查队列的原因
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public StartResult tryStartRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run run = row.run();
            if (run.status() != Run.Status.QUEUED) {
                return StartResult.NOT_QUEUED;
            }
            if (row.abortIntent().isPresent()) {
                return StartResult.ABORT_REQUESTED;
            }
            Session session = db.requireSession(jdbc, run.sessionId());
            if (runningHolder(jdbc, "s.workspace_path = ?", List.of(session.workspace().toString())).isPresent()) {
                return StartResult.RESOURCES_OCCUPIED;
            }
            if (runningHolder(jdbc, "s.task_id = ?", List.of(session.taskId())).isPresent()) {
                return StartResult.RESOURCES_OCCUPIED;
            }
            if (earlierEligibleQueuedRun(jdbc, run.acceptedOrder()).isPresent()) {
                return StartResult.EARLIER_ELIGIBLE_TURN;
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE executor_runs SET status = 'RUNNING', phase = 'WORK', status_reason = NULL, started_at = ? WHERE id = ?")) {
                update.setLong(1, System.currentTimeMillis());
                update.setString(2, runId);
                update.executeUpdate();
            }
            Run started = new Run(runId, run.sessionId(), run.number(), run.acceptedOrder(), Run.Status.RUNNING,
                    Optional.of(Run.Phase.WORK), Optional.empty());
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, runId,
                    CommitLogJson.writeRunView(started));
            return StartResult.STARTED;
        });
    }

    /**
     * 记录 run 的持久中止意图，已有意图时保留首次记录的原因。
     *
     * @param runId 需要中止的 run ID
     * @param reason 用户取消或无法继续推进的原因
     * @return 已登记意图时返回首次有效原因，run 已终结时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<String> recordAbortIntent(String runId, String reason) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(reason, "reason");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run.Status status = row.run().status();
            if (status == Run.Status.ABORTED || status == Run.Status.COMPLETED) {
                return Optional.empty();
            }
            String effective = row.abortIntent().orElse(reason);
            if (row.abortIntent().isEmpty()) {
                try (PreparedStatement update = jdbc.prepareStatement(
                        "UPDATE executor_runs SET abort_intent = ? WHERE id = ?")) {
                    update.setString(1, effective);
                    update.setString(2, runId);
                    update.executeUpdate();
                }
            }
            return Optional.of(effective);
        });
    }

    /**
     * 在 Runtime 确认在途执行已结束后提交中止终态并释放执行资格。
     *
     * @param runId 已登记中止意图的 run ID
     * @return 已提交的中止状态
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException run 已完成或尚未登记中止意图
     */
    @Override
    public Run commitAbortedRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run run = row.run();
            if (run.status() == Run.Status.ABORTED) {
                return run;
            }
            if (run.status() == Run.Status.COMPLETED) {
                throw new IllegalStateException("Run " + runId + " 已完成，不能提交中止");
            }
            String reason = row.abortIntent()
                    .orElseThrow(() -> new IllegalStateException("Run " + runId + " 尚未登记中止意图"));
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE executor_runs SET status = 'ABORTED', status_reason = ?, abort_intent = NULL, finished_at = ? WHERE id = ?")) {
                update.setString(1, reason);
                update.setLong(2, System.currentTimeMillis());
                update.setString(3, runId);
                update.executeUpdate();
            }
            Run aborted = new Run(runId, run.sessionId(), run.number(), run.acceptedOrder(), Run.Status.ABORTED,
                    run.phase(), Optional.of(reason));
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, runId,
                    CommitLogJson.writeRunView(aborted));
            return aborted;
        });
    }

    /**
     * 在同一事务复核用户补充、中止意图及当前目标，只为已处理完消息的无目标 run 提交完成。
     *
     * @param runId 达到完成条件的 run ID
     * @return 已完成或当前无法结束的原因
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public CompletionResult tryCompleteRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run run = row.run();
            if (run.status() == Run.Status.COMPLETED) {
                return CompletionResult.COMPLETED;
            }
            if (run.status() != Run.Status.RUNNING) {
                return CompletionResult.NOT_RUNNING;
            }
            if (row.abortIntent().isPresent()) {
                return CompletionResult.ABORT_REQUESTED;
            }
            if (pendingUserMessageCount(jdbc, runId, run.sessionId()) > 0) {
                return CompletionResult.USER_MESSAGES_PENDING;
            }
            if (findGoal(jdbc, runId, Optional.empty()).isPresent()) {
                return CompletionResult.GOAL_REQUIRES_VERIFICATION;
            }
            completeExecutor(jdbc, runId);
            Run completed = new Run(runId, run.sessionId(), run.number(), run.acceptedOrder(),
                    Run.Status.COMPLETED, run.phase(), Optional.empty());
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, runId,
                    CommitLogJson.writeRunView(completed));
            return CompletionResult.COMPLETED;
        });
    }

    /**
     * 一并提交 Run 完成时间与闲置保留起点。独立验收占用的时间不消耗完成后的保留期限。
     * @param jdbc 提交当前 Run 终态的事务连接
     * @param runId 已满足完成条件的 Run
     * @throws SQLException 无法写入终态或停放起点
     */
    static void completeExecutor(Connection jdbc, String runId) throws SQLException {
        long finished = System.currentTimeMillis();
        try (var update = jdbc.prepareStatement(
                "UPDATE executor_runs SET status='COMPLETED', status_reason=NULL, finished_at=? WHERE id=?")) {
            update.setLong(1, finished);
            update.setString(2, runId);
            update.executeUpdate();
        }
        try (var park = jdbc.prepareStatement(
                "UPDATE executor_environment_uses SET parked_at=? WHERE phase='PARKED' AND registration_id IN "
                        + "(SELECT id FROM sandbox_registrations WHERE executor_run_id=? AND external_tool_call_id IS NULL)")) {
            park.setLong(1, finished);
            park.setString(2, runId);
            park.executeUpdate();
        }
    }

    /**
     * 记录或清除进行中 run 的等待原因，并在同一事务登记回放视图。
     * 授权等待的原因由授权存储维护，本方法只处理执行循环的其他等待状态。
     *
     * @param runId 进行中的 run ID
     * @param reason 新的等待原因，清除时为空
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException run 未处于进行中
     */
    @Override
    public void recordWaitingReason(String runId, Optional<String> reason) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(reason, "reason");
        database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, runId);
            Run run = row.run();
            if (run.status() != Run.Status.RUNNING) {
                throw new IllegalStateException("Run " + runId + " 未处于进行中，无法记录等待原因");
            }
            try (PreparedStatement update = jdbc
                    .prepareStatement("UPDATE executor_runs SET status_reason = ? WHERE id = ?")) {
                update.setString(1, reason.orElse(null));
                update.setString(2, runId);
                update.executeUpdate();
            }
            Run updated = new Run(runId, run.sessionId(), run.number(), run.acceptedOrder(), run.status(),
                    run.phase(), reason);
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, runId,
                    CommitLogJson.writeRunView(updated));
            return null;
        });
    }

    /**
     * 读取进程重启后需要处理的进行中 run 及已登记中止意图的排队 run。
     * 先返回尚待完成中止的 run，再返回其余进行中 run，各组按受理顺序排列。
     * 进行中 run 沿用原有执行资格。
     *
     * @return 可恢复的 run、原 Executor 回复额度及中止意图
     */
    @Override
    public List<RunProgress> listRecoverableRuns() {
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            List<RunProgress> recoverable = new ArrayList<>();
            String[] queries = {
                    "SELECT * FROM executor_runs WHERE abort_intent IS NOT NULL "
                            + "AND status IN ('QUEUED', 'RUNNING') ORDER BY accepted_order",
                    "SELECT * FROM executor_runs WHERE status = 'RUNNING' AND abort_intent IS NULL "
                            + "ORDER BY accepted_order", };
            for (String query : queries) {
                try (PreparedStatement list = jdbc.prepareStatement(query); ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        RunRow row = SqliteDatabase.mapRunRow(rows);
                        recoverable.add(new RunProgress(row.run(), row.replyLimit(), row.abortIntent()));
                    }
                }
            }
            return recoverable;
        });
    }

    /**
     * 在同一事务保存 Executor 的完整输入、可见目标版本、Task 自动快照位置、消息关联和 Session 回放记录。
     *
     * @param request 带有输入快照及稳定位置的 Executor 请求，验收 ID 为空
     * @param includedMessageIds 本次纳入的待处理会话消息 ID，按会话消息序号排列
     * @param goal 本批消息和此前实际纳入的消息所确定的目标，尚未设置时为空
     * @param taskInjection 自动目录在本次输入中的位置，缺少目录时为空
     * @throws NoSuchElementException 请求归属的 run 或指定消息不存在
     * @throws IllegalArgumentException 请求带有验收 ID，消息或目标不满足纳入条件，或自动注入的归属、位置或消息形状不合法
     * @throws IllegalStateException run 未处于进行中、已登记中止意图、请求身份或位置已登记，或指定消息已纳入
     */
    @Override
    public void saveExecutorTurn(ModelRequest request, List<String> includedMessageIds,
            Optional<RunGoal> goal, Optional<Injection> taskInjection) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(includedMessageIds, "includedMessageIds");
        Objects.requireNonNull(goal, "goal");
        Objects.requireNonNull(taskInjection, "taskInjection");
        if (request.verificationId().isPresent()) {
            throw new IllegalArgumentException("Executor 请求的验收 ID 必须为空");
        }
        database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = requireWritableSessionTurn(db, jdbc, request);
            List<MessageRow> included = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            long previousNumber = 0;
            for (String messageId : includedMessageIds) {
                if (!seen.add(messageId)) {
                    throw new IllegalArgumentException("消息重复出现: " + messageId);
                }
                MessageRow messageRow = db.findMessageRow(jdbc, messageId)
                        .orElseThrow(() -> new NoSuchElementException("Message " + messageId));
                SessionMessage message = messageRow.message();
                if (!message.sessionId().equals(row.run().sessionId())) {
                    throw new IllegalArgumentException("消息不属于该会话: " + messageId);
                }
                if (message.includedModelRequestId().isPresent()) {
                    throw new IllegalStateException("消息已纳入模型请求: " + messageId);
                }
                if (!message.originalRunId().equals(request.runId())) {
                    boolean carried = message.source() == SessionMessage.Source.USER
                            && abortedRun(jdbc, message.originalRunId()) && carryableAppend(jdbc, message);
                    if (!carried) {
                        throw new IllegalArgumentException("消息不满足当前请求的纳入条件: " + messageId);
                    }
                }
                if (message.number() <= previousNumber) {
                    throw new IllegalArgumentException("消息顺序与会话序号不符: " + messageId);
                }
                previousNumber = message.number();
                included.add(messageRow);
            }
            String sessionId = row.run().sessionId();
            if (taskInjection.isPresent()) {
                Session session = db.findSession(jdbc, sessionId).orElseThrow();
                validateTaskContextInjection(jdbc, request, session, included.size(), taskInjection.orElseThrow());
            }
            if (!goal.equals(findGoal(jdbc, request.runId(), Optional.of(seen)))) {
                throw new IllegalArgumentException("请求目标与本轮实际纳入消息不一致");
            }
            insertSessionTurn(jdbc, request, taskInjection, goal);
            for (MessageRow messageRow : included) {
                SessionMessage message = messageRow.message();
                try (PreparedStatement update = jdbc.prepareStatement(
                        "UPDATE session_input_messages SET included_executor_turn_id = ? WHERE id = ?")) {
                    update.setString(1, request.id());
                    update.setString(2, message.id());
                    update.executeUpdate();
                }
            }
            long position = db.nextSessionCommitPosition(jdbc, sessionId);
            for (MessageRow messageRow : included) {
                SessionMessage message = messageRow.message();
                SessionMessage updated = new SessionMessage(message.id(), message.sessionId(),
                        message.originalRunId(), message.number(), message.source(), message.body(),
                        message.clientRequestId(), Optional.of(request.id()));
                db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MESSAGE_KIND, message.id(),
                        CommitLogJson.writeMessageView(messageRow.evidenceSequence(), updated));
            }
            db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MODEL_TURN_KIND, request.id(),
                    CommitLogJson.writeRequestTurnView(request.runId(), row.run().number(), request.verificationId(),
                            request.id(),
                            request.turnNumber()));
            return null;
        });
    }

    /**
     * 保存正式验收使用的完整输入和请求位置，供当前验收重试与恢复。
     *
     * @param request 带有验收 ID、稳定位置和输入快照的 Verifier 请求
     * @throws NoSuchElementException 原 run 不存在
     * @throws IllegalArgumentException 请求缺少验收 ID
     * @throws IllegalStateException 原 run 未处于进行中、已登记中止意图，或请求身份或位置已登记
     */
    @Override
    public void saveVerifierTurn(ModelRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.verificationId().isEmpty()) {
            throw new IllegalArgumentException("Verifier 请求必须携带验收 ID");
        }
        database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = requireWritableSessionTurn(db, jdbc, request);
            insertSessionTurn(jdbc, request, Optional.empty(), Optional.empty());
            String sessionId = row.run().sessionId();
            db.appendSessionReplayEntry(jdbc, sessionId, db.nextSessionCommitPosition(jdbc, sessionId),
                    CommitLogJson.MODEL_TURN_KIND, request.id(),
                    CommitLogJson.writeRequestTurnView(request.runId(), row.run().number(), request.verificationId(),
                            request.id(), request.turnNumber()));
            return null;
        });
    }

    /**
     * 在独立提交位置保存已结束的 Task 等待。run 归属决定回放的 Session。
     *
     * @param wait 本次等待的实际结果
     * @throws NoSuchElementException 等待所属的 run 不存在
     */
    @Override
    public void recordTaskContextWait(RunTimelineEvents.TaskContextWait wait) {
        Objects.requireNonNull(wait, "wait");
        database.write(db -> {
            Connection jdbc = db.jdbc();
            String sessionId = db.requireRunRow(jdbc, wait.runId()).run().sessionId();
            long position = db.nextSessionCommitPosition(jdbc, sessionId);
            db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.TASK_CONTEXT_WAIT_KIND,
                    wait.id(), CommitLogJson.writeTimelineEvent(wait));
            return null;
        });
    }

    /**
     * 按原请求保存的目录下标读取版本，恢复工具批次时也使用当时的输入。
     *
     * @param requestId 工具调用所属回复的模型请求 ID
     * @return 该输入所见目录的版本，未记录目录时为空
     */
    @Override
    public OptionalLong readTaskDirectoryVersion(String requestId) {
        return database.read(db -> {
            try (PreparedStatement find = db.jdbc().prepareStatement(
                    """
                            SELECT json_extract(input_snapshot,
                                '$.messages[' || json_extract(input_snapshot, '$.taskDirectoryIndex') || '].taskInjection.version')
                            FROM executor_turns WHERE id = ?
                            """)) {
                find.setString(1, requestId);
                try (ResultSet rows = find.executeQuery()) {
                    if (rows.next()) {
                        long version = rows.getLong(1);
                        if (!rows.wasNull()) {
                            return OptionalLong.of(version);
                        }
                    }
                    return OptionalLong.empty();
                }
            }
        });
    }

    /**
     * 读取同一逻辑模型请求的固定输入、尝试次数以及已提交的完整回复。
     *
     * @param requestId 模型请求 ID
     * @return 已提交的请求进度，请求不存在时返回空值
     */
    @Override
    public Optional<ModelProgress> readTurnProgress(String requestId) {
        Objects.requireNonNull(requestId, "requestId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            ModelRequest request;
            int attempts;
            try (PreparedStatement find = jdbc
                    .prepareStatement("SELECT * FROM " + SqliteDatabase.SESSION_TURNS + " WHERE id = ?")) {
                find.setString(1, requestId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.<ModelProgress>empty();
                    }
                    request = SqliteDatabase.mapSessionTurn(rows);
                    attempts = rows.getInt("attempt_count");
                }
            }
            Optional<StoredModelReply> reply = db.findReply(jdbc, requestId)
                    .map(SqliteDatabase.ReplyRow::reply);
            return Optional.of(new ModelProgress(request, attempts, reply));
        });
    }

    /**
     * 按 run 查找 Executor 最近的模型请求及其已提交的进度。
     *
     * @param runId run ID
     * @return 最近请求的固定输入、累计尝试数和可用的完整回复，尚无 Executor 请求时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<ModelProgress> readLatestExecutorTurn(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            db.requireRunRow(jdbc, runId);
            ModelRequest request;
            int attempts;
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT * FROM " + SqliteDatabase.SESSION_TURNS + " WHERE run_id = ? AND verification_id IS NULL "
                            + "ORDER BY turn_no DESC LIMIT 1")) {
                find.setString(1, runId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.<ModelProgress>empty();
                    }
                    request = SqliteDatabase.mapSessionTurn(rows);
                    attempts = rows.getInt("attempt_count");
                }
            }
            Optional<StoredModelReply> reply = db.findReply(jdbc, request.id())
                    .map(SqliteDatabase.ReplyRow::reply);
            return Optional.of(new ModelProgress(request, attempts, reply));
        });
    }

    /**
     * 统计 run 中已经提交的 Executor 完整回复。
     *
     * @param runId run ID
     * @return 已消耗的 Executor 回复额度
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public int countCommittedExecutorReplies(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            db.requireRunRow(jdbc, runId);
            try (PreparedStatement count = jdbc.prepareStatement(
                    "SELECT COUNT(*) FROM model_replies v JOIN executor_turns q ON v.executor_turn_id = q.id"
                            + " WHERE q.executor_run_id = ?")) {
                count.setString(1, runId);
                try (ResultSet rows = count.executeQuery()) {
                    rows.next();
                    return (int) rows.getLong(1);
                }
            }
        });
    }

    /**
     * 读取当前 run 最后受理的用户目标。
     *
     * @param runId 目标所属 run
     * @return 当前目标，无目标时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<RunGoal> readRunGoal(String runId) {
        return database.read(db -> {
            db.requireRunRow(db.jdbc(), runId);
            return findGoal(db.jdbc(), runId, Optional.empty());
        });
    }

    /**
     * 以本次读取的消息集合为界选择输入目标。组装期间新到达的消息保留给后续输入。
     *
     * @param runId 目标所属 run
     * @param pendingMessageIds 本次准备纳入的待处理消息 ID
     * @return 已纳入或即将纳入的最新目标，无可见目标时为空
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public Optional<RunGoal> readExecutorInputGoal(String runId, List<String> pendingMessageIds) {
        Set<String> pending = Set.copyOf(pendingMessageIds);
        return database.read(db -> {
            db.requireRunRow(db.jdbc(), runId);
            return findGoal(db.jdbc(), runId, Optional.of(pending));
        });
    }

    /**
     * 按版本从新到旧选择 run 的目标；提供消息范围时只接纳历史已纳入或本批选中的目标。
     *
     * @param jdbc 当前事务的数据库连接
     * @param runId 目标所属 run
     * @param pending 本次可纳入的消息 ID，未提供范围时读取最新受理的目标
     * @return 符合范围的最新目标，没有时为空
     * @throws SQLException 查询目标消息失败
     */
    private static Optional<RunGoal> findGoal(Connection jdbc, String runId, Optional<Set<String>> pending)
            throws SQLException {
        try (PreparedStatement query = jdbc.prepareStatement("""
                SELECT id, goal_revision, goal_body, included_executor_turn_id FROM session_input_messages
                WHERE original_executor_run_id = ? AND goal_revision IS NOT NULL ORDER BY goal_revision DESC
                """)) {
            query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString("id");
                    if (pending.isEmpty() || rows.getString("included_executor_turn_id") != null
                            || pending.orElseThrow().contains(id)) {
                        return Optional.of(new RunGoal(id, rows.getLong("goal_revision"), rows.getString("goal_body")));
                    }
                }
                return Optional.empty();
            }
        }
    }

    /**
     * 通过请求保存的消息 ID 还原其对应的目标版本及原文。
     *
     * @param executorTurnId Executor 请求 ID
     * @return 请求保存时的目标，当时尚无目标则为空
     * @throws NoSuchElementException Executor 请求不存在
     */
    @Override
    public Optional<RunGoal> readExecutorTurnGoal(String executorTurnId) {
        return database.read(db -> {
            try (PreparedStatement query = db.jdbc().prepareStatement("""
                    SELECT t.goal_message_id, m.goal_revision, m.goal_body
                    FROM executor_turns t LEFT JOIN session_input_messages m ON m.id = t.goal_message_id
                    WHERE t.id = ?
                    """)) {
                query.setString(1, executorTurnId);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchElementException("Executor 请求 " + executorTurnId);
                    }
                    String id = rows.getString("goal_message_id");
                    return id == null ? Optional.empty()
                            : Optional.of(new RunGoal(id, rows.getLong("goal_revision"), rows.getString("goal_body")));
                }
            }
        });
    }

    /**
     * 原子保存完整回复、来源尝试及有序工具调用引用。
     *
     * @param reply 含有完整有序消息、持久调用 ID 与调用块下标的回复
     * @param attemptId 该回复来自的同一 Turn 已登记尝试
     * @param inputTokens 供上下文估算的实测输入总量
     * @throws NoSuchElementException 对应的模型请求不存在
     * @throws IllegalArgumentException 实测输入量为负
     * @throws IllegalStateException 已有已提交的回复，或回复及调用的持久身份与已保存记录冲突
     */
    @Override
    public void saveModelReply(StoredModelReply reply, String attemptId, Optional<Integer> inputTokens) {
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(inputTokens, "inputTokens");
        if (inputTokens.isPresent() && inputTokens.orElseThrow() < 0) {
            throw new IllegalArgumentException("实测输入量不能为负数");
        }
        database.write(db -> {
            Connection jdbc = db.jdbc();
            ModelRequest request = db.requireSessionTurn(jdbc, reply.requestId());
            if (db.findReply(jdbc, reply.requestId()).isPresent()) {
                throw new IllegalStateException("模型请求已有已提交的完整回复: " + reply.requestId());
            }
            try (PreparedStatement taken = jdbc
                    .prepareStatement("SELECT COUNT(*) FROM model_replies WHERE id = ?")) {
                taken.setString(1, reply.id());
                try (ResultSet rows = taken.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) > 0) {
                        throw new IllegalStateException("回复身份已登记: " + reply.id());
                    }
                }
            }
            for (ToolCall call : reply.toolCalls()) {
                if (db.findToolCall(jdbc, call.id()).isPresent()) {
                    throw new IllegalStateException("工具调用身份已登记: " + call.id());
                }
            }
            long evidenceSequence = db.insertReply(jdbc, reply, attemptId, inputTokens,
                    request.verificationId().isPresent() ? "verifier_turn_id" : "executor_turn_id");
            RunRow row = db.requireRunRow(jdbc, request.runId());
            String sessionId = row.run().sessionId();
            long position = db.nextSessionCommitPosition(jdbc, sessionId);
            db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MODEL_TURN_KIND, request.id(),
                    CommitLogJson.writeReplyTurnView(request.runId(), row.run().number(), request.verificationId(),
                            request.id(), request.turnNumber(), new Evidence<>(evidenceSequence, reply)));

            db.reachFault(CrashPoint.BEFORE_MODEL_REPLY_COMMIT, request.id());
            return null;
        });
    }

    /**
     * 在同一事务保存 Sandbox 登记及本次使用的环境定义。
     *
     * @param environment Sandbox 的身份登记与已确定的环境定义
     * @throws NoSuchElementException 所属 run 或关联的联网调用不存在
     * @throws IllegalStateException Sandbox ID 或容器名已经登记
     */
    @Override
    public void saveSandboxRegistration(Environment environment) {
        Objects.requireNonNull(environment, "environment");
        database.write(db -> {
            Connection jdbc = db.jdbc();
            Registration registration = environment.registration();
            RunRow runRow = db.requireRunRow(jdbc, registration.runId());
            Optional<String> verificationId = Optional.empty();
            if (runRow.run().phase().orElse(null) == Run.Phase.VERIFICATION) {
                verificationId = activeVerificationId(jdbc, registration.runId());
                if (verificationId.isEmpty()) {
                    throw new IllegalStateException("验收阶段缺少在途验收: " + registration.runId());
                }
            }
            if (registration.networkToolCallId().isPresent()) {
                ToolCall linked = db.requireToolCall(jdbc, registration.networkToolCallId().get());
                ToolCallSite site = requireToolCallSite(jdbc, linked.id());
                if (!site.runId().equals(registration.runId()) || !site.verificationId().equals(verificationId)) {
                    throw new IllegalArgumentException("联网调用的归属与 Sandbox 登记不符: " + linked.id());
                }
            }
            try (PreparedStatement taken = jdbc.prepareStatement(
                    "SELECT COUNT(*) FROM sandbox_registrations WHERE id = ? OR container_name = ?")) {
                taken.setString(1, registration.id());
                taken.setString(2, registration.containerName());
                try (ResultSet rows = taken.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) > 0) {
                        throw new IllegalStateException(
                                "Sandbox ID 或容器名已经登记: " + registration.id() + " " + registration.containerName());
                    }
                }
            }
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO sandbox_registrations(id, executor_run_id, execution_id, container_name, image_identity, "
                            + "network_tool_call_id, working_directory, cache_mounts, network_targets, verifier_run_id, registered_at, external_tool_call_id) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, registration.id());
                insert.setString(2, verificationId.isEmpty() ? registration.runId() : null);
                insert.setString(3, registration.executionId());
                insert.setString(4, registration.containerName());
                insert.setString(5, registration.imageIdentity());
                insert.setString(6, registration.networkToolCallId().orElse(null));
                insert.setString(7, environment.workingDirectory().toString());
                insert.setString(8, SqliteDatabase.writeCacheMounts(environment.cacheMounts()));
                insert.setString(9, SqliteDatabase.writeNetworkTargets(environment.networkTargets()));
                insert.setString(10, verificationId.orElse(null));
                insert.setLong(11, System.currentTimeMillis());
                insert.setString(12, environment.externalToolCallId().orElse(null));
                insert.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 按 run 读取已持久化的 Sandbox 环境及其登记，按登记顺序返回。
     * 结果包含已经登记容器名但尚未创建的实例，调用方据此取首个登记作为恢复所用的环境定义。
     *
     * @param runId 需要恢复的原 run ID
     * @return 属于该 run 的环境记录，按写入顺序排列
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public List<Environment> listSandboxEnvironments(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            db.requireRunRow(jdbc, runId);
            List<Environment> environments = new ArrayList<>();
            try (PreparedStatement list = jdbc
                    .prepareStatement("SELECT * FROM " + SqliteDatabase.SANDBOX_ENVIRONMENTS
                            + " WHERE run_id = ? ORDER BY registration_order")) {
                list.setString(1, runId);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        environments.add(SqliteDatabase.mapSandboxRegistration(rows));
                    }
                }
            }
            return environments;
        });
    }

    /**
     * 按所属角色读取 run 已持久化的 Sandbox 环境。
     *
     * @param runId 原 run ID
     * @param verificationId 正式验收 ID，Executor 环境使用空值
     * @return 属于该 run 和角色的环境记录，按写入顺序排列
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public List<Environment> listSandboxEnvironments(String runId, Optional<String> verificationId) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(verificationId, "verificationId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            db.requireRunRow(jdbc, runId);
            return listSandboxEnvironments(jdbc, runId, verificationId.orElse(null));
        });
    }

    /**
     * 在给定连接上读取 Sandbox 环境。验收 ID 为空时只读取 Executor 环境，非空时读取对应验收环境。
     *
     * @param jdbc 读取使用的连接
     * @param runId 原 run ID
     * @param verificationId 正式验收 ID，Executor 环境使用空值
     * @return 环境记录
     * @throws SQLException 查询失败
     */
    private static List<Environment> listSandboxEnvironments(Connection jdbc, String runId, String verificationId)
            throws SQLException {
        List<Environment> environments = new ArrayList<>();
        String query = verificationId == null
                ? "SELECT * FROM " + SqliteDatabase.SANDBOX_ENVIRONMENTS
                        + " WHERE run_id = ? AND verification_id IS NULL ORDER BY registration_order"
                : "SELECT * FROM " + SqliteDatabase.SANDBOX_ENVIRONMENTS
                        + " WHERE run_id = ? AND verification_id = ? ORDER BY registration_order";
        try (PreparedStatement list = jdbc.prepareStatement(query)) {
            list.setString(1, runId);
            if (verificationId != null) {
                list.setString(2, verificationId);
            }
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    environments.add(SqliteDatabase.mapSandboxRegistration(rows));
                }
            }
        }
        return environments;
    }

    /**
     * 在发起工具执行前保存该次启动记录。
     *
     * @param attempt 关联原调用和 Sandbox 的启动记录
     * @throws NoSuchElementException Tool Call 或 Sandbox 登记不存在
     * @throws IllegalArgumentException Sandbox 登记与调用所属 run 或关联的联网调用不一致
     * @throws IllegalStateException run 未处于进行中、已登记中止意图、调用已结束、尝试序号冲突或前序调用尚无最终结果
     */
    @Override
    public void recordToolAttempt(ToolAttempt attempt) {
        Objects.requireNonNull(attempt, "attempt");
        String sandboxId = attempt.sandboxId()
                .orElseThrow(() -> new IllegalArgumentException("Sandbox 执行尝试必须登记环境"));
        database.write(db -> {
            Connection jdbc = db.jdbc();
            ToolCall call = db.requireToolCall(jdbc, attempt.toolCallId());
            Environment sandbox = db.findSandboxRegistration(jdbc, sandboxId)
                    .orElseThrow(() -> new NoSuchElementException("Sandbox " + sandboxId));
            ToolCallSite site = requireToolCallSite(jdbc, call.id());
            if (!sandbox.registration().runId().equals(site.runId())) {
                throw new IllegalArgumentException("Sandbox 登记与调用所属的 run 不一致: " + sandboxId);
            }
            try (PreparedStatement check = jdbc.prepareStatement(
                    "SELECT 1 FROM sandbox_registrations WHERE id = ? AND verifier_run_id IS ?")) {
                check.setString(1, sandboxId);
                check.setString(2, site.verificationId().orElse(null));
                try (ResultSet rows = check.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalArgumentException("Sandbox 登记与调用所属角色不一致: " + sandboxId);
                    }
                }
            }
            Optional<String> linkedCall = sandbox.registration().networkToolCallId();
            if (linkedCall.isPresent() && !linkedCall.get().equals(attempt.toolCallId())) {
                throw new IllegalArgumentException("Sandbox 登记的联网调用与本次调用不一致: " + attempt.toolCallId());
            }
            RunRow row = db.requireRunRow(jdbc, site.runId());
            requireRunningWithoutAbort(row, "登记工具启动");
            if (db.findToolResult(jdbc, call.id()).isPresent()) {
                throw new IllegalStateException("调用已有最终结果: " + call.id());
            }
            int expected = nextAttemptNumber(jdbc, call.id());
            if (attempt.number() != expected) {
                throw new IllegalStateException("尝试序号冲突，期望 " + expected + " 但提交 " + attempt.number());
            }
            requirePrecedingResults(jdbc, call.modelResponseId(), call.blockIndex());
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO agent_tool_attempts(tool_call_id, sandbox_id, attempt_no, started_at) "
                            + "VALUES(?, ?, ?, ?)")) {
                insert.setString(1, attempt.toolCallId());
                insert.setString(2, sandboxId);
                insert.setInt(3, attempt.number());
                insert.setLong(4, attempt.startedAt().toEpochMilli());
                insert.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 登记一条实际执行的进程内调用。已经提交结果的调用没有新的执行尝试。
     *
     * @param toolCallId 工具调用 ID
     */
    @Override
    public void recordInProcessToolAttempt(String toolCallId) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            ToolCallSite site = requireToolCallSite(jdbc, toolCallId);
            requireRunningWithoutAbort(db.requireRunRow(jdbc, site.runId()), "登记进程内工具尝试");
            if (db.findToolResult(jdbc, toolCallId).isPresent()) {
                throw new IllegalStateException("调用已有最终结果: " + toolCallId);
            }
            finishOpenToolAttempt(jdbc, toolCallId, "INTERRUPTED", null);
            insertInProcessToolAttempt(jdbc, toolCallId);
            return null;
        });
    }

    /**
     * 在当前事务追加无 Sandbox 的执行尝试。
     *
     * @param jdbc 写事务连接
     * @param toolCallId 工具调用 ID
     * @throws SQLException 启动记录无法保存
     */
    static void insertInProcessToolAttempt(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO agent_tool_attempts(tool_call_id, attempt_no, started_at) VALUES(?, ?, ?)")) {
            insert.setString(1, toolCallId);
            insert.setInt(2, nextAttemptNumber(jdbc, toolCallId));
            insert.setLong(3, System.currentTimeMillis());
            insert.executeUpdate();
        }
    }

    /**
     * 记录原尝试的观察结局，已经结束的尝试保持首次记录。
     *
     * @param toolCallId 工具调用 ID
     * @param outcome 已观察结局
     * @param reason 可用的结束原因
     */
    @Override
    public void finishToolAttempt(String toolCallId, String outcome, String reason) {
        database.write(db -> {
            finishOpenToolAttempt(db.jdbc(), toolCallId, outcome, reason);
            return null;
        });
    }

    /**
     * 在给定事务中结束调用最新的一次未结算尝试。
     *
     * @param jdbc 写事务连接
     * @param toolCallId 工具调用 ID
     * @param outcome 本次尝试结局
     * @param reason 可用的结束原因
     * @throws SQLException 无法写入结局
     */
    static void finishOpenToolAttempt(Connection jdbc, String toolCallId, String outcome, String reason)
            throws SQLException {
        try (PreparedStatement update = jdbc.prepareStatement("""
                UPDATE agent_tool_attempts SET finished_at = ?, outcome = ?, outcome_reason = ?
                WHERE tool_call_id = ? AND finished_at IS NULL AND attempt_no = (
                    SELECT MAX(attempt_no) FROM agent_tool_attempts WHERE tool_call_id = ?)
                """)) {
            update.setLong(1, System.currentTimeMillis());
            update.setString(2, outcome);
            update.setString(3, reason);
            update.setString(4, toolCallId);
            update.setString(5, toolCallId);
            update.executeUpdate();
        }
    }

    /**
     * 保存单次调用的最终结果。
     *
     * @param result 对应原 Tool Call 的最终结果
     * @throws NoSuchElementException Tool Call 不存在
     * @throws IllegalArgumentException 结果为必须和批次尾部一起提交的 {@code OUTCOME_UNKNOWN}
     * @throws IllegalStateException 该调用已有最终结果
     */
    @Override
    public void saveToolResult(ToolResult result) {
        Objects.requireNonNull(result, "result");
        if (result.status() == ToolResult.Status.OUTCOME_UNKNOWN) {
            throw new IllegalArgumentException("OUTCOME_UNKNOWN 结果必须与同批未执行结果一起提交");
        }
        database.write(db -> {
            Connection jdbc = db.jdbc();
            ToolCall call = db.requireToolCall(jdbc, result.toolCallId());
            if (db.findToolResult(jdbc, call.id()).isPresent()) {
                throw new IllegalStateException("调用已有最终结果: " + call.id());
            }
            long evidenceSequence = db.nextCounter(jdbc, "evidence-sequence");
            insertToolResult(jdbc, result, evidenceSequence);
            logResultTurnView(db, jdbc, call.id(), List.of(new Evidence<>(evidenceSequence, result)));
            if (result.source() == ToolResult.Source.RECONCILIATION) {
                db.reachFault(CrashPoint.BEFORE_RECOVERED_TOOL_RESULT_COMMIT, call.id());
            }
            return null;
        });
    }

    /**
     * 确认旧执行停止后，在一个事务中保存结果未知的结论及同批尚未启动的所有未执行结果。
     *
     * @param unknown 对应原调用的 {@code OUTCOME_UNKNOWN} 结果
     * @param unstartedTail 同批尚未启动的调用的 {@code NOT_EXECUTED} 结果，按批次顺序排列
     * @throws NoSuchElementException 指定的 Tool Call 不存在
     * @throws IllegalArgumentException 结果状态、批次归属或尾部调用的集合不符合约定
     * @throws IllegalStateException 原调用缺少启动记录、相关调用已有结果，或尾部已有调用启动
     */
    @Override
    public void saveUnknownToolBatch(ToolResult unknown, List<ToolResult> unstartedTail) {
        Objects.requireNonNull(unknown, "unknown");
        Objects.requireNonNull(unstartedTail, "unstartedTail");
        database.write(db -> {
            Connection jdbc = db.jdbc();
            if (unknown.status() != ToolResult.Status.OUTCOME_UNKNOWN) {
                throw new IllegalArgumentException("批次首项必须是 OUTCOME_UNKNOWN 结果");
            }
            List<ToolResult> tail = List.copyOf(unstartedTail);
            for (ToolResult result : tail) {
                if (result.status() != ToolResult.Status.NOT_EXECUTED) {
                    throw new IllegalArgumentException("批次尾部必须是 NOT_EXECUTED 结果: " + result.toolCallId());
                }
            }
            ToolCall unknownCall = db.requireToolCall(jdbc, unknown.toolCallId());
            ToolCallSite unknownSite = requireToolCallSite(jdbc, unknownCall.id());
            if (attemptCount(jdbc, unknownCall.id()) == 0) {
                throw new IllegalStateException("原调用缺少启动记录: " + unknownCall.id());
            }
            if (db.findToolResult(jdbc, unknownCall.id()).isPresent()) {
                throw new IllegalStateException("原调用已有最终结果: " + unknownCall.id());
            }
            List<String> tailIds = new ArrayList<>();
            int previousBlockIndex = unknownCall.blockIndex();
            for (ToolResult result : tail) {
                ToolCall tailCall = db.requireToolCall(jdbc, result.toolCallId());
                ToolCallSite site = requireToolCallSite(jdbc, tailCall.id());
                if (!site.replyId().equals(unknownSite.replyId())) {
                    throw new IllegalArgumentException("尾部调用与原调用不属于同一批次: " + tailCall.id());
                }
                if (tailCall.blockIndex() <= previousBlockIndex) {
                    throw new IllegalArgumentException("尾部调用未按批次顺序排列: " + tailCall.id());
                }
                previousBlockIndex = tailCall.blockIndex();
                if (attemptCount(jdbc, tailCall.id()) > 0) {
                    throw new IllegalStateException("尾部调用已有启动记录: " + tailCall.id());
                }
                if (db.findToolResult(jdbc, tailCall.id()).isPresent()) {
                    throw new IllegalStateException("尾部调用已有结果: " + tailCall.id());
                }
                tailIds.add(tailCall.id());
            }
            List<String> remainingCalls = callsAfter(jdbc, unknownSite.replyId(), unknownCall.blockIndex());
            if (!remainingCalls.equals(tailIds)) {
                throw new IllegalArgumentException("尾部调用集合与批次剩余调用不符");
            }
            List<Evidence<ToolResult>> saved = new ArrayList<>();
            long unknownEvidence = db.nextCounter(jdbc, "evidence-sequence");
            insertToolResult(jdbc, unknown, unknownEvidence);
            saved.add(new Evidence<>(unknownEvidence, unknown));
            for (ToolResult result : tail) {
                long evidenceSequence = db.nextCounter(jdbc, "evidence-sequence");
                insertToolResult(jdbc, result, evidenceSequence);
                saved.add(new Evidence<>(evidenceSequence, result));
            }
            logResultTurnView(db, jdbc, unknownCall.id(), saved);
            db.reachFault(CrashPoint.BEFORE_RECOVERED_TOOL_RESULT_COMMIT, unknownCall.id());
            return null;
        });
    }

    /**
     * 按调用块在原回复中的下标读取整批 Tool Call 的持久执行进度。
     *
     * @param replyId 已提交的完整模型回复 ID
     * @return 按块下标排列的调用引用、启动记录及最终结果
     * @throws NoSuchElementException 模型回复不存在
     */
    @Override
    public List<ToolProgress> readToolProgress(String replyId) {
        Objects.requireNonNull(replyId, "replyId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement exists = jdbc
                    .prepareStatement("SELECT COUNT(*) FROM model_replies WHERE id = ?")) {
                exists.setString(1, replyId);
                try (ResultSet rows = exists.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) == 0) {
                        throw new NoSuchElementException("Model reply " + replyId);
                    }
                }
            }
            List<ToolCall> calls = new ArrayList<>();
            try (PreparedStatement list = jdbc
                    .prepareStatement("SELECT * FROM agent_tool_calls WHERE model_reply_id = ? ORDER BY block_index")) {
                list.setString(1, replyId);
                try (ResultSet rows = list.executeQuery()) {
                    while (rows.next()) {
                        calls.add(SqliteDatabase.mapToolCall(rows));
                    }
                }
            }
            List<ToolProgress> progress = new ArrayList<>();
            for (ToolCall call : calls) {
                progress.add(new ToolProgress(call, attemptsOf(jdbc, call.id()), db.findToolResult(jdbc, call.id())));
            }
            return progress;
        });
    }

    /**
     * 按持久 Tool Call ID 读取原调用所属的回复、run 和完整参数。
     * 查询覆盖 Executor 与 Verifier 的调用，供授权等待和页面展示使用。
     *
     * @param toolCallId Harness 分配的持久 Tool Call ID
     * @return 原调用展示信息，调用不存在时为空
     * @throws IllegalStateException 已提交的回复或调用引用缺失，无法还原原调用
     */
    @Override
    public Optional<ToolCallDetails> findToolCallDetails(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            ToolCallSite site;
            try {
                site = requireToolCallSite(jdbc, toolCallId);
            } catch (NoSuchElementException missing) {
                return Optional.empty();
            }
            ToolCall call = db.findToolCall(jdbc, toolCallId).orElseThrow(
                    () -> new IllegalStateException("Tool call 引用缺失: " + toolCallId));
            StoredModelReply reply = db.findReply(jdbc, site.requestId())
                    .map(SqliteDatabase.ReplyRow::reply)
                    .orElseThrow(() -> new IllegalStateException("模型回复缺失: " + site.replyId()));
            ToolCallBlock block = reply.resolveToolCall(call);
            return Optional.of(new ToolCallDetails(toolCallId, site.runId(), site.verificationId(), site.replyId(),
                    site.blockIndex(), block.providerCallId(), block.name(), block.arguments()));
        });
    }

    /**
     * 插入一个排队 run 并返回其提交后状态。
     *
     * @param db 提供共享设施的数据句柄
     * @param jdbc 事务使用的连接
     * @param sessionId 所属会话 ID
     * @param runId 存储分配的 run ID
     * @param executorReplyLimit 受理时确定的 Executor 回复额度
     * @return 已提交的排队 run 状态
     * @throws SQLException run 写入失败
     */
    private Run insertQueuedRun(SqliteDatabase db, Connection jdbc, String sessionId, String runId,
            int executorReplyLimit) throws SQLException {
        long runNumber = nextRunNumber(jdbc, sessionId);
        long acceptedOrder = db.nextCounter(jdbc, "accepted-order");
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO executor_runs(id, session_id, run_no, accepted_order, status, phase, status_reason, "
                        + "reply_limit, authorization_mode, abort_intent, accepted_at) "
                        + "VALUES(?, ?, ?, ?, 'QUEUED', NULL, NULL, ?, ?, NULL, ?)")) {
            insert.setString(1, runId);
            insert.setString(2, sessionId);
            insert.setLong(3, runNumber);
            insert.setLong(4, acceptedOrder);
            insert.setInt(5, executorReplyLimit);
            insert.setString(6, readAuthorizationMode(jdbc, sessionId));
            insert.setLong(7, System.currentTimeMillis());
            insert.executeUpdate();
        }
        return new Run(runId, sessionId, runNumber, acceptedOrder, Run.Status.QUEUED, Optional.empty(),
                Optional.empty());
    }

    /**
     * 插入一条会话消息并返回其提交后状态。
     *
     * @param jdbc 事务使用的连接
     * @param messageId 存储分配的消息 ID
     * @param sessionId 消息所属会话 ID
     * @param runId 受理消息时关联的 run ID
     * @param messageNumber 会话内的消息序号
     * @param source 消息来源
     * @param body 消息正文
     * @param clientRequestId 用户消息的客户端请求 ID
     * @param includedRequestId 实际纳入的模型请求 ID，等待纳入时为空
     * @param evidenceSequence 消息写入时分配的证据序号
     * @return 已提交的消息记录
     * @throws SQLException 消息写入失败
     */
    static SessionMessage insertMessage(Connection jdbc, String messageId, String sessionId, String runId,
            long messageNumber, SessionMessage.Source source, String body, Optional<String> clientRequestId,
            Optional<String> includedRequestId, long evidenceSequence) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO session_input_messages(id, session_id, original_executor_run_id, message_no, source, body, "
                        + "client_request_id, included_executor_turn_id, evidence_sequence) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, messageId);
            insert.setString(2, sessionId);
            insert.setString(3, runId);
            insert.setLong(4, messageNumber);
            insert.setString(5, source.name());
            insert.setString(6, body);
            insert.setString(7, clientRequestId.orElse(null));
            insert.setString(8, includedRequestId.orElse(null));
            insert.setLong(9, evidenceSequence);
            insert.executeUpdate();
        }
        return new SessionMessage(messageId, sessionId, runId, messageNumber, source, body, clientRequestId,
                includedRequestId);
    }

    /**
     * 保存最终回执，并在同一事务中把已开放的 Executor 联网登记转到撤权阶段。
     *
     * @param jdbc 事务使用的连接
     * @param result 对应原调用的最终结果
     * @param evidenceSequence 结果写入时分配的证据序号
     * @throws SQLException 结果写入失败
     */
    static void insertToolResult(Connection jdbc, ToolResult result, long evidenceSequence) throws SQLException {
        String attemptOutcome = result.source() == ToolResult.Source.RECONCILIATION ? "OUTCOME_UNKNOWN"
                : result.status() == ToolResult.Status.NOT_EXECUTED ? "INTERRUPTED" : result.status().name();
        finishOpenToolAttempt(jdbc, result.toolCallId(), attemptOutcome, null);
        try (var revoke = jdbc.prepareStatement(
                "UPDATE executor_environment_uses SET phase='REVOKING' WHERE phase='ACTIVE' AND registration_id IN (SELECT id FROM sandbox_registrations WHERE network_tool_call_id=?)")) {
            revoke.setString(1, result.toolCallId());
            revoke.executeUpdate();
        }
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO agent_tool_results(tool_call_id, status, output, source, evidence, evidence_sequence, committed_at, exit_code) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, result.toolCallId());
            insert.setString(2, result.status().name());
            insert.setString(3, result.output());
            insert.setString(4, result.source().name());
            insert.setString(5, result.evidence().orElse(null));
            insert.setLong(6, evidenceSequence);
            insert.setLong(7, System.currentTimeMillis());
            insert.setObject(8, result.exitCode().isPresent() ? result.exitCode().getAsInt() : null);
            insert.executeUpdate();
        }
    }

    /**
     * 把一次提交保存的工具结果登记到所属 Session 回放视图。
     *
     * @param db 提供共享设施的数据句柄
     * @param jdbc 事务使用的连接
     * @param toolCallId 结果所属的 Tool Call ID
     * @param results 本次提交的结果及其证据序号
     * @throws SQLException 视图登记失败
     */
    static void logResultTurnView(SqliteDatabase db, Connection jdbc, String toolCallId,
            List<Evidence<ToolResult>> results) throws SQLException {
        ToolCallSite site = requireToolCallSite(jdbc, toolCallId);
        RunRow row = db.requireRunRow(jdbc, site.runId());
        String sessionId = row.run().sessionId();
        long position = db.nextSessionCommitPosition(jdbc, sessionId);
        db.appendSessionReplayEntry(jdbc, sessionId, position, CommitLogJson.MODEL_TURN_KIND, site.requestId(),
                CommitLogJson.writeResultTurnView(site.runId(), row.run().number(), site.verificationId(),
                        site.requestId(),
                        site.turnNumber(), results));
    }

    /**
     * 读取会话的下一个 run 序号。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 会话 ID
     * @return 该会话的下一个 run 序号，从一开始递增
     * @throws SQLException 序号查询失败
     */
    private long nextRunNumber(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(run_no), 0) + 1 FROM executor_runs WHERE session_id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 读取会话的下一个消息序号。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 会话 ID
     * @return 该会话的下一个消息序号，从一开始递增
     * @throws SQLException 序号查询失败
     */
    static long nextMessageNumber(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(message_no), 0) + 1 FROM session_input_messages WHERE session_id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 读取会话受理新 run 时沿用的授权模式。
     *
     * @param jdbc 事务使用的连接
     * @param sessionId 会话 ID
     * @return 会话当前保存的授权模式
     * @throws SQLException 模式查询失败
     */
    private String readAuthorizationMode(Connection jdbc, String sessionId) throws SQLException {
        try (PreparedStatement find = jdbc
                .prepareStatement("SELECT authorization_mode FROM sessions WHERE id = ?")) {
            find.setString(1, sessionId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getString(1);
            }
        }
    }

    /**
     * 按条件查找当前占用某项资格的进行中 run。
     *
     * @param jdbc 读取使用的连接
     * @param condition 针对会话表的占用条件
     * @param arguments 条件的绑定参数
     * @return 占用该资格的 run ID，当前空闲时为空
     * @throws SQLException 查询失败
     */
    private Optional<String> runningHolder(Connection jdbc, String condition, List<String> arguments)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT r.id FROM executor_runs r JOIN sessions s ON r.session_id = s.id WHERE r.status = 'RUNNING' AND "
                        + condition + " LIMIT 1")) {
            for (int index = 0; index < arguments.size(); index++) {
                find.setString(index + 1, arguments.get(index));
            }
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        }
    }

    /**
     * 查找受理更早且当前满足全部资格的排队候选。
     *
     * @param jdbc 读取使用的连接
     * @param acceptedOrder 被检查 run 的受理顺序
     * @return 受理更早且可启动的候选，没有时为空
     * @throws SQLException 查询失败
     */
    private Optional<Run> earlierEligibleQueuedRun(Connection jdbc, long acceptedOrder) throws SQLException {
        List<Run> candidates = new ArrayList<>();
        List<String> candidateWorkspaces = new ArrayList<>();
        List<Optional<String>> candidateTasks = new ArrayList<>();
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT r.*, s.workspace_path AS candidate_workspace, s.task_id AS candidate_task "
                        + "FROM executor_runs r JOIN sessions s ON r.session_id = s.id "
                        + "WHERE r.status = 'QUEUED' AND r.abort_intent IS NULL AND r.accepted_order < ? "
                        + "ORDER BY r.accepted_order")) {
            list.setLong(1, acceptedOrder);
            try (ResultSet rows = list.executeQuery()) {
                while (rows.next()) {
                    candidates.add(SqliteDatabase.mapRun(rows));
                    candidateWorkspaces.add(rows.getString("candidate_workspace"));
                    String task = rows.getString("candidate_task");
                    candidateTasks.add(task == null ? Optional.empty() : Optional.of(task));
                }
            }
        }
        for (int index = 0; index < candidates.size(); index++) {
            if (runningHolder(jdbc, "s.workspace_path = ?", List.of(candidateWorkspaces.get(index))).isPresent()) {
                continue;
            }
            Optional<String> candidateTask = candidateTasks.get(index);
            if (candidateTask.isPresent()
                    && runningHolder(jdbc, "s.task_id = ?", List.of(candidateTask.get())).isPresent()) {
                continue;
            }
            return Optional.of(candidates.get(index));
        }
        return Optional.empty();
    }

    /**
     * 读取 run 当前在途的正式验收 ID。
     *
     * @param jdbc 读取使用的连接
     * @param runId 原 run ID
     * @return 尚未提交报告且未进入清理的验收 ID，没有在途验收时为空
     * @throws SQLException 查询失败
     */
    private static Optional<String> activeVerificationId(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT id FROM verifier_runs WHERE executor_run_id = ? AND status IN ('ACCEPTED', 'RUNNING') "
                        + "AND copy_state = 'ACTIVE' ORDER BY created_order DESC LIMIT 1")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        }
    }

    /**
     * 检查模型请求的原 run、持久 ID 和角色内位置是否允许登记。
     *
     * @param db 提供共享查询设施的数据句柄
     * @param jdbc 写事务使用的连接
     * @param request 待登记位置与快照的模型请求
     * @return 未收到中止意图的进行中 run 记录
     * @throws NoSuchElementException 原 run 不存在
     * @throws IllegalStateException run 未处于进行中、已登记中止意图，或请求 ID 或位置已登记
     * @throws SQLException 无法读取请求或 run 的持久状态
     */
    private RunRow requireWritableSessionTurn(SqliteDatabase db, Connection jdbc, ModelRequest request)
            throws SQLException {
        RunRow row = db.requireRunRow(jdbc, request.runId());
        requireRunningWithoutAbort(row, "保存模型请求");
        Optional<String> verificationId = request.verificationId();
        if (verificationId.isPresent()) {
            if (row.run().phase().orElse(null) != Run.Phase.VERIFICATION
                    || !verificationId.equals(activeVerificationId(jdbc, request.runId()))) {
                throw new IllegalStateException("模型请求不属于原 run 的在途验收: " + request.id());
            }
        } else if (row.run().phase().orElse(null) != Run.Phase.WORK) {
            throw new IllegalStateException("模型请求不属于原 run 的工作阶段: " + request.id());
        }
        if (db.findSessionTurn(jdbc, request.id()).isPresent()) {
            throw new IllegalStateException("模型请求身份已登记: " + request.id());
        }
        if (turnPositionTaken(jdbc, request)) {
            throw new IllegalStateException("模型请求位置已登记: " + request.id());
        }
        return row;
    }

    /**
     * 在当前事务保存模型请求位置和展开后的完整输入，尝试次数从零开始。
     *
     * @param jdbc 写事务使用的连接
     * @param request 已校验的请求位置及完整输入
     * @param injection 本轮实际可见的 Task 目录位置，Verifier 或缺少目录时为空
     * @param goal Executor 输入绑定的 Run 目标，Verifier 或无目标时为空
     * @throws SQLException 请求无法写入
     */
    private void insertSessionTurn(Connection jdbc, ModelRequest request, Optional<Injection> injection,
            Optional<RunGoal> goal) throws SQLException {
        boolean executor = request.verificationId().isEmpty();
        String sql = executor
                ? "INSERT INTO executor_turns(id, executor_run_id, turn_no, input_snapshot, created_at, goal_message_id) VALUES(?, ?, ?, ?, ?, ?)"
                : "INSERT INTO verifier_turns(id, verifier_run_id, turn_no, input_snapshot, created_at) VALUES(?, ?, ?, ?, ?)";
        try (PreparedStatement insert = jdbc.prepareStatement(sql)) {
            insert.setString(1, request.id());
            insert.setString(2, request.verificationId().orElse(request.runId()));
            insert.setLong(3, request.turnNumber());
            insert.setString(4, ModelJson.writeInput(request.input(), injection));
            insert.setLong(5, System.currentTimeMillis());
            if (executor) {
                insert.setString(6, goal.map(RunGoal::messageId).orElse(null));
            }
            insert.executeUpdate();
        }
    }

    /**
     * 核对自动快照的会话归属、输入位置与发布版本，校验通过后随输入快照写入标记。
     *
     * @param jdbc 当前 Executor Turn 的写事务连接
     * @param request 准备保存完整输入的 Executor 请求
     * @param session 该请求所属的会话
     * @param includedCount 输入末尾纳入的会话消息条数
     * @param injection 组装器确定的自动快照版本和下标
     * @throws IllegalArgumentException 快照与 Session 的 Task 不同，或下标未指向待处理消息前的 Harness 文本
     * @throws IllegalStateException 快照引用的 Task 版本尚未发布
     * @throws SQLException 已发布版本查询失败
     */
    private static void validateTaskContextInjection(Connection jdbc, ModelRequest request, Session session,
            int includedCount, Injection injection) throws SQLException {
        if (!injection.taskId().equals(session.taskId())) {
            throw new IllegalArgumentException("自动快照不属于当前 Session 的 Task");
        }
        int index = injection.messageIndex();
        int lastPosition = request.input().messages().size() - includedCount - 1;
        if (index > lastPosition || (injection.firstUse() && index != lastPosition)) {
            throw new IllegalArgumentException("Task 目录位置无效，新目录应紧邻本次纳入的会话消息");
        }
        TaskContextSnapshot.requireSnapshotMessage(request.input().messages().get(index));
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT 1 FROM task_versions WHERE task_id = ? AND version = ?")) {
            find.setString(1, injection.taskId());
            find.setLong(2, injection.version());
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("自动快照引用未发布的 Task 版本: " + injection);
                }
            }
        }
    }

    /**
     * 判断模型请求的持久位置是否已被占用。
     *
     * @param jdbc 读取使用的连接
     * @param request 待保存的模型请求
     * @return 位置已登记时为 true
     * @throws SQLException 查询失败
     */
    private boolean turnPositionTaken(Connection jdbc, ModelRequest request) throws SQLException {
        try (PreparedStatement count = jdbc.prepareStatement(request.verificationId().isEmpty()
                ? "SELECT COUNT(*) FROM " + SqliteDatabase.SESSION_TURNS
                        + " WHERE run_id = ? AND turn_no = ? AND verification_id IS NULL"
                : "SELECT COUNT(*) FROM " + SqliteDatabase.SESSION_TURNS
                        + " WHERE verification_id = ? AND turn_no = ?")) {
            count.setString(1, request.verificationId().isEmpty() ? request.runId()
                    : request.verificationId().get());
            count.setLong(2, request.turnNumber());
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 0;
            }
        }
    }

    /**
     * 判断指定 run 是否已处于中止终态。
     *
     * @param jdbc 读取使用的连接
     * @param runId run ID
     * @return run 已中止时为 true
     * @throws SQLException 查询失败
     */
    private boolean abortedRun(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement count = jdbc
                .prepareStatement("SELECT COUNT(*) FROM executor_runs WHERE id = ? AND status = 'ABORTED'")) {
            count.setString(1, runId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 0;
            }
        }
    }

    /**
     * 核对消息是其原 run 内可按 Q130 带入下一 run 的普通追加。目标修订只在原 run 内生效。
     *
     * @param jdbc 读取使用的连接
     * @param message 待检查的会话消息
     * @return 消息属于普通追加且原 run 内存在更早的消息时为 true
     * @throws SQLException 查询失败
     */
    private boolean carryableAppend(Connection jdbc, SessionMessage message) throws SQLException {
        try (PreparedStatement count = jdbc.prepareStatement(
                """
                        SELECT 1 FROM session_input_messages m
                        WHERE m.id = ? AND m.goal_revision IS NULL AND EXISTS (
                            SELECT 1 FROM session_input_messages p
                            WHERE p.original_executor_run_id = m.original_executor_run_id AND p.message_no < m.message_no)
                        """)) {
            count.setString(1, message.id());
            try (ResultSet rows = count.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * 复核 run 处于进行中且没有待处理的中止意图。
     *
     * @param row run 的持久化行
     * @param action 被拒绝时写入错误信息的操作名称
     * @throws IllegalStateException run 未处于进行中或已登记中止意图
     */
    static void requireRunningWithoutAbort(RunRow row, String action) {
        if (row.run().status() != Run.Status.RUNNING) {
            throw new IllegalStateException("Run 未处于进行中，无法" + action + ": " + row.run().id());
        }
        if (row.abortIntent().isPresent()) {
            throw new IllegalStateException("Run 已登记中止意图，无法" + action + ": " + row.run().id());
        }
    }

    /**
     * 读取一条调用的完整位置信息。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 调用所属的回复、请求和 run 位置
     * @throws NoSuchElementException Tool Call 不存在
     * @throws SQLException 查询失败
     */
    static ToolCallSite requireToolCallSite(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT c.id AS call_id, c.block_index AS call_block, v.id AS reply_id, "
                        + "" + SqliteDatabase.REPLY_TURN_ID + " AS request_id, r.id AS run_id, r.run_no AS run_number, "
                        + "q.turn_no AS turn_number, q.verification_id FROM agent_tool_calls c "
                        + "JOIN model_replies v ON c.model_reply_id = v.id "
                        + "JOIN " + SqliteDatabase.SESSION_TURNS + " q ON " + SqliteDatabase.REPLY_TURN_ID + " = q.id "
                        + "JOIN executor_runs r ON q.run_id = r.id WHERE c.id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Tool call " + toolCallId);
                }
                return new ToolCallSite(rows.getString("call_id"), rows.getInt("call_block"),
                        rows.getString("reply_id"), rows.getString("request_id"), rows.getString("run_id"),
                        rows.getLong("run_number"), rows.getLong("turn_number"),
                        Optional.ofNullable(rows.getString("verification_id")));
            }
        }
    }

    /**
     * 读取调用已登记的启动记录，按尝试序号排列。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用已保存的启动记录
     * @throws SQLException 查询失败
     */
    private List<ToolAttempt> attemptsOf(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT * FROM agent_tool_attempts WHERE tool_call_id = ? ORDER BY attempt_no")) {
            list.setString(1, toolCallId);
            try (ResultSet rows = list.executeQuery()) {
                List<ToolAttempt> attempts = new ArrayList<>();
                while (rows.next()) {
                    attempts.add(SqliteDatabase.mapToolAttempt(rows));
                }
                return attempts;
            }
        }
    }

    /**
     * 统计调用已登记的启动记录数。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用已保存的启动记录数
     * @throws SQLException 统计失败
     */
    private long attemptCount(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement count = jdbc
                .prepareStatement("SELECT COUNT(*) FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            count.setString(1, toolCallId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 读取调用的下一个尝试序号。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 该调用的下一个尝试序号，从一开始递增
     * @throws SQLException 查询失败
     */
    private static int nextAttemptNumber(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM agent_tool_attempts WHERE tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return (int) rows.getLong(1);
            }
        }
    }

    /**
     * 复核批次中前序调用都已保存最终结果。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 调用所属的模型回复 ID
     * @param blockIndex 当前调用的内容块下标
     * @throws IllegalStateException 存在尚无最终结果的前序调用
     * @throws SQLException 查询失败
     */
    private void requirePrecedingResults(Connection jdbc, String replyId, int blockIndex) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT c.id FROM agent_tool_calls c LEFT JOIN agent_tool_results t ON t.tool_call_id = c.id "
                        + "WHERE c.model_reply_id = ? AND c.block_index < ? AND t.tool_call_id IS NULL")) {
            list.setString(1, replyId);
            list.setInt(2, blockIndex);
            try (ResultSet rows = list.executeQuery()) {
                if (rows.next()) {
                    throw new IllegalStateException("前序调用尚无最终结果: " + rows.getString(1));
                }
            }
        }
    }

    /**
     * 读取一个回复中位于指定调用之后的全部调用 ID，按块下标排列。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 模型回复 ID
     * @param blockIndex 排除的块下标下界
     * @return 批次中尚未覆盖的尾部调用 ID
     * @throws SQLException 查询失败
     */
    private List<String> callsAfter(Connection jdbc, String replyId, int blockIndex) throws SQLException {
        try (PreparedStatement list = jdbc.prepareStatement(
                "SELECT id FROM agent_tool_calls WHERE model_reply_id = ? AND block_index > ? ORDER BY block_index")) {
            list.setString(1, replyId);
            list.setInt(2, blockIndex);
            try (ResultSet rows = list.executeQuery()) {
                List<String> calls = new ArrayList<>();
                while (rows.next()) {
                    calls.add(rows.getString(1));
                }
                return calls;
            }
        }
    }

    /**
     * 保存一条 Tool Call 的完整位置信息。
     *
     * @param toolCallId Tool Call ID
     * @param blockIndex 调用块在原回复中的下标
     * @param replyId 调用所属的模型回复 ID
     * @param requestId 回复对应的模型请求 ID
     * @param runId 请求归属的 run ID
     * @param runNumber 该 run 在会话内的序号
     * @param turnNumber 模型请求在该 run 内的位置
     * @param verificationId 工具请求所属的验收 ID，Executor 请求为空
     */
    record ToolCallSite(String toolCallId, int blockIndex, String replyId, String requestId, String runId,
            long runNumber, long turnNumber, Optional<String> verificationId) {
    }
}
