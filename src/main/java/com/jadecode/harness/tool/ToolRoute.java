package com.jadecode.harness.tool;

/** 标识工具目录项对应的现有执行入口。 */
public enum ToolRoute {
    /** 通过 Sandbox 执行，沿用授权、限时、启动记录和恢复流程。 */
    SANDBOX,
    /** 由 Harness 直接执行的上下文工具。 */
    CONTEXT,
    /** 由 Harness 直接执行的 Task 读写工具。 */
    TASK,
    /** Executor 提交交付验收。 */
    SUBMIT_VERIFICATION,
    /** Verifier 提交结构化验收报告。 */
    SUBMIT_VERIFICATION_REPORT
}
