package com.jadecode.harness.context;

import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import java.util.Optional;

/** 对当前角色的已提交 History 执行主动或自动上下文压缩。 */
public interface ContextCompactor {

    /**
     * 选择可压缩的完整历史前缀。一个完整模型回复及其所有 Tool Calls 和 Tool Results 作为整体覆盖，
     * 尚有工具结果缺失的批次保留在摘要之外。增量压缩使用上一份已提交摘要和它之后的新增前缀。
     * 摘要生成按给定上限尝试，成功后与累计覆盖范围一起提交。
     *
     * @param execution 需要压缩的 Session History 或 Verifier History
     * @param maxAttempts 本轮摘要生成允许的总尝试次数
     * @param minimumCoveredRequestId 本次必须覆盖的模型请求 ID，通常为主动压缩请求所在的完整 turn；
     *        指定时覆盖端点至少包含该请求且仍须落在完整批次末尾，为空时按保留数选择端点
     * @return 压缩结果及当前可用于重新组装的已提交摘要
     * @throws IllegalArgumentException 允许的尝试次数小于一
     * @throws java.util.NoSuchElementException 最小覆盖端点不属于该历史，或摘要覆盖端点不属于该历史
     * @throws InterruptedException 生成摘要期间执行线程被中断
     */
    Result compact(Execution execution, int maxAttempts, Optional<String> minimumCoveredRequestId)
            throws InterruptedException;

    /**
     * 按保留数选择可压缩的完整历史前缀，不要求覆盖指定请求。
     *
     * @param execution 需要压缩的 Session History 或 Verifier History
     * @param maxAttempts 本轮摘要生成允许的总尝试次数
     * @return 压缩结果及当前可用于重新组装的已提交摘要
     * @throws IllegalArgumentException 允许的尝试次数小于一
     * @throws InterruptedException 生成摘要期间执行线程被中断
     */
    default Result compact(Execution execution, int maxAttempts) throws InterruptedException {
        return compact(execution, maxAttempts, Optional.empty());
    }

    /**
     * 提供新上下文组装所需的压缩结果。
     *
     * @param status 本次是否推进已提交摘要
     * @param summary 当前最新已提交摘要，首次生成前为空
     */
    record Result(Status status, Optional<ContextSummary> summary) {
    }

    /** 表示本次压缩的结果。 */
    enum Status {
        /** 已提交新的摘要和覆盖范围。 */
        COMMITTED,
        /** 本次使用现有摘要，例如当前没有可压缩的完整前缀。 */
        UNCHANGED,
        /** 摘要生成失败，组装回退到上一已提交的摘要与后续 History，首次失败时使用原 History。 */
        FAILED
    }
}
