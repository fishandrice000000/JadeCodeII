package com.jadecode.harness.tool;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 记录 Harness 准备发起一次工具执行的事实。
 * 已保存的记录用于识别中断时可能已经执行过的调用。
 *
 * @param toolCallId 原 Tool Call 的持久 ID
 * @param sandboxId 本次尝试使用的 Sandbox 登记 ID，进程内尝试为空
 * @param number 同一个 Tool Call 内的尝试序号
 * @param startedAt Harness 登记此次尝试的时间
 */
public record ToolAttempt(String toolCallId, Optional<String> sandboxId, int number, Instant startedAt) {

    /**
     * 构造一次工具调用的启动记录。
     *
     * @param toolCallId 原 Tool Call 的持久 ID
     * @param sandboxId 本次尝试使用的 Sandbox 登记 ID，进程内尝试为空
     * @param number 同一个 Tool Call 内的尝试序号
     * @param startedAt Harness 登记此次尝试的时间
     * @throws IllegalArgumentException 尝试序号小于一
     */
    public ToolAttempt {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(sandboxId, "sandboxId");
        Objects.requireNonNull(startedAt, "startedAt");
        if (number < 1) {
            throw new IllegalArgumentException("Attempt numbering starts at one");
        }
    }
}
