package com.jadecode.harness.tool;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 为缺少最终结果的工具调用提供静态重试策略和可核对的执行结果。
 * Runtime 按持久化断点选择重试、核对或结束批次，并提交最终结果。
 */
public interface ToolRecovery {

    /**
     * 根据工具名和已持久化参数确定恢复策略。
     * Shell 调用的安全重试范围由显式清单确定。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 调用的恢复策略，无法确认自动重试安全性且缺少核对方式时返回 {@link RetryPolicy#NO_AUTO_RETRY}
     */
    RetryPolicy retryPolicy(ToolCallBlock block);

    /**
     * 核对原调用的预期效果。Runtime 确认旧环境和子进程停止后，才发起只读核对。
     * 整文件写入按原调用的新内容核对，局部编辑按写盘前持久提交的摘要核对。
     *
     * @param toolCallId 已有启动记录且缺少最终结果的原调用 ID
     * @param block 根据该调用的持久引用读取的原始调用块，支持效果核对
     * @param workingDirectory 原调用使用的宿主机工作目录，验收时为该次验收副本
     * @param edit 写盘前持久提交的局部编辑计划，未登记时为空
     * @return 关联原调用、来源为 {@link ToolResult.Source#RECONCILIATION} 且附有证据的结果，证据不足时为空
     * @throws IOException 无法读取核对所需的状态
     * @throws InterruptedException 核对期间执行线程被中断
     */
    Optional<ToolResult> reconcile(String toolCallId, ToolCallBlock block, Path workingDirectory,
            Optional<FileEditIntentStore.Intent> edit)
            throws IOException, InterruptedException;

    /** 描述已登记启动且结果缺失时的恢复策略。 */
    enum RetryPolicy {
        /** 在确认旧执行停止后，可以按原调用自动再执行。 */
        SAFE_RETRY,
        /** 先核对工具声明的预期效果，证据不足时交由 Runtime 处理结果未知。 */
        RECONCILE,
        /** 保守处理可能产生副作用的调用，由 Runtime 依据可用证据处理。 */
        NO_AUTO_RETRY
    }
}
