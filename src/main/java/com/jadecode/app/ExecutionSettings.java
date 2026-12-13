package com.jadecode.app;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * 保存本地服务用于受理、推理和工具执行的数值配置。
 *
 * @param executorReplyLimit 新 run 的 Executor 回复额度
 * @param verifierReplyLimit 每次正式验收可提交的 Verifier 完整回复条数上限
 * @param modelAttempts 同一模型请求的总尝试上限，含首次尝试
 * @param inputWindowTokens 上下文输入窗口
 * @param outputReservePercent 为模型输出预留的最低窗口百分比
 * @param estimationMarginPercent 为输入估算误差预留的窗口百分比
 * @param compactionThresholdPercent 缺省压缩阈值占模型总窗口的百分比
 * @param compactionThresholdTokens 显式指定的压缩阈值，缺省时使用 compactionThresholdPercent
 * @param toolTimeout 未显式指定时的单次工具限时
 * @param maxShellTimeoutSeconds Shell 可显式指定的单次限时上限
 * @param stopAttemptTimeout 单次 Sandbox 停止确认限时
 * @param stopRetryDelays 停止确认失败后各次重试的等待时间
 * @param maxOutputTokens Executor 和 Verifier 各自的单请求输出 token 上限
 * @param summaryOutputTokens 上下文摘要的单请求输出 token 上限
 * @param toolResultExcerptChars 工具结果正文片段和按需回读的回执字符额度
 * @param retainedCompleteTurns 压缩时保留在摘要之外的最近完整 turn 数
 */
public record ExecutionSettings(int executorReplyLimit, int verifierReplyLimit,
        int modelAttempts, int inputWindowTokens, int outputReservePercent, int estimationMarginPercent,
        int compactionThresholdPercent, OptionalInt compactionThresholdTokens,
        Duration toolTimeout, int maxShellTimeoutSeconds, Duration stopAttemptTimeout,
        List<Duration> stopRetryDelays, OutputLimits maxOutputTokens, int summaryOutputTokens,
        int toolResultExcerptChars, int retainedCompleteTurns) {

    /**
     * 校验运行参数，保存两种角色的输出上限及停止确认的重试等待序列。
     *
     * @param executorReplyLimit 新 run 的 Executor 回复额度
     * @param verifierReplyLimit 每次正式验收可提交的 Verifier 完整回复条数上限
     * @param modelAttempts 同一模型请求的总尝试上限
     * @param inputWindowTokens 上下文输入窗口
     * @param outputReservePercent 为模型输出预留的最低窗口百分比
     * @param estimationMarginPercent 为输入估算误差预留的窗口百分比
     * @param compactionThresholdPercent 缺省压缩阈值占模型总窗口的百分比
     * @param compactionThresholdTokens 显式指定的压缩阈值，缺省时使用 compactionThresholdPercent
     * @param toolTimeout 默认工具限时
     * @param maxShellTimeoutSeconds Shell 显式限时上限
     * @param stopAttemptTimeout 单次停止确认限时
     * @param stopRetryDelays 按顺序使用的重试等待时间
     * @param maxOutputTokens Executor 和 Verifier 各自的单请求输出 token 上限
     * @param summaryOutputTokens 上下文摘要的单请求输出 token 上限
     * @param toolResultExcerptChars 工具结果正文片段和按需回读的回执字符额度
     * @param retainedCompleteTurns 压缩时保留在摘要之外的最近完整 turn 数
     * @throws IllegalArgumentException 回复额度、尝试次数或时限非正，窗口预留比例或压缩阈值超出允许范围，
     *         模型输出或片段额度非正，或保留 turn 数为负
     */
    public ExecutionSettings {
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        Objects.requireNonNull(stopAttemptTimeout, "stopAttemptTimeout");
        stopRetryDelays = List.copyOf(stopRetryDelays);
        if (executorReplyLimit < 1 || verifierReplyLimit < 1 || modelAttempts < 1) {
            throw new IllegalArgumentException("回复额度和模型尝试次数必须为正数");
        }
        Objects.requireNonNull(compactionThresholdTokens, "compactionThresholdTokens");
        int threshold = compactionThresholdTokens.orElse(inputWindowTokens);
        if (threshold < 1 || inputWindowTokens < threshold) {
            throw new IllegalArgumentException("压缩阈值必须位于输入窗口内");
        }
        if (outputReservePercent < 0 || outputReservePercent >= 100 || estimationMarginPercent < 0
                || estimationMarginPercent >= 100 || outputReservePercent + estimationMarginPercent >= 100) {
            throw new IllegalArgumentException("outputReservePercent 和 estimationMarginPercent 必须非负且合计小于 100");
        }
        if (compactionThresholdPercent < 1 || compactionThresholdPercent > 100) {
            throw new IllegalArgumentException("compactionThresholdPercent 必须在 1 至 100 之间");
        }
        if (maxShellTimeoutSeconds < 1 || toolTimeout.isZero() || toolTimeout.isNegative()
                || stopAttemptTimeout.isZero() || stopAttemptTimeout.isNegative()
                || stopRetryDelays.stream().anyMatch(delay -> delay.isZero() || delay.isNegative())) {
            throw new IllegalArgumentException("执行与停止确认时限必须为正数");
        }
        Objects.requireNonNull(maxOutputTokens, "maxOutputTokens");
        if (summaryOutputTokens < 1 || toolResultExcerptChars < 1) {
            throw new IllegalArgumentException("模型输出上限和工具结果片段额度必须为正数");
        }
        if (retainedCompleteTurns < 0) {
            throw new IllegalArgumentException("压缩保留的完整 turn 数不能为负");
        }
    }

    /**
     * 保存两种主角色的单请求输出上限。
     *
     * @param executor 每次 Executor 请求的输出 token 上限
     * @param verifier 每次 Verifier 请求的输出 token 上限
     */
    public record OutputLimits(int executor, int verifier) {

        /**
         * 校验并保存两种角色独立的输出额度。
         *
         * @param executor Executor 的单请求输出上限
         * @param verifier Verifier 的单请求输出上限
         * @throws IllegalArgumentException 任一角色的输出上限小于一
         */
        public OutputLimits {
            if (executor < 1 || verifier < 1) {
                throw new IllegalArgumentException("Executor 和 Verifier 的输出上限必须为正数");
            }
        }
    }

    /**
     * 提供本地服务的默认执行配置。Executor 和 Verifier 分别使用独立的回复上限。
     * 工具结果片段的字符额度取模型总窗口 token 数的百分之一，向下取整且至少为一。
     *
     * @return 一份可由启动配置覆盖的运行参数
     */
    public static ExecutionSettings defaults() {
        int contextWindowTokens = ServiceModel.TOKEN_LIMITS.contextWindowTokens();
        int toolResultExcerptChars = Math.max(1, contextWindowTokens / 100);
        return new ExecutionSettings(160, 80, 3, contextWindowTokens, 5, 3, 90,
                OptionalInt.empty(),
                Duration.ofSeconds(120), 3600,
                Duration.ofSeconds(5), List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
                        Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofSeconds(80)),
                new OutputLimits(32_768, 32_768), 32_768, toolResultExcerptChars, 2);
    }
}
