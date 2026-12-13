package com.jadecode.app;

import com.jadecode.harness.context.ContextAssembler;

/**
 * 将服务配置展开为五类请求可用的模型预算。Executor 和 Verifier 另有自动压缩门限。
 *
 * @param executor Executor 的窗口、自动压缩门限及输出上限
 * @param verifier Verifier 的窗口、自动压缩门限及输出上限
 * @param compaction 生成上下文摘要的输入与输出上限
 * @param rollout Task 提炼的输入与输出上限
 * @param curator Curator 整理的输入与输出上限
 */
public record ModelBudgets(RoleBudget executor, RoleBudget verifier, RequestBudget compaction,
        RequestBudget rollout, RequestBudget curator) {

    /**
     * 保存主角色的上下文限制和新请求输出上限。
     *
     * @param contextLimits 有效输入窗口、自动压缩门限和工具结果片段限制
     * @param maxOutputTokens 该角色每次模型请求的输出上限
     */
    public record RoleBudget(ContextAssembler.Limits contextLimits, int maxOutputTokens) {
    }

    /**
     * 保存辅助模型请求的有效输入和输出上限。
     *
     * @param inputWindowTokens 本类请求的有效输入窗口
     * @param maxOutputTokens 本类请求的单次输出上限
     */
    public record RequestBudget(int inputWindowTokens, int maxOutputTokens) {
    }

    /**
     * 推导实际执行所用预算，无需启动供应商适配器。
     *
     * @param settings 已解析的服务设置
     * @return 各用途的有效预算
     * @throws IllegalArgumentException 输出上限或预留比例无法提供有效输入窗口
     */
    public static ModelBudgets forSettings(LocalService.Settings settings) {
        return derive(settings.execution(), settings.taskMaintenance(), ServiceModel.TOKEN_LIMITS);
    }

    /**
     * 计算每类请求的有效输入上限。缺省的 Task 输入配置继承原始执行窗口，
     * 每类请求按自己的输出额度预留空间。主角色的压缩门限最多取各自的有效窗口。
     *
     * @param execution 原始执行预算和预留比例
     * @param maintenance 原始 Task 提炼和整理预算
     * @param model 模型的总窗口及最大输出
     * @return 五类请求的独立预算
     * @throws IllegalArgumentException 任一用途的输出超过模型上限，或扣除预留后没有输入空间
     */
    static ModelBudgets derive(ExecutionSettings execution, TaskMaintenanceConfig maintenance, ModelTokenLimits model) {
        int configuredInput = execution.inputWindowTokens();
        int threshold = execution.compactionThresholdTokens()
                .orElseGet(() -> model.compactionThreshold(execution.compactionThresholdPercent()));
        RequestBudget executor = request(execution, model, configuredInput,
                execution.maxOutputTokens().executor());
        RequestBudget verifier = request(execution, model, configuredInput,
                execution.maxOutputTokens().verifier());
        return new ModelBudgets(
                role(executor, threshold, execution.toolResultExcerptChars()),
                role(verifier, threshold, execution.toolResultExcerptChars()),
                request(execution, model, configuredInput, execution.summaryOutputTokens()),
                request(execution, model, maintenance.extractionInputWindowTokens().orElse(configuredInput),
                        maintenance.extractionOutputTokens()),
                request(execution, model, maintenance.curationInputWindowTokens().orElse(configuredInput),
                        maintenance.curationOutputTokens()));
    }

    /**
     * 用当前请求的输出上限和服务预留比例计算可用输入窗口。
     *
     * @param execution 输出预留和估算余量的配置
     * @param model 模型额度
     * @param configuredInput 本类请求配置的输入上限
     * @param output 本类请求配置的输出上限
     * @return 请求的有效输入和配置输出上限
     * @throws IllegalArgumentException 模型不能容纳指定输出或剩余输入不足一个 token
     */
    private static RequestBudget request(ExecutionSettings execution, ModelTokenLimits model, int configuredInput,
            int output) {
        int input = model.inputWindow(configuredInput, output, execution.outputReservePercent(),
                execution.estimationMarginPercent());
        return new RequestBudget(input, output);
    }

    /**
     * 为支持自动压缩的请求应用门限和回执片段限制。
     *
     * @param request 当前角色的输入和输出上限
     * @param threshold 显式配置或由模型总窗口推导的压缩门限
     * @param excerptChars 每条工具结果进入上下文的字符上限
     * @return 角色请求使用的预算及压缩限制
     */
    private static RoleBudget role(RequestBudget request, int threshold, int excerptChars) {
        int input = request.inputWindowTokens();
        return new RoleBudget(new ContextAssembler.Limits(input, Math.min(threshold, input), excerptChars),
                request.maxOutputTokens());
    }
}
