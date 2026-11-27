package com.jadecode.harness.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 供应商报告的一次完整模型响应的用量。空值表示供应商没有给出该项用量。
 *
 * @param inputTokens 普通输入 token 数
 * @param cacheReadTokens 从缓存读取的输入 token 数
 * @param cacheWriteTokens 写入缓存的输入 token 数
 * @param outputTokens 生成的输出 token 数
 */
public record TokenUsage(Optional<Long> inputTokens, Optional<Long> cacheReadTokens,
        Optional<Long> cacheWriteTokens, Optional<Long> outputTokens) {

    /** 四项用量均未知。 */
    public static final TokenUsage UNKNOWN = new TokenUsage(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

    /**
     * 保存供应商分别报告的四项用量。
     *
     * @param inputTokens 普通输入 token 数
     * @param cacheReadTokens 从缓存读取的输入 token 数
     * @param cacheWriteTokens 写入缓存的输入 token 数
     * @param outputTokens 生成的输出 token 数
     * @throws IllegalArgumentException 任一已知计数为负
     */
    public TokenUsage {
        checkCount(inputTokens);
        checkCount(cacheReadTokens);
        checkCount(cacheWriteTokens);
        checkCount(outputTokens);
    }

    /**
     * 按窗口估算一直使用的口径汇总输入用量。供应商给出普通输入时累加已报告的缓存用量。
     *
     * @return 窗口估算使用的输入总量，普通输入缺失时为空，超过整数范围时取整数上限
     */
    public Optional<Integer> totalInputTokens() {
        return inputTokens.map(input -> {
            long total = Math.min(input, Integer.MAX_VALUE)
                    + Math.min(cacheReadTokens.orElse(0L), Integer.MAX_VALUE)
                    + Math.min(cacheWriteTokens.orElse(0L), Integer.MAX_VALUE);
            return (int) Math.min(total, Integer.MAX_VALUE);
        });
    }

    /**
     * 校验一个可缺失的用量计数。
     *
     * @param count 供应商报告的计数
     * @throws IllegalArgumentException 计数为负
     */
    private static void checkCount(Optional<Long> count) {
        if (Objects.requireNonNull(count, "count").orElse(0L) < 0) {
            throw new IllegalArgumentException("Token 计数不能为负");
        }
    }
}
