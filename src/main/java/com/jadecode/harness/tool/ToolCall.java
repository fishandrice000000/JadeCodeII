package com.jadecode.harness.tool;

import java.util.Objects;

/**
 * 记录工具调用的持久身份和它在完整模型回复中的位置。
 * 工具名、参数和供应商调用 ID 取自该位置的内容块。
 *
 * @param id Harness 分配的 Tool Call ID，同一调用的重试沿用此值
 * @param modelResponseId 包含调用块的完整模型回复 ID
 * @param blockIndex 从零开始的内容块下标，计入正文和思考块
 */
public record ToolCall(String id, String modelResponseId, int blockIndex) {

    /**
     * 保存工具调用的持久身份和回复块位置。
     *
     * @param id Harness 分配的 Tool Call ID
     * @param modelResponseId 包含调用块的完整模型回复 ID
     * @param blockIndex 从零开始的内容块下标
     * @throws IllegalArgumentException 内容块下标小于零
     */
    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(modelResponseId, "modelResponseId");
        if (blockIndex < 0) {
            throw new IllegalArgumentException("Content block index must be nonnegative");
        }
    }
}
