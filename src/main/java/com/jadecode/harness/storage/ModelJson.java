package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInput.Options;
import com.jadecode.harness.model.ModelInput.ToolDefinition;
import com.jadecode.harness.session.SessionMessage.Source;
import com.jadecode.harness.task.TaskContextSnapshot.Injection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 在模型输入、模型消息和 JSON 文本之间转换，供 SQLite 存储保存输入快照和回复载荷。
 * 写出的 JSON 保留每个内容块的类型标识与原顺序，工具参数、思考载荷和工具 Schema 保持 JSON 对象结构。
 * 读取时按类型标识和原顺序还原内容块，并交给对应记录的构造器复核来源与角色约束。
 * JSON 无法解析或缺少必需字段时抛出 {@link IllegalStateException}。
 */
final class ModelJson {

    /** 解析已保存 JSON 文本使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造输出 JSON 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 工具类隐藏构造器，只提供静态转换。 */
    private ModelJson() {
    }

    /**
     * 将展开后的完整模型输入序列化为 JSON 文本。
     *
     * @param input 已固定配置、指令、有序消息和工具定义的模型输入
     * @param injection 本轮实际可见的 Task 目录位置，缺少目录时为空
     * @return 保留全部内容块顺序、对象结构和本轮注入标记的 JSON 文本
     */
    static String writeInput(ModelInput input, Optional<Injection> injection) {
        ObjectNode root = NODES.objectNode();
        root.set("options", writeOptions(input.options()));
        root.put("systemInstructions", input.systemInstructions());
        ArrayNode messages = root.putArray("messages");
        for (Message message : input.messages()) {
            messages.add(messageNode(message));
        }
        injection.ifPresent(value -> {
            // 每个 Turn 记录自己看到的目录；新注入的 Turn 同时是后续重放的历史锚点。
            root.put("taskDirectoryIndex", value.messageIndex());
            if (value.firstUse()) {
                root.put("taskInjectionIndex", value.messageIndex());
            }
            ObjectNode message = (ObjectNode) messages.get(value.messageIndex());
            ObjectNode marker = message.putObject("taskInjection");
            marker.put("taskId", value.taskId());
            marker.put("version", value.version());
        });
        ArrayNode tools = root.putArray("tools");
        for (ToolDefinition tool : input.tools()) {
            ObjectNode node = tools.addObject();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("inputSchema", tool.inputSchema());
        }
        return root.toString();
    }

    /**
     * 从 JSON 文本还原完整模型输入。
     *
     * @param json 存储中保存的输入快照文本
     * @return 保留原配置、消息和工具定义的模型输入
     * @throws IllegalStateException JSON 无法解析、缺少必需字段或枚举值未知
     */
    static ModelInput readInput(String json) {
        ObjectNode root = requireObject(parse(json), "模型输入");
        Options options = readOptions(requireObject(root.get("options"), "options"));
        String systemInstructions = requireText(root, "systemInstructions");
        List<Message> messages = new ArrayList<>();
        for (JsonNode item : requireArray(root, "messages")) {
            messages.add(readMessageNode(requireObject(item, "消息")));
        }
        List<ToolDefinition> tools = new ArrayList<>();
        for (JsonNode item : requireArray(root, "tools")) {
            ObjectNode node = requireObject(item, "工具定义");
            tools.add(new ToolDefinition(requireText(node, "name"), requireText(node, "description"),
                    requireObject(node.get("inputSchema"), "inputSchema")));
        }
        return new ModelInput(options, systemInstructions, messages, tools);
    }

    /**
     * 保存助手回复的有序内容，工具指令的位置用占位节点表示。
     *
     * @param message 助手消息
     * @return 可通过工具调用表还原的内容块数组
     */
    static String writeReplyContent(Message message) {
        var content = NODES.arrayNode();
        for (ContentBlock block : message.content()) {
            if (block instanceof ToolCallBlock) {
                content.addObject().put("type", "tool_call_reference");
            } else {
                content.add(writeBlock(block));
            }
        }
        return content.toString();
    }

    /**
     * 按原下标拼接回复正文和工具调用，复原模型产生的助手消息。
     *
     * @param json 保存有占位的内容块数组
     * @param calls 以内容块下标索引的工具指令
     * @return 完整的助手消息
     * @throws IllegalStateException 内容块无效或工具引用缺失
     */
    static Message readReplyContent(String json, java.util.Map<Integer, ToolCallBlock> calls) {
        JsonNode items = parse(json);
        if (!items.isArray()) {
            throw new IllegalStateException("回复内容必须为数组");
        }
        List<ContentBlock> content = new ArrayList<>();
        for (JsonNode item : items) {
            ObjectNode block = requireObject(item, "回复块");
            if ("tool_call_reference".equals(requireText(block, "type"))) {
                ToolCallBlock call = calls.get(content.size());
                if (call == null) {
                    throw new IllegalStateException("回复工具占位缺少对应记录");
                }
                content.add(call);
            } else {
                content.add(readBlock(block));
            }
        }
        return new Message(Message.Role.ASSISTANT, content, Optional.empty());
    }

    /**
     * 构造一条模型消息的 JSON 节点，供其他存储载荷内嵌使用。
     *
     * @param message 含角色、有序内容块及可选来源的模型消息
     * @return 保留角色、来源和内容块顺序的 JSON 对象节点
     */
    static ObjectNode messageNode(Message message) {
        ObjectNode root = NODES.objectNode();
        root.put("role", message.role().name());
        if (message.source().isPresent()) {
            root.put("source", message.source().get().name());
        } else {
            root.putNull("source");
        }
        ArrayNode content = root.putArray("content");
        for (ContentBlock block : message.content()) {
            content.add(writeBlock(block));
        }
        return root;
    }

    /**
     * 从 JSON 节点还原一条模型消息。
     *
     * @param node 存储载荷中保存的消息对象
     * @return 保留原角色、来源和内容块的消息记录
     * @throws IllegalStateException JSON 缺少必需字段或枚举值未知
     */
    static Message readMessageNode(ObjectNode node) {
        Message.Role role = requireEnum(node, "role", Message.Role.class);
        Optional<Source> source = optionalText(node, "source").map(Source::valueOf);
        List<ContentBlock> content = new ArrayList<>();
        for (JsonNode item : requireArray(node, "content")) {
            content.add(readBlock(requireObject(item, "内容块")));
        }
        return new Message(role, content, source);
    }

    /**
     * 还原从输入快照中按位置提取的单条消息。
     *
     * @param json 输入快照中的消息 JSON
     * @return 保留原角色、来源和内容块的消息
     * @throws IllegalStateException 消息 JSON 非法或缺少所需字段
     */
    static Message readMessage(String json) {
        return readMessageNode(requireObject(parse(json), "消息"));
    }

    /**
     * 构造请求选项的 JSON 节点。
     *
     * @param options 本次请求选定的供应商、模型与请求配置
     * @return 保留路由、会话身份、输出上限和思考档位的 JSON 对象节点
     */
    static ObjectNode writeOptions(Options options) {
        ObjectNode node = NODES.objectNode();
        node.put("provider", options.provider());
        node.put("model", options.model());
        if (options.providerSessionId().isPresent()) {
            node.put("providerSessionId", options.providerSessionId().get());
        } else {
            node.putNull("providerSessionId");
        }
        node.put("maxOutputTokens", options.maxOutputTokens());
        options.reasoningEffort().ifPresent(effort -> node.put("reasoningEffort", effort));
        return node;
    }

    /**
     * 从 JSON 节点还原请求选项。
     *
     * @param node 存储中保存的选项对象
     * @return 保留原路由、会话身份、输出上限和思考档位的请求选项
     * @throws IllegalStateException JSON 缺少必需字段
     */
    static Options readOptions(ObjectNode node) {
        return new Options(requireText(node, "provider"), requireText(node, "model"),
                optionalText(node, "providerSessionId"), requireInt(node, "maxOutputTokens"),
                optionalText(node, "reasoningEffort"));
    }

    /**
     * 构造一个内容块的 JSON 节点，保存其类型标识和全部字段。
     *
     * @param block 模型消息中的单个有序内容块
     * @return 带类型标识的 JSON 对象节点
     */
    private static ObjectNode writeBlock(ContentBlock block) {
        return switch (block) {
            case TextBlock text -> {
                ObjectNode node = NODES.objectNode();
                node.put("type", "text");
                node.put("text", text.text());
                yield node;
            }
            case ThinkingBlock thinking -> {
                ObjectNode node = NODES.objectNode();
                node.put("type", "thinking");
                node.set("payload", thinking.payload());
                yield node;
            }
            case ToolCallBlock call -> {
                ObjectNode node = NODES.objectNode();
                node.put("type", "tool_call");
                node.put("providerCallId", call.providerCallId());
                node.put("name", call.name());
                node.set("arguments", call.arguments());
                yield node;
            }
            case ToolResultContent result -> {
                ObjectNode node = NODES.objectNode();
                node.put("type", "tool_result");
                node.put("providerCallId", result.providerCallId());
                node.put("content", result.content());
                yield node;
            }
        };
    }

    /**
     * 从 JSON 节点还原一个内容块。
     *
     * @param node 存储中保存的内容块对象
     * @return 按类型标识还原的有序内容块
     * @throws IllegalStateException 类型标识未知或必需字段缺失
     */
    private static ContentBlock readBlock(ObjectNode node) {
        String type = requireText(node, "type");
        return switch (type) {
            case "text" -> new TextBlock(requireText(node, "text"));
            case "thinking" -> new ThinkingBlock(requireObject(node.get("payload"), "payload"));
            case "tool_call" -> new ToolCallBlock(requireText(node, "providerCallId"), requireText(node, "name"),
                    requireObject(node.get("arguments"), "arguments"));
            case "tool_result" -> new ToolResultContent(requireText(node, "providerCallId"),
                    requireText(node, "content"));
            default -> throw new IllegalStateException("未知的内容块类型: " + type);
        };
    }

    /**
     * 解析 JSON 文本为节点树。
     *
     * @param json 存储中保存的 JSON 文本
     * @return 解析得到的节点，空文本解析为缺失节点
     * @throws IllegalStateException 文本不是有效的 JSON
     */
    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法解析已保存的模型 JSON", invalid);
        }
    }

    /**
     * 确认节点是 JSON 对象。
     *
     * @param node 已解析的节点，字段缺失时为 null
     * @param what 节点在错误信息中描述的内容
     * @return 可按字段访问的 JSON 对象
     * @throws IllegalStateException 节点缺失或不是对象
     */
    private static ObjectNode requireObject(JsonNode node, String what) {
        if (node == null || !node.isObject()) {
            throw new IllegalStateException("已保存的 " + what + " 不是 JSON 对象");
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
            throw new IllegalStateException("已保存的 JSON 缺少数组字段 " + field);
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
            throw new IllegalStateException("已保存的 JSON 缺少文本字段 " + field);
        }
        return node.asText();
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
        if (node == null || !node.isInt()) {
            throw new IllegalStateException("已保存的 JSON 缺少整数字段 " + field);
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
            throw new IllegalStateException("已保存的 JSON 字段 " + field + " 不是文本");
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
            throw new IllegalStateException("已保存的 JSON 含未知枚举值: " + name, unknown);
        }
    }
}
