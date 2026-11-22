package com.jadecode.harness.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 在 SQLite 的 TEXT 列与 Task 记忆类型之间转换 JSON。
 * 写入时只保留已规范化的主题、Workspace、正文和证据序号；读取失败视为数据库内容损坏。
 */
final class TaskJson {

    /** 读写 Task JSON 使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造 JSON 节点使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 工具类隐藏构造器。 */
    private TaskJson() {
    }

    /**
     * 写入字符串列表。
     *
     * @param values 待写入的列表
     * @return JSON 数组文本
     */
    static String writeStrings(List<String> values) {
        ArrayNode array = NODES.arrayNode();
        for (String value : values) {
            array.add(value);
        }
        return array.toString();
    }

    /**
     * 读取字符串列表。
     *
     * @param text JSON 数组文本
     * @return 按原顺序读取的列表
     * @throws IllegalStateException 文本不是字符串数组
     */
    static List<String> readStrings(String text) {
        JsonNode node = read(text);
        if (!node.isArray()) {
            throw new IllegalStateException("Task 记录不是字符串数组");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalStateException("Task 记录含非字符串项");
            }
            values.add(item.asText());
        }
        return List.copyOf(values);
    }

    /**
     * 写入语义记忆列表。
     *
     * @param items 待写入的记忆
     * @return JSON 数组文本
     */
    static String writeMemory(List<MemoryItem> items) {
        ArrayNode array = NODES.arrayNode();
        for (MemoryItem item : items) {
            ObjectNode object = array.addObject();
            object.put("topic", item.topic());
            item.scope().workspace().ifPresentOrElse(workspace -> object.put("workspace", workspace.toString()),
                    () -> object.putNull("workspace"));
            object.put("text", item.text());
            ArrayNode evidence = object.putArray("evidenceSequences");
            for (Long sequence : item.evidenceSequences()) {
                evidence.add(sequence);
            }
        }
        return array.toString();
    }

    /**
     * 读取语义记忆列表。
     *
     * @param text JSON 数组文本
     * @return 按原顺序读取的记忆
     * @throws IllegalStateException 文本结构不合法
     */
    static List<MemoryItem> readMemory(String text) {
        JsonNode node = read(text);
        if (!node.isArray()) {
            throw new IllegalStateException("Task 记忆不是数组");
        }
        List<MemoryItem> items = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isObject()) {
                throw new IllegalStateException("Task 记忆含非对象项");
            }
            String topic = textField(element, "topic");
            String content = textField(element, "text");
            JsonNode workspaceNode = element.get("workspace");
            Optional<Path> workspace;
            if (workspaceNode == null || workspaceNode.isNull()) {
                workspace = Optional.empty();
            } else if (workspaceNode.isTextual()) {
                workspace = Optional.of(Path.of(workspaceNode.asText()));
            } else {
                throw new IllegalStateException("Task 记忆的 Workspace 不是文本");
            }
            JsonNode evidenceNode = element.get("evidenceSequences");
            if (evidenceNode == null || !evidenceNode.isArray()) {
                throw new IllegalStateException("Task 记忆缺少证据序号数组");
            }
            List<Long> evidence = new ArrayList<>();
            for (JsonNode sequence : evidenceNode) {
                if (!sequence.isIntegralNumber() || !sequence.canConvertToLong()) {
                    throw new IllegalStateException("Task 记忆的证据序号不是整数");
                }
                evidence.add(sequence.asLong());
            }
            items.add(new MemoryItem(topic, new Scope(workspace), content, evidence));
        }
        return List.copyOf(items);
    }

    /**
     * 写入显式记忆改动列表。
     *
     * @param edits 待写入的改动
     * @return JSON 数组文本
     */
    static String writeEdits(List<MemoryEdit> edits) {
        ArrayNode array = NODES.arrayNode();
        for (MemoryEdit edit : edits) {
            ObjectNode object = array.addObject();
            object.put("kind", switch (edit.kind()) {
                case ADD -> "add";
                case UPDATE -> "update";
                case REMOVE -> "remove";
            });
            object.put("topic", edit.topic());
            edit.scope().workspace().ifPresentOrElse(workspace -> object.put("workspace", workspace.toString()),
                    () -> object.putNull("workspace"));
            object.put("text", edit.text());
            ArrayNode evidence = object.putArray("evidenceSequences");
            for (Long sequence : edit.evidenceSequences()) {
                evidence.add(sequence);
            }
            object.put("reason", edit.reason());
            ArrayNode sources = object.putArray("sourceMaterials");
            for (String source : edit.sourceMaterials()) {
                sources.add(source);
            }
        }
        return array.toString();
    }

    /**
     * 读取显式记忆改动列表。
     *
     * @param text JSON 数组文本
     * @return 按原顺序读取的改动
     * @throws IllegalStateException 文本结构不合法
     */
    static List<MemoryEdit> readEdits(String text) {
        JsonNode node = read(text);
        if (!node.isArray()) {
            throw new IllegalStateException("Task 改动不是数组");
        }
        List<MemoryEdit> edits = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isObject()) {
                throw new IllegalStateException("Task 改动含非对象项");
            }
            String kindText = textField(element, "kind");
            MemoryEdit.Kind kind = switch (kindText) {
                case "add" -> MemoryEdit.Kind.ADD;
                case "update" -> MemoryEdit.Kind.UPDATE;
                case "remove" -> MemoryEdit.Kind.REMOVE;
                default -> throw new IllegalStateException("未知的 Task 改动类型: " + kindText);
            };
            String topic = textField(element, "topic");
            JsonNode workspaceNode = element.get("workspace");
            Optional<Path> workspace;
            if (workspaceNode == null || workspaceNode.isNull()) {
                workspace = Optional.empty();
            } else if (workspaceNode.isTextual()) {
                workspace = Optional.of(Path.of(workspaceNode.asText()));
            } else {
                throw new IllegalStateException("Task 改动的 Workspace 不是文本");
            }
            String content = textField(element, "text");
            String reason = textField(element, "reason");
            JsonNode evidenceNode = element.get("evidenceSequences");
            if (evidenceNode == null || !evidenceNode.isArray()) {
                throw new IllegalStateException("Task 改动缺少证据序号数组");
            }
            List<Long> evidence = new ArrayList<>();
            for (JsonNode sequence : evidenceNode) {
                if (!sequence.isIntegralNumber() || !sequence.canConvertToLong()) {
                    throw new IllegalStateException("Task 改动的证据序号不是整数");
                }
                evidence.add(sequence.asLong());
            }
            JsonNode sourcesNode = element.get("sourceMaterials");
            if (sourcesNode == null || !sourcesNode.isArray()) {
                throw new IllegalStateException("Task 改动缺少来源材料数组");
            }
            List<String> sources = new ArrayList<>();
            for (JsonNode source : sourcesNode) {
                if (!source.isTextual()) {
                    throw new IllegalStateException("Task 改动的来源材料不是文本");
                }
                sources.add(source.asText());
            }
            edits.add(new MemoryEdit(kind, topic, new Scope(workspace), content, evidence, reason, sources));
        }
        return List.copyOf(edits);
    }

    /**
     * 写入选源区间列表。
     *
     * @param ranges 待写入的区间
     * @return JSON 数组文本
     */
    static String writeRanges(List<HistoryRange> ranges) {
        ArrayNode array = NODES.arrayNode();
        for (HistoryRange range : ranges) {
            ObjectNode object = array.addObject();
            object.put("sessionId", range.sessionId());
            object.put("after", range.afterEvidenceSequence());
            object.put("through", range.throughEvidenceSequence());
        }
        return array.toString();
    }

    /**
     * 读取来源区间列表。
     *
     * @param text JSON 数组文本
     * @return 按原顺序读取的区间
     * @throws IllegalStateException 文本结构不合法
     */
    static List<HistoryRange> readRanges(String text) {
        JsonNode node = read(text);
        if (!node.isArray()) {
            throw new IllegalStateException("Task 来源区间不是数组");
        }
        List<HistoryRange> ranges = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isObject()) {
                throw new IllegalStateException("Task 来源区间含非对象项");
            }
            ranges.add(new HistoryRange(textField(element, "sessionId"), longField(element, "after"),
                    longField(element, "through")));
        }
        return List.copyOf(ranges);
    }

    /**
     * 读取一个 JSON 节点。
     *
     * @param text JSON 文本
     * @return 解析后的节点
     * @throws IllegalStateException 文本不是合法 JSON
     */
    private static JsonNode read(String text) {
        try {
            return JSON.readTree(text);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法读取 Task JSON", failure);
        }
    }

    /**
     * 读取必填文本字段。
     *
     * @param node 对象节点
     * @param field 字段名
     * @return 字段文本
     * @throws IllegalStateException 字段缺失或不是文本
     */
    private static String textField(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalStateException("Task 记录缺少文本字段: " + field);
        }
        return value.asText();
    }

    /**
     * 读取必填整数字段。
     *
     * @param node 对象节点
     * @param field 字段名
     * @return 字段值
     * @throws IllegalStateException 字段缺失或不是整数
     */
    private static long longField(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalStateException("Task 记录缺少整数字段: " + field);
        }
        return value.asLong();
    }
}
