package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 在回放提交日志的记录视图与 JSON 文本之间转换。
 * 写入端在提交事务内保存各记录在该次提交后的视图，读取端按原样还原，
 * 使按游标补读的更新反映各次提交当时的状态。
 * JSON 无法解析或缺少必需字段时抛出 {@link IllegalStateException}。
 */
final class CommitLogJson {

    /** 提交日志中 run 记录视图的种类标识。 */
    static final String RUN_KIND = "run";

    /** 提交日志中会话消息记录视图的种类标识。 */
    static final String MESSAGE_KIND = "message";

    /** 提交日志中模型 turn 记录视图的种类标识。 */
    static final String MODEL_TURN_KIND = "model_turn";

    /** Task 等待结束的回放记录种类。 */
    static final String TASK_CONTEXT_WAIT_KIND = "task_context_wait";

    /** 验收已受理的回放记录种类。 */
    static final String VERIFICATION_REQUESTED_KIND = "verification_requested";

    /** 验收报告已提交的回放记录种类。 */
    static final String VERIFICATION_RESULT_KIND = "verification_result";

    /** 解析已保存 JSON 文本使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造输出 JSON 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 工具类隐藏构造器，只提供静态转换。 */
    private CommitLogJson() {
    }

    /**
     * 把带类型的运行节点转换成日志保存的 JSON 文本。
     *
     * @param event 已固定的 Task 等待、验收受理或验收结果记录
     * @return 运行节点的 JSON 文本
     */
    static String writeTimelineEvent(Record event) {
        return JSON.valueToTree(event).toString();
    }

    /**
     * 按调用方依据记录种类选择的类型还原运行节点。
     *
     * @param <T> 运行节点类型
     * @param json 数据库中保存的 JSON 文本
     * @param type 对应记录种类的 Java 类型
     * @return 已提交的运行节点
     * @throws IllegalStateException JSON 无法按该类型解析
     */
    static <T extends Record> T readTimelineEvent(String json, Class<T> type) {
        try {
            return JSON.treeToValue(requireObject(json, type.getSimpleName()), type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法解析运行节点: " + type.getSimpleName(), invalid);
        }
    }

    /**
     * 构造 run 状态的提交后视图。
     *
     * @param run 该次提交生效后的 run 状态
     * @return 保留状态、阶段和原因的 JSON 文本
     */
    static String writeRunView(Run run) {
        ObjectNode root = NODES.objectNode();
        root.put("id", run.id());
        root.put("sessionId", run.sessionId());
        root.put("number", run.number());
        root.put("acceptedOrder", run.acceptedOrder());
        root.put("status", run.status().name());
        if (run.phase().isPresent()) {
            root.put("phase", run.phase().get().name());
        } else {
            root.putNull("phase");
        }
        if (run.reason().isPresent()) {
            root.put("reason", run.reason().get());
        } else {
            root.putNull("reason");
        }
        return root.toString();
    }

    /**
     * 从 JSON 文本还原 run 状态视图。
     *
     * @param json 提交日志保存的 run 视图文本
     * @return 该次提交生效后的 run 状态
     * @throws IllegalStateException JSON 无法解析、缺少必需字段或枚举值未知
     */
    static Run readRunView(String json) {
        ObjectNode root = requireObject(json, "run 视图");
        Run.Status status = requireEnum(root, "status", Run.Status.class);
        Optional<Run.Phase> phase = optionalText(root, "phase").map(Run.Phase::valueOf);
        Optional<String> reason = optionalText(root, "reason");
        return new Run(requireText(root, "id"), requireText(root, "sessionId"), requireLong(root, "number"),
                requireLong(root, "acceptedOrder"), status, phase, reason);
    }

    /**
     * 构造会话消息的提交后视图，关联其原始证据序号。
     *
     * @param sequence 消息写入时分配的原始证据序号
     * @param message 该次提交生效后的会话消息
     * @return 保留原始归属与纳入位置的 JSON 文本
     */
    static String writeMessageView(long sequence, SessionMessage message) {
        ObjectNode root = NODES.objectNode();
        root.put("sequence", sequence);
        root.put("id", message.id());
        root.put("sessionId", message.sessionId());
        root.put("originalRunId", message.originalRunId());
        root.put("number", message.number());
        root.put("source", message.source().name());
        root.put("body", message.body());
        if (message.clientRequestId().isPresent()) {
            root.put("clientRequestId", message.clientRequestId().get());
        } else {
            root.putNull("clientRequestId");
        }
        if (message.includedModelRequestId().isPresent()) {
            root.put("includedModelRequestId", message.includedModelRequestId().get());
        } else {
            root.putNull("includedModelRequestId");
        }
        return root.toString();
    }

    /**
     * 从 JSON 文本还原会话消息视图。
     *
     * @param json 提交日志保存的消息视图文本
     * @return 关联原证据序号的会话消息
     * @throws IllegalStateException JSON 无法解析、缺少必需字段或枚举值未知
     */
    static Evidence<SessionMessage> readMessageView(String json) {
        ObjectNode root = requireObject(json, "消息视图");
        SessionMessage.Source source = requireEnum(root, "source", SessionMessage.Source.class);
        SessionMessage message = new SessionMessage(requireText(root, "id"), requireText(root, "sessionId"),
                requireText(root, "originalRunId"), requireLong(root, "number"), source,
                requireText(root, "body"), optionalText(root, "clientRequestId"),
                optionalText(root, "includedModelRequestId"));
        return new Evidence<>(requireLong(root, "sequence"), message);
    }

    /**
     * 构造保存完整回复时模型 turn 的提交后视图。
     *
     * @param runId 模型 turn 所属的 run ID
     * @param runNumber 该 run 在会话内的序号
     * @param verificationId 模型 turn 所属验收 ID
     * @param requestId 模型请求 ID
     * @param turnNumber 模型请求在该 run 内的位置
     * @param reply 本次提交的完整回复及其证据序号
     * @return 保留回复内容与调用引用的 JSON 文本
     */
    static String writeReplyTurnView(String runId, long runNumber, Optional<String> verificationId,
            String requestId, long turnNumber,
            Evidence<StoredModelReply> reply) {
        ObjectNode root = turnFrame(runId, runNumber, verificationId, requestId, turnNumber);
        root.set("reply", replyNode(reply));
        root.putArray("results");
        return root.toString();
    }

    /**
     * 构造保存工具结果时模型 turn 的提交后视图。
     *
     * @param runId 模型 turn 所属的 run ID
     * @param runNumber 该 run 在会话内的序号
     * @param verificationId 模型 turn 所属验收 ID
     * @param requestId 模型请求 ID
     * @param turnNumber 模型请求在该 run 内的位置
     * @param results 本次提交的工具结果及其证据序号
     * @return 保留结果状态与核对依据的 JSON 文本
     */
    static String writeResultTurnView(String runId, long runNumber, Optional<String> verificationId,
            String requestId, long turnNumber,
            List<Evidence<ToolResult>> results) {
        ObjectNode root = turnFrame(runId, runNumber, verificationId, requestId, turnNumber);
        root.putNull("reply");
        ArrayNode resultArray = root.putArray("results");
        for (Evidence<ToolResult> result : results) {
            resultArray.add(resultNode(result));
        }
        return root.toString();
    }

    /**
     * 构造保存模型请求位置时 turn 的提交后视图，尚无回复与结果。
     *
     * @param runId 模型 turn 所属的 run ID
     * @param runNumber 该 run 在会话内的序号
     * @param verificationId 模型 turn 所属验收 ID
     * @param requestId 模型请求 ID
     * @param turnNumber 模型请求在该 run 内的位置
     * @return 标明请求位置且内容为空的 JSON 文本
     */
    static String writeRequestTurnView(String runId, long runNumber, Optional<String> verificationId,
            String requestId, long turnNumber) {
        ObjectNode root = turnFrame(runId, runNumber, verificationId, requestId, turnNumber);
        root.putNull("reply");
        root.putArray("results");
        return root.toString();
    }

    /**
     * 从 JSON 文本还原模型 turn 视图。
     *
     * @param json 提交日志保存的 turn 视图文本
     * @return 该次提交可见的模型 turn 内容及其 run 序号
     * @throws IllegalStateException JSON 无法解析、缺少必需字段或枚举值未知
     */
    static TurnView readTurnView(String json) {
        ObjectNode root = requireObject(json, "turn 视图");
        String runId = requireText(root, "runId");
        String requestId = requireText(root, "requestId");
        long turnNumber = requireLong(root, "turnNumber");
        long runNumber = requireLong(root, "runNumber");
        Optional<Evidence<StoredModelReply>> reply = Optional.empty();
        JsonNode replyNode = root.get("reply");
        if (replyNode != null && replyNode.isObject()) {
            reply = Optional.of(readReplyNode((ObjectNode) replyNode));
        }
        List<Evidence<ToolResult>> results = new ArrayList<>();
        JsonNode resultNodes = root.get("results");
        if (resultNodes != null && resultNodes.isArray()) {
            for (JsonNode item : resultNodes) {
                ObjectNode node = requireObjectNode(item, "结果视图");
                ToolResult result = new ToolResult(requireText(node, "toolCallId"),
                        requireEnum(node, "status", ToolResult.Status.class), requireText(node, "output"),
                        requireEnum(node, "source", ToolResult.Source.class), optionalText(node, "evidence"));
                results.add(new Evidence<>(requireLong(node, "sequence"), result));
            }
        }
        return new TurnView(runNumber,
                new ModelTurn(runId, optionalText(root, "verificationId"), requestId, turnNumber, reply, results));
    }

    /**
     * 构造 turn 视图的公共框架字段。
     *
     * @param runId 模型 turn 所属的 run ID
     * @param runNumber 该 run 在会话内的序号
     * @param verificationId 模型 turn 所属验收 ID
     * @param requestId 模型请求 ID
     * @param turnNumber 模型请求在该 run 内的位置
     * @return 已填入定位字段的 JSON 对象节点
     */
    private static ObjectNode turnFrame(String runId, long runNumber, Optional<String> verificationId,
            String requestId, long turnNumber) {
        ObjectNode root = NODES.objectNode();
        root.put("runId", runId);
        root.put("runNumber", runNumber);
        root.put("verificationId", verificationId.orElse(null));
        root.put("requestId", requestId);
        root.put("turnNumber", turnNumber);
        return root;
    }

    /**
     * 保存一个 turn 视图还原结果及其 run 序号。
     *
     * @param runNumber 视图对应 run 在会话内的序号，供回放排序
     * @param turn 该次提交可见的模型 turn 内容
     */
    record TurnView(long runNumber, ModelTurn turn) {
    }

    /**
     * 构造完整回复的视图节点。
     *
     * @param reply 完整回复及其证据序号
     * @return 保留回复消息和调用引用的 JSON 对象节点
     */
    private static ObjectNode replyNode(Evidence<StoredModelReply> reply) {
        StoredModelReply value = reply.value();
        ObjectNode node = NODES.objectNode();
        node.put("sequence", reply.sequence());
        node.put("id", value.id());
        node.put("requestId", value.requestId());
        node.set("message", ModelJson.messageNode(value.message()));
        ArrayNode calls = node.putArray("toolCalls");
        for (ToolCall call : value.toolCalls()) {
            ObjectNode callNode = calls.addObject();
            callNode.put("id", call.id());
            callNode.put("blockIndex", call.blockIndex());
        }
        return node;
    }

    /**
     * 从 JSON 节点还原完整回复视图。
     *
     * @param node 提交日志保存的回复视图对象
     * @return 关联证据序号的完整回复
     * @throws IllegalStateException 必需字段缺失
     */
    private static Evidence<StoredModelReply> readReplyNode(ObjectNode node) {
        String id = requireText(node, "id");
        String requestId = requireText(node, "requestId");
        Message message = ModelJson.readMessageNode(requireObjectNode(node.get("message"), "message"));
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : requireArray(node, "toolCalls")) {
            ObjectNode callNode = requireObjectNode(item, "调用引用视图");
            calls.add(new ToolCall(requireText(callNode, "id"), id, requireInt(callNode, "blockIndex")));
        }
        StoredModelReply reply = new StoredModelReply(id, requestId, message, calls);
        return new Evidence<>(requireLong(node, "sequence"), reply);
    }

    /**
     * 构造工具结果的视图节点。
     *
     * @param result 工具结果及其证据序号
     * @return 保留状态、输出、来源和核对依据的 JSON 对象节点
     */
    private static ObjectNode resultNode(Evidence<ToolResult> result) {
        ToolResult value = result.value();
        ObjectNode node = NODES.objectNode();
        node.put("sequence", result.sequence());
        node.put("toolCallId", value.toolCallId());
        node.put("status", value.status().name());
        node.put("output", value.output());
        node.put("source", value.source().name());
        if (value.evidence().isPresent()) {
            node.put("evidence", value.evidence().get());
        } else {
            node.putNull("evidence");
        }
        return node;
    }

    /**
     * 解析 JSON 文本并确认其为对象。
     *
     * @param json 提交日志保存的视图文本
     * @param what 视图在错误信息中描述的内容
     * @return 可按字段访问的 JSON 对象
     * @throws IllegalStateException 文本无法解析或不是对象
     */
    private static ObjectNode requireObject(String json, String what) {
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法解析提交日志中的 " + what, invalid);
        }
        return requireObjectNode(node, what);
    }

    /**
     * 确认节点是 JSON 对象。
     *
     * @param node 已解析的节点，字段缺失时为 null
     * @param what 节点在错误信息中描述的内容
     * @return 可按字段访问的 JSON 对象
     * @throws IllegalStateException 节点缺失或不是对象
     */
    private static ObjectNode requireObjectNode(JsonNode node, String what) {
        if (node == null || !node.isObject()) {
            throw new IllegalStateException("提交日志中的 " + what + " 不是 JSON 对象");
        }
        return (ObjectNode) node;
    }

    /**
     * 读取父对象中的必需数组字段。
     *
     * @param parent 包含该字段的 JSON 对象
     * @param field 数组字段名
     * @return 可按序遍历的 JSON 数组
     * @throws IllegalStateException 字段缺失或不是数组
     */
    private static ArrayNode requireArray(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isArray()) {
            throw new IllegalStateException("提交日志视图缺少数组字段 " + field);
        }
        return (ArrayNode) node;
    }

    /**
     * 读取父对象中的必需文本字段。
     *
     * @param parent 包含该字段的 JSON 对象
     * @param field 文本字段名
     * @return 字段的文本值
     * @throws IllegalStateException 字段缺失或不是文本
     */
    private static String requireText(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isTextual()) {
            throw new IllegalStateException("提交日志视图缺少文本字段 " + field);
        }
        return node.asText();
    }

    /**
     * 读取父对象中的必需长整数字段。
     *
     * @param parent 包含该字段的 JSON 对象
     * @param field 长整数字段名
     * @return 字段的长整数值
     * @throws IllegalStateException 字段缺失或不是整数
     */
    private static long requireLong(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isIntegralNumber()) {
            throw new IllegalStateException("提交日志视图缺少整数字段 " + field);
        }
        return node.asLong();
    }

    /**
     * 读取父对象中的必需整数字段。
     *
     * @param parent 包含该字段的 JSON 对象
     * @param field 整数字段名
     * @return 字段的整数值
     * @throws IllegalStateException 字段缺失或不是整数
     */
    private static int requireInt(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isIntegralNumber()) {
            throw new IllegalStateException("提交日志视图缺少整数字段 " + field);
        }
        return node.asInt();
    }

    /**
     * 读取父对象中允许为空的文本字段。
     *
     * @param parent 包含该字段的 JSON 对象
     * @param field 文本字段名
     * @return 字段的文本值，字段缺失或为 null 时为空
     */
    private static Optional<String> optionalText(ObjectNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        if (!node.isTextual()) {
            throw new IllegalStateException("提交日志视图字段 " + field + " 不是文本");
        }
        return Optional.of(node.asText());
    }

    /**
     * 读取父对象中的必需枚举字段。
     *
     * @param <E> 枚举类型
     * @param parent 包含该字段的 JSON 对象
     * @param field 枚举字段名
     * @param type 枚举的 Java 类型
     * @return 枚举值
     * @throws IllegalStateException 字段缺失或枚举值未知
     */
    private static <E extends Enum<E>> E requireEnum(ObjectNode parent, String field, Class<E> type) {
        String name = requireText(parent, field);
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException unknown) {
            throw new IllegalStateException("提交日志视图含未知枚举值: " + name, unknown);
        }
    }
}
