package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.tool.ToolCall;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * 使用调用方的当前连接读写完整模型回复和持久调用引用。
 * 保存时保留调用方指定的 Turn 归属、来源尝试、实测输入量和证据序号。
 */
final class ModelReplySql {

    /** 还原工具块参数使用的 JSON 映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 工具类只提供静态的 SQL 操作。 */
    private ModelReplySql() {
    }

    /**
     * 按模型请求 ID 查询已提交的完整回复及其证据序号。
     *
     * @param jdbc 读取使用的连接
     * @param requestId 模型请求 ID
     * @return 完整回复及其证据序号，尚未提交时为空
     * @throws SQLException 查询失败或工具参数 JSON 无法解析
     * @throws IllegalStateException 回复内容无效或占位缺少工具记录
     */
    static Optional<ReplyRow> findReply(Connection jdbc, String requestId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement(
                "SELECT * FROM model_replies WHERE executor_turn_id = ? OR verifier_turn_id = ? OR curator_turn_id = ?")) {
            find.setString(1, requestId);
            find.setString(2, requestId);
            find.setString(3, requestId);
            try (ResultSet rows = find.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                String replyId = rows.getString("id");
                StoredModelReply reply = readReply(jdbc, replyId, requestId, rows.getString("content_blocks"));
                return Optional.of(new ReplyRow(rows.getLong("evidence_sequence"), reply));
            }
        }
    }

    /**
     * 按工具块下标读取该回复的调用，一次还原持久引用和助手消息中的协议内容块。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 回复 ID
     * @param requestId 生成该回复的模型请求 ID
     * @param content 含工具占位的有序内容
     * @return 完整回复及其有序调用引用
     * @throws SQLException 调用查询失败或参数 JSON 无法解析
     * @throws IllegalStateException 回复内容无效或占位缺少工具记录
     */
    private static StoredModelReply readReply(Connection jdbc, String replyId, String requestId, String content)
            throws SQLException {
        List<ToolCall> calls = new ArrayList<>();
        Map<Integer, ToolCallBlock> blocks = new HashMap<>();
        try (PreparedStatement find = jdbc.prepareStatement("""
                SELECT id, model_reply_id, block_index, provider_call_id, tool_name, arguments_json
                FROM agent_tool_calls
                WHERE model_reply_id = ?
                ORDER BY block_index
                """)) {
            find.setString(1, replyId);
            try (ResultSet rows = find.executeQuery()) {
                while (rows.next()) {
                    ToolCall call = mapToolCall(rows);
                    calls.add(call);
                    blocks.put(call.blockIndex(), new ToolCallBlock(rows.getString("provider_call_id"),
                            rows.getString("tool_name"), (ObjectNode) JSON.readTree(rows.getString("arguments_json"))));
                }
            } catch (JsonProcessingException failure) {
                throw new SQLException("工具调用参数无法读取 " + replyId, failure);
            }
        }
        Message message = ModelJson.readReplyContent(content, blocks);
        return new StoredModelReply(replyId, requestId, message, calls);
    }

    /**
     * 保存完整回复的有序内容与全部工具调用，调用方在同一事务登记回放。
     *
     * @param jdbc 写事务连接
     * @param reply 完整回复
     * @param attemptId 产生该回复且属于同一 Turn 的模型尝试 ID
     * @param inputTokens 供应商报告的输入用量
     * @param turnColumn 对应角色的固定 Turn 外键列
     * @param evidenceSequence 调用方在当前事务分配的证据序号
     * @throws SQLException 回复或工具调用无法保存
     */
    static void insertReply(Connection jdbc, StoredModelReply reply, String attemptId, Optional<Integer> inputTokens,
            String turnColumn, long evidenceSequence) throws SQLException {
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO model_replies(id, " + turnColumn
                        + ", attempt_id, content_blocks, evidence_sequence, input_tokens, committed_at)"
                        + " VALUES(?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, reply.id());
            insert.setString(2, reply.requestId());
            insert.setString(3, attemptId);
            insert.setString(4, ModelJson.writeReplyContent(reply.message()));
            insert.setLong(5, evidenceSequence);
            insert.setObject(6, inputTokens.orElse(null));
            insert.setLong(7, System.currentTimeMillis());
            insert.executeUpdate();
        }
        try (PreparedStatement insert = jdbc.prepareStatement(
                "INSERT INTO agent_tool_calls(id, model_reply_id, block_index, provider_call_id, tool_name, arguments_json)"
                        + " VALUES(?, ?, ?, ?, ?, ?)")) {
            for (ToolCall call : reply.toolCalls()) {
                ToolCallBlock block = reply.resolveToolCall(call);
                insert.setString(1, call.id());
                insert.setString(2, reply.id());
                insert.setInt(3, call.blockIndex());
                insert.setString(4, block.providerCallId());
                insert.setString(5, block.name());
                insert.setString(6, block.arguments().toString());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    /**
     * 按持久 ID 查询 Tool Call。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的调用引用，找不到该 ID 时为空
     * @throws SQLException 查询失败
     */
    static Optional<ToolCall> findToolCall(Connection jdbc, String toolCallId) throws SQLException {
        try (PreparedStatement find = jdbc.prepareStatement("SELECT * FROM agent_tool_calls WHERE id = ?")) {
            find.setString(1, toolCallId);
            try (ResultSet rows = find.executeQuery()) {
                return rows.next() ? Optional.of(mapToolCall(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 按持久 ID 查询 Tool Call，找不到时抛出 {@link NoSuchElementException}。
     *
     * @param jdbc 读取使用的连接
     * @param toolCallId Tool Call ID
     * @return 已提交的调用引用
     * @throws SQLException 查询失败
     * @throws NoSuchElementException Tool Call 不存在
     */
    static ToolCall requireToolCall(Connection jdbc, String toolCallId) throws SQLException {
        return findToolCall(jdbc, toolCallId)
                .orElseThrow(() -> new NoSuchElementException("Tool call " + toolCallId));
    }

    /**
     * 从结果集还原工具调用引用。
     *
     * @param rows 工具调用表当前行
     * @return 调用的持久身份和回复块位置
     * @throws SQLException 列读取失败
     */
    private static ToolCall mapToolCall(ResultSet rows) throws SQLException {
        return new ToolCall(rows.getString("id"), rows.getString("model_reply_id"), rows.getInt("block_index"));
    }

    /**
     * 按原块下标读取回复的持久调用引用，只读取调用身份和位置。
     *
     * @param jdbc 读取使用的连接
     * @param replyId 回复 ID
     * @return 有序调用引用，回复没有调用时为空
     * @throws SQLException 调用查询失败
     */
    static List<ToolCall> toolCallsOf(Connection jdbc, String replyId) throws SQLException {
        List<ToolCall> calls = new ArrayList<>();
        try (PreparedStatement find = jdbc.prepareStatement("""
                SELECT id, model_reply_id, block_index
                FROM agent_tool_calls
                WHERE model_reply_id = ?
                ORDER BY block_index
                """)) {
            find.setString(1, replyId);
            try (ResultSet rows = find.executeQuery()) {
                while (rows.next()) {
                    calls.add(mapToolCall(rows));
                }
            }
        }
        return calls;
    }

    /**
     * 保存一条已提交完整回复及其证据序号。
     *
     * @param evidenceSequence 回复写入时分配的原始证据序号
     * @param reply 含有序内容块和调用引用的完整回复
     */
    record ReplyRow(long evidenceSequence, StoredModelReply reply) {
    }
}
