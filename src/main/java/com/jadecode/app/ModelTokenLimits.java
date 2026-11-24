package com.jadecode.app;

/**
 * 保存单个模型的协议额度，并为请求预留输出空间与输入估算余量。
 *
 * @param contextWindowTokens 供应商的输入与输出合计上限
 * @param maxOutputTokens 供应商接受的单请求输出上限
 */
record ModelTokenLimits(int contextWindowTokens, int maxOutputTokens) {

    /**
     * 从模型窗口扣除输出预留与输入估算余量，再应用调用方的输入限制。按百分比保留的空间向上取整。
     *
     * @param configuredInputTokens 调用方配置的输入上限
     * @param requestedOutputTokens 本类请求配置的输出上限
     * @param outputReservePercent 为模型输出预留的最低窗口百分比
     * @param estimationMarginPercent 为输入估算误差预留的窗口百分比
     * @return 实际用于请求组装的正数输入上限
     * @throws IllegalArgumentException 输出超过模型上限或模型窗口已无可用输入空间
     */
    int inputWindow(int configuredInputTokens, int requestedOutputTokens, int outputReservePercent,
            int estimationMarginPercent) {
        if (requestedOutputTokens > maxOutputTokens) {
            throw new IllegalArgumentException("输出上限 " + requestedOutputTokens
                    + " 超出模型上限 " + maxOutputTokens);
        }
        long reserve = Math.max(requestedOutputTokens,
                ((long) contextWindowTokens * outputReservePercent + 99) / 100);
        long margin = ((long) contextWindowTokens * estimationMarginPercent + 99) / 100;
        long available = contextWindowTokens - reserve - margin;
        if (available < 1) {
            throw new IllegalArgumentException("模型窗口扣除输出预算和估算余量后没有可用输入空间");
        }
        return (int) Math.min(configuredInputTokens, available);
    }

    /**
     * 按模型总窗口计算比例门限，向下取整后至少为一个 token。组装时再应用有效输入上限。
     *
     * @param compactionThresholdPercent 压缩阈值占模型总窗口的百分比
     * @return 按比例计算的压缩门限 token 数
     */
    int compactionThreshold(int compactionThresholdPercent) {
        return Math.max(1, (int) ((long) contextWindowTokens * compactionThresholdPercent / 100));
    }
}
