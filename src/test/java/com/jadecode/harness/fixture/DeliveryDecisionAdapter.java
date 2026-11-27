package com.jadecode.harness.fixture;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.verifier.StandardDeliveryRequirementJudge;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 为交付判定请求固定返回“无需交付”，其余请求交给原适配器。
 * 判定请求不写入存储，也不占用执行额度；包装层让不关注交付门槛的测试保持原有脚本和请求记录。
 */
public final class DeliveryDecisionAdapter implements ModelAdapter {

    /** 真正交付脚本回复的适配器。 */
    private final ModelAdapter delegate;

    /**
     * 包装指定适配器。
     *
     * @param delegate 处理非交付判定请求的适配器
     */
    public DeliveryDecisionAdapter(ModelAdapter delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /**
     * 判定请求返回结构化的“无需交付”，其他请求原样委托。
     *
     * @param request 当前逻辑请求
     * @param attemptNumber 本次尝试序号
     * @param onUpdate 接收展示片段的回调
     * @return 判定结论或委托适配器的结果
     * @throws InterruptedException 委托适配器等待时线程被中断
     */
    @Override
    public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate)
            throws InterruptedException {
        if (!request.id().startsWith("delivery-")) {
            return delegate.complete(request, attemptNumber, onUpdate);
        }
        ToolCallBlock decision = new ToolCallBlock("provider-delivery",
                StandardDeliveryRequirementJudge.DECISION_TOOL, JsonNodeFactory.instance.objectNode()
                        .put("requiresDelivery", false)
                        .put("reason", "测试固定为无需交付"));
        Message reply = new Message(Message.Role.ASSISTANT, List.of(decision), Optional.empty());
        return new Success(reply, TokenUsage.UNKNOWN, Optional.empty());
    }
}
