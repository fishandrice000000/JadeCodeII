package com.jadecode.harness.model;

import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelAttemptStore.Start;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 为所有 Harness 模型用途登记尝试，发送一次请求并保存调用结论。 */
public final class ModelCalls {

    /** 审计结束记录无法保存时的日志。 */
    private static final Logger LOGGER = Logger.getLogger(ModelCalls.class.getName());

    /** 负责本地协议准备、发送和完整回复组装的适配器。 */
    private final ModelAdapter adapter;

    /** 将已固定的输入交给供应商适配器准备发送。 */
    private final RequestPreparation preparation;

    /** 保存开始记录与结束快照的存储。 */
    private final ModelAttemptStore attempts;

    /**
     * 创建模型调用入口。
     *
     * @param adapter 使用该次固定输入的适配器
     * @param attempts 模型调用审计存储
     */
    public ModelCalls(ModelAdapter adapter, ModelAttemptStore attempts) {
        this(adapter, attempts, RequestPreparation.DIRECT);
    }

    /**
     * 使用配置的出站准备组件，保持原始 Turn 与尝试的持久关联。
     *
     * @param adapter 实际调用供应商的适配器
     * @param attempts 登记尝试和使用量的存储
     * @param preparation 根据请求用途准备出站调用
     */
    public ModelCalls(ModelAdapter adapter, ModelAttemptStore attempts, RequestPreparation preparation) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.attempts = Objects.requireNonNull(attempts, "attempts");
        this.preparation = Objects.requireNonNull(preparation, "preparation");
    }

    /**
     * 按已保存的 Turn 发起一次模型调用。登记序号用于回调和脚本响应选择。
     *
     * @param request Turn 的固定请求
     * @param purpose 正式 Turn 的所属角色
     * @param onUpdate 接收尝试序号和实时展示片段
     * @return 已登记的尝试身份、序号和调用结论
     * @throws InterruptedException 调用开始前或接收响应时线程被中断
     */
    public Completed completeTurn(ModelRequest request, Purpose purpose, BiConsumer<Integer, StreamUpdate> onUpdate)
            throws InterruptedException {
        return complete(request, purpose, request.id(), Optional.empty(), 0, onUpdate);
    }

    /**
     * 按辅助流程发起一次模型调用。同一份固定输入的重试沿用传入的逻辑 ID。
     *
     * @param request 固定的辅助模型输入及业务位置
     * @param purpose rollout 提炼或上下文压缩
     * @param requestId 此份辅助输入的逻辑 ID
     * @param relatedId 非空白的 rollout 请求 ID 或压缩覆盖的末尾 Turn ID
     * @param attemptNumber 在此份输入内从一开始的尝试序号
     * @return 完整回复或适配器识别的错误
     * @throws InterruptedException 调用开始前或接收响应时线程被中断
     * @throws IllegalArgumentException 用途不是辅助用途、关联标识为空白或尝试序号小于一
     */
    public AttemptResult completeAuxiliary(ModelRequest request, Purpose purpose, String requestId,
            String relatedId, int attemptNumber) throws InterruptedException {
        return complete(request, purpose, requestId, Optional.of(relatedId), attemptNumber, (attempt, update) -> {
        }).result();
    }

    /**
     * 完成本地检查后先提交开始记录，再发送请求。将完整响应的用量或失败原因交给存储。
     *
     * @param request 固定输入及执行身份
     * @param purpose 调用的用途
     * @param requestId 审计使用的逻辑请求 ID
     * @param relatedId 适用时提供辅助调用的业务关联
     * @param attemptNumber 辅助流程提供的序号，正式 Turn 使用零
     * @param onUpdate 接收持久序号和展示片段
     * @return 已登记的尝试和原始调用结论
     * @throws InterruptedException 调用开始前或接收响应时线程被中断
     */
    private Completed complete(ModelRequest request, Purpose purpose, String requestId, Optional<String> relatedId,
            int attemptNumber, BiConsumer<Integer, StreamUpdate> onUpdate) throws InterruptedException {
        var prepared = preparation.prepare(adapter, purpose, requestId, request);
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("准备发送模型请求时被中断");
        }
        String attemptId = UUID.randomUUID().toString();
        int registered = attempts.start(new Start(attemptId, requestId, purpose, request,
                attemptNumber, relatedId, Instant.now()));
        AttemptResult result;
        try {
            result = prepared.send(registered, update -> onUpdate.accept(registered, update));
        } catch (InterruptedException interrupted) {
            finish(attemptId, "INTERRUPTED", TokenUsage.UNKNOWN);
            throw interrupted;
        } catch (RuntimeException failure) {
            finish(attemptId, "LOCAL_ERROR", TokenUsage.UNKNOWN);
            throw failure;
        }
        if (result instanceof Success success) {
            finish(attemptId, "OK", success.usage());
        } else {
            finish(attemptId, ((Failure) result).auditStatus(), TokenUsage.UNKNOWN);
        }
        return new Completed(attemptId, registered, result);
    }

    /** 在尝试登记前完成适配器的本地发送准备。 */
    @FunctionalInterface
    public interface RequestPreparation {

        /** 将持久化输入原样交给供应商适配器。 */
        RequestPreparation DIRECT = (adapter, purpose, requestId, request) -> adapter.prepare(request);

        /**
         * 为一个逻辑请求准备即将发送的适配器调用。
         *
         * @param adapter 目标模型适配器
         * @param purpose 运行、验收、整理、提炼或压缩
         * @param requestId 尝试审计使用的逻辑请求 ID
         * @param request Harness 固定的逻辑请求与输入
         * @return 登记尝试后才会执行的调用
         */
        ModelAdapter.PreparedCall prepare(ModelAdapter adapter, Purpose purpose, String requestId,
                ModelRequest request);
    }

    /**
     * 保存结束快照。存储无法保存时留下带尝试 ID 的错误，调用方仍可处理原模型结果。
     *
     * @param attemptId 已登记的尝试 ID
     * @param status 适配器调用的结论
     * @param usage 完整回复的用量，失败时四项均未知
     */
    private void finish(String attemptId, String status, TokenUsage usage) {
        try {
            attempts.finish(attemptId, Instant.now(), status, usage);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "模型用量快照保存失败，attempt_id=" + attemptId, failure);
        }
    }

    /**
     * 交付调用结论和 Harness 可追溯的持久身份。
     *
     * @param attemptId 开始记录的持久 ID
     * @param attemptNumber 本次调用的已登记序号
     * @param result 适配器返回的结果
     */
    public record Completed(String attemptId, int attemptNumber, AttemptResult result) {
    }
}
