package com.jadecode.harness.context;

import java.util.Optional;

/** 保存各执行历史的压缩摘要与累计覆盖位置。 */
public interface ContextSummaryStore {

    /**
     * 读取指定历史已提交的最新摘要及其覆盖边界。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，读取 Executor 的 Session History 摘要时为空
     * @return 已提交的摘要和覆盖范围，尚未发布时为空
     */
    Optional<ContextSummary> findLatest(String sessionId, Optional<String> verificationId);

    /**
     * 在同一事务核对摘要基线并提交新摘要及其累计覆盖范围。
     * 新边界须落在该历史的完整模型 turn 末尾，且位于原边界之后。生成摘要的模型调用在事务之前完成。
     *
     * @param summary 待发布的摘要和新边界
     * @param expectedPreviousRequestId 增量压缩所用摘要的边界，首次发布时为空
     * @return 已原子发布时为 true，基线已被其他摘要推进时为 false
     * @throws IllegalArgumentException 新边界属于其他历史、位置未推进或工具批次结果尚未齐备
     */
    boolean publish(ContextSummary summary, Optional<String> expectedPreviousRequestId);

    /**
     * 表示一个执行历史的累计摘要。覆盖范围从该历史起点至指定模型 turn 末尾，
     * 按消息实际进入模型请求的位置和工具批次边界确定。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，Executor 时为空
     * @param coveredThroughRequestId 已覆盖的最后一个模型请求 ID，包含该请求的完整回复和整批工具结果
     * @param text 覆盖前缀的压缩内容
     */
    record ContextSummary(String sessionId, Optional<String> verificationId, String coveredThroughRequestId,
            String text) {
    }
}
