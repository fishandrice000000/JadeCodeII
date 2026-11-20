package com.jadecode.harness.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 标识执行历史中等待完整模型回复的一个位置。
 * 各次尝试共用该位置和首次发送前持久化的输入。
 *
 * @param id 逻辑模型请求的持久 ID
 * @param runId 请求归属的 run ID
 * @param verificationId Verifier 请求所属的正式验收 ID，Executor 请求使用空值
 * @param turnNumber 在 Executor run 或单次 Verifier 验收内的请求序号
 * @param input 此位置固定使用的模型输入
 */
public record ModelRequest(String id, String runId, Optional<String> verificationId, long turnNumber,
        ModelInput input) {

    /**
     * 为固定输入指定持久身份和历史位置。
     *
     * @param id 逻辑模型请求的持久 ID
     * @param runId 请求归属的 run ID
     * @param verificationId Verifier 请求所属的正式验收 ID，Executor 请求使用空值
     * @param turnNumber 在 Executor run 或单次 Verifier 验收内的请求序号
     * @param input 此位置固定使用的模型输入
     * @throws IllegalArgumentException 请求序号小于一
     */
    public ModelRequest {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(verificationId, "verificationId");
        Objects.requireNonNull(input, "input");
        if (turnNumber < 1) {
            throw new IllegalArgumentException("Model request ordering starts at one");
        }
    }
}
