package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Settings;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/** 离线展开摘要对照的各类请求额度，与正式服务使用同一预算推导。 */
public final class CompactionProfileMain {

    /** 工具只通过静态入口执行。 */
    private CompactionProfileMain() {
    }

    /**
     * 读取服务模板，输出模型路线和五类请求额度。Executor 和 Verifier 同时输出压缩门限。
     * 只解析配置和计算额度，无需模型凭据或运行中的服务。
     *
     * @param args 单个服务模板文件的路径
     * @throws IOException 配置无法读取或结果无法序列化
     * @throws IllegalArgumentException 参数、模型路线或额度配置不合法
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("用法: CompactionProfileMain <service-template>");
        }
        Settings settings = LocalServiceConfig.load(Path.of(args[0]));
        if (!(settings.modelSource() instanceof DeepSeekModel model)) {
            throw new IllegalArgumentException("摘要对照模板要求 DeepSeek 模型");
        }
        ModelBudgets budgets = ModelBudgets.derive(settings.execution(), settings.taskMaintenance(),
                ServiceModel.TOKEN_LIMITS);
        System.out.println(new JsonMapper().writeValueAsString(Map.of(
                "provider", ServiceModel.providerId(model.provider()),
                "model", ServiceModel.modelId(model.provider()),
                "reasoningEffort", model.reasoningEffort().orElse(""),
                "roles", Map.of(
                        "executor", compactable(budgets.executor()),
                        "verifier", compactable(budgets.verifier()),
                        "compaction", window(budgets.compaction()),
                        "rollout", window(budgets.rollout()),
                        "curator", window(budgets.curator())))));
    }

    /**
     * 输出主角色的输入窗口、输出上限和自动压缩门限。
     *
     * @param budget 当前主角色的有效预算
     * @return 该角色使用的三个数值
     */
    private static Map<String, Integer> compactable(ModelBudgets.RoleBudget budget) {
        return Map.of("inputWindowTokens", budget.contextLimits().inputWindowTokens(),
                "maxOutputTokens", budget.maxOutputTokens(),
                "compactionThresholdTokens", budget.contextLimits().compactionThresholdTokens());
    }

    /**
     * 输出辅助请求的输入窗口及输出上限。
     *
     * @param budget 当前用途的有效预算
     * @return 该用途的输入和输出上限
     */
    private static Map<String, Integer> window(ModelBudgets.RequestBudget budget) {
        return Map.of("inputWindowTokens", budget.inputWindowTokens(), "maxOutputTokens", budget.maxOutputTokens());
    }
}
