package com.jadecode.harness.model;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAdapter.TextDelta;
import com.jadecode.harness.model.ModelAdapter.ToolArgumentsDelta;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 按固定脚本交付模型回复或错误的适配器，供 Runtime 验收与故障注入以同一组输入稳定复现案例。
 * 每个逻辑请求按请求 ID 关联一个按尝试序号排列的结果序列，序号超出序列长度或请求未登记时
 * 使用默认结果。交付回复时按内容块顺序发出正文与工具参数片段，交付错误时不发出片段。
 */
public final class ScriptedModelAdapter implements ModelAdapter {

    /** 每个请求 ID 按尝试序号排列的结果序列。 */
    private final Map<String, List<AttemptResult>> resultsByRequest;

    /** 请求未登记或序号超出序列时使用的结果。 */
    private final AttemptResult fallbackResult;

    /**
     * 创建固定脚本适配器。
     *
     * @param resultsByRequest 每个逻辑请求按尝试序号排列的结果序列
     * @param fallbackResult 请求未登记或序号超出序列时使用的结果
     * @throws IllegalArgumentException 任何请求的序列含有空项
     */
    public ScriptedModelAdapter(Map<String, List<AttemptResult>> resultsByRequest, AttemptResult fallbackResult) {
        Objects.requireNonNull(resultsByRequest, "resultsByRequest");
        Objects.requireNonNull(fallbackResult, "fallbackResult");
        Map<String, List<AttemptResult>> copied = new LinkedHashMap<>();
        for (Map.Entry<String, List<AttemptResult>> entry : resultsByRequest.entrySet()) {
            for (AttemptResult result : entry.getValue()) {
                if (result == null) {
                    throw new IllegalArgumentException("脚本结果不能为空: " + entry.getKey());
                }
            }
            copied.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        this.resultsByRequest = copied;
        this.fallbackResult = fallbackResult;
    }

    /**
     * 按请求 ID 与尝试序号选择配置的结果。回复按内容块顺序发出展示片段后整体交付。
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @param attemptNumber Runtime 本次发起前已提交的尝试序号，从一开始
     * @param onUpdate 接收本次尝试的展示片段，回调发生在本次调用返回之前
     * @return 配置的完整回复或错误
     * @throws IllegalArgumentException 尝试序号小于一
     */
    @Override
    public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(onUpdate, "onUpdate");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("Attempt numbering starts at one");
        }
        List<AttemptResult> results = resultsByRequest.get(request.id());
        AttemptResult result = results != null && attemptNumber <= results.size() ? results.get(attemptNumber - 1)
                : fallbackResult;
        if (result instanceof Success success) {
            for (ContentBlock block : success.reply().content()) {
                if (block instanceof TextBlock text) {
                    onUpdate.accept(new TextDelta(text.text()));
                } else if (block instanceof ToolCallBlock call) {
                    onUpdate.accept(new ToolArgumentsDelta(call.providerCallId(), call.name(),
                            call.arguments().toString()));
                }
            }
        }
        return result;
    }
}
