package com.jadecode.app;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * 保存本地服务用于受理、推理和工具执行的数值配置。
 *
 * @param executorReplyLimit 新 run 的 Executor 回复额度
 * @param verifierReplyMinimum 每次验收的 Verifier 回复额度下限
 * @param verifierReplyRatio 按 Executor 已获准额度计算 Verifier 额度的比例
 * @param modelAttempts 同一模型请求的总尝试上限，含首次尝试
 * @param compactionAttempts 一次压缩的摘要生成尝试上限
 * @param inputWindowTokens 上下文输入窗口
 * @param compactionThresholdTokens 触发自动压缩的输入 token 数
 * @param toolTimeout 未显式指定时的单次工具限时
 * @param maxShellTimeoutSeconds Shell 可显式指定的单次限时上限
 * @param stopAttemptTimeout 单次 Sandbox 停止确认限时
 * @param stopRetryDelays 停止确认失败后各次重试的等待时间
 */
public record ExecutionSettings(int executorReplyLimit, int verifierReplyMinimum, double verifierReplyRatio,
        int modelAttempts, int compactionAttempts, int inputWindowTokens, int compactionThresholdTokens,
        Duration toolTimeout, int maxShellTimeoutSeconds, Duration stopAttemptTimeout,
        List<Duration> stopRetryDelays) {

    /**
     * 校验运行参数并固定停止确认的重试等待序列。
     *
     * @param executorReplyLimit 新 run 的 Executor 回复额度
     * @param verifierReplyMinimum 单次验收的 Verifier 回复额度下限
     * @param verifierReplyRatio Verifier 按 Executor 额度取值的比例
     * @param modelAttempts 同一模型请求的总尝试上限
     * @param compactionAttempts 一次压缩的摘要生成尝试上限
     * @param inputWindowTokens 上下文输入窗口
     * @param compactionThresholdTokens 触发自动压缩的输入 token 数
     * @param toolTimeout 默认工具限时
     * @param maxShellTimeoutSeconds Shell 显式限时上限
     * @param stopAttemptTimeout 单次停止确认限时
     * @param stopRetryDelays 按顺序使用的重试等待时间
     * @throws IllegalArgumentException 额度、尝试次数、比例或时限无效，或压缩阈值超出输入窗口
     */
    public ExecutionSettings {
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        Objects.requireNonNull(stopAttemptTimeout, "stopAttemptTimeout");
        stopRetryDelays = List.copyOf(stopRetryDelays);
        if (executorReplyLimit < 1 || verifierReplyMinimum < 1 || !Double.isFinite(verifierReplyRatio)
                || verifierReplyRatio <= 0 || modelAttempts < 1 || compactionAttempts < 1) {
            throw new IllegalArgumentException("回复额度、比例和尝试次数必须为正数");
        }
        if (compactionThresholdTokens < 1 || inputWindowTokens < compactionThresholdTokens) {
            throw new IllegalArgumentException("压缩阈值必须位于输入窗口内");
        }
        if (maxShellTimeoutSeconds < 1 || toolTimeout.isZero() || toolTimeout.isNegative()
                || stopAttemptTimeout.isZero() || stopAttemptTimeout.isNegative()
                || stopRetryDelays.stream().anyMatch(delay -> delay.isZero() || delay.isNegative())) {
            throw new IllegalArgumentException("执行与停止确认时限必须为正数");
        }
    }

    /**
     * 提供首版接线与代表性任务评估使用的初始值。
     *
     * @return 一份可由启动配置覆盖的运行参数
     */
    public static ExecutionSettings defaults() {
        return new ExecutionSettings(40, 10, 0.5, 3, 2, 1_000_000, 900_000, Duration.ofSeconds(120), 3600,
                Duration.ofSeconds(5), List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
                        Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofSeconds(80)));
    }
}
