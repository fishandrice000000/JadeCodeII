package com.jadecode.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.session.Turn;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 核对各模块共用的固定输入、恢复断点和 Workspace 争用记录。 */
class SharedExecutionContractTest {

    /** 各测试共享的固定执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /** 核对追加消息到达后，重试沿用原输入，追加消息仍待纳入。 */
    @Test
    void retryKeepsTheOriginalSnapshot() {
        ModelRequest originalRequest = scenario.modelProgress().request();
        ModelInput originalInput = originalRequest.input();
        List<ModelInput.Message> messages = new ArrayList<>(originalInput.messages());
        List<ModelInput.ToolDefinition> tools = new ArrayList<>(originalInput.tools());
        ModelInput snapshot = new ModelInput(originalInput.model(), originalInput.systemInstructions(), messages,
                tools);
        ModelRequest requestBeforeReply = new ModelRequest(originalRequest.id(), originalRequest.turnId(),
                originalRequest.verificationId(), originalRequest.step(), snapshot);

        SessionMessage appended = scenario.appendedMessage();
        messages.add(new ModelInput.InputMessage(appended.source(), appended.body()));
        tools.clear();
        ModelProgress retry = new ModelProgress(requestBeforeReply, 2, Optional.empty());

        assertEquals(originalRequest, retry.request());
        assertEquals(2, retry.attemptCount());
        assertTrue(retry.reply().isEmpty());
        assertTrue(appended.includedModelRequestId().isEmpty());
        assertThrows(UnsupportedOperationException.class, snapshot.messages()::clear);
        assertThrows(UnsupportedOperationException.class, snapshot.tools()::clear);
    }

    /** 核对已提交回复的调用顺序和模型协议标识能够用于后续请求。 */
    @Test
    void preservesToolOrderAndProtocolIdsInHistory() {
        StoredModelReply reply = scenario.modelProgress().reply().orElseThrow();
        List<ToolCall> callBuffer = new ArrayList<>(reply.toolCalls());
        StoredModelReply saved = new StoredModelReply(reply.id(), reply.requestId(), reply.text(), callBuffer);
        callBuffer.clear();

        assertEquals(scenario.modelProgress().request().id(), saved.requestId());
        assertEquals(List.of("tool-call-a1", "tool-call-a2"), saved.toolCalls().stream().map(ToolCall::id).toList());
        assertEquals(List.of("provider-write", "provider-read"),
                saved.toModelReply().toolCalls().stream().map(ToolCall.Invocation::providerCallId).toList());
        assertEquals(List.of("write_file", "read_file"),
                saved.toModelReply().toolCalls().stream().map(ToolCall.Invocation::name).toList());
    }

    /** 核对写入回执缺失时保留原调用、启动记录和 Sandbox 归属。 */
    @Test
    void capturesTheCheckpointBeforeAWriteResultIsSaved() {
        ToolProgress write = scenario.toolProgress().getFirst();
        ToolProgress read = scenario.toolProgress().getLast();

        assertEquals(scenario.modelProgress().reply().orElseThrow().toolCalls(),
                scenario.toolProgress().stream().map(ToolProgress::call).toList());
        assertEquals(1, write.attempts().size());
        assertEquals(write.call().id(), write.attempts().getFirst().toolCallId());
        assertEquals(1, write.attempts().getFirst().number());
        assertEquals(scenario.sandbox().registration().id(), write.attempts().getFirst().sandboxId());
        assertEquals(scenario.active().turn().id(), scenario.sandbox().registration().turnId());
        assertTrue(write.result().isEmpty());
        assertTrue(read.attempts().isEmpty());
        assertTrue(read.result().isEmpty());
    }

    /** 核对恢复核实成功时结果关联原写入调用，并携带核对依据。 */
    @Test
    void attachesReconciliationEvidenceToTheOriginalCall() {
        ToolResult result = scenario.reconciledWrite();

        assertEquals(scenario.toolProgress().getFirst().call().id(), result.toolCallId());
        assertEquals(ToolResult.Status.SUCCESS, result.status());
        assertEquals(ToolResult.Source.RECONCILIATION, result.source());
        assertTrue(result.evidence().isPresent());
        assertThrows(IllegalArgumentException.class, () -> new ToolResult(result.toolCallId(), result.status(),
                result.output(), result.source(), Optional.empty()));
    }

    /** 核对无法核实时，待提交的结果覆盖原写入调用和剩余未启动的读取。 */
    @Test
    void representsTheWholeUnknownOutcomeBatch() {
        List<ToolResult> results = scenario.unknownBatch();

        assertEquals(scenario.toolProgress().stream().map(progress -> progress.call().id()).toList(),
                results.stream().map(ToolResult::toolCallId).toList());
        assertEquals(List.of(ToolResult.Status.OUTCOME_UNKNOWN, ToolResult.Status.NOT_EXECUTED),
                results.stream().map(ToolResult::status).toList());
        assertTrue(results.stream().allMatch(result -> result.source() == ToolResult.Source.HARNESS));
        assertThrows(IllegalArgumentException.class, () -> new ToolResult(results.getFirst().toolCallId(),
                ToolResult.Status.OUTCOME_UNKNOWN, "执行失败", ToolResult.Source.WORKER, Optional.empty()));
    }

    /** 核对补充消息随新的大轮次纳入时仍可查询到原受理归属。 */
    @Test
    void carriesAnAppendWithoutChangingItsOriginalReceipt() {
        SessionMessage appended = scenario.appendedMessage();
        MessageReceipt receipt = new MessageReceipt(appended.id(), appended.originalTurnId());
        ModelInput nextInput = new ModelInput("scripted-model", "处理用户的补充要求。",
                List.of(new ModelInput.InputMessage(appended.source(), appended.body())), List.of());
        ModelRequest next = new ModelRequest("model-request-a-next", "turn-a-next", Optional.empty(), 1, nextInput);
        SessionMessage carried = new SessionMessage(appended.id(), appended.sessionId(), appended.originalTurnId(),
                appended.number(), appended.source(), appended.body(), appended.clientRequestId(),
                Optional.of(next.id()));

        assertEquals(receipt.messageId(), carried.id());
        assertEquals(receipt.turnId(), carried.originalTurnId());
        assertEquals(next.id(), carried.includedModelRequestId().orElseThrow());
        assertNotEquals(next.turnId(), carried.originalTurnId());
    }

    /** 核对两个会话争用同一个 Workspace 时的受理顺序与阶段。 */
    @Test
    void distinguishesQueuedAndRunningTurnsForTheSameWorkspace() {
        Turn running = scenario.active().turn();
        Turn queued = scenario.queued().turn();

        assertEquals(scenario.active().session().workspace(), scenario.queued().session().workspace());
        assertNotEquals(running.sessionId(), queued.sessionId());
        assertEquals(Turn.Status.RUNNING, running.status());
        assertEquals(Turn.Phase.WORK, running.phase().orElseThrow());
        assertEquals(Turn.Status.QUEUED, queued.status());
        assertTrue(queued.phase().isEmpty());
        assertTrue(running.acceptedOrder() < queued.acceptedOrder());
        assertThrows(IllegalArgumentException.class, () -> new Turn(queued.id(), queued.sessionId(), queued.number(),
                queued.acceptedOrder(), queued.status(), running.phase(), queued.reason()));
    }

    /** 核对联网目标与登记中的单次调用绑定，常规 Sandbox 使用空目标。 */
    @Test
    void tiesNetworkingTargetsToAnExplicitToolCall() {
        Sandbox.Environment offline = scenario.sandbox();
        Sandbox.Registration base = offline.registration();
        String callId = scenario.toolProgress().getFirst().call().id();
        Sandbox.Registration linked = new Sandbox.Registration("sandbox-network", base.turnId(), base.executionId(),
                "jadecodeii-sandbox-network", base.imageIdentity(), Optional.of(callId));
        List<String> targets = new ArrayList<>(List.of("repository.example"));
        Sandbox.Environment temporary = new Sandbox.Environment(linked, offline.workingDirectory(), List.of(), targets);
        targets.clear();

        assertTrue(base.networkToolCallId().isEmpty());
        assertTrue(offline.networkTargets().isEmpty());
        assertEquals(callId, temporary.registration().networkToolCallId().orElseThrow());
        assertEquals(List.of("repository.example"), temporary.networkTargets());
        assertThrows(IllegalArgumentException.class, () -> new Sandbox.Environment(base, offline.workingDirectory(),
                List.of(), temporary.networkTargets()));
        assertThrows(IllegalArgumentException.class, () -> new Sandbox.Environment(linked, offline.workingDirectory(),
                List.of(), List.of()));
    }
}
