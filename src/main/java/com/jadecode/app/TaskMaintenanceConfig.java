package com.jadecode.app;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * 保存服务启动时可调整的 Task 维护预算。
 *
 * @param contextWaitSeconds Executor 重组上下文时等待 Task 发布的最长秒数，零表示直接读取已发布版本
 * @param curationTurnLimit Curator 每轮可完成的模型 turn 数
 * @param extractionOutputTokens rollout 提炼的单请求输出 token 上限
 * @param extractionInputWindowTokens 提炼的输入上限，缺省时继承执行配置
 * @param curationOutputTokens Curator 的单请求输出 token 上限
 */
public record TaskMaintenanceConfig(int contextWaitSeconds, int curationTurnLimit, int extractionOutputTokens,
        OptionalInt extractionInputWindowTokens, int curationOutputTokens) {

    /**
     * 校验 Task 等待时间和模型预算。
     *
     * @param contextWaitSeconds 重组上下文时允许等待的秒数
     * @param curationTurnLimit Curator 每轮可完成的模型 turn 数
     * @param extractionOutputTokens rollout 提炼的单请求输出 token 上限
     * @param extractionInputWindowTokens 提炼的输入上限，缺省时继承执行配置
     * @param curationOutputTokens Curator 的单请求输出 token 上限
     * @throws IllegalArgumentException 等待时间为负，或模型尝试和输出上限小于一
     */
    public TaskMaintenanceConfig {
        if (contextWaitSeconds < 0) {
            throw new IllegalArgumentException("Task 等待时间不能为负数");
        }
        Objects.requireNonNull(extractionInputWindowTokens, "extractionInputWindowTokens");
        if (curationTurnLimit < 1 || extractionOutputTokens < 1 || curationOutputTokens < 1
                || extractionInputWindowTokens.orElse(1) < 1) {
            throw new IllegalArgumentException("Curator turn 上限和 Task 输入输出上限必须为正数");
        }
    }

    /**
     * 提供 Task 维护的服务默认值。
     *
     * @return 可由启动配置覆盖的 Task 维护预算
     */
    public static TaskMaintenanceConfig defaults() {
        return new TaskMaintenanceConfig(60, 12, 32768, OptionalInt.empty(), 32768);
    }
}
