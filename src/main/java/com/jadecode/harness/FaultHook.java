package com.jadecode.harness;

/** 在执行线程上同步通知首版验收所需的故障边界。 */
@FunctionalInterface
public interface FaultHook {

    /** 正式装配和普通测试使用的空处理器。 */
    FaultHook NONE = (point, subjectId) -> {
    };

    /**
     * 在调用线程越过执行或提交边界之前接收通知。
     *
     * @param point 实际到达的边界
     * @param subjectId 该边界对应的持久请求、工具调用、run 或 Task 的 ID
     */
    void reached(CrashPoint point, String subjectId);

    /** 标明故障注入需要准确命中的执行和提交边界。 */
    enum CrashPoint {
        /** 模型回复和全部工具引用已写入事务，即将提交，主体为模型请求 ID。 */
        BEFORE_MODEL_REPLY_COMMIT,
        /** 联网环境意图已提交，尚未创建调用专属网络。 */
        BEFORE_EXECUTOR_NETWORK_OPEN,
        /** 联网 Worker 已返回，结果尚未提交。 */
        BEFORE_EXECUTOR_NETWORK_RESULT,
        /** 联网结果已提交，待关闭代理及工作容器。 */
        AFTER_EXECUTOR_NETWORK_RESULT,
        /** Docker 撤权清理完成，停放状态尚未提交。 */
        BEFORE_EXECUTOR_NETWORK_PARK_COMMIT,
        /** Executor 完工回复已提交且执行环境已停止，即将检查该 Run 的验收条件。主体为 Run ID。 */
        AFTER_EXECUTOR_FINAL_REPLY,
        /** 编辑前后摘要已提交，Worker 尚未写盘，主体为 Tool Call ID。 */
        AFTER_FILE_EDIT_INTENT_BEFORE_WRITE,
        /** Executor 的文件写入已经成功，结果尚未提交，主体为 Tool Call ID。 */
        AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT,
        /** 恢复核对或结果未知的记录已写入事务，尚未提交，主体为原 Tool Call ID。 */
        BEFORE_RECOVERED_TOOL_RESULT_COMMIT,
        /** 中止意图已提交，Runtime 尚未请求停止工具，主体为 run ID。 */
        AFTER_ABORT_INTENT_COMMIT_BEFORE_TOOL_STOP,
        /** 草稿和编辑回执已写入事务，尚未提交，主体为原工具调用 ID。 */
        BEFORE_CURATOR_DRAFT_COMMIT,
        /** 草稿和编辑回执已一起提交，尚未执行同批下一条调用，主体为原工具调用 ID。 */
        AFTER_CURATOR_DRAFT_COMMIT,
        /** Task 新版本及材料状态已写入事务，即将提交，主体为 Task ID。 */
        BEFORE_TASK_PUBLICATION_COMMIT,
        /** Verifier 工具启动已登记，最终结果尚待提交，主体为 Tool Call ID。 */
        AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT,
        /** 摘要正文、清单和覆盖端点已写入事务，尚未提交，主体为覆盖端点的请求 ID。 */
        BEFORE_CONTEXT_SUMMARY_COMMIT
    }
}
