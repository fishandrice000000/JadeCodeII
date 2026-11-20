package com.jadecode.harness.model;

import java.util.Objects;
import java.util.function.Consumer;

/** 将一份固定输入转换成一次模型供应商请求，并交付本次尝试的完整结果。 */
public interface ModelAdapter {

    /**
     * 按请求中的固定输入执行一次模型调用。
     * 正文片段可通过回调实时展示，完整回复和工具批次由返回值交付。
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @param onTextDelta 处理实时正文片段的展示回调
     * @return 完整回复或可识别的模型错误
     * @throws InterruptedException 在等待或接收模型回复时执行线程被中断
     */
    AttemptResult complete(ModelRequest request, Consumer<String> onTextDelta) throws InterruptedException;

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
     * @param retryable 根据适配器所识别的错误性质是否允许再次请求
     * @param message 供 Harness 记录和展示的错误信息
     */
    record Failure(boolean retryable, String message) implements AttemptResult {

        /**
         * 保存重试分类及错误信息。
         *
         * @param retryable 根据适配器所识别的错误性质是否允许再次请求
         * @param message 供 Harness 记录和展示的错误信息
         */
        public Failure {
            Objects.requireNonNull(message, "message");
        }
    }
}
