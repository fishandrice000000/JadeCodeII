package com.jadecode.harness.task;

import com.jadecode.harness.model.ModelInput;
import java.time.Duration;
import java.util.Objects;

/**
 * 保存 Task 维护、rollout 提炼和 Memory Curator 的本地配置。
 * 提炼与整理使用独立配置，默认沿用服务选定的模型供应商与模型。
 *
 * @param contextWait 上下文重组时等待维护的最长时间，零表示立即读取
 * @param extraction rollout 提炼配置
 * @param curation Memory Curator 配置
 */
public record TaskMaintenanceSettings(Duration contextWait, ExtractionSettings extraction, CurationSettings curation) {

    /** 上下文重组时等待 Task 维护的默认上限。 */
    public static final Duration DEFAULT_CONTEXT_WAIT = Duration.ofSeconds(30);

    /** Memory Curator 每轮默认最多发起的模型调用次数。 */
    public static final int DEFAULT_CURATION_MODEL_CALL_LIMIT = 12;

    /**
     * 保存 Task 维护配置。
     *
     * @param contextWait 上下文重组时等待维护的最长时间
     * @param extraction rollout 提炼配置
     * @param curation Memory Curator 配置
     * @throws IllegalArgumentException 等待时间为负
     */
    public TaskMaintenanceSettings {
        Objects.requireNonNull(contextWait, "contextWait");
        Objects.requireNonNull(extraction, "extraction");
        Objects.requireNonNull(curation, "curation");
        if (contextWait.isNegative()) {
            throw new IllegalArgumentException("Task context wait cannot be negative");
        }
    }

    /**
     * 保存 rollout 提炼的调用、窗口和输出配置。
     *
     * @param attemptLimit 单条请求允许的提炼尝试次数
     * @param inputWindowTokens 提炼请求的输入 token 上限
     * @param toolResultExcerptChars 单条工具结果进入提炼输入的字符上限
     * @param existingTopicBudgetTokens 提炼输入中已有主题的固定 token 预算
     * @param maxSummaryItems 单次提炼最多接受的事实条数
     * @param outputTokens 提炼请求的输出 token 上限
     * @param instructions 提炼请求使用的系统指令
     * @param modelOptions 提炼请求使用的供应商、模型与基础请求配置
     */
    public record ExtractionSettings(int attemptLimit, int inputWindowTokens, int toolResultExcerptChars,
            int existingTopicBudgetTokens, int maxSummaryItems, int outputTokens, String instructions,
            ModelInput.Options modelOptions) {

        /**
         * 保存提炼配置。
         *
         * @param attemptLimit 单条请求允许的提炼尝试次数
         * @param inputWindowTokens 提炼请求输入上限
         * @param toolResultExcerptChars 工具结果片段上限
         * @param existingTopicBudgetTokens 已有主题的固定 token 预算
         * @param maxSummaryItems 单次提炼最多接受的事实条数
         * @param outputTokens 提炼请求输出上限
         * @param instructions 提炼系统指令
         * @param modelOptions 提炼请求模型配置
         * @throws IllegalArgumentException 任一数量、上限或指令不合要求
         */
        public ExtractionSettings {
            Objects.requireNonNull(instructions, "instructions");
            Objects.requireNonNull(modelOptions, "modelOptions");
            if (attemptLimit < 1 || inputWindowTokens < 1 || toolResultExcerptChars < 1
                    || existingTopicBudgetTokens < 1 || maxSummaryItems < 1 || outputTokens < 1) {
                throw new IllegalArgumentException("Task extraction limits must be positive");
            }
            if (instructions.isBlank()) {
                throw new IllegalArgumentException("Task extraction instructions cannot be blank");
            }
        }
    }

    /**
     * 保存 Memory Curator 的调用上限、读取配置和指令。
     * 工具调用次数、单次读取字符数和改动条数为零时表示不施加整理层的额外上限。
     *
     * @param modelCallLimit 每轮最多发起的模型调用次数
     * @param toolCallLimit 每轮最多执行的工具调用次数，零表示不限制
     * @param readChars 单次工具读取返回的最大字符数，零表示不限制
     * @param maxEdits 单次提交最多包含的改动条数，零表示不限制
     * @param instructions Memory Curator 使用的系统指令
     * @param modelOptions Memory Curator 使用的供应商、模型与请求配置
     */
    public record CurationSettings(int modelCallLimit, int toolCallLimit, int readChars, int maxEdits,
            String instructions, ModelInput.Options modelOptions) {

        /**
         * 保存 Memory Curator 配置。
         *
         * @param modelCallLimit 每轮最多发起的模型调用次数
         * @param toolCallLimit 每轮最多执行的工具调用次数
         * @param readChars 单次工具读取返回的最大字符数
         * @param maxEdits 单次提交最多包含的改动条数
         * @param instructions Memory Curator 系统指令
         * @param modelOptions Memory Curator 模型配置
         * @throws IllegalArgumentException 模型调用上限小于一、其他上限为负，或指令为空白
         */
        public CurationSettings {
            Objects.requireNonNull(instructions, "instructions");
            Objects.requireNonNull(modelOptions, "modelOptions");
            if (modelCallLimit < 1 || toolCallLimit < 0 || readChars < 0 || maxEdits < 0) {
                throw new IllegalArgumentException("Task curation limits are invalid");
            }
            if (instructions.isBlank()) {
                throw new IllegalArgumentException("Task curation instructions cannot be blank");
            }
        }
    }
}
