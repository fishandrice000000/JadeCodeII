package com.jadecode.app;

import com.jadecode.harness.task.TaskMaintenanceSettings;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * 保存服务启动时可调整的 Task 维护预算。
 *
 * @param contextWaitSeconds Executor 重组上下文时等待 Task 发布的最长秒数，零表示直接读取已发布版本
 * @param extractionInputWindowTokens 提炼输入上限，缺省时继承执行配置
 * @param extractionOutputTokens rollout 提炼的单请求输出 token 上限
 * @param extractionToolResultExcerptChars 提炼中每条工具结果的正文片段字符数
 * @param extractionExistingTopicBudgetTokens 提炼输入中已有主题占用的估算 token 预算
 * @param extractionMaxSummaryItems 每份 rollout 摘要保留的事实条数上限
 * @param curationInputWindowTokens 整理输入上限，缺省时继承执行配置
 * @param curationOutputTokens Curator 的单请求输出 token 上限
 * @param curationTurnLimit Curator 每轮可完成的模型 turn 数
 * @param curationToolCallLimit Curator 每轮工具调用上限，零表示无额外上限
 * @param curationReadChars Curator 单次读取回执的字符上限，零表示无额外上限
 * @param curationMaxEdits Curator 单次提交的改动条数上限，零表示无额外上限
 */
public record TaskMaintenanceConfig(int contextWaitSeconds, OptionalInt extractionInputWindowTokens,
        int extractionOutputTokens, int extractionToolResultExcerptChars, int extractionExistingTopicBudgetTokens,
        int extractionMaxSummaryItems, OptionalInt curationInputWindowTokens, int curationOutputTokens,
        int curationTurnLimit, int curationToolCallLimit, int curationReadChars, int curationMaxEdits) {

    /**
     * 校验 Task 等待时间、提炼预算和整理预算。
     *
     * @param contextWaitSeconds 重组上下文时允许等待的最长时间，单位秒
     * @param extractionInputWindowTokens 提炼输入上限，缺省时继承执行配置
     * @param extractionOutputTokens 提炼的单请求输出 token 上限
     * @param extractionToolResultExcerptChars 提炼中每条工具结果的片段字符数
     * @param extractionExistingTopicBudgetTokens 提炼已有主题的估算 token 预算
     * @param extractionMaxSummaryItems 每份摘要保留的事实条数上限
     * @param curationInputWindowTokens 整理输入上限，缺省时继承执行配置
     * @param curationOutputTokens Curator 的单请求输出 token 上限
     * @param curationTurnLimit Curator 每轮可完成的模型 turn 数
     * @param curationToolCallLimit Curator 每轮工具调用上限，零表示无额外上限
     * @param curationReadChars Curator 单次读取回执的字符上限，零表示无额外上限
     * @param curationMaxEdits Curator 单次提交的改动条数上限，零表示无额外上限
     * @throws IllegalArgumentException 等待时间或可选整理上限为负，或必需预算小于一
     */
    public TaskMaintenanceConfig {
        Objects.requireNonNull(extractionInputWindowTokens, "extractionInputWindowTokens");
        Objects.requireNonNull(curationInputWindowTokens, "curationInputWindowTokens");
        if (contextWaitSeconds < 0) {
            throw new IllegalArgumentException("Task 等待时间不能为负数");
        }
        if (extractionExistingTopicBudgetTokens < TaskMaintenanceSettings.MIN_TOPIC_BUDGET_TOKENS) {
            throw new IllegalArgumentException(
                    "extractionExistingTopicBudgetTokens 至少为 " + TaskMaintenanceSettings.MIN_TOPIC_BUDGET_TOKENS);
        }
        if (extractionInputWindowTokens.orElse(1) < 1 || extractionOutputTokens < 1
                || extractionToolResultExcerptChars < 1
                || extractionMaxSummaryItems < 1) {
            throw new IllegalArgumentException("Task 提炼输入、输出、片段和事实预算必须为正数");
        }
        if (curationInputWindowTokens.orElse(1) < 1 || curationOutputTokens < 1 || curationTurnLimit < 1) {
            throw new IllegalArgumentException("Curator 输入、输出和 turn 上限必须为正数");
        }
        if (curationToolCallLimit < 0 || curationReadChars < 0 || curationMaxEdits < 0) {
            throw new IllegalArgumentException("Curator 工具调用、读取和改动上限不能为负数");
        }
    }

    /**
     * 提供 Task 维护的服务默认值。
     * Executor 直接读取已发布版本，Curator 每次整理最多提交 30 条完整回复。
     *
     * @return 可由启动配置覆盖的 Task 维护预算
     */
    public static TaskMaintenanceConfig defaults() {
        return new TaskMaintenanceConfig(0, OptionalInt.empty(), 32_768, 16_000, 16_000, 50,
                OptionalInt.empty(), 32_768, 30, 0, 0, 0);
    }
}
