package com.jadecode.harness.task;

import com.jadecode.harness.model.ModelInput;
import java.time.Duration;
import java.util.Objects;

/**
 * 保存 Task 维护与提炼的本地配置。
 * 提炼请求使用独立的输出上限和系统指令，但沿用服务选定的模型供应商与模型。
 *
 * @param contextWait 上下文重组时等待维护的最长时间，零表示立即读取
 * @param extractionAttemptLimit 单条 rollout 请求允许的提炼尝试次数
 * @param extractionInputWindowTokens 提炼请求的输入 token 上限
 * @param toolResultExcerptChars 单条工具结果进入提炼输入的字符上限
 * @param extractionOutputTokens 提炼请求的输出 token 上限
 * @param existingTopicBudgetTokens 提炼输入中已有主题的固定 token 预算
 * @param maxSummaryItems 单次提炼最多接受的事实条数
 * @param extractionInstructions 提炼请求使用的系统指令
 * @param modelOptions 提炼请求沿用的供应商、模型与基础请求配置
 */
public record TaskMaintenanceSettings(Duration contextWait, int extractionAttemptLimit,
        int extractionInputWindowTokens, int toolResultExcerptChars, int extractionOutputTokens,
        int existingTopicBudgetTokens, int maxSummaryItems, String extractionInstructions,
        ModelInput.Options modelOptions) {

    /** 上下文重组时等待 Task 维护的默认上限。 */
    public static final Duration DEFAULT_CONTEXT_WAIT = Duration.ofSeconds(3);

    /**
     * 保存 Task 维护配置。
     *
     * @param contextWait 上下文重组时等待维护的最长时间
     * @param extractionAttemptLimit 单条请求允许的提炼尝试次数
     * @param extractionInputWindowTokens 提炼请求输入上限
     * @param toolResultExcerptChars 工具结果片段上限
     * @param extractionOutputTokens 提炼请求输出上限
     * @param existingTopicBudgetTokens 已有主题的固定 token 预算
     * @param maxSummaryItems 单次提炼最多接受的事实条数
     * @param extractionInstructions 提炼系统指令
     * @param modelOptions 提炼请求沿用的模型配置
     * @throws IllegalArgumentException 等待时间为负，或任一数量、上限、指令不合要求
     */
    public TaskMaintenanceSettings {
        Objects.requireNonNull(contextWait, "contextWait");
        Objects.requireNonNull(extractionInstructions, "extractionInstructions");
        Objects.requireNonNull(modelOptions, "modelOptions");
        if (contextWait.isNegative()) {
            throw new IllegalArgumentException("Task context wait cannot be negative");
        }
        if (extractionAttemptLimit < 1 || extractionInputWindowTokens < 1 || toolResultExcerptChars < 1
                || extractionOutputTokens < 1 || existingTopicBudgetTokens < 1 || maxSummaryItems < 1) {
            throw new IllegalArgumentException("Task maintenance limits must be positive");
        }
        if (extractionInstructions.isBlank()) {
            throw new IllegalArgumentException("Task extraction instructions cannot be blank");
        }
    }
}
