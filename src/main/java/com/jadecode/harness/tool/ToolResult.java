package com.jadecode.harness.tool;

import java.util.Objects;
import java.util.Optional;

/**
 * 表示一条 Tool Call 的最终结果。结果持久化后，该调用在恢复时已结束。
 *
 * @param toolCallId 对应的 Tool Call ID
 * @param status 调用结束状态
 * @param output 保存的完整输出或说明
 * @param source 结果的产生方式
 * @param evidence 供恢复或验收使用的核对依据
 */
public record ToolResult(String toolCallId, Status status, String output, Source source, Optional<String> evidence) {

    /**
     * 创建带有状态、输出和来源的工具结果。
     *
     * @param toolCallId 对应的 Tool Call ID
     * @param status 调用结束状态
     * @param output 保存的完整输出或说明
     * @param source 结果的产生方式
     * @param evidence 供恢复或验收使用的核对依据
     * @throws IllegalArgumentException 结果未知或未执行的结论来自 Harness 之外，或核对结果缺少依据
     */
    public ToolResult {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(evidence, "evidence");
        if ((status == Status.OUTCOME_UNKNOWN || status == Status.NOT_EXECUTED) && source != Source.HARNESS) {
            throw new IllegalArgumentException("Only the Harness marks a call as unknown or not executed");
        }
        if (source == Source.RECONCILIATION && evidence.isEmpty()) {
            throw new IllegalArgumentException("A reconciled result requires evidence");
        }
    }

    /** 表示持久化 Tool Result 的结束状态。 */
    public enum Status {
        /** 已执行成功，或恢复时核对出预期结果。 */
        SUCCESS,
        /** 执行失败或 Harness 已确定调用不能成功。 */
        FAILURE,
        /** 旧执行已停止，原调用仍可能已经产生副作用。 */
        OUTCOME_UNKNOWN,
        /** 批次结束时尚未启动的调用。 */
        NOT_EXECUTED
    }

    /** 记录最终结果来自实际执行、恢复核对或 Harness 判断。 */
    public enum Source {
        /** Worker 返回的实际执行结果。 */
        WORKER,
        /** Harness 恢复时通过核对证据得到的结果。 */
        RECONCILIATION,
        /** Harness 根据执行流程生成的结果。 */
        HARNESS
    }
}
