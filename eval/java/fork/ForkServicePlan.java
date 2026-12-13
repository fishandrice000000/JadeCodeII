package com.jadecode.eval.fork;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.acceptance.BenchmarkServiceSettings;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.ModelBudgets;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 解析评测分支与基础设置，并固定服务实际使用的配置和预算。
 *
 * @param id 试次条件标识
 * @param overrides 分支请求修改的整数设置
 * @param compactor 请求使用的压缩组件
 * @param visibility Task 记忆可见性
 * @param version Task 版本选择方式
 */
record ForkServicePlan(String id, ObjectNode overrides, String compactor, String visibility, String version) {

    /** 输出 JSON 并拒绝声明中的重复键及尾随内容。 */
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** 允许以点路径覆盖的执行设置，嵌套键单独列出。 */
    private static final Set<String> EXECUTION = Set.of("executorReplyLimit", "verifierReplyLimit", "modelAttempts",
            "inputWindowTokens", "compactionThresholdTokens", "outputReservePercent", "estimationMarginPercent",
            "compactionThresholdPercent", "toolTimeoutSeconds", "maxShellTimeoutSeconds", "stopAttemptTimeoutSeconds",
            "maxOutputTokens.executor", "maxOutputTokens.verifier", "summaryOutputTokens", "toolResultExcerptChars",
            "retainedCompleteTurns");

    /** 允许覆盖的 Task 维护整数设置。 */
    private static final Set<String> MAINTENANCE = Set.of("contextWaitSeconds", "extractionInputWindowTokens",
            "extractionOutputTokens", "extractionToolResultExcerptChars", "extractionExistingTopicBudgetTokens",
            "extractionMaxSummaryItems", "curationInputWindowTokens", "curationOutputTokens", "curationTurnLimit",
            "curationToolCallLimit", "curationReadChars", "curationMaxEdits");

    /**
     * 读取一个分支声明，无干预时选择正式行为。
     *
     * @param file 分支 JSON 文件
     * @return 已核对字段、类型及冲突的分支
     * @throws IOException 无法读取或解析文件
     * @throws IllegalArgumentException 声明含非法值、字段或冲突的设置
     */
    static ForkServicePlan read(Path file) throws IOException {
        ObjectNode branch = requireObject(JSON.readTree(file.toFile()), "分支");
        checkKeys(branch, "分支", Set.of("id", "settings", "components", "interventions"));
        String id = choiceText(branch, "id", "");
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) {
            throw new IllegalArgumentException("分支 id 不合法");
        }
        ObjectNode components = child(branch, "components", Set.of("contextCompactor"));
        ObjectNode interventions = child(branch, "interventions", Set.of("taskMemory"));
        ObjectNode memory = child(interventions, "taskMemory", Set.of("visibility", "version"));
        boolean memoryDeclared = interventions.has("taskMemory");
        String visibility = choiceText(memory, "visibility", memoryDeclared ? "" : "VISIBLE");
        String version = choiceText(memory, "version", memoryDeclared ? "" : "LATEST");
        String compactor = choiceText(components, "contextCompactor", "standard");
        if (!Set.of("VISIBLE", "HIDDEN").contains(visibility) || !Set.of("FIXED", "LATEST").contains(version)
                || !Set.of("standard", "retain-none").contains(compactor)) {
            throw new IllegalArgumentException("Task 记忆模式或上下文压缩组件无效");
        }
        ObjectNode overrides = branch.has("settings") ? requireObject(branch.get("settings"), "settings")
                : JSON.createObjectNode();
        if ((compactor.equals("retain-none") && overrides.has("execution.retainedCompleteTurns"))
                || (overrides.has("execution.compactionThresholdTokens")
                        && overrides.has("execution.compactionThresholdPercent"))) {
            throw new IllegalArgumentException("分支中的压缩设置相互冲突");
        }
        return new ForkServicePlan(id, overrides, compactor, visibility, version);
    }

    /**
     * 使用正式配置解析器展开试次设置并校验观察窗口时使用的模型预算。
     *
     * @param template 原始模型模板
     * @param scratch 保存脱敏设置和服务状态的目录
     * @param repository 标准题的原始仓库
     * @param workspace 专用试次工作目录
     * @param image 显式指定的基础镜像，空值表示沿用项目镜像
     * @param allowRealModel 试次是否明确许可调用真实模型
     * @return 包含原模型凭据的内存设置，不把凭据写入文件
     * @throws IOException 模板或工作路径不可读
     * @throws IllegalArgumentException 模板不符合隔离要求，真实模型未授权，或分支预算无效
     */
    Settings settings(Path template, Path scratch, Path repository, Path workspace, String image,
            boolean allowRealModel) throws IOException {
        Settings base = BenchmarkServiceSettings.loadTemplate(template, allowRealModel);
        Path source = repository.toRealPath();
        Path worktree = workspace.toRealPath();
        if (!worktree.equals(workspace.toAbsolutePath().normalize()) || worktree.startsWith(source)
                || source.startsWith(worktree) || scratch.startsWith(worktree)) {
            throw new IllegalArgumentException("试次工作区必须是独立的真实路径，状态目录不得位于工作区内");
        }
        WorkspaceExecution original = base.workspaces().getOrDefault(source,
                new WorkspaceExecution(base.defaultSandboxImage(), List.of(), List.of()));
        if (!original.cacheMounts().isEmpty()) {
            throw new IllegalArgumentException("分叉试次不支持缓存挂载");
        }
        String chosenImage = image.isEmpty() ? original.image() : image;
        WorkspaceExecution environment = new WorkspaceExecution(chosenImage, List.of(),
                original.preapprovedShellCommands());
        Settings settings = new Settings(scratch.resolve("state"), 0, base.modelSource(), base.execution(),
                base.taskMaintenance(), chosenImage, Map.of(worktree, environment));
        ObjectNode tree = LocalServiceConfig.toTree(settings);
        ObjectNode execution = requireObject(tree.get("execution"), "execution");
        ObjectNode maintenance = requireObject(tree.get("taskMaintenance"), "taskMaintenance");
        overrides.properties().forEach(entry -> apply(execution, maintenance, entry.getKey(), entry.getValue()));
        if (overrides.has("execution.compactionThresholdPercent") && execution.has("compactionThresholdTokens")) {
            throw new IllegalArgumentException("现有绝对压缩阈值会覆盖分支指定的比例");
        }
        return LocalServiceConfig.withRuntimeSettings(settings, execution, maintenance);
    }

    /**
     * 应用一个经类型及白名单校验的覆盖项。
     *
     * @param execution 已展开的执行设置
     * @param maintenance 已展开的 Task 维护设置
     * @param path 声明中的点路径
     * @param value 声明的整数值
     * @throws IllegalArgumentException 路径未知或值不是非负有界整数
     */
    private static void apply(ObjectNode execution, ObjectNode maintenance, String path, JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw new IllegalArgumentException("分支设置须为非负整数: " + path);
        }
        if (path.startsWith("execution.")) {
            String key = path.substring("execution.".length());
            if (EXECUTION.contains(key)) {
                if (key.startsWith("maxOutputTokens.")) {
                    requireObject(execution.get("maxOutputTokens"), "maxOutputTokens")
                            .set(key.substring("maxOutputTokens.".length()), value);
                } else {
                    execution.set(key, value);
                }
                return;
            }
        }
        if (path.startsWith("taskMaintenance.")) {
            String key = path.substring("taskMaintenance.".length());
            if (MAINTENANCE.contains(key)) {
                maintenance.set(key, value);
                return;
            }
        }
        throw new IllegalArgumentException("未知分支设置: " + path);
    }

    /**
     * 写出已解析设置及各角色实际使用的输入、输出和压缩门限。
     *
     * @param scratch 保存回执的试次目录
     * @param settings 服务使用的设置
     * @throws IOException 无法发布回执
     */
    void writeEffective(Path scratch, Settings settings) throws IOException {
        ModelBudgets budgets = ModelBudgets.forSettings(settings);
        ObjectNode effective = JSON.createObjectNode().put("id", id);
        ObjectNode rendered = LocalServiceConfig.toTree(settings);
        effective.set("settings", rendered);
        ObjectNode interventions = effective.putObject("interventions");
        interventions.set("settings", overrides);
        interventions.putObject("components").put("contextCompactor", compactor);
        interventions.set("taskMemory", taskMemory(Map.of()));
        ObjectNode budget = effective.putObject("budgets");
        role(budget, "executor", budgets.executor());
        role(budget, "verifier", budgets.verifier());
        auxiliary(budget, "compaction", budgets.compaction());
        auxiliary(budget, "rollout", budgets.rollout());
        auxiliary(budget, "curator", budgets.curator());
        write(scratch.resolve("service.json"), rendered);
        write(scratch.resolve("effective.json"), effective);
    }

    /**
     * 记录 Task 视图及其适用的冻结上界。
     *
     * @param ceilings 检查点所载 Task 的版本号
     * @return 视图回执对象
     */
    ObjectNode taskMemory(Map<String, Long> ceilings) {
        ObjectNode memory = JSON.createObjectNode().put("visibility", visibility).put("version", version);
        if (version.equals("FIXED") && !ceilings.isEmpty()) {
            if (ceilings.size() == 1) {
                memory.put("maxVersion", ceilings.values().iterator().next());
            }
            memory.set("maxVersions", JSON.valueToTree(ceilings));
        }
        return memory;
    }

    /**
     * 输出具备自动压缩的角色预算。
     *
     * @param all 父级预算对象
     * @param name 角色名
     * @param role 该角色的有效限制
     */
    private static void role(ObjectNode all, String name, ModelBudgets.RoleBudget role) {
        all.putObject(name).put("inputWindowTokens", role.contextLimits().inputWindowTokens())
                .put("compactionThresholdTokens", role.contextLimits().compactionThresholdTokens())
                .put("maxOutputTokens", role.maxOutputTokens());
    }

    /**
     * 输出无需自动压缩的辅助用途预算。
     *
     * @param all 父级预算对象
     * @param name 辅助请求用途
     * @param request 该用途的有效窗口
     */
    private static void auxiliary(ObjectNode all, String name, ModelBudgets.RequestBudget request) {
        all.putObject(name).put("inputWindowTokens", request.inputWindowTokens())
                .put("maxOutputTokens", request.maxOutputTokens());
    }

    /**
     * 原子发布一份完整 JSON 回执到试次目录。
     *
     * @param target 回执路径
     * @param document 已构造的回执对象
     * @throws IOException 无法写入或移动回执
     */
    static void write(Path target, ObjectNode document) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), document);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * 读取仅允许指定键的可选子对象。
     *
     * @param parent 上级对象
     * @param key 子对象字段
     * @param allowed 对象允许的键
     * @return 通过校验的对象，缺省时为空对象
     */
    private static ObjectNode child(ObjectNode parent, String key, Set<String> allowed) {
        ObjectNode child = parent.has(key) ? requireObject(parent.get(key), key) : JSON.createObjectNode();
        checkKeys(child, key, allowed);
        return child;
    }

    /**
     * 要求节点是对象。
     *
     * @param node 待检查的节点
     * @param label 当前配置项名称
     * @return 可访问字段的对象
     * @throws IllegalArgumentException 节点缺失或不是对象
     */
    private static ObjectNode requireObject(JsonNode node, String label) {
        if (!(node instanceof ObjectNode object)) {
            throw new IllegalArgumentException(label + " 必须是 JSON 对象");
        }
        return object;
    }

    /**
     * 拒绝对象中未声明的字段。
     *
     * @param object 待检查的对象
     * @param label 当前配置项名称
     * @param allowed 对象允许的字段
     * @throws IllegalArgumentException 存在未知字段
     */
    private static void checkKeys(ObjectNode object, String label, Set<String> allowed) {
        object.properties().forEach(entry -> {
            if (!allowed.contains(entry.getKey())) {
                throw new IllegalArgumentException(label + " 包含未知字段: " + entry.getKey());
            }
        });
    }

    /**
     * 读取文本配置项，未提供时使用默认值。
     *
     * @param object 字段所属对象
     * @param key 待查字段名
     * @param fallback 字段缺失时的默认值
     * @return 文本或默认值
     * @throws IllegalArgumentException 显式指定了非文本值
     */
    private static String choiceText(ObjectNode object, String key, String fallback) {
        JsonNode value = object.get(key);
        if (value == null) {
            return fallback;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(key + " 必须是文本");
        }
        return value.textValue();
    }
}
