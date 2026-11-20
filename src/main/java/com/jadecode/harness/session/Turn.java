package com.jadecode.harness.session;

import java.util.Objects;
import java.util.Optional;

/**
 * 保存一个会话内大轮次在某个提交位置的状态。
 *
 * @param id 大轮次的持久 ID
 * @param sessionId 所属会话 ID
 * @param number 大轮次在所属会话内的序号
 * @param acceptedOrder 可跨会话比较的受理顺序
 * @param status 运行状态
 * @param phase 当前或结束时所在的阶段，启动前为空
 * @param reason 排队、等待或中止的原因，按状态填写
 */
public record Turn(String id, String sessionId, long number, long acceptedOrder,
        Status status, Optional<Phase> phase, Optional<String> reason) {

    /**
     * 创建一个大轮次状态快照。
     *
     * @param id 大轮次的持久 ID
     * @param sessionId 所属会话 ID
     * @param number 大轮次在所属会话内的序号
     * @param acceptedOrder 可跨会话比较的受理顺序
     * @param status 运行状态
     * @param phase 当前或结束时所在的阶段，启动前为空
     * @param reason 排队、等待或中止的原因，按状态填写
     * @throws IllegalArgumentException 序号小于一，排队时已有阶段，或进行中及完成时缺少阶段
     */
    public Turn {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(reason, "reason");
        if (number < 1 || acceptedOrder < 1) {
            throw new IllegalArgumentException("Turn ordering starts at one");
        }
        if (status == Status.QUEUED && phase.isPresent()) {
            throw new IllegalArgumentException("A queued turn has no phase");
        }
        if ((status == Status.RUNNING || status == Status.COMPLETED) && phase.isEmpty()) {
            throw new IllegalArgumentException("A started turn requires a phase");
        }
    }

    /** 描述大轮次从受理到终结的运行状态。 */
    public enum Status {
        /** 已受理，等待取得所需执行资格。 */
        QUEUED,
        /** 已启动，等待授权和服务重启后的自动恢复也属于此状态。 */
        RUNNING,
        /** 因用户取消或无法继续推进而结束。 */
        ABORTED,
        /** 已满足当前交付或答复的结束条件。 */
        COMPLETED
    }

    /** 描述已启动的大轮次当前推进的工作。 */
    public enum Phase {
        /** Executor 处理用户请求。 */
        WORK,
        /** Verifier 独立检查当前交付。 */
        VERIFICATION,
        /** Executor 根据未通过的报告修复交付。 */
        REPAIR
    }
}
