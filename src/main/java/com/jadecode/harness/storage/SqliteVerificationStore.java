package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.SqliteDatabase.MessageRow;
import com.jadecode.harness.storage.SqliteDatabase.RunRow;
import com.jadecode.harness.storage.SqliteExecutionStore.ToolCallSite;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore;
import com.jadecode.harness.verifier.VerificationTools;
import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 在 SQLite 中保存正式验收、独立历史、报告和副本清理状态。
 * 正式受理在同一事务写入验收记录、提交动作的成功结果并把 run 切到验收阶段；
 * 报告提交在同一事务写入报告、报告动作的工具结果并推进 run 的阶段或终态。
 * 文件复制、模型调用和 Sandbox 操作留在事务之外，失败的写入事务整体回滚。
 */
public final class SqliteVerificationStore implements VerificationStore {

    /** 解析和保存要求来源、验收条件及报告依据使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 字符串列表的读取类型。 */
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    /** 验收存储使用的目标数据库。 */
    private final SqliteDatabase database;

    /**
     * 创建包裹指定数据库的验收存储。
     *
     * @param database 已完成初始化的数据库句柄
     */
    public SqliteVerificationStore(SqliteDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * 在副本准备完成后原子保存验收记录、提交结果和验收阶段。
     *
     * @param verification 当前提交的目标、要求来源、可用副本和已配置的 Verifier 额度
     * @param submissionResult 与验收一同持久化的成功工具结果
     * @return 已受理的验收记录
     * @throws NoSuchElementException 原 run、提交调用或要求消息不存在
     * @throws IllegalArgumentException 提交调用不属于该 run、不是独占批次，或要求来源不符合约定
     * @throws IllegalStateException 当前 run 无法受理新验收
     */
    @Override
    public VerificationRun accept(VerificationRun verification, ToolResult submissionResult) {
        Objects.requireNonNull(verification, "verification");
        Objects.requireNonNull(submissionResult, "submissionResult");
        if (submissionResult.status() != ToolResult.Status.SUCCESS
                || submissionResult.source() != ToolResult.Source.HARNESS) {
            throw new IllegalArgumentException("验收提交结果必须是由 Harness 记录的成功结果");
        }
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            RunRow row = db.requireRunRow(jdbc, verification.runId());
            Run run = row.run();
            if (run.status() != Run.Status.RUNNING) {
                throw new IllegalStateException("Run " + run.id() + " 未处于进行中，无法受理验收");
            }
            if (row.abortIntent().isPresent()) {
                throw new IllegalStateException("Run " + run.id() + " 已登记中止意图，无法受理验收");
            }
            if (run.phase().orElse(null) != Run.Phase.WORK) {
                throw new IllegalStateException("Run " + run.id() + " 不处于工作阶段，无法受理验收");
            }
            Optional<VerificationRun> existing = findBySubmission(jdbc, verification.submissionToolCallId());
            if (existing.isPresent()) {
                return existing.orElseThrow();
            }
            ToolCallSite site = SqliteExecutionStore.requireToolCallSite(jdbc, verification.submissionToolCallId());
            if (!site.runId().equals(verification.runId()) || site.verificationId().isPresent()) {
                throw new IllegalArgumentException("提交调用不属于该 run 的 Executor 历史");
            }
            if (!VerificationTools.SUBMIT_VERIFICATION.equals(toolName(db, jdbc, site))) {
                throw new IllegalArgumentException("验收受理调用不是提交验收动作");
            }
            if (toolCallCount(jdbc, site.replyId()) != 1) {
                throw new IllegalArgumentException("提交验收动作必须独占工具批次");
            }
            if (!submissionResult.toolCallId().equals(verification.submissionToolCallId())) {
                throw new IllegalArgumentException("提交结果与提交调用不一致");
            }
            if (db.findToolResult(jdbc, verification.submissionToolCallId()).isPresent()) {
                throw new IllegalStateException("提交调用已有最终结果，但未登记验收");
            }
            if (findActive(jdbc, verification.runId()).isPresent()) {
                throw new IllegalStateException("Run " + verification.runId() + " 已有另一在途验收");
            }
            validateRequirementMessages(db, jdbc, verification);
            long generation = deliveryGeneration(jdbc, verification.runId());
            long createdOrder = db.nextCounter(jdbc, "verification");
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO verifier_runs(id, executor_run_id, submission_tool_call_id, delivery_goal, "
                            + "acceptance_criteria, requirement_message_ids, copy_id, copy_path, reply_limit, "
                            + "delivery_generation, created_order, copy_state, session_id, status, accepted_at) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, 'ACCEPTED', ?)")) {
                insert.setString(1, verification.id());
                insert.setString(2, verification.runId());
                insert.setString(3, verification.submissionToolCallId());
                insert.setString(4, verification.delivery().goal());
                insert.setString(5, writeList(verification.delivery().acceptanceCriteria()));
                insert.setString(6, writeList(verification.requirementMessageIds()));
                insert.setString(7, verification.copy().id());
                insert.setString(8, verification.copy().directory().toString());
                insert.setInt(9, verification.replyLimit());
                insert.setLong(10, generation);
                insert.setLong(11, createdOrder);
                insert.setString(12, run.sessionId());
                insert.setLong(13, System.currentTimeMillis());
                insert.executeUpdate();
            }
            long resultSequence = db.nextCounter(jdbc, "evidence-sequence");
            SqliteExecutionStore.insertToolResult(jdbc, submissionResult, resultSequence);
            Run verifying = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                    Run.Status.RUNNING, Optional.of(Run.Phase.VERIFICATION), Optional.empty());
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE executor_runs SET phase = 'VERIFICATION', status_reason = NULL WHERE id = ?")) {
                update.setString(1, run.id());
                update.executeUpdate();
            }
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, run.id(),
                    CommitLogJson.writeRunView(verifying));
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.VERIFICATION_REQUESTED_KIND,
                    verification.id(), CommitLogJson.writeTimelineEvent(new RunTimelineEvents.VerificationRequested(
                            run.id(), verification.id(), verification.submissionToolCallId(),
                            verification.delivery().goal())));
            SqliteExecutionStore.logResultTurnView(db, jdbc, submissionResult.toolCallId(),
                    List.of(new Evidence<>(resultSequence, submissionResult)));
            return findById(jdbc, verification.id()).orElseThrow();
        });
    }

    /**
     * 读取某个独占提交动作原先受理的验收。
     *
     * @param toolCallId 提交验收动作的持久 ID
     * @return 对应的验收，尚未完成受理时为空
     */
    @Override
    public Optional<VerificationRun> findBySubmission(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return database.read(db -> findBySubmission(db.jdbc(), toolCallId));
    }

    /**
     * 读取原 run 当前仍在进行的验收。
     *
     * @param runId 原 run ID
     * @return 当前正式验收，没有在途验收时为空
     */
    @Override
    public Optional<VerificationRun> findActive(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> findActive(db.jdbc(), runId));
    }

    /**
     * 启动已受理的验收，恢复推进时沿用首次开始时间。
     *
     * @param verificationId 正式验收 ID
     */
    @Override
    public void markVerifierRunStarted(String verificationId) {
        database.write(db -> {
            try (PreparedStatement update = db.jdbc().prepareStatement(
                    "UPDATE verifier_runs SET status = 'RUNNING', started_at = ? WHERE id = ? AND status = 'ACCEPTED'")) {
                update.setLong(1, System.currentTimeMillis());
                update.setString(2, verificationId);
                update.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 读取原 run 最近一次受理的验收。
     *
     * @param runId 原 run ID
     * @return 最近受理的验收，尚未受理过验收时为空
     */
    @Override
    public Optional<VerificationRun> findLatest(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> findLatest(db.jdbc(), runId));
    }

    /**
     * 读取全部仍在进行的验收。
     *
     * @return 尚未提交报告且未进入清理的验收
     */
    @Override
    public List<VerificationRun> listActive() {
        return database.read(db -> listByState(db.jdbc(), "ACTIVE", true));
    }

    /**
     * 读取已经结束但副本尚未确认清理的验收。
     *
     * @return 待清理的验收
     */
    @Override
    public List<VerificationRun> listPendingCleanup() {
        return database.read(db -> listByState(db.jdbc(), "PENDING_CLEANUP", false));
    }

    /**
     * 把原 run 当前在途的验收标记为待清理。
     *
     * @param runId 原 run ID
     */
    @Override
    public void markActiveCleanupPending(String runId) {
        Objects.requireNonNull(runId, "runId");
        database.write(db -> {
            try (PreparedStatement update = db.jdbc().prepareStatement(
                    "UPDATE verifier_runs SET copy_state = 'PENDING_CLEANUP', status = 'ABORTED', finished_at = ? "
                            + "WHERE executor_run_id = ? AND status IN ('ACCEPTED', 'RUNNING') AND copy_state = 'ACTIVE'")) {
                update.setLong(1, System.currentTimeMillis());
                update.setString(2, runId);
                update.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 在确认副本已经删除后标记该次验收的收尾完成。
     *
     * @param verificationId 正式验收 ID
     */
    @Override
    public void markCopyCleaned(String verificationId) {
        Objects.requireNonNull(verificationId, "verificationId");
        database.write(db -> {
            try (PreparedStatement update = db.jdbc().prepareStatement(
                    "UPDATE verifier_runs SET copy_state = 'CLEANED' WHERE id = ?")) {
                update.setString(1, verificationId);
                update.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 按单次正式验收读取其独立模型历史。
     *
     * @param verificationId 正式验收 ID
     * @return 该次验收的模型请求、回复和工具结果
     * @throws NoSuchElementException 验收不存在
     */
    @Override
    public List<ModelTurn> readHistory(String verificationId) {
        Objects.requireNonNull(verificationId, "verificationId");
        requireVerificationExists(verificationId);
        return new SqliteHistoryReader(database).readVerifierHistory(verificationId);
    }

    /**
     * 读取该次验收位置最近的模型请求及其已提交断点。
     *
     * @param verificationId 正式验收 ID
     * @return 最近请求的固定输入、尝试次数及完整回复，尚无请求时为空
     * @throws NoSuchElementException 验收不存在
     */
    @Override
    public Optional<ModelProgress> readLatestVerifierTurn(String verificationId) {
        Objects.requireNonNull(verificationId, "verificationId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            requireVerificationExists(jdbc, verificationId);
            com.jadecode.harness.model.ModelRequest request;
            int attempts;
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT * FROM " + SqliteDatabase.SESSION_TURNS
                            + " WHERE verification_id = ? ORDER BY turn_no DESC LIMIT 1")) {
                find.setString(1, verificationId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.<ModelProgress>empty();
                    }
                    request = SqliteDatabase.mapSessionTurn(rows);
                    attempts = rows.getInt("attempt_count");
                }
            }
            Optional<com.jadecode.harness.model.StoredModelReply> reply = db.findReply(jdbc, request.id())
                    .map(SqliteDatabase.ReplyRow::reply);
            return Optional.of(new ModelProgress(request, attempts, reply));
        });
    }

    /**
     * 统计该次验收已经提交的完整模型回复。
     *
     * @param verificationId 正式验收 ID
     * @return 该次验收已消耗的回复额度
     * @throws NoSuchElementException 验收不存在
     */
    @Override
    public int countCommittedReplies(String verificationId) {
        Objects.requireNonNull(verificationId, "verificationId");
        return database.read(db -> {
            Connection jdbc = db.jdbc();
            requireVerificationExists(jdbc, verificationId);
            try (PreparedStatement count = jdbc.prepareStatement(
                    "SELECT COUNT(*) FROM model_replies v JOIN verifier_turns q ON v.verifier_turn_id = q.id"
                            + " WHERE q.verifier_run_id = ?")) {
                count.setString(1, verificationId);
                try (ResultSet rows = count.executeQuery()) {
                    rows.next();
                    return (int) rows.getLong(1);
                }
            }
        });
    }

    /**
     * 在同一事务提交报告、报告动作的工具结果，并推进原 run。
     *
     * @param report 对当前正式验收及其交付目标作出的结论
     * @param reportResult 报告动作的最终工具结果
     * @return 报告和本次提交后的 run 状态
     * @throws NoSuchElementException 验收或报告调用不存在
     * @throws IllegalArgumentException 报告工具结果不属于该次验收或不是独占批次
     * @throws IllegalStateException 报告与已提交结果冲突，或验收已经失去推进原 run 的资格
     */
    @Override
    public ReportCommit commitReport(VerificationReport report, ToolResult reportResult) {
        return commitReport(report, Optional.of(reportResult));
    }

    /**
     * 将 Harness 发现的环境故障作为失败报告提交并原子切回工作阶段。
     *
     * @param verificationId 当前正式验收 ID
     * @param summary 环境故障原因
     * @param evidence 本次故障的执行信息
     * @return 已提交的报告与原 run 状态
     */
    @Override
    public ReportCommit commitEnvironmentFailure(String verificationId, String summary, List<String> evidence) {
        return commitReport(new VerificationReport(verificationId, false, summary, evidence), Optional.empty());
    }

    /**
     * 复核验收归属和阶段，在同一事务保存报告、阶段和副本状态。模型提交时一并保存报告调用结果。
     *
     * @param report 正式验收的结论
     * @param reportResult 模型提交报告的工具结果，Harness 环境故障报告时为空
     * @return 已提交的报告与原 run 状态
     */
    private ReportCommit commitReport(VerificationReport report, Optional<ToolResult> reportResult) {
        Objects.requireNonNull(report, "report");
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            VerificationRun verification = findById(jdbc, report.verificationId())
                    .orElseThrow(() -> new NoSuchElementException("Verification " + report.verificationId()));
            RunRow row = db.requireRunRow(jdbc, verification.runId());
            Optional<Evidence<VerificationReport>> existing = readReport(jdbc, report.verificationId());
            if (existing.isPresent()) {
                if (!existing.orElseThrow().value().equals(report)) {
                    throw new IllegalStateException("同一验收已提交另一份报告");
                }
                return new ReportCommit(existing.orElseThrow(), row.run());
            }
            Run run = row.run();
            if (run.status() != Run.Status.RUNNING) {
                throw new IllegalStateException("Run " + run.id() + " 未处于进行中，无法提交验收报告");
            }
            if (row.abortIntent().isPresent()) {
                throw new IllegalStateException("Run " + run.id() + " 已登记中止意图，无法提交验收报告");
            }
            if (run.phase().orElse(null) != Run.Phase.VERIFICATION) {
                throw new IllegalStateException("Run " + run.id() + " 不处于验收阶段");
            }
            if (!verificationState(jdbc, verification.id()).active()) {
                throw new IllegalStateException("验收已经不能推进原 run: " + verification.id());
            }
            if (reportResult.isPresent()) {
                validateReportResult(db, jdbc, report.verificationId(), reportResult.orElseThrow());
            }
            boolean complete = report.passed()
                    && SqliteExecutionStore.pendingUserMessageCount(jdbc, run.id(), run.sessionId()) == 0;
            long sequence = db.nextCounter(jdbc, "evidence-sequence");
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO verifier_reports(verifier_run_id, passed, summary, evidence, evidence_sequence, committed_at) "
                            + "VALUES(?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, report.verificationId());
                insert.setInt(2, report.passed() ? 1 : 0);
                insert.setString(3, report.summary());
                insert.setString(4, writeList(report.evidence()));
                insert.setLong(5, sequence);
                insert.setLong(6, System.currentTimeMillis());
                insert.executeUpdate();
            }
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE verifier_runs SET status = 'COMPLETED', copy_state = 'PENDING_CLEANUP', finished_at = ? WHERE id = ?")) {
                update.setLong(1, System.currentTimeMillis());
                update.setString(2, report.verificationId());
                update.executeUpdate();
            }
            if (reportResult.isPresent()) {
                long resultSequence = db.nextCounter(jdbc, "evidence-sequence");
                ToolResult result = reportResult.orElseThrow();
                SqliteExecutionStore.insertToolResult(jdbc, result, resultSequence);
                SqliteExecutionStore.logResultTurnView(db, jdbc, result.toolCallId(),
                        List.of(new Evidence<>(resultSequence, result)));
            }
            Run next;
            if (complete) {
                next = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                        Run.Status.COMPLETED, run.phase(), Optional.empty());
                try (PreparedStatement update = jdbc.prepareStatement(
                        "UPDATE executor_runs SET status = 'COMPLETED', status_reason = NULL, finished_at = ? WHERE id = ?")) {
                    update.setLong(1, System.currentTimeMillis());
                    update.setString(2, run.id());
                    update.executeUpdate();
                }
            } else {
                next = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                        Run.Status.RUNNING, Optional.of(Run.Phase.WORK), Optional.empty());
                try (PreparedStatement update = jdbc.prepareStatement(
                        "UPDATE executor_runs SET status = 'RUNNING', phase = 'WORK', status_reason = NULL WHERE id = ?")) {
                    update.setString(1, run.id());
                    update.executeUpdate();
                }
                SqliteExecutionStore.appendHarnessMessage(db, jdbc, row, reportMessage(report));
            }
            long position = db.nextSessionCommitPosition(jdbc, run.sessionId());
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.RUN_KIND, run.id(),
                    CommitLogJson.writeRunView(next));
            db.appendSessionReplayEntry(jdbc, run.sessionId(), position, CommitLogJson.VERIFICATION_RESULT_KIND,
                    verification.id(), CommitLogJson.writeTimelineEvent(new RunTimelineEvents.VerificationResult(
                            run.id(), verification.id(), report.passed(), report.summary())));
            return new ReportCommit(new Evidence<>(sequence, report), next);
        });
    }

    /**
     * 核对模型报告动作的归属、独占批次、结果类型以及该调用既有状态。
     *
     * @param db 当前写事务所属数据库
     * @param jdbc 当前写事务的连接
     * @param verificationId 正式验收 ID
     * @param reportResult 报告调用的最终结果
     * @throws SQLException 查询调用或批次失败
     */
    private static void validateReportResult(SqliteDatabase db, Connection jdbc, String verificationId,
            ToolResult reportResult) throws SQLException {
        ToolCallSite site = SqliteExecutionStore.requireToolCallSite(jdbc, reportResult.toolCallId());
        if (!site.verificationId().equals(Optional.of(verificationId))) {
            throw new IllegalArgumentException("报告工具结果不属于该次验收");
        }
        if (!VerificationTools.SUBMIT_VERIFICATION_REPORT.equals(toolName(db, jdbc, site))) {
            throw new IllegalArgumentException("验收报告调用不是报告动作");
        }
        if (toolCallCount(jdbc, site.replyId()) != 1) {
            throw new IllegalArgumentException("验收报告动作必须独占工具批次");
        }
        if (reportResult.status() != ToolResult.Status.SUCCESS
                || reportResult.source() != ToolResult.Source.HARNESS) {
            throw new IllegalArgumentException("验收报告结果必须是由 Harness 记录的成功结果");
        }
        if (db.findToolResult(jdbc, reportResult.toolCallId()).isPresent()) {
            throw new IllegalStateException("报告调用已有最终结果，但未登记报告");
        }
    }

    /**
     * 读取原 run 各次已结束验收的报告及其原始证据序号。
     *
     * @param runId 原 run ID
     * @return 按报告提交顺序排列的验收证据
     */
    @Override
    public List<Evidence<VerificationReport>> readReports(String runId) {
        Objects.requireNonNull(runId, "runId");
        return database.read(db -> {
            try (PreparedStatement list = db.jdbc().prepareStatement(
                    "SELECT p.* FROM verifier_reports p JOIN verifier_runs v ON p.verifier_run_id = v.id "
                            + "WHERE v.executor_run_id = ? ORDER BY p.evidence_sequence")) {
                list.setString(1, runId);
                try (ResultSet rows = list.executeQuery()) {
                    List<Evidence<VerificationReport>> reports = new ArrayList<>();
                    while (rows.next()) {
                        reports.add(mapReport(rows));
                    }
                    return reports;
                }
            }
        });
    }

    /**
     * 在读取连接上按提交动作查找验收。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId 提交动作 ID
     * @return 验收记录
     * @throws SQLException 查询失败
     */
    private static Optional<VerificationRun> findBySubmission(Connection jdbc, String toolCallId)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM verifier_runs WHERE submission_tool_call_id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapVerification(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 在读取连接上查找 run 当前在途的验收。
     *
     * @param jdbc 读取使用的连接
     * @param runId 原 run ID
     * @return 在途验收
     * @throws SQLException 查询失败
     */
    private static Optional<VerificationRun> findActive(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM verifier_runs WHERE executor_run_id = ? AND status IN ('ACCEPTED', 'RUNNING') "
                        + "AND copy_state = 'ACTIVE' ORDER BY created_order DESC LIMIT 1")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapVerification(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 在读取连接上查找 run 最近受理的验收。
     *
     * @param jdbc 读取使用的连接
     * @param runId 原 run ID
     * @return 最近受理的验收
     * @throws SQLException 查询失败
     */
    private static Optional<VerificationRun> findLatest(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM verifier_runs WHERE executor_run_id = ? ORDER BY created_order DESC LIMIT 1")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapVerification(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 在读取连接上按 ID 查找验收。
     *
     * @param jdbc 读取使用的连接
     * @param verificationId 正式验收 ID
     * @return 验收记录
     * @throws SQLException 查询失败
     */
    private static Optional<VerificationRun> findById(Connection jdbc, String verificationId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM verifier_runs WHERE id = ?")) {
            find.setString(1, verificationId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapVerification(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按副本状态列出验收。
     *
     * @param jdbc 读取使用的连接
     * @param state 副本状态
     * @param activeOnly 是否只要求未提交报告
     * @return 验收记录
     * @throws SQLException 查询失败
     */
    private static List<VerificationRun> listByState(Connection jdbc, String state, boolean activeOnly)
            throws SQLException {
        String query = "SELECT * FROM verifier_runs WHERE copy_state = ?"
                + (activeOnly ? " AND status IN ('ACCEPTED', 'RUNNING')" : "") + " ORDER BY created_order";
        try (PreparedStatement list = jdbc.prepareStatement(query)) {
            list.setString(1, state);
            try (ResultSet rows = list.executeQuery()) {
                List<VerificationRun> verifications = new ArrayList<>();
                while (rows.next()) {
                    verifications.add(mapVerification(rows));
                }
                return verifications;
            }
        }
    }

    /**
     * 读取 run 当前交付代次。
     *
     * @param jdbc 读取使用的连接
     * @param runId run ID
     * @return 当前交付代次
     * @throws SQLException 查询失败
     */
    private static long deliveryGeneration(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT delivery_generation FROM executor_runs WHERE id = ?")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /**
     * 校验冻结要求按会话顺序来自当前 run 已实际纳入的 Executor 请求。
     *
     * @param jdbc 写事务使用的连接
     * @param verification 待受理的验收
     * @throws SQLException 查询失败
     * @throws IllegalArgumentException 要求来源为空、重复、顺序不符或不属于当前 run
     */
    private static void validateRequirementMessages(SqliteDatabase db, Connection jdbc,
            VerificationRun verification) throws SQLException {
        if (verification.requirementMessageIds().isEmpty()) {
            throw new IllegalArgumentException("正式验收至少需要一条已纳入的用户要求");
        }
        long previous = 0;
        for (String messageId : verification.requirementMessageIds()) {
            MessageRow row = db.findMessageRow(jdbc, messageId)
                    .orElseThrow(() -> new NoSuchElementException("Message " + messageId));
            SessionMessage message = row.message();
            if (message.source() != SessionMessage.Source.USER
                    || !message.sessionId().equals(sessionIdOf(jdbc, verification.runId()))
                    || message.includedModelRequestId().isEmpty()) {
                throw new IllegalArgumentException("要求消息不满足纳入条件: " + messageId);
            }
            if (message.number() <= previous) {
                throw new IllegalArgumentException("要求消息顺序不符合会话序号: " + messageId);
            }
            previous = message.number();
            String requestId = message.includedModelRequestId().orElseThrow();
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT run_id FROM " + SqliteDatabase.SESSION_TURNS
                            + " WHERE id = ? AND verification_id IS NULL")) {
                find.setString(1, requestId);
                try (ResultSet rows = find.executeQuery()) {
                    if (!rows.next() || !rows.getString("run_id").equals(verification.runId())) {
                        throw new IllegalArgumentException("要求消息未纳入当前 run 的 Executor 请求: " + messageId);
                    }
                }
            }
        }
    }

    /**
     * 读取 run 所属会话 ID。
     *
     * @param jdbc 读取使用的连接
     * @param runId run ID
     * @return 会话 ID
     * @throws SQLException 查询失败
     */
    private static String sessionIdOf(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT session_id FROM executor_runs WHERE id = ?")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Run " + runId);
                }
                return rows.getString(1);
            }
        }
    }

    /**
     * 读取工具调用在原模型回复中的名称。
     *
     * @param db 提供共享查询设施的数据句柄
     * @param jdbc 读取使用的连接
     * @param site 工具调用在回复和请求中的位置
     * @return 原调用块中的工具名
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 模型回复或调用不存在
     */
    private static String toolName(SqliteDatabase db, Connection jdbc, ToolCallSite site) throws SQLException {
        ToolCall call = db.requireToolCall(jdbc, site.toolCallId());
        StoredModelReply reply = db.findReply(jdbc, site.requestId())
                .orElseThrow(() -> new NoSuchElementException("回复 " + site.replyId()))
                .reply();
        return reply.resolveToolCall(call).name();
    }

    /**
     * 统计模型回复中的工具调用数量。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 模型回复 ID
     * @return 调用数量
     * @throws SQLException 查询失败
     */
    private static int toolCallCount(Connection jdbc, String replyId) throws SQLException {
        try (PreparedStatement count = jdbc.prepareStatement(
                "SELECT COUNT(*) FROM agent_tool_calls WHERE model_reply_id = ?")) {
            count.setString(1, replyId);
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return (int) rows.getLong(1);
            }
        }
    }

    /**
     * 读取验收的副本状态。
     *
     * @param jdbc 读取使用的连接
     * @param verificationId 正式验收 ID
     * @return 当前副本状态
     * @throws SQLException 查询失败
     */
    private static VerificationState verificationState(Connection jdbc, String verificationId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT status, copy_state FROM verifier_runs WHERE id = ?")) {
            find.setString(1, verificationId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new NoSuchElementException("Verification " + verificationId);
                }
                return new VerificationState(rows.getString("status"),
                        rows.getString("copy_state"));
            }
        }
    }

    /**
     * 确认验收存在。
     *
     * @param verificationId 正式验收 ID
     * @throws NoSuchElementException 验收不存在
     */
    private void requireVerificationExists(String verificationId) {
        database.read(db -> {
            requireVerificationExists(db.jdbc(), verificationId);
            return null;
        });
    }

    /**
     * 在给定连接上确认验收存在。
     *
     * @param jdbc 读取使用的连接
     * @param verificationId 正式验收 ID
     * @throws SQLException 查询失败
     * @throws NoSuchElementException 验收不存在
     */
    private static void requireVerificationExists(Connection jdbc, String verificationId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT COUNT(*) FROM verifier_runs WHERE id = ?")) {
            find.setString(1, verificationId);
            try (ResultSet rows = find.executeQuery()) {
                rows.next();
                if (rows.getLong(1) == 0) {
                    throw new NoSuchElementException("Verification " + verificationId);
                }
            }
        }
    }

    /**
     * 读取一份已提交报告。
     *
     * @param jdbc 读取使用的连接
     * @param verificationId 正式验收 ID
     * @return 报告及其证据序号
     * @throws SQLException 查询失败
     */
    private static Optional<Evidence<VerificationReport>> readReport(Connection jdbc, String verificationId)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM verifier_reports WHERE verifier_run_id = ?")) {
            find.setString(1, verificationId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapReport(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 从查询结果还原验收记录。
     *
     * @param rows 验收表当前行
     * @return 验收记录
     * @throws SQLException 读取失败
     */
    private static VerificationRun mapVerification(ResultSet rows) throws SQLException {
        Delivery delivery = new Delivery(rows.getString("delivery_goal"),
                readList(rows.getString("acceptance_criteria")));
        Copy copy = new Copy(rows.getString("copy_id"), Path.of(rows.getString("copy_path")));
        return new VerificationRun(rows.getString("id"), rows.getString("executor_run_id"),
                rows.getString("submission_tool_call_id"), delivery,
                readList(rows.getString("requirement_message_ids")), copy, rows.getInt("reply_limit"),
                rows.getLong("delivery_generation"));
    }

    /**
     * 从查询结果还原报告。
     *
     * @param rows 报告表当前行
     * @return 报告及其证据序号
     * @throws SQLException 读取失败
     */
    private static Evidence<VerificationReport> mapReport(ResultSet rows) throws SQLException {
        VerificationReport report = new VerificationReport(rows.getString("verifier_run_id"),
                rows.getInt("passed") != 0, rows.getString("summary"), readList(rows.getString("evidence")));
        return new Evidence<>(rows.getLong("evidence_sequence"), report);
    }

    /**
     * 把报告整理为交给 Executor 的 Harness 消息。
     *
     * @param report 本次验收报告
     * @return 包含结论、依据和后续动作的消息正文
     */
    private static String reportMessage(VerificationReport report) {
        StringBuilder body = new StringBuilder();
        body.append("【验收报告 ").append(report.verificationId()).append("】")
                .append(report.passed() ? "通过" : "未通过").append('\n')
                .append("结论: ").append(report.summary()).append('\n');
        if (!report.evidence().isEmpty()) {
            body.append("依据:\n");
            for (String item : report.evidence()) {
                body.append("- ").append(item).append('\n');
            }
        }
        if (report.passed()) {
            body.append("验收通过，但仍有待处理用户消息。请先处理这些消息；如交付目标改变，修复后重新提交验收。");
        } else {
            body.append("请根据报告诊断或修复；需要交付时重新调用 submit_verification。");
        }
        return body.toString();
    }

    /**
     * 把字符串列表写入 JSON 文本。
     *
     * @param values 待写入的列表
     * @return JSON 数组文本
     */
    private static String writeList(List<String> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法保存验收字符串列表", failure);
        }
    }

    /**
     * 从 JSON 文本读取字符串列表。
     *
     * @param value JSON 数组文本
     * @return 读取出的列表
     */
    private static List<String> readList(String value) {
        try {
            return List.copyOf(JSON.readValue(value, STRING_LIST));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法读取验收字符串列表", failure);
        }
    }

    /**
     * 保存验收的运行和副本清理状态。
     *
     * @param status 验收的执行状态
     * @param copyState 副本状态
     */
    private record VerificationState(String status, String copyState) {

        /**
         * 判断验收是否仍可推进原 run。
         *
         * @return 副本仍在原验收中且尚未提交报告时为 true
         */
        private boolean active() {
            return ("ACCEPTED".equals(status) || "RUNNING".equals(status)) && "ACTIVE".equals(copyState);
        }
    }
}
