package com.jadecode.harness.model;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** 保存模型调用的开始记录与一次性结束快照。 */
public interface ModelAttemptStore {

    /**
     * 在发送前登记尝试。对正式 Turn 同时递增持久尝试序号。
     *
     * @param start 本次待发送调用的固定身份和业务归属
     * @return 已登记的尝试序号
     */
    int start(Start start);

    /**
     * 写入本次调用的不可变结束快照。重复提交同一快照时复用原记录。
     *
     * @param attemptId 已登记的尝试 ID
     * @param finishedAt 调用结束时间
     * @param status 完整响应使用 OK，其他状态描述本次失败原因
     * @param usage 完整响应报告的用量，失败时四项均未知
     */
    void finish(String attemptId, Instant finishedAt, String status, TokenUsage usage);

    /** 标识一次模型调用服务的 Harness 流程。 */
    enum Purpose {
        /** Executor 的模型 Turn。 */
        EXECUTOR,
        /** Verifier 的模型 Turn。 */
        VERIFIER,
        /** Curator 的模型 Turn。 */
        CURATOR,
        /** SQLite v11 审计结构保留的旧交付判定用途，正式服务已停止发起此类请求。 */
        DELIVERY,
        /** 从指定历史区间提炼 Task 记忆。 */
        ROLLOUT,
        /** 生成覆盖到指定 Turn 的摘要。 */
        COMPACTION;

        /**
         * 判断用途是否对应已提交的正式 Turn。
         *
         * @return Executor、Verifier 或 Curator 用途时为真
         */
        public boolean usesTurn() {
            return this == EXECUTOR || this == VERIFIER || this == CURATOR;
        }
    }

    /**
     * 一次尝试在登记前已固定的信息。执行身份和模型配置来自本次发送的请求。
     *
     * @param attemptId 本次调用独立的持久 ID
     * @param requestId 同一份固定输入的逻辑 ID，正式调用使用 Turn ID
     * @param purpose 本次调用的用途
     * @param request 提供发送配置和执行归属的固定请求
     * @param attemptNumber 辅助请求的尝试序号，正式 Turn 使用零并由存储分配序号
     * @param relatedId rollout 请求 ID 或压缩覆盖末尾的 Turn ID，其余用途为空
     * @param startedAt 准备登记并发送的时间
     */
    record Start(String attemptId, String requestId, Purpose purpose, ModelRequest request,
            int attemptNumber, Optional<String> relatedId, Instant startedAt) {

        /**
         * 校验正式与辅助调用所需的身份和定位字段。
         *
         * @param attemptId 本次调用独立的持久 ID
         * @param requestId 逻辑请求 ID
         * @param purpose 本次调用用途
         * @param request 已固定的模型请求
         * @param attemptNumber 辅助请求的尝试序号，正式 Turn 使用零
         * @param relatedId 适用时提供 rollout 请求或压缩端点
         * @param startedAt 准备发送的时间
         * @throws IllegalArgumentException 用途与尝试序号、逻辑 ID 或业务关联不一致
         */
        public Start {
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(relatedId, "relatedId");
            Objects.requireNonNull(startedAt, "startedAt");
            if (purpose.usesTurn() ? attemptNumber != 0 || !requestId.equals(request.id()) : attemptNumber < 1) {
                throw new IllegalArgumentException("模型尝试的逻辑请求或序号与用途不一致");
            }
            if ((purpose == Purpose.ROLLOUT || purpose == Purpose.COMPACTION) != relatedId.isPresent()) {
                throw new IllegalArgumentException("模型尝试的业务关联与用途不一致");
            }
        }
    }
}
