package com.jadecode.app;

/**
 * 保存单个模型的协议额度，并为请求预留输出空间与输入估算余量。
 *
 * @param contextWindowTokens 供应商的输入与输出合计上限
 * @param maxOutputTokens 供应商接受的单请求输出上限
 */
record ModelTokenLimits(int contextWindowTokens, int maxOutputTokens) {

    /** 预算默认给输出保留模型窗口的 5%。 */
    private static final int OUTPUT_RESERVE_PERCENT = 5;

    /** 输入估算使用模型窗口的 3% 作为额外余量。 */
    private static final int ESTIMATION_MARGIN_PERCENT = 3;

    /** 自动压缩默认在模型窗口的 90% 触发。 */
    private static final int COMPACTION_PERCENT = 90;

    /**
     * 从模型窗口扣除输出预留与输入估算余量，再应用调用方的输入限制。
     *
     * @param configuredInputTokens 调用方配置的输入上限
     * @param requestedOutputTokens 本类请求配置的输出上限
     * @return 实际用于请求组装的正数输入上限
     * @throws IllegalArgumentException 输出超过模型上限或模型窗口已无可用输入空间
     */
    int inputWindow(int configuredInputTokens, int requestedOutputTokens) {
        if (requestedOutputTokens > maxOutputTokens) {
            throw new IllegalArgumentException("输出上限 " + requestedOutputTokens
                    + " 超出模型上限 " + maxOutputTokens);
        }
        long reserve = Math.max(requestedOutputTokens,
                ((long) contextWindowTokens * OUTPUT_RESERVE_PERCENT + 99) / 100);
        long margin = ((long) contextWindowTokens * ESTIMATION_MARGIN_PERCENT + 99) / 100;
        long available = contextWindowTokens - reserve - margin;
        if (available < 1) {
            throw new IllegalArgumentException("模型窗口扣除输出预算和估算余量后没有可用输入空间");
        }
        return (int) Math.min(configuredInputTokens, available);
    }

    /**
     * 按模型总窗口计算默认压缩门限，组装时再限制到对应角色的有效输入上限。
     *
     * @return 默认触发压缩的估算输入 token 数
     */
    int defaultCompactionThreshold() {
        return (int) ((long) contextWindowTokens * COMPACTION_PERCENT / 100);
    }
}
