package com.jadecode.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.ModelSource;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.ScriptedModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.model.ExecutionModelOptions.RequestRole;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.tool.Sandbox.CacheMount;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 从 JSON 文件读取和写出本地服务的启动设置。
 * 文件中的相对路径按配置文件所在目录解析。执行和 Task 维护字段缺省时分别使用
 * {@link ExecutionSettings#defaults()} 和 {@link TaskMaintenanceConfig#defaults()}。
 * Workspace 条目可以省略，省略时使用基础镜像且不挂载缓存。
 */
public final class LocalServiceConfig {

    /** 解析 JSON 使用的映射器，拒绝重复字段以避免配置歧义。 */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    /** 构造输出节点使用的工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 默认的基础 Sandbox 镜像。 */
    public static final String DEFAULT_SANDBOX_IMAGE = "jadecodeii-sandbox:dev";

    /** 隐藏构造器，配置文件只提供静态读取和写出入口。 */
    private LocalServiceConfig() {
    }

    /**
     * 读取配置文件并转换为服务启动设置。相对路径按配置文件所在目录解析。
     *
     * @param file JSON 配置文件
     * @return 可直接传给 {@link LocalService#start(Settings)} 的设置
     * @throws IOException 配置文件无法读取或无法解析
     * @throws IllegalArgumentException 配置字段缺失、类型错误或取值不合法
     */
    public static Settings load(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        Path config = file.toAbsolutePath().normalize();
        JsonNode root;
        try {
            root = JSON.readTree(Files.readString(config, StandardCharsets.UTF_8));
        } catch (JsonProcessingException invalid) {
            throw new IOException("无法解析服务配置: " + config, invalid);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("服务配置必须是 JSON 对象: " + config);
        }
        Path base = config.getParent() == null ? Path.of("").toAbsolutePath() : config.getParent();
        requireAllowed(root, Set.of("stateDirectory", "port", "model", "execution", "taskMaintenance",
                "defaultSandboxImage", "workspaces"), "服务配置");
        Path stateDirectory = resolve(base, requireText(root, "stateDirectory", "服务配置"));
        int port = optionalInt(root, "port", 0);
        ModelSource model = readModel(root.get("model"), base);
        ExecutionSettings execution = readExecution(root.get("execution"));
        TaskMaintenanceConfig taskMaintenance = readTaskMaintenance(root.get("taskMaintenance"));
        String defaultImage = optionalText(root, "defaultSandboxImage", DEFAULT_SANDBOX_IMAGE);
        Map<Path, WorkspaceExecution> workspaces = readWorkspaces(root.get("workspaces"), base, defaultImage);
        return new Settings(stateDirectory, port, model, execution, taskMaintenance, defaultImage, workspaces);
    }

    /**
     * 写出可归档的服务设置。API 凭据由启动时读取的本机配置或环境提供。
     *
     * @param file 目标配置文件
     * @param settings 待保存的服务设置
     * @throws IOException 无法创建目录或写入文件
     */
    public static void write(Path file, Settings settings) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(settings, "settings");
        Path target = file.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String text = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(toTree(settings));
        Files.writeString(target, text + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    /**
     * 把设置转换为 JSON 树。
     *
     * @param settings 待序列化的服务设置
     * @return 完整 JSON 对象
     */
    private static ObjectNode toTree(Settings settings) {
        ObjectNode root = NODES.objectNode();
        root.put("stateDirectory", settings.stateDirectory().toString());
        root.put("port", settings.port());
        root.set("model", modelTree(settings.modelSource()));
        root.set("execution", executionTree(settings.execution()));
        root.set("taskMaintenance", taskMaintenanceTree(settings.taskMaintenance()));
        root.put("defaultSandboxImage", settings.defaultSandboxImage());
        ObjectNode workspaces = root.putObject("workspaces");
        settings.workspaces().forEach((workspace, project) -> workspaces.set(workspace.toString(),
                workspaceTree(project)));
        return root;
    }

    /**
     * 把模型来源转换为 JSON。
     *
     * @param source 模型来源
     * @return 模型来源对象
     */
    private static ObjectNode modelTree(ModelSource source) {
        ObjectNode model = NODES.objectNode();
        if (source instanceof ScriptedModel scripted) {
            model.put("type", "scripted");
            model.put("scriptFile", scripted.scriptFile().toAbsolutePath().normalize().toString());
            return model;
        }
        DeepSeekModel deepSeek = (DeepSeekModel) source;
        model.put("type", "deepseek");
        model.put("provider", deepSeek.provider() == Provider.DEEPSEEK_OFFICIAL
                ? "deepseek-official"
                : "opencode-go");
        deepSeek.reasoningEffort().ifPresent(effort -> model.put("reasoningEffort", effort));
        return model;
    }

    /**
     * 把执行参数转换为 JSON。时长使用秒，避免依赖额外的 Jackson 时间模块。
     *
     * @param execution 执行参数
     * @return 执行参数对象
     */
    private static ObjectNode executionTree(ExecutionSettings execution) {
        ObjectNode node = NODES.objectNode();
        node.put("executorReplyLimit", execution.executorReplyLimit());
        node.put("verifierReplyMinimum", execution.verifierReplyMinimum());
        node.put("verifierReplyRatio", execution.verifierReplyRatio());
        node.put("modelAttempts", execution.modelAttempts());
        node.put("inputWindowTokens", execution.inputWindowTokens());
        node.put("outputReservePercent", execution.outputReservePercent());
        node.put("estimationMarginPercent", execution.estimationMarginPercent());
        node.put("compactionThresholdPercent", execution.compactionThresholdPercent());
        execution.compactionThresholdTokens().ifPresent(value -> node.put("compactionThresholdTokens", value));
        node.put("toolTimeoutSeconds", execution.toolTimeout().toSeconds());
        node.put("maxShellTimeoutSeconds", execution.maxShellTimeoutSeconds());
        node.put("stopAttemptTimeoutSeconds", execution.stopAttemptTimeout().toSeconds());
        ArrayNode delays = node.putArray("stopRetryDelaysSeconds");
        execution.stopRetryDelays().forEach(delay -> delays.add(delay.toSeconds()));
        ObjectNode outputLimits = node.putObject("maxOutputTokens");
        for (RequestRole role : RequestRole.values()) {
            outputLimits.put(role.name().toLowerCase(Locale.ROOT), execution.maxOutputTokens().get(role));
        }
        node.put("summaryOutputTokens", execution.summaryOutputTokens());
        node.put("toolResultExcerptChars", execution.toolResultExcerptChars());
        node.put("retainedCompleteTurns", execution.retainedCompleteTurns());
        return node;
    }

    /**
     * 把 Task 的等待时间与提炼、整理预算转换为 JSON。省略未覆盖的输入上限。
     *
     * @param taskMaintenance Task 维护配置
     * @return 使用整数保存预算的 JSON 对象
     */
    private static ObjectNode taskMaintenanceTree(TaskMaintenanceConfig taskMaintenance) {
        ObjectNode node = NODES.objectNode();
        node.put("contextWaitSeconds", taskMaintenance.contextWaitSeconds());
        taskMaintenance.extractionInputWindowTokens()
                .ifPresent(value -> node.put("extractionInputWindowTokens", value));
        node.put("extractionOutputTokens", taskMaintenance.extractionOutputTokens());
        node.put("extractionToolResultExcerptChars", taskMaintenance.extractionToolResultExcerptChars());
        node.put("extractionExistingTopicBudgetTokens", taskMaintenance.extractionExistingTopicBudgetTokens());
        node.put("extractionMaxSummaryItems", taskMaintenance.extractionMaxSummaryItems());
        taskMaintenance.curationInputWindowTokens()
                .ifPresent(value -> node.put("curationInputWindowTokens", value));
        node.put("curationOutputTokens", taskMaintenance.curationOutputTokens());
        node.put("curationTurnLimit", taskMaintenance.curationTurnLimit());
        node.put("curationToolCallLimit", taskMaintenance.curationToolCallLimit());
        node.put("curationReadChars", taskMaintenance.curationReadChars());
        node.put("curationMaxEdits", taskMaintenance.curationMaxEdits());
        return node;
    }

    /**
     * 把 Workspace 执行配置转换为 JSON。
     *
     * @param project Workspace 执行配置
     * @return Workspace 配置对象
     */
    private static ObjectNode workspaceTree(WorkspaceExecution project) {
        ObjectNode node = NODES.objectNode();
        node.put("image", project.image());
        ArrayNode mounts = node.putArray("cacheMounts");
        for (CacheMount mount : project.cacheMounts()) {
            ObjectNode item = mounts.addObject();
            item.put("source", mount.source().toAbsolutePath().normalize().toString());
            item.put("destination", mount.destination());
        }
        ArrayNode commands = node.putArray("preapprovedShellCommands");
        project.preapprovedShellCommands().forEach(commands::add);
        return node;
    }

    /**
     * 解析模型来源，并验证 DeepSeek 可选的思考档位。
     *
     * @param node 模型来源节点
     * @param base 配置文件所在目录
     * @return 模型来源
     */
    private static ModelSource readModel(JsonNode node, Path base) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("服务配置缺少 model 对象");
        }
        String type = requireText(node, "type", "model").toLowerCase(Locale.ROOT);
        return switch (type) {
            case "scripted", "script" -> {
                requireAllowed(node, Set.of("type", "scriptFile"), "model");
                yield new ScriptedModel(resolve(base, requireText(node, "scriptFile", "model")));
            }
            case "deepseek" -> {
                requireAllowed(node, Set.of("type", "provider", "reasoningEffort", "apiKey"), "model");
                String effort = optionalText(node, "reasoningEffort", null);
                if (effort != null && !Set.of("low", "high", "max").contains(effort)) {
                    throw new IllegalArgumentException("model.reasoningEffort 必须为 low、high 或 max");
                }
                yield new DeepSeekModel(parseProvider(requireText(node, "provider", "model")),
                        Optional.ofNullable(effort), Optional.ofNullable(optionalText(node, "apiKey", null)));
            }
            default -> throw new IllegalArgumentException("未知的模型来源类型: " + type);
        };
    }

    /**
     * 解析真实模型供应商名称。
     *
     * @param text JSON 中的供应商名称
     * @return 首版支持的供应商
     */
    private static Provider parseProvider(String text) {
        String normalized = text.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (normalized) {
            case "deepseek-official", "deepseek", "official" -> Provider.DEEPSEEK_OFFICIAL;
            case "opencode-go", "opencode", "go" -> Provider.OPENCODE_GO;
            default -> throw new IllegalArgumentException("未知的模型供应商: " + text);
        };
    }

    /**
     * 解析执行参数，未提供的字段沿用默认值。
     *
     * @param node 执行参数节点，可以为空
     * @return 执行参数
     */
    private static ExecutionSettings readExecution(JsonNode node) {
        ExecutionSettings defaults = ExecutionSettings.defaults();
        if (node == null) {
            return defaults;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("execution 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("executorReplyLimit", "verifierReplyMinimum", "verifierReplyRatio",
                "modelAttempts", "inputWindowTokens", "compactionThresholdTokens",
                "outputReservePercent", "estimationMarginPercent", "compactionThresholdPercent",
                "toolTimeoutSeconds", "maxShellTimeoutSeconds", "stopAttemptTimeoutSeconds",
                "stopRetryDelaysSeconds", "maxOutputTokens",
                "summaryOutputTokens", "toolResultExcerptChars",
                "retainedCompleteTurns"), "execution");
        List<Duration> delays = defaults.stopRetryDelays();
        JsonNode delayNode = node.get("stopRetryDelaysSeconds");
        if (delayNode != null) {
            if (!delayNode.isArray() || delayNode.isEmpty()) {
                throw new IllegalArgumentException("stopRetryDelaysSeconds 必须是非空数组");
            }
            delays = new ArrayList<>();
            for (JsonNode item : delayNode) {
                if (!item.canConvertToLong() || item.asLong() < 1) {
                    throw new IllegalArgumentException("停止重试等待必须是正整数秒");
                }
                delays.add(Duration.ofSeconds(item.asLong()));
            }
        }
        return new ExecutionSettings(
                optionalInt(node, "executorReplyLimit", defaults.executorReplyLimit()),
                optionalInt(node, "verifierReplyMinimum", defaults.verifierReplyMinimum()),
                optionalDouble(node, "verifierReplyRatio", defaults.verifierReplyRatio()),
                optionalInt(node, "modelAttempts", defaults.modelAttempts()),
                optionalInt(node, "inputWindowTokens", defaults.inputWindowTokens()),
                optionalInt(node, "outputReservePercent", defaults.outputReservePercent()),
                optionalInt(node, "estimationMarginPercent", defaults.estimationMarginPercent()),
                optionalInt(node, "compactionThresholdPercent", defaults.compactionThresholdPercent()),
                optionalPositiveInt(node, "compactionThresholdTokens"),
                Duration.ofSeconds(optionalLong(node, "toolTimeoutSeconds", defaults.toolTimeout().toSeconds())),
                optionalInt(node, "maxShellTimeoutSeconds", defaults.maxShellTimeoutSeconds()),
                Duration.ofSeconds(optionalLong(node, "stopAttemptTimeoutSeconds",
                        defaults.stopAttemptTimeout().toSeconds())),
                delays,
                readOutputLimits(node.get("maxOutputTokens"), defaults.maxOutputTokens()),
                optionalInt(node, "summaryOutputTokens", defaults.summaryOutputTokens()),
                optionalInt(node, "toolResultExcerptChars", defaults.toolResultExcerptChars()),
                optionalInt(node, "retainedCompleteTurns", defaults.retainedCompleteTurns()));
    }

    /**
     * 读取按请求用途指定的输出上限。省略的用途各自沿用默认值。
     *
     * @param node maxOutputTokens 对象
     * @param defaults 各请求用途的默认上限
     * @return 应用显式覆盖后的完整映射
     * @throws IllegalArgumentException 配置不是对象、存在未知用途或上限不是整数
     */
    private static Map<RequestRole, Integer> readOutputLimits(JsonNode node, Map<RequestRole, Integer> defaults) {
        if (node == null) {
            return defaults;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("execution.maxOutputTokens 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("executor", "verifier", "delivery"), "execution.maxOutputTokens");
        Map<RequestRole, Integer> limits = new EnumMap<>(defaults);
        for (RequestRole role : RequestRole.values()) {
            String key = role.name().toLowerCase(Locale.ROOT);
            if (node.has(key)) {
                limits.put(role, optionalInt(node, key, 0));
            }
        }
        return limits;
    }

    /**
     * 读取 Task 维护参数，为缺省字段保留服务默认预算。
     *
     * @param node Task 维护配置节点，缺省时为空
     * @return 已校验的 Task 维护配置
     * @throws IllegalArgumentException 节点不是对象、字段未知或预算无效
     */
    private static TaskMaintenanceConfig readTaskMaintenance(JsonNode node) {
        TaskMaintenanceConfig defaults = TaskMaintenanceConfig.defaults();
        if (node == null) {
            return defaults;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("taskMaintenance 必须是 JSON 对象");
        }
        requireAllowed(node, Set.of("contextWaitSeconds", "extractionInputWindowTokens", "extractionOutputTokens",
                "extractionToolResultExcerptChars", "extractionExistingTopicBudgetTokens", "extractionMaxSummaryItems",
                "curationInputWindowTokens", "curationOutputTokens", "curationTurnLimit", "curationToolCallLimit",
                "curationReadChars", "curationMaxEdits"), "taskMaintenance");
        return new TaskMaintenanceConfig(
                optionalInt(node, "contextWaitSeconds", defaults.contextWaitSeconds()),
                optionalPositiveInt(node, "extractionInputWindowTokens"),
                optionalInt(node, "extractionOutputTokens", defaults.extractionOutputTokens()),
                optionalInt(node, "extractionToolResultExcerptChars", defaults.extractionToolResultExcerptChars()),
                optionalInt(node, "extractionExistingTopicBudgetTokens",
                        defaults.extractionExistingTopicBudgetTokens()),
                optionalInt(node, "extractionMaxSummaryItems", defaults.extractionMaxSummaryItems()),
                optionalPositiveInt(node, "curationInputWindowTokens"),
                optionalInt(node, "curationOutputTokens", defaults.curationOutputTokens()),
                optionalInt(node, "curationTurnLimit", defaults.curationTurnLimit()),
                optionalInt(node, "curationToolCallLimit", defaults.curationToolCallLimit()),
                optionalInt(node, "curationReadChars", defaults.curationReadChars()),
                optionalInt(node, "curationMaxEdits", defaults.curationMaxEdits()));
    }

    /**
     * 解析 Workspace 配置。键按配置文件目录解析为绝对路径。
     *
     * @param node Workspace 对象，可以为空
     * @param base 配置文件所在目录
     * @param defaultImage 未声明镜像时使用的基础镜像
     * @return 按 Workspace 路径索引的执行配置
     */
    private static Map<Path, WorkspaceExecution> readWorkspaces(JsonNode node, Path base, String defaultImage) {
        if (node == null) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("workspaces 必须是 JSON 对象");
        }
        Map<Path, WorkspaceExecution> workspaces = new LinkedHashMap<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            Path workspace = resolve(base, entry.getKey());
            JsonNode value = entry.getValue();
            if (!value.isObject()) {
                throw new IllegalArgumentException("Workspace 配置必须是对象: " + entry.getKey());
            }
            requireAllowed(value, Set.of("image", "cacheMounts", "preapprovedShellCommands"),
                    "Workspace " + entry.getKey());
            String image = optionalText(value, "image", defaultImage);
            List<CacheMount> mounts = readMounts(value.get("cacheMounts"), base, workspace, entry.getKey());
            List<String> commands = readStringArray(value.get("preapprovedShellCommands"),
                    "preapprovedShellCommands", entry.getKey());
            WorkspaceExecution project = new WorkspaceExecution(image, mounts, commands);
            if (workspaces.put(workspace, project) != null) {
                throw new IllegalArgumentException("Workspace 重复配置: " + workspace);
            }
        }
        return workspaces;
    }

    /**
     * 解析依赖缓存挂载。相对源路径按 Workspace 目录解析。
     *
     * @param node 挂载数组，可以为空
     * @param base 配置文件所在目录
     * @param workspace Workspace 绝对路径
     * @param label 错误说明使用的 Workspace 标识
     * @return 已解析的挂载
     */
    private static List<CacheMount> readMounts(JsonNode node, Path base, Path workspace, String label) {
        if (node == null) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("cacheMounts 必须是数组: " + label);
        }
        List<CacheMount> mounts = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isObject()) {
                throw new IllegalArgumentException("缓存挂载必须是对象: " + label);
            }
            requireAllowed(item, Set.of("source", "destination"), "cacheMount");
            String sourceText = requireText(item, "source", "cacheMount");
            Path source = Path.of(sourceText).isAbsolute()
                    ? Path.of(sourceText)
                    : workspace.resolve(sourceText);
            mounts.add(new CacheMount(resolve(base, source.toString()),
                    requireText(item, "destination", "cacheMount")));
        }
        return mounts;
    }

    /**
     * 解析字符串数组，缺省时返回空列表。
     *
     * @param node 字符串数组节点
     * @param field 字段名
     * @param label 错误说明使用的对象标识
     * @return 保持原顺序的字符串列表
     */
    private static List<String> readStringArray(JsonNode node, String field, String label) {
        if (node == null) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException(field + " 必须是字符串数组: " + label);
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " 不能包含空白项: " + label);
            }
            values.add(item.asText());
        }
        return values;
    }

    /**
     * 解析路径；相对路径按给定目录解析。
     *
     * @param base 路径基准目录
     * @param text 配置中的路径文本
     * @return 绝对规范化路径
     */
    private static Path resolve(Path base, String text) {
        Path path = Path.of(text);
        return (path.isAbsolute() ? path : base.resolve(path)).toAbsolutePath().normalize();
    }

    /**
     * 读取必填文本。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param label 错误说明
     * @return 非空文本
     */
    private static String requireText(JsonNode parent, String field, String label) {
        JsonNode value = parent.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(label + " 缺少非空字段 " + field);
        }
        return value.asText();
    }

    /**
     * 读取可选文本。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param fallback 缺省值
     * @return 字段文本或缺省值
     */
    private static String optionalText(JsonNode parent, String field, String fallback) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("字段 " + field + " 必须是非空文本");
        }
        return value.asText();
    }

    /**
     * 读取可选的整数字段。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param fallback 缺省值
     * @return 字段整数或缺省值
     */
    private static int optionalInt(JsonNode parent, String field, int fallback) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException("字段 " + field + " 必须是整数");
        }
        return value.asInt();
    }

    /**
     * 读取可选的正整数覆盖值，保留配置省略状态。
     *
     * @param parent 父对象
     * @param field 字段名
     * @return 显式提供的正数，省略时为空
     * @throws IllegalArgumentException 显式值不为正整数
     */
    private static OptionalInt optionalPositiveInt(JsonNode parent, String field) {
        if (!parent.hasNonNull(field)) {
            return OptionalInt.empty();
        }
        int value = optionalInt(parent, field, 0);
        if (value < 1) {
            throw new IllegalArgumentException("字段 " + field + " 必须为正整数");
        }
        return OptionalInt.of(value);
    }

    /**
     * 读取可选的长整数字段。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param fallback 缺省值
     * @return 字段长整数或缺省值
     */
    private static long optionalLong(JsonNode parent, String field, long fallback) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalArgumentException("字段 " + field + " 必须是整数");
        }
        return value.asLong();
    }

    /**
     * 读取可选的小数字段。
     *
     * @param parent 父对象
     * @param field 字段名
     * @param fallback 缺省值
     * @return 字段小数或缺省值
     */
    private static double optionalDouble(JsonNode parent, String field, double fallback) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isNumber()) {
            throw new IllegalArgumentException("字段 " + field + " 必须是数字");
        }
        return value.asDouble();
    }

    /**
     * 拒绝未声明的字段，避免拼写错误被静默忽略。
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
}
