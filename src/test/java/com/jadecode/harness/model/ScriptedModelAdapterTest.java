package com.jadecode.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAdapter.TextDelta;
import com.jadecode.harness.model.ModelAdapter.ToolArgumentsDelta;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 固定脚本适配器的验收：按请求位置与尝试序号稳定重现配置的回复与错误。 */
class ScriptedModelAdapterTest {

    /** 供脚本验收使用的固定执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /**
     * 按配置的回复重复交付同一结果，片段与完整回复稳定一致。
     */
    @Test
    void replaysTheConfiguredReplyWithStableDeltas() {
        Message reply = scenario.modelProgress().reply().orElseThrow().message();
        ScriptedModelAdapter adapter = new ScriptedModelAdapter(
                Map.of("model-request-a1", List.of(new Success(reply, TokenUsage.UNKNOWN, Optional.empty()))),
                defaultReply());
        ModelRequest request = new ModelRequest("model-request-a1", "run-a", Optional.empty(), 1, minimalInput());
        List<StreamUpdate> updates = new ArrayList<>();
        Success first = assertInstanceOf(Success.class, adapter.complete(request, 1, updates::add));
        Success second = assertInstanceOf(Success.class, adapter.complete(request, 1, updates::add));
        assertEquals(reply, first.reply());
        assertEquals(first, second);
        // 两次调用共发出六段片段，按内容块顺序：写调用、正文、读调用
        assertEquals(6, updates.size());
        ToolArgumentsDelta write = assertInstanceOf(ToolArgumentsDelta.class, updates.get(0));
        assertEquals("provider-write", write.providerCallId());
        assertEquals("write_file", write.toolName());
        assertEquals(new TextDelta("写入后读取确认。"), updates.get(1));
        ToolArgumentsDelta read = assertInstanceOf(ToolArgumentsDelta.class, updates.get(2));
        assertEquals("provider-read", read.providerCallId());
        assertEquals("read_file", read.toolName());
        assertEquals(updates.get(0), updates.get(3));
        assertEquals(updates.get(1), updates.get(4));
        assertEquals(updates.get(2), updates.get(5));
    }

    /**
     * 按尝试序号消费失败序列，超出序列或未登记的请求使用默认结果。
     */
    @Test
    void selectsFailuresAndReplyByAttemptNumber() {
        Failure overload = new Failure(FailureKind.REQUEST_FAILED, true, "服务暂时不可用", Optional.empty());
        Failure interrupted = new Failure(FailureKind.STREAM_INTERRUPTED, true, "连接中断", Optional.empty());
        Failure fallback = new Failure(FailureKind.INVALID_RESPONSE, true, "默认错误", Optional.empty());
        Success recovered = new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("已恢复。")),
                Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
        ScriptedModelAdapter adapter = new ScriptedModelAdapter(
                Map.of("model-request-a1", List.of(overload, interrupted, recovered)), fallback);
        ModelRequest request = new ModelRequest("model-request-a1", "run-a", Optional.empty(), 1, minimalInput());
        // 错误结果不发出展示片段
        List<StreamUpdate> failures = new ArrayList<>();
        assertEquals(overload, adapter.complete(request, 1, failures::add));
        assertEquals(interrupted, adapter.complete(request, 2, failures::add));
        assertTrue(failures.isEmpty());
        // 序列中的恢复回复按内容块发出片段
        List<StreamUpdate> recovery = new ArrayList<>();
        assertEquals(recovered, adapter.complete(request, 3, recovery::add));
        assertEquals(List.of(new TextDelta("已恢复。")), recovery);
        // 超出序列与未登记的请求使用默认错误，同样不发出片段
        List<StreamUpdate> fallbacks = new ArrayList<>();
        assertEquals(fallback, adapter.complete(request, 4, fallbacks::add));
        ModelRequest unknown = new ModelRequest("model-request-b1", "run-b", Optional.empty(), 1, minimalInput());
        assertEquals(fallback, adapter.complete(unknown, 1, fallbacks::add));
        assertTrue(fallbacks.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> adapter.complete(request, 0, fallbacks::add));
    }

    /**
     * 拒绝含有空项的脚本序列。
     */
    @Test
    void rejectsScriptsContainingNullResults() {
        assertThrows(IllegalArgumentException.class, () -> new ScriptedModelAdapter(
                Map.of("model-request-a1", java.util.Arrays.asList((AttemptResult) null)), defaultReply()));
    }

    /**
     * 构造最小模型输入。
     *
     * @return 不含消息与工具的固定输入
     */
    private static ModelInput minimalInput() {
        return new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "处理用户请求。", List.of(), List.of());
    }

    /**
     * 构造默认回复结果。
     *
     * @return 一段固定正文的完整回复
     */
    private static Success defaultReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("默认回复。")), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }
}
