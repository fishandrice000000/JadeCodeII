package com.jadecode.harness.model;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 将固定输入转换成一次模型请求，并交付本次尝试的结果。
 * 真实模型和固定脚本使用同一契约。Runtime 负责固定输入、登记尝试、提交完整回复、计额和重试。
 */
public interface ModelAdapter {

    /**
     * 按固定快照组装角色、消息、工具定义和工具结果，执行一次模型调用。
     * 组装协议消息时保留输入来源和消息先后，用原供应商调用 ID 将历史工具结果与调用配对。
     * 固定脚本按逻辑请求位置和持久尝试序号选择配置的回复或错误。
     *
     * <p>回调按收到的顺序交付展示片段。适配器确认响应结束后，按原工具顺序交付完整回复，
     * 每条调用携带供应商调用 ID 和已经组装、校验的 JSON 对象参数。断流、缺少结束标记或参数组装失败时，
     * 返回相应的 {@link Failure}。Runtime 在完整回复提交后才推进工具批次。</p>
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @param attemptNumber Runtime 本次发起前已提交的尝试序号，从一开始，重启后继续累计
     * @param onUpdate 接收本次尝试的展示片段，回调发生在本次调用返回之前
     * @return 完整回复或可识别的模型错误
     * @throws IllegalArgumentException 尝试序号小于一
     * @throws InterruptedException 在等待或接收模型回复时执行线程被中断
     */
    AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate)
            throws InterruptedException;

    /** 供界面实时展示一次模型尝试收到的增量片段。 */
    sealed interface StreamUpdate permits TextDelta, ToolArgumentsDelta {
    }

    /**
     * 一段新增的模型回复正文。
     *
     * @param text 本次收到的正文片段
     */
    record TextDelta(String text) implements StreamUpdate {
    }

    /**
     * 一条工具调用的参数预览。界面按供应商调用 ID 累积该调用的片段。
     *
     * @param providerCallId 本次回复内用于配对的供应商调用 ID
     * @param toolName 当前调用引用的工具名
     * @param fragment 新收到的参数 JSON 片段，可以是未闭合的 JSON
     */
    record ToolArgumentsDelta(String providerCallId, String toolName, String fragment) implements StreamUpdate {
    }

    /** 表示供应商一次请求尝试的结束情况，供 Harness 决定后续动作。 */
    sealed interface AttemptResult permits Success, Failure {
    }

    /**
     * 表示适配器已成功组装完整回复。
     *
     * @param reply 完整正文及整批工具请求
     */
    record Success(ModelReply reply) implements AttemptResult {

        /**
         * 保存可以整体提交的完整回复。
         *
         * @param reply 完整正文及整批工具请求
         */
        public Success {
            Objects.requireNonNull(reply, "reply");
        }
    }

    /**
     * 表示此次尝试未取得可提交的完整回复。
     *
     * @param kind 适配器识别的失败类别
     * @param retryable 根据适配器所识别的错误性质是否允许再次请求
     * @param message 供 Harness 记录和展示的错误信息
     */
    record Failure(FailureKind kind, boolean retryable, String message) implements AttemptResult {

        /**
         * 保存重试分类及错误信息。
         *
         * @param kind 适配器识别的失败类别
         * @param retryable 根据适配器所识别的错误性质是否允许再次请求
         * @param message 供 Harness 记录和展示的错误信息
         */
        public Failure {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(message, "message");
        }
    }

    /** 将供应商和流读取错误映射为 Runtime 可识别的失败类别。 */
    enum FailureKind {
        /** 请求发送失败，或服务端拒绝请求。 */
        REQUEST_FAILED,
        /** 接收回复期间发生断连或流读取错误。 */
        STREAM_INTERRUPTED,
        /** 响应结束时仍缺少协议要求的完成标记。 */
        MISSING_COMPLETION,
        /** 工具参数片段未能组装为单个完整的 JSON 对象。 */
        INVALID_TOOL_ARGUMENTS,
        /** 响应结构违反协议，例如同批工具调用缺少唯一的配对标识。 */
        INVALID_RESPONSE
    }
}
