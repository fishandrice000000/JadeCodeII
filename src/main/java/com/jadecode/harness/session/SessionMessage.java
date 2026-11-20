package com.jadecode.harness.session;

import java.util.Objects;
import java.util.Optional;

/**
 * 保存一条已受理的会话输入及其进入模型请求的位置。
 * 用户消息的幂等键由会话 ID 与客户端请求 ID 组成。
 *
 * @param id 消息的持久 ID
 * @param sessionId 消息所属会话
 * @param originalTurnId 受理消息时关联的大轮次 ID
 * @param number 消息在会话内的受理序号
 * @param source 消息来自用户或 Harness
 * @param body 受理的正文
 * @param clientRequestId 用户提交时携带的请求 ID，Harness 消息使用空值
 * @param includedModelRequestId 实际纳入的模型请求 ID，等待纳入时为空
 */
public record SessionMessage(String id, String sessionId, String originalTurnId, long number,
        Source source, String body, Optional<String> clientRequestId, Optional<String> includedModelRequestId) {

    /**
     * 创建保留原始归属及当前纳入位置的消息记录。
     *
     * @param id 消息的持久 ID
     * @param sessionId 消息所属会话
     * @param originalTurnId 受理消息时关联的大轮次 ID
     * @param number 消息在会话内的受理序号
     * @param source 消息来自用户或 Harness
     * @param body 受理的正文
     * @param clientRequestId 用户提交时携带的请求 ID，Harness 消息使用空值
     * @param includedModelRequestId 实际纳入的模型请求 ID，等待纳入时为空
     * @throws IllegalArgumentException 消息序号小于一，或客户端请求 ID 与消息来源不匹配
     */
    public SessionMessage {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(originalTurnId, "originalTurnId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(clientRequestId, "clientRequestId");
        Objects.requireNonNull(includedModelRequestId, "includedModelRequestId");
        if (number < 1) {
            throw new IllegalArgumentException("Message ordering starts at one");
        }
        if ((source == Source.USER) != clientRequestId.isPresent()) {
            throw new IllegalArgumentException("Only user messages carry a client request ID");
        }
    }

    /** 标识会话输入的来源，供上下文组装保留来源语义。 */
    public enum Source {
        /** 客户端提交的用户输入。 */
        USER,
        /** Harness 生成的提醒或提示。 */
        HARNESS
    }
}
