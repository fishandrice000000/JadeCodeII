package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.task.CuratorRunStore;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskMemoryDraft;
import com.jadecode.harness.task.TaskStore.CurationReview;
import com.jadecode.harness.tool.ToolResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 在 SQLite 中保存 Curator 断点并按整理轮读取已提交历史。 */
public final class SqliteCuratorRunStore implements CuratorRunStore {

    /** 序列化整理设置、材料标识和进度。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 整理执行或发布是否还有待处理的工作。 */
    static final String UNFINISHED = "(status = 'RUNNING' OR publication_status = 'PENDING')";

    /** 提供短写事务和证据序号。 */
    private final SqliteDatabase database;

    /**
     * 创建整理执行存储。
     *
     * @param database 所属数据库
     */
    SqliteCuratorRunStore(SqliteDatabase database) {
        this.database = database;
    }

    /**
     * 开始整理或读取已有的持久断点，重启时使用原轮冻结的设置。
     *
     * @param context 本轮基线和材料
     * @param settings 新轮使用的设置
     * @return 此轮执行断点
     */
    @Override
    public Checkpoint open(CurationContext context, CurationSettings settings) {
        FrozenMaterials frozen = new FrozenMaterials(
                context.summaries().stream().map(item -> item.request().id()).toList(),
                context.notes().stream().map(note -> note.toolCallId()).toList());
        return database.write(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement find = jdbc.prepareStatement(
                    "SELECT * FROM curator_runs WHERE task_id = ? AND " + UNFINISHED)) {
                find.setString(1, context.base().taskId());
                try (ResultSet rows = find.executeQuery()) {
                    if (rows.next()) {
                        if (context.base().version() != rows.getLong("base_version")
                                || !frozen.equals(readMaterials(rows.getString("frozen_materials")))) {
                            throw new IllegalStateException("恢复 Curator 时必须使用原基线和冻结材料");
                        }
                        String runId = rows.getString("id");
                        String submission = rows.getString("submission_snapshot");
                        Optional<ModelProgress> turn = latestTurn(jdbc, runId);
                        Map<String, ToolResult> results = new LinkedHashMap<>();
                        for (var call : turn.flatMap(ModelProgress::reply).map(StoredModelReply::toolCalls)
                                .orElseGet(List::of)) {
                            ToolExecutionSql.findToolResult(jdbc, call.id())
                                    .ifPresent(result -> results.put(call.id(), result));
                        }
                        return new Checkpoint(runId, readSettings(rows.getString("settings_snapshot")),
                                new TaskMemoryDraft(rows.getLong("draft_revision"),
                                        TaskJson.readEdits(rows.getString("draft_edits"))),
                                JSON.readValue(rows.getString("review_progress"), ReadProgress.class), turn,
                                results, countResults(jdbc, runId),
                                submission == null ? Optional.empty() : Optional.of(readSubmission(submission)));
                    }
                } catch (JsonProcessingException failure) {
                    throw new SQLException("无法读取 Curator 断点", failure);
                }
            }
            String runId = "curator-" + UUID.randomUUID();
            ReadProgress progress = ReadProgress.empty();
            try (PreparedStatement insert = jdbc.prepareStatement(
                    """
                            INSERT INTO curator_runs(id, task_id, base_version, frozen_materials, settings_snapshot,
                                review_progress, reply_limit, status, started_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'RUNNING', ?)
                            """)) {
                insert.setString(1, runId);
                insert.setString(2, context.base().taskId());
                insert.setLong(3, context.base().version());
                insert.setString(4, write(frozen));
                insert.setString(5, writeSettings(settings));
                insert.setString(6, write(progress));
                insert.setInt(7, settings.turnLimit());
                insert.setLong(8, System.currentTimeMillis());
                insert.executeUpdate();
            }
            append(jdbc, runId, "run", runId, JSON.createObjectNode().put("status", "RUNNING").toString());
            return new Checkpoint(runId, settings, TaskMemoryDraft.EMPTY, progress, Optional.empty(), Map.of(), 0,
                    Optional.empty());
        });
    }

    /**
     * 保存一个逻辑 Turn 的完整输入与进入该输入的材料。
     *
     * @param request 即将发出的逻辑请求
     * @param progress 最新阅读进度
     */
    @Override
    public void saveCuratorTurn(ModelRequest request, ReadProgress progress) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement insert = jdbc.prepareStatement(
                    "INSERT INTO curator_turns(id, curator_run_id, turn_no, input_snapshot, created_at)"
                            + " VALUES(?, ?, ?, ?, ?)")) {
                insert.setString(1, request.id());
                insert.setString(2, request.runId());
                insert.setLong(3, request.turnNumber());
                insert.setString(4, ModelJson.writeInput(request.input(), Optional.empty()));
                insert.setLong(5, System.currentTimeMillis());
                insert.executeUpdate();
            }
            saveProgress(jdbc, request.runId(), progress);
            append(jdbc, request.runId(), "model_turn", request.id(),
                    CommitLogJson.writeRequestTurnView(request.runId(), 1, Optional.empty(),
                            request.id(), request.turnNumber()));
            return null;
        });
    }

    /**
     * 在一个事务内提交带来源尝试的模型回复、工具调用和对应回放记录。
     *
     * @param runId 整理轮 ID
     * @param reply 完整回复和调用引用
     * @param attemptId 该回复来自的同一 Turn 已登记尝试
     * @param inputTokens 供应商报告的输入量
     */
    @Override
    public void saveModelReply(String runId, StoredModelReply reply, String attemptId, Optional<Integer> inputTokens) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            long turn = turnNumber(jdbc, runId, reply.requestId());
            long evidence = db.nextCounter(jdbc, "evidence-sequence");
            ModelReplySql.insertReply(jdbc, reply, attemptId, inputTokens, "curator_turn_id", evidence);
            append(jdbc, runId, "model_turn", reply.requestId(), CommitLogJson.writeReplyTurnView(
                    runId, 1, Optional.empty(), reply.requestId(), turn, new Evidence<>(evidence, reply)));
            return null;
        });
    }

    /**
     * 为进程内工具登记尝试。重启后发现之前的尝试没有回执时，先记录它已中断。
     *
     * @param runId 整理轮 ID
     * @param toolCallId 已提交的工具调用
     */
    @Override
    public void recordToolAttempt(String runId, String toolCallId) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            callTurn(jdbc, runId, toolCallId);
            ToolExecutionSql.finishOpenToolAttempt(jdbc, toolCallId, "INTERRUPTED", null);
            ToolExecutionSql.insertInProcessToolAttempt(jdbc, toolCallId);
            return null;
        });
    }

    /**
     * 保存工具的最终结果，并在同一事务更新材料断点或接受整理提交。
     *
     * @param runId 整理轮 ID
     * @param result 工具回执
     * @param progress 工具返回后的阅读进度
     * @param edited 本次工具受理的草稿修订，普通读取和正式提交为空
     * @param submission 本次接受的整理提交
     */
    @Override
    public void saveToolResult(String runId, ToolResult result, ReadProgress progress, Optional<TaskMemoryDraft> edited,
            Optional<CurationSubmission> submission) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            CallTurn callTurn = callTurn(jdbc, runId, result.toolCallId());
            long evidence = db.nextCounter(jdbc, "evidence-sequence");
            ToolExecutionSql.insertToolResult(jdbc, result, evidence);
            saveProgress(jdbc, runId, progress);
            long position = nextPosition(jdbc, runId);
            long createdAt = System.currentTimeMillis();
            append(jdbc, runId, position, createdAt, "model_turn", callTurn.id(),
                    CommitLogJson.writeResultTurnView(runId, 1, Optional.empty(), callTurn.id(),
                            callTurn.number(), List.of(new Evidence<>(evidence, result))));
            if (edited.isPresent()) {
                TaskMemoryDraft draft = edited.orElseThrow();
                // 草稿、修订号和此调用的回执同成同败。旧修订不能覆盖新草稿。
                try (PreparedStatement update = jdbc.prepareStatement(
                        "UPDATE curator_runs SET draft_revision=?, draft_edits=? "
                                + "WHERE id=? AND draft_revision=? AND status='RUNNING'")) {
                    update.setLong(1, draft.revision());
                    update.setString(2, TaskJson.writeEdits(draft.edits()));
                    update.setString(3, runId);
                    update.setLong(4, draft.revision() - 1);
                    if (update.executeUpdate() != 1) {
                        throw new SQLException("Curator 草稿修订冲突 " + runId);
                    }
                }
                db.reachFault(CrashPoint.BEFORE_CURATOR_DRAFT_COMMIT, result.toolCallId());
            }
            if (submission.isPresent()) {
                String snapshot = writeSubmission(submission.orElseThrow());
                try (PreparedStatement update = jdbc.prepareStatement(
                        """
                                UPDATE curator_runs SET status = 'COMPLETED', finished_at = ?, submission_tool_call_id = ?,
                                    submission_snapshot = ?, publication_status = 'PENDING' WHERE id = ? AND status = 'RUNNING'
                                """)) {
                    update.setLong(1, createdAt);
                    update.setString(2, result.toolCallId());
                    update.setString(3, snapshot);
                    update.setString(4, runId);
                    if (update.executeUpdate() != 1) {
                        throw new SQLException("Curator Run 已结束 " + runId);
                    }
                }
                append(jdbc, runId, position, createdAt, "submission", result.toolCallId(), snapshot);
                append(jdbc, runId, position, createdAt, "run", runId,
                        JSON.createObjectNode().put("status", "COMPLETED").put("publicationStatus", "PENDING")
                                .toString());
            }
            return null;
        });
        if (edited.isPresent()) {
            database.reachFault(CrashPoint.AFTER_CURATOR_DRAFT_COMMIT, result.toolCallId());
        }
    }

    /**
     * 记录整理失败及结束时间，保持原材料可供后续整理。
     *
     * @param runId 整理轮 ID
     * @param reason 结束原因
     */
    @Override
    public void abortCuratorRun(String runId, String reason) {
        database.write(db -> {
            Connection jdbc = db.jdbc();
            try (PreparedStatement update = jdbc.prepareStatement(
                    "UPDATE curator_runs SET status = 'ABORTED', status_reason = ?, finished_at = ?"
                            + " WHERE id = ? AND status = 'RUNNING'")) {
                update.setString(1, reason);
                update.setLong(2, System.currentTimeMillis());
                update.setString(3, runId);
                if (update.executeUpdate() == 1) {
                    append(jdbc, runId, "run", runId,
                            JSON.createObjectNode().put("status", "ABORTED").put("reason", reason).toString());
                }
            }
            return null;
        });
    }

    /**
     * 读取指定游标后的提交记录，按位置和行标识稳定排列。
     *
     * @param runId 整理轮 ID
     * @param afterPosition 最后读到的提交位置，零代表从头读取
     * @return 已提交的回放记录
     */
    public List<ReplayEntry> readReplayAfter(String runId, long afterPosition) {
        return database.read(db -> {
            List<ReplayEntry> entries = new ArrayList<>();
            try (PreparedStatement select = db.jdbc().prepareStatement(
                    """
                            SELECT commit_position, record_kind, record_id, record_json, created_at
                            FROM curator_run_replay_entries WHERE curator_run_id = ? AND commit_position > ?
                            ORDER BY commit_position, record_kind, record_id
                            """)) {
                select.setString(1, runId);
                select.setLong(2, afterPosition);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        entries.add(new ReplayEntry(rows.getLong(1), rows.getString(2), rows.getString(3),
                                rows.getString(4), rows.getLong(5)));
                    }
                }
            }
            return List.copyOf(entries);
        });
    }

    /**
     * 与 Task 版本更新共用事务，写入待发布整理轮的发布结果。
     *
     * @param jdbc 发布事务连接
     * @param taskId 所属 Task ID
     * @param baseVersion 整理轮冻结的版本
     * @param status 发布结局
     * @param reason 可用的失败原因
     * @param version 发布的新版本，未发布时为空
     * @throws SQLException 记录写入失败
     */
    static void finishPublication(Connection jdbc, String taskId, long baseVersion, String status, String reason,
            Long version) throws SQLException {
        String runId;
        try (PreparedStatement update = jdbc.prepareStatement(
                """
                        UPDATE curator_runs SET publication_status = ?, publication_reason = ?, published_version = ?
                        WHERE task_id = ? AND base_version = ? AND publication_status = 'PENDING' RETURNING id
                        """)) {
            update.setString(1, status);
            update.setString(2, reason);
            update.setObject(3, version);
            update.setString(4, taskId);
            update.setLong(5, baseVersion);
            try (ResultSet rows = update.executeQuery()) {
                if (!rows.next()) {
                    return;
                }
                runId = rows.getString(1);
            }
        }
        ObjectNode outcome = JSON.createObjectNode().put("status", status).put("reason", reason);
        if (version != null) {
            outcome.put("publishedVersion", version);
        }
        append(jdbc, runId, "publication", runId, outcome.toString());
    }

    /**
     * 读取冻结材料的持久标识。
     *
     * @param json 材料清单
     * @return 按原次序排列的材料 ID
     * @throws SQLException 清单无法解析
     */
    static FrozenMaterials readMaterials(String json) throws SQLException {
        try {
            return JSON.readValue(json, FrozenMaterials.class);
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法读取 Curator 冻结材料", failure);
        }
    }

    /**
     * 恢复发布时使用的冻结额度和模型已见材料。
     *
     * @param settings 本轮冻结配置
     * @param progress 持久化的阅读进度
     * @return 供本轮提交复核的材料与额度
     * @throws SQLException 设置或阅读进度无法解析
     */
    static CurationReview readReview(String settings, String progress) throws SQLException {
        try {
            return new CurationReview(readSettings(settings).maxEdits(),
                    JSON.readValue(progress, ReadProgress.class).presentedMaterials());
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法读取 Curator 已呈现材料", failure);
        }
    }

    /**
     * 查询最近的逻辑请求断点和完整回复。
     *
     * @param jdbc 读取连接
     * @param runId 整理轮 ID
     * @return 最近一条请求进度
     * @throws SQLException 读取失败
     */
    private static Optional<ModelProgress> latestTurn(Connection jdbc, String runId)
            throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM curator_turns WHERE curator_run_id = ? ORDER BY turn_no DESC LIMIT 1")) {
            find.setString(1, runId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                String id = rows.getString("id");
                ModelRequest request = new ModelRequest(id, runId, Optional.empty(), rows.getLong("turn_no"),
                        ModelJson.readInput(rows.getString("input_snapshot")));
                return Optional.of(new ModelProgress(request, rows.getInt("attempt_count"),
                        ModelReplySql.findReply(jdbc, id).map(ModelReplySql.ReplyRow::reply)));
            }
        }
    }

    /**
     * 统计此轮已提交结果的调用。
     *
     * @param jdbc 读取连接
     * @param runId 整理轮 ID
     * @return 已提交的调用件数
     * @throws SQLException 读取失败
     */
    private static int countResults(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement count = jdbc.prepareStatement("""
                SELECT COUNT(*) FROM agent_tool_results r JOIN agent_tool_calls c ON r.tool_call_id = c.id
                JOIN model_replies v ON c.model_reply_id = v.id JOIN curator_turns t ON v.curator_turn_id = t.id
                WHERE t.curator_run_id = ?
                """)) {
            count.setString(1, runId);
            try (ResultSet rows = count.executeQuery()) {
                return rows.getInt(1);
            }
        }
    }

    /**
     * 校验 Turn 的整理轮归属并读取位置。
     *
     * @param jdbc 读取连接
     * @param runId 整理轮 ID
     * @param turnId Turn ID
     * @return Turn 序号
     * @throws SQLException Turn 缺失或无法读取
     */
    private static long turnNumber(Connection jdbc, String runId, String turnId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT turn_no FROM curator_turns WHERE id = ? AND curator_run_id = ?")) {
            find.setString(1, turnId);
            find.setString(2, runId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Curator Turn 不属于当前整理轮 " + turnId);
                }
                return rows.getLong(1);
            }
        }
    }

    /**
     * 定位工具调用在此整理轮中的 Turn。
     *
     * @param jdbc 读取连接
     * @param runId 整理轮 ID
     * @param toolCallId 调用 ID
     * @return 调用所在 Turn 的 ID 和序号
     * @throws SQLException 归属不符或无法读取
     */
    private static CallTurn callTurn(Connection jdbc, String runId, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("""
                SELECT t.id, t.turn_no FROM agent_tool_calls c
                JOIN model_replies v ON c.model_reply_id = v.id JOIN curator_turns t ON v.curator_turn_id = t.id
                WHERE c.id = ? AND t.curator_run_id = ?
                """)) {
            find.setString(1, toolCallId);
            find.setString(2, runId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("工具调用不属于当前整理轮 " + toolCallId);
                }
                return new CallTurn(rows.getString(1), rows.getLong(2));
            }
        }
    }

    /**
     * 持久保存当前材料阅读进度。
     *
     * @param jdbc 写事务连接
     * @param runId 整理轮 ID
     * @param progress 阅读进度
     * @throws SQLException 进度无法保存
     */
    private static void saveProgress(Connection jdbc, String runId, ReadProgress progress) throws SQLException {
        try (PreparedStatement update = jdbc.prepareStatement(
                "UPDATE curator_runs SET review_progress = ? WHERE id = ? AND status = 'RUNNING'")) {
            update.setString(1, write(progress));
            update.setString(2, runId);
            if (update.executeUpdate() != 1) {
                throw new SQLException("Curator Run 已结束 " + runId);
            }
        }
    }

    /**
     * 分配当前整理轮的下一个回放位置。
     *
     * @param jdbc 写事务连接
     * @param runId 整理轮 ID
     * @return 下一个提交位置
     * @throws SQLException 位置无法读取
     */
    private static long nextPosition(Connection jdbc, String runId) throws SQLException {
        try (PreparedStatement select = jdbc.prepareStatement(
                "SELECT COALESCE(MAX(commit_position), 0) + 1 FROM curator_run_replay_entries WHERE curator_run_id = ?")) {
            select.setString(1, runId);
            try (ResultSet rows = select.executeQuery()) {
                return rows.getLong(1);
            }
        }
    }

    /**
     * 在此整理轮的独立位置登记一条回放记录。
     *
     * @param jdbc 写事务连接
     * @param runId 整理轮 ID
     * @param kind 记录类型
     * @param id 记录身份
     * @param payload 记录快照
     * @throws SQLException 日志写入失败
     */
    private static void append(Connection jdbc, String runId, String kind, String id, String payload)
            throws SQLException {
        append(jdbc, runId, nextPosition(jdbc, runId), System.currentTimeMillis(), kind, id, payload);
    }

    /**
     * 向已分配的一批提交记录追加一行。
     *
     * @param jdbc 写事务连接
     * @param runId 整理轮 ID
     * @param position 本批提交位置
     * @param createdAt 本批记录的共有创建时间
     * @param kind 记录类型
     * @param id 记录身份
     * @param payload 记录快照
     * @throws SQLException 日志写入失败
     */
    private static void append(Connection jdbc, String runId, long position, long createdAt, String kind, String id,
            String payload) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO curator_run_replay_entries(curator_run_id, commit_position, record_kind, record_id, "
                        + "record_json, created_at) VALUES(?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, runId);
            insert.setLong(2, position);
            insert.setString(3, kind);
            insert.setString(4, id);
            insert.setString(5, payload);
            insert.setLong(6, createdAt);
            insert.executeUpdate();
        }
    }

    /**
     * 编码整理轮首次启动时的配置。
     *
     * @param settings 冻结设置
     * @return 配置快照
     */
    private static String writeSettings(CurationSettings settings) {
        return JSON.createObjectNode().put("turnLimit", settings.turnLimit())
                .put("attemptLimit", settings.attemptLimit()).put("inputWindowTokens", settings.inputWindowTokens())
                .put("toolCallLimit", settings.toolCallLimit()).put("readChars", settings.readChars())
                .put("maxEdits", settings.maxEdits()).put("systemInstructions", settings.instructions())
                .set("modelOptions", ModelJson.writeOptions(settings.modelOptions())).toString();
    }

    /**
     * 还原冻结的整理配置。
     *
     * @param json 配置快照
     * @return 整理设置
     * @throws SQLException 快照无法解析
     */
    private static CurationSettings readSettings(String json) throws SQLException {
        try {
            JsonNode node = JSON.readTree(json);
            return new CurationSettings(node.required("turnLimit").intValue(), node.required("attemptLimit").intValue(),
                    node.required("inputWindowTokens").intValue(), node.required("toolCallLimit").intValue(),
                    node.required("readChars").intValue(), node.required("maxEdits").intValue(),
                    node.required("systemInstructions").textValue(),
                    ModelJson.readOptions((ObjectNode) node.required("modelOptions")));
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法读取 Curator 配置", failure);
        }
    }

    /**
     * 保存已通过整理工具校验的提交内容。
     *
     * @param submission 整理提交
     * @return 提交快照
     * @throws SQLException 改动无法编码为 JSON
     */
    private static String writeSubmission(CurationSubmission submission) throws SQLException {
        ObjectNode root = JSON.createObjectNode().put("baselineVersion", submission.baselineVersion());
        try {
            root.set("edits", JSON.readTree(TaskJson.writeEdits(submission.edits())));
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法编码 Curator 改动", failure);
        }
        root.set("reviewedMaterials", JSON.valueToTree(submission.reviewedMaterials()));
        return root.toString();
    }

    /**
     * 复原等待发布的整理提交。
     *
     * @param json 提交快照
     * @return 已接受提交
     * @throws SQLException 快照无法解析
     */
    private static CurationSubmission readSubmission(String json) throws SQLException {
        try {
            JsonNode node = JSON.readTree(json);
            List<String> reviewed = new ArrayList<>();
            node.required("reviewedMaterials").forEach(item -> reviewed.add(item.textValue()));
            return new CurationSubmission(node.required("baselineVersion").longValue(),
                    TaskJson.readEdits(node.required("edits").toString()), reviewed);
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法读取 Curator 提交", failure);
        }
    }

    /**
     * 编码受控的材料清单或进度对象。
     *
     * @param value 要保存的数据
     * @return JSON
     * @throws SQLException 数据无法编码
     */
    private static String write(Object value) throws SQLException {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new SQLException("无法写入 Curator 断点", failure);
        }
    }

    /**
     * 保存整理轮可见材料的原始 ID 与顺序。
     *
     * @param rolloutRequestIds 本轮可见的摘要请求 ID
     * @param noteToolCallIds 本轮可见的笔记调用 ID
     */
    record FrozenMaterials(List<String> rolloutRequestIds, List<String> noteToolCallIds) {
    }

    /**
     * 工具所属 Turn 的位置。
     *
     * @param id Turn ID
     * @param number Turn 序号
     */
    private record CallTurn(String id, long number) {
    }

    /**
     * Curator 提交历史的一行。
     *
     * @param commitPosition 整理轮内的提交位置
     * @param recordKind 记录类型
     * @param recordId 记录身份
     * @param recordJson 提交后的记录快照
     * @param createdAt Unix 毫秒时间
     */
    public record ReplayEntry(long commitPosition, String recordKind, String recordId, String recordJson,
            long createdAt) {
    }
}
