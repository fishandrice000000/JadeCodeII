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

    /** 渲染主题清单标题时容纳总数、已列数与省略数三个十位整数所需的最小估算 token 数。 */
    public static final int MIN_TOPIC_BUDGET_TOKENS = 11;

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
     * @param existingTopicBudgetTokens 提炼输入中已有主题清单的估算 token 上限
     * @param maxSummaryItems 单次提炼最多接受的事实条数
     * @param instructions 提炼请求使用的系统指令
     * @param modelOptions 提炼请求使用的供应商、模型与输出 token 上限
     */
    public record ExtractionSettings(int attemptLimit, int inputWindowTokens, int toolResultExcerptChars,
            int existingTopicBudgetTokens, int maxSummaryItems, String instructions,
            ModelInput.Options modelOptions) {

        /**
         * 保存提炼配置。
         *
         * @param attemptLimit 单条请求允许的提炼尝试次数
         * @param inputWindowTokens 提炼请求输入上限
         * @param toolResultExcerptChars 工具结果片段上限
         * @param existingTopicBudgetTokens 已有主题清单的估算 token 上限
         * @param maxSummaryItems 单次提炼最多接受的事实条数
         * @param instructions 提炼系统指令
         * @param modelOptions 提炼请求的模型路由和输出 token 上限
         * @throws IllegalArgumentException 任一数量、上限或指令不合要求
         */
        public ExtractionSettings {
            Objects.requireNonNull(instructions, "instructions");
            Objects.requireNonNull(modelOptions, "modelOptions");
            if (existingTopicBudgetTokens < MIN_TOPIC_BUDGET_TOKENS) {
                throw new IllegalArgumentException(
                        "extractionExistingTopicBudgetTokens 至少为 " + MIN_TOPIC_BUDGET_TOKENS);
            }
            if (attemptLimit < 1 || inputWindowTokens < 1 || toolResultExcerptChars < 1 || maxSummaryItems < 1) {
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
     * @param turnLimit 每轮最多处理的完整模型回复数
     * @param attemptLimit 单个逻辑请求的模型尝试上限，包含首次
     * @param inputWindowTokens 单次请求组装后允许的输入 token 上限
     * @param toolCallLimit 每轮最多执行的工具调用次数，零表示不限制
     * @param readChars 单次工具读取返回的最大字符数，零表示不限制
     * @param maxEdits 单次提交最多包含的改动条数，零表示不限制
     * @param instructions Memory Curator 使用的系统指令
     * @param modelOptions Memory Curator 使用的供应商、模型与请求配置
     */
    public record CurationSettings(int turnLimit, int attemptLimit, int inputWindowTokens, int toolCallLimit,
            int readChars,
            int maxEdits,
            String instructions, ModelInput.Options modelOptions) {

        /**
         * 保存 Memory Curator 配置。
         *
         * @param turnLimit 每轮最多处理的完整模型回复数
         * @param attemptLimit 单个逻辑请求的模型尝试上限，包含首次
         * @param inputWindowTokens 单次请求组装后允许的输入 token 上限
         * @param toolCallLimit 每轮最多执行的工具调用次数
         * @param readChars 单次工具读取返回的最大字符数
         * @param maxEdits 单次提交最多包含的改动条数
         * @param instructions Memory Curator 系统指令
         * @param modelOptions Memory Curator 模型配置
         * @throws IllegalArgumentException 模型 turn、尝试或输入上限小于一，其他上限为负，或指令为空白
         */
        public CurationSettings {
            Objects.requireNonNull(instructions, "instructions");
            Objects.requireNonNull(modelOptions, "modelOptions");
            if (turnLimit < 1 || attemptLimit < 1 || inputWindowTokens < 1
                    || toolCallLimit < 0 || readChars < 0 || maxEdits < 0) {
                throw new IllegalArgumentException("Task curation limits are invalid");
            }
            if (instructions.isBlank()) {
                throw new IllegalArgumentException("Task curation instructions cannot be blank");
            }
        }
    }
}
