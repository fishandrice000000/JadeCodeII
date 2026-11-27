package com.jadecode.harness.context;

import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import java.util.Optional;

/** 对当前角色的已提交 History 执行主动或自动上下文压缩。 */
public interface ContextCompactor {

    /**
     * 为当前作用域选择以完整工具批次结尾的历史前缀。首次生成从历史起点取材，增量生成从已提交端点之后取材。
     * 对每个选定前缀固定一份无工具的模型输入，同一轮重试复用此输入。正文涵盖的历史也是 Harness 累计文件清单的范围。
     * 正文、文件清单和覆盖端点在一次发布中提交。发布基线已被其他调用推进时，返回最新已提交的摘要。
     *
     * <p>正文栏目由提示词约定，栏目缺失、改名或换序不影响发布。空白正文和可重试的供应商错误
     * 使用剩余尝试额度。截断、实际工具调用块、不可重试错误和额度耗尽均应保留已提交的摘要。</p>
     *
     * <p>主动压缩请求只决定本次是否调用压缩，覆盖端点仍按完整批次边界、保留数与摘要输入窗口选择，
     * 不会为了覆盖请求所在的 turn 而调整端点规则。</p>
     *
     * @param execution 需要压缩的 Session History 或 Verifier History
     * @param maxAttempts 本轮摘要生成允许的总尝试次数，包含首次请求
     * @return 压缩结果及当前可用于重新组装的已提交摘要
     * @throws IllegalArgumentException 允许的尝试次数小于一
     * @throws InterruptedException 生成摘要期间执行线程被中断
     */
    Result compact(Execution execution, int maxAttempts) throws InterruptedException;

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
