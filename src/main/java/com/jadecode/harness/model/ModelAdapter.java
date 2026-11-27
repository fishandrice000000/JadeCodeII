package com.jadecode.harness.model;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 将固定输入转换成一次模型请求，并交付本次尝试的结果。
 * 真实模型和固定脚本使用同一契约。Runtime 负责固定输入、登记尝试、提交完整回复、计额和重试。
 */
public interface ModelAdapter {

    /**
     * 按固定快照中的供应商、模型和设置发送请求。按协议合并相邻用户角色消息时，
     * 保持块顺序，把同批工具结果放在追加的文本之前，并用原供应商调用 ID 配对。
     * 固定脚本按逻辑请求位置和持久尝试序号选择配置的回复或错误。
     *
     * <p>回调按收到的顺序交付展示片段。适配器确认响应结束后，交付含有原顺序正文、思考和工具调用块的完整回复。
     * 参数分片在完整工具块结束后组装为单个 JSON 对象。断流、缺少结束标记或参数组装失败时，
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

    /**
     * 校验并准备发送固定请求。协议适配器在这里检查端点和请求参数，Harness 随后登记发送尝试。
     * 本地脚本直接在调用时选择与尝试序号对应的响应。
     *
     * @param request 固定的请求位置和输入
     * @return 登记序号后可发送的一次调用
     */
    default PreparedCall prepare(ModelRequest request) {
        return (attempt, onUpdate) -> complete(request, attempt, onUpdate);
    }

    /** 已完成本地请求准备、等待 Harness 登记后发送的调用。 */
    @FunctionalInterface
    interface PreparedCall {

        /**
         * 发起一次模型调用并组装完整响应。
         *
         * @param attemptNumber 已登记的尝试序号
         * @param onUpdate 按顺序接收展示片段的回调
         * @return 完整回复或模型调用错误
         * @throws InterruptedException 调用被中断
         */
        AttemptResult send(int attemptNumber, Consumer<StreamUpdate> onUpdate) throws InterruptedException;
    }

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
     * @param reply 包含原始有序内容块的助手回复
     * @param usage 供应商报告的完整响应用量，各字段独立保留缺失值
     * @param stopReason 供应商声明的结束原因，缺省或未提供时为空；截断输出为 {@code max_tokens}
     */
    record Success(Message reply, TokenUsage usage, Optional<String> stopReason)
            implements AttemptResult {

        /**
         * 保存可以整体提交的完整回复、供应商实测输入量与结束原因。
         *
         * @param reply 包含原始有序内容块的助手回复
         * @param usage 供应商报告的用量
         * @param stopReason 供应商声明的结束原因，未提供时为空
         * @throws IllegalArgumentException 消息角色不是助手，或结束原因为空白
         */
        public Success {
            Objects.requireNonNull(reply, "reply");
            Objects.requireNonNull(usage, "usage");
            Objects.requireNonNull(stopReason, "stopReason");
            if (reply.role() != Message.Role.ASSISTANT) {
                throw new IllegalArgumentException("Model replies require the assistant role");
            }
            if (stopReason.isPresent() && stopReason.orElseThrow().isBlank()) {
                throw new IllegalArgumentException("Stop reason cannot be blank");
            }
        }

        /**
         * 汇总完整回复用于上下文窗口估算的实测输入量。
         *
         * @return 普通输入与已报告缓存输入的合计，普通输入缺失时为空
         */
        public Optional<Integer> inputTokens() {
            return usage.totalInputTokens();
        }

        /**
         * 判断供应商是否因为输出额度或模型上下文窗口提前结束生成。
         *
         * @return 供应商已声明这两种结束原因之一时为真
         */
        public boolean truncated() {
            return stopReason.filter(reason -> reason.equals("max_tokens")
                    || reason.equals("model_context_window_exceeded")).isPresent();
        }
    }

    /**
     * 表示此次尝试未取得可提交的完整回复。
     *
     * @param kind 适配器识别的失败类别
     * @param retryable 根据适配器所识别的错误性质是否允许再次请求
     * @param message 供 Harness 记录和展示的错误信息
     * @param httpStatus 供应商拒绝请求时的 HTTP 状态码
     */
    record Failure(FailureKind kind, boolean retryable, String message, Optional<Integer> httpStatus)
            implements AttemptResult {

        /**
         * 保存重试分类及错误信息。
         *
         * @param kind 适配器识别的失败类别
         * @param retryable 根据适配器所识别的错误性质是否允许再次请求
         * @param message 供 Harness 记录和展示的错误信息
         * @param httpStatus 供应商拒绝请求时的 HTTP 状态码
         */
        public Failure {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(message, "message");
            Objects.requireNonNull(httpStatus, "httpStatus");
        }

        /**
         * 取得本次失败在审计中的状态。HTTP 拒绝保留具体状态码。
         *
         * @return 具体 HTTP 状态或适配器识别的错误类别
         */
        public String auditStatus() {
            return httpStatus.map(status -> "HTTP_" + status).orElseGet(kind::name);
        }
    }

    /** 将供应商和流读取错误映射为 Runtime 可识别的失败类别。 */
    enum FailureKind {
        /** 请求发送失败，或服务端拒绝请求。 */
        REQUEST_FAILED,
        /** 等待服务端或接收流时连接超时。 */
        TIMEOUT,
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
