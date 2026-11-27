package com.jadecode.harness.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAdapter.TextDelta;
import com.jadecode.harness.model.ModelAdapter.ToolArgumentsDelta;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 JSON 文件加载固定模型回复和分类错误。
 * 普通请求按持久请求 ID 和尝试序号匹配；Memory Curator 请求按 Task ID、turn 和尝试序号匹配，
 * 不依赖每轮随机生成的 round ID。脚本漏配、重复配置或匹配到多个位置时返回带实际请求位置的
 * 不可重试 {@link Failure}，由 Runtime 走既有中止流程，避免验收使用默认回复掩盖脚本错误。
 */
public final class ScriptedModelScript implements ModelAdapter {

    /** 解析脚本使用的映射器，拒绝重复 JSON 字段。 */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    /** Curator 请求 ID 中可识别的 Task 与 turn 部分。 */
    private static final Pattern CURATOR_REQUEST = Pattern.compile("^curation-(.+)/curator-[a-zA-Z0-9-]+-t(\\d+)$");

    /** 普通请求 ID 到按尝试序号排列的结果。 */
    private final Map<String, List<AttemptResult>> requests;

    /** Curator 的 Task ID 与 turn 到按尝试序号排列的结果。 */
    private final Map<CurationKey, List<AttemptResult>> curation;

    /** 脚本文件内容的摘要，用于模型来源身份。 */
    private final String digest;

    /**
     * 创建已解析的脚本适配器。
     *
     * @param requests 普通请求结果
     * @param curation Curator 请求结果
     * @param digest 脚本内容摘要
     */
    private ScriptedModelScript(Map<String, List<AttemptResult>> requests,
            Map<CurationKey, List<AttemptResult>> curation, String digest) {
        this.requests = Map.copyOf(requests);
        this.curation = Map.copyOf(curation);
        this.digest = Objects.requireNonNull(digest, "digest");
    }

    /**
     * 从 JSON 文件加载脚本。
     *
     * @param file 脚本文件
     * @return 可重复使用的脚本适配器
     * @throws IOException 文件无法读取或 JSON 无法解析
     * @throws IllegalArgumentException 脚本结构、字段类型或匹配键不合法
     */
    public static ScriptedModelScript load(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        Path source = file.toAbsolutePath().normalize();
        byte[] bytes = Files.readAllBytes(source);
        String digest = sha256(bytes);
        JsonNode root;
        try {
            root = JSON.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonProcessingException invalid) {
            throw new IOException("无法解析模型脚本: " + source, invalid);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("模型脚本必须是 JSON 对象: " + source);
        }
        requireAllowed(root, Set.of("requests", "curator"), "模型脚本");
        Map<String, List<AttemptResult>> requests = readRequests(root.get("requests"));
        Map<CurationKey, List<AttemptResult>> curation = readCuration(root.get("curator"));
        if (requests.isEmpty() && curation.isEmpty()) {
            throw new IllegalArgumentException("模型脚本至少需要 requests 或 curator: " + source);
        }
        return new ScriptedModelScript(requests, curation, digest);
    }

    /**
     * 返回脚本内容摘要，用于在数据库中核对重启是否复用同一份脚本。
     *
     * @return 十六进制的 SHA-256 摘要
     */
    public String digest() {
        return digest;
    }

    /**
     * 按请求位置选择配置结果。普通请求使用完整请求 ID；Curator 请求忽略随机 round ID。
     * 回复按内容块顺序发出展示片段后整体交付，错误不发出片段。
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @param attemptNumber Runtime 本次发起前已提交的尝试序号，从一开始
     * @param onUpdate 接收本次尝试的展示片段
     * @return 配置的完整回复，或带实际请求位置的不可重试分类错误
     * @throws IllegalArgumentException 尝试序号小于一
     */
    @Override
    public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(onUpdate, "onUpdate");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("Attempt numbering starts at one");
        }
        List<AttemptResult> attempts;
        try {
            attempts = lookup(request, attemptNumber);
        } catch (IllegalStateException mismatch) {
            // 脚本漏配、歧义和尝试越界属于不可重试的验收配置错误，交回 Runtime 收尾。
            return new Failure(FailureKind.INVALID_RESPONSE, false, mismatch.getMessage(), Optional.empty());
        }
        AttemptResult result = attempts.get(attemptNumber - 1);
        if (result instanceof Success success) {
            for (ContentBlock block : success.reply().content()) {
                if (block instanceof TextBlock text) {
                    onUpdate.accept(new TextDelta(text.text()));
                } else if (block instanceof ToolCallBlock call) {
                    onUpdate.accept(new ToolArgumentsDelta(call.providerCallId(), call.name(),
                            call.arguments().toString()));
                }
            }
        }
        return result;
    }

    /**
     * 按请求位置查找尝试序列。
     *
     * @param request 当前模型请求
     * @param attemptNumber 本次尝试序号
     * @return 非空的尝试序列
     * @throws IllegalStateException 缺少配置、尝试越界或存在歧义
     */
    private List<AttemptResult> lookup(ModelRequest request, int attemptNumber) {
        String requestId = request.id();
        List<AttemptResult> exact = requests.get(requestId);
        Matcher curator = CURATOR_REQUEST.matcher(requestId);
        List<AttemptResult> curatorResult = null;
        if (curator.matches()) {
            curatorResult = curation.get(new CurationKey(curator.group(1), Long.parseLong(curator.group(2))));
        }
        if (exact != null && curatorResult != null) {
            throw new IllegalStateException("模型脚本匹配到多个位置: request=" + requestId
                    + ", turn=" + request.turnNumber() + ", attempt=" + attemptNumber);
        }
        List<AttemptResult> attempts = exact != null ? exact : curatorResult;
        if (attempts == null) {
            throw new IllegalStateException("模型脚本缺少请求: request=" + requestId
                    + ", turn=" + request.turnNumber() + ", attempt=" + attemptNumber);
        }
        if (attemptNumber > attempts.size()) {
            throw new IllegalStateException("模型脚本缺少尝试: request=" + requestId
                    + ", turn=" + request.turnNumber() + ", attempt=" + attemptNumber
                    + ", configured=" + attempts.size());
        }
        return attempts;
    }

    /**
     * 解析普通请求配置。
     *
     * @param node requests 节点，可以为空
     * @return 按请求 ID 索引的尝试序列
     */
    private static Map<String, List<AttemptResult>> readRequests(JsonNode node) {
        if (node == null) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("requests 必须是 JSON 对象");
        }
        Map<String, List<AttemptResult>> requests = new LinkedHashMap<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (entry.getKey().isBlank()) {
                throw new IllegalArgumentException("requests 不能包含空请求 ID");
            }
            List<AttemptResult> attempts = readAttempts(entry.getValue(), "requests." + entry.getKey());
            requests.put(entry.getKey(), attempts);
        }
        return requests;
    }

    /**
     * 解析 Curator 配置。每项由 Task ID、turn 和尝试序列组成。
     *
     * @param node curator 节点，可以为空
     * @return 按 Task ID 与 turn 索引的尝试序列
     */
    private static Map<CurationKey, List<AttemptResult>> readCuration(JsonNode node) {
        if (node == null) {
            return Map.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("curator 必须是 JSON 数组");
        }
        Map<CurationKey, List<AttemptResult>> curation = new LinkedHashMap<>();
        for (JsonNode item : node) {
            if (!item.isObject()) {
                throw new IllegalArgumentException("curator 每项必须是 JSON 对象");
            }
            requireAllowed(item, Set.of("taskId", "turn", "attempts"), "curator");
            String taskId = requireText(item, "taskId", "curator");
            JsonNode turnNode = item.get("turn");
            if (turnNode == null || !turnNode.isIntegralNumber() || !turnNode.canConvertToLong()
                    || turnNode.asLong() < 1) {
                throw new IllegalArgumentException("curator.turn 必须是正整数");
            }
            CurationKey key = new CurationKey(taskId, turnNode.asLong());
            if (curation.put(key, readAttempts(item.get("attempts"), "curator." + taskId + ".turn"
                    + key.turn())) != null) {
                throw new IllegalArgumentException("curator 重复配置: taskId=" + taskId + ", turn=" + key.turn());
            }
        }
        return curation;
    }

    /**
     * 解析一组尝试结果。
     *
     * @param node 尝试数组节点
     * @param label 错误说明使用的配置位置
     * @return 非空的不可变尝试序列
     */
    private static List<AttemptResult> readAttempts(JsonNode node, String label) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new IllegalArgumentException(label + " 必须是非空数组");
        }
        List<AttemptResult> attempts = new ArrayList<>();
        int attempt = 1;
        for (JsonNode item : node) {
            attempts.add(readAttempt(item, label + ".attempt" + attempt));
            attempt++;
        }
        return List.copyOf(attempts);
    }

    /**
     * 解析一次成功回复或分类错误。
     *
     * @param node 尝试节点
     * @param label 错误说明使用的配置位置
     * @return 成功回复或错误
     */
    private static AttemptResult readAttempt(JsonNode node, String label) {
        if (!node.isObject()) {
            throw new IllegalArgumentException(label + " 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("reply", "error"), label);
        JsonNode reply = node.get("reply");
        JsonNode error = node.get("error");
        if ((reply == null) == (error == null)) {
            throw new IllegalArgumentException(label + " 必须且只能提供 reply 或 error");
        }
        return reply != null ? readReply(reply, label) : readError(error, label);
    }

    /**
     * 解析成功回复和脚本分别给出的四项用量。
     *
     * @param node reply 节点
     * @param label 错误说明使用的配置位置
     * @return 完整成功回复
     */
    private static Success readReply(JsonNode node, String label) {
        if (!node.isObject()) {
            throw new IllegalArgumentException(label + ".reply 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("content", "inputTokens", "cacheReadTokens", "cacheWriteTokens",
                "outputTokens", "stopReason"), label + ".reply");
        JsonNode contentNode = node.get("content");
        if (contentNode == null || !contentNode.isArray() || contentNode.isEmpty()) {
            throw new IllegalArgumentException(label + ".reply.content 必须是非空数组");
        }
        List<ContentBlock> content = new ArrayList<>();
        int index = 0;
        for (JsonNode item : contentNode) {
            content.add(readBlock(item, label + ".reply.content[" + index + "]"));
            index++;
        }
        TokenUsage usage = new TokenUsage(readCount(node, "inputTokens", label),
                readCount(node, "cacheReadTokens", label), readCount(node, "cacheWriteTokens", label),
                readCount(node, "outputTokens", label));
        Optional<String> stopReason = Optional.empty();
        JsonNode stop = node.get("stopReason");
        if (stop != null) {
            if (!stop.isTextual() || stop.asText().isBlank()) {
                throw new IllegalArgumentException(label + ".reply.stopReason 必须是非空文本");
            }
            stopReason = Optional.of(stop.asText());
        }
        return new Success(new Message(Message.Role.ASSISTANT, content, Optional.empty()), usage, stopReason);
    }

    /**
     * 读取脚本回复中的一个可省略计数字段。
     *
     * @param reply 脚本回复节点
     * @param name 用量字段名
     * @param label 错误说明使用的配置位置
     * @return 脚本提供的计数，字段缺失时为空
     * @throws IllegalArgumentException 字段不是非负整数
     */
    private static Optional<Long> readCount(JsonNode reply, String name, String label) {
        JsonNode field = reply.get(name);
        if (field == null) {
            return Optional.empty();
        }
        if (!field.isIntegralNumber() || !field.canConvertToLong() || field.asLong() < 0) {
            throw new IllegalArgumentException(label + ".reply." + name + " 必须是非负整数");
        }
        return Optional.of(field.asLong());
    }

    /**
     * 解析一个有序内容块。
     *
     * @param node 内容块节点
     * @param label 错误说明使用的配置位置
     * @return 文本、思考或工具调用块
     */
    private static ContentBlock readBlock(JsonNode node, String label) {
        if (!node.isObject()) {
            throw new IllegalArgumentException(label + " 必须是 JSON 对象");
        }
        String type = requireText(node, "type", label).toLowerCase(Locale.ROOT);
        return switch (type) {
            case "text" -> {
                requireAllowed(node, Set.of("type", "text"), label);
                yield new TextBlock(requireText(node, "text", label));
            }
            case "thinking" -> {
                requireAllowed(node, Set.of("type", "payload"), label);
                JsonNode payload = node.get("payload");
                if (payload == null || !payload.isObject()) {
                    throw new IllegalArgumentException(label + ".payload 必须是 JSON 对象");
                }
                yield new ThinkingBlock((ObjectNode) payload.deepCopy());
            }
            case "toolcall", "tool_call" -> {
                requireAllowed(node, Set.of("type", "providerCallId", "name", "arguments"), label);
                JsonNode arguments = node.get("arguments");
                if (arguments == null || !arguments.isObject()) {
                    throw new IllegalArgumentException(label + ".arguments 必须是 JSON 对象");
                }
                yield new ToolCallBlock(requireText(node, "providerCallId", label),
                        requireText(node, "name", label), (ObjectNode) arguments.deepCopy());
            }
            default -> throw new IllegalArgumentException(label + " 含未知内容块类型: " + type);
        };
    }

    /**
     * 解析分类错误。
     *
     * @param node error 节点
     * @param label 错误说明使用的配置位置
     * @return 分类错误
     */
    private static Failure readError(JsonNode node, String label) {
        if (!node.isObject()) {
            throw new IllegalArgumentException(label + ".error 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("kind", "retryable", "message"), label + ".error");
        String kindText = requireText(node, "kind", label + ".error");
        FailureKind kind;
        try {
            kind = FailureKind.valueOf(kindText.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException(label + ".error.kind 未知: " + kindText, unknown);
        }
        JsonNode retryable = node.get("retryable");
        if (retryable == null || !retryable.isBoolean()) {
            throw new IllegalArgumentException(label + ".error.retryable 必须是布尔值");
        }
        return new Failure(kind, retryable.asBoolean(), requireText(node, "message", label + ".error"),
                Optional.empty());
    }

    /**
     * 校验对象没有未声明字段。
     *
     * @param node 待检查对象
     * @param allowed 允许的字段名
     * @param label 错误说明
     */
    private static void requireAllowed(JsonNode node, Set<String> allowed, String label) {
        var fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw new IllegalArgumentException(label + " 含未知字段 " + field);
            }
        }
    }

    /**
     * 读取必填非空文本。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param label 错误说明
     * @return 字段文本
     */
    private static String requireText(JsonNode parent, String field, String label) {
        JsonNode value = parent.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(label + " 缺少非空字段 " + field);
        }
        return value.asText();
    }

    /**
     * 计算字节内容的 SHA-256。
     *
     * @param bytes 文件内容
     * @return 十六进制摘要
     */
    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("当前 JDK 缺少 SHA-256", unavailable);
        }
    }

    /**
     * 保存 Curator 的 Task ID 和 turn 匹配键。
     *
     * @param taskId Task ID
     * @param turn Curator 的 turn 序号
     */
    private record CurationKey(String taskId, long turn) {

        /**
         * 校验匹配键字段。
         *
         * @param taskId Task ID
         * @param turn Curator turn 序号
         */
        private CurationKey {
            Objects.requireNonNull(taskId, "taskId");
            if (taskId.isBlank() || turn < 1) {
                throw new IllegalArgumentException("Curator 匹配键不合法");
            }
        }
    }
}
