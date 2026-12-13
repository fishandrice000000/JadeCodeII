package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.LinearContextAssembler;
import com.jadecode.harness.fixture.LoopProgressStore;
import com.jadecode.harness.fixture.RecordingSandbox;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.StorageException;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 用固定回复、可控 Sandbox 替身与真实 SQLite 验证执行循环的工具批次推进：
 * 串行执行与结果保存、逐次审批、预授权与 YOLO、联网临时环境、回执丢失的核对与未知结果、
 * 超时重放、重启续接和停止确认退避。
 */
class StandardAgentLoopBatchTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /**
     * 从最新断点取得已提交的回复，按顺序执行整批调用并保存结果。
     * 默认环境只创建一次，结果进入下一轮输入。
     *
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @Test
    void batchExecutesCallsInOrderAndSavesResults() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(writeCall("provider-write"), readCall("provider-read"))))))) {
            StartedRun started = fixture.startRun("workspace", "创建并读取 notes.txt。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            List<ToolProgress> progress = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(2, progress.size());
            for (ToolProgress call : progress) {
                assertEquals(ToolResult.Status.SUCCESS, call.result().orElseThrow().status());
                assertEquals(1, call.attempts().size());
            }
            assertEquals(progress.get(0).attempts().getFirst().sandboxId(),
                    progress.get(1).attempts().getFirst().sandboxId());
            // 默认环境只创建一次，批次推进期间没有停止与清理，完成前才确认停止
            List<String> events = fixture.sandbox().events();
            assertEquals(1, events.stream().filter(event -> event.startsWith("create:")).count());
            assertEquals(List.of("call-run-1-t1-b0", "call-run-1-t1-b1"),
                    events.stream().filter(event -> event.startsWith("execute:"))
                            .map(event -> event.split(":")[1]).toList());
            assertEquals(1, events.stream().filter(event -> event.startsWith("stop:")).count());
            assertEquals(1, events.stream().filter(event -> event.startsWith("remove:")).count());
            // 停止与清理发生在两条调用都结束之后
            int stopIndex = indexOfPrefix(events, "stop:");
            assertTrue(stopIndex > indexOfExecute(events, "call-run-1-t1-b0"));
            assertTrue(stopIndex > indexOfExecute(events, "call-run-1-t1-b1"));
            // 工具结果按供应商调用 ID 配对进入第二个请求
            List<ToolResultContent> results = fixture.store().readLatestExecutorTurn(started.runId())
                    .orElseThrow().request().input().messages().stream()
                    .flatMap(message -> message.content().stream()).filter(ToolResultContent.class::isInstance)
                    .map(ToolResultContent.class::cast).toList();
            assertEquals(2, results.size());
        }
    }

    /**
     * 模型提交最后一条允许的完整回复后，先执行该回复的两条调用，随后在下一次请求边界中止。
     *
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @Test
    void lastAllowedReplyFinishesToolsBeforeQuotaAbort() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(writeCall("provider-write"), readCall("provider-read"))))))) {
            StartedRun started = fixture.startRun("workspace", "创建并读取 notes.txt。", 1);
            assertEquals(StopReason.ABORTED, fixture.loop().run(started.execution(), update -> {
            }));
            List<ToolProgress> calls = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(2, calls.size());
            for (ToolProgress call : calls) {
                assertEquals(ToolResult.Status.SUCCESS, call.result().orElseThrow().status());
                assertEquals(1, call.attempts().size());
            }
            assertEquals(List.of("mr-run-1-t1"), fixture.adapter().attempted());
            assertEquals(Optional.of("回复额度已用尽"),
                    fixture.store().findRun(started.runId()).orElseThrow().run().reason());
        }
    }

    /**
     * 最新断点读不到刚提交的回复时，直接暴露存储异常，期间不得再发模型请求或启动工具。
     *
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @Test
    void missingCommittedCheckpointFailsBeforeNewRequestOrToolExecution() throws Exception {
        String requestId = "mr-run-1-t1";
        try (BatchFixture fixture = new BatchFixture(script(Map.of(requestId,
                List.of(replyWithCalls(writeCall("provider-write"), readCall("provider-read"))))),
                folder.resolve("store.db"), Map.of(), progress -> progress.filter(turn -> turn.reply().isEmpty()),
                reason -> {
                })) {
            StartedRun started = fixture.startRun("workspace", "创建并读取 notes.txt。");
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> fixture.loop().run(started.execution(), update -> {
                    }));
            assertTrue(failure.getMessage().contains(requestId));
            assertEquals(List.of(requestId), fixture.adapter().attempted());
            assertTrue(fixture.sandbox().events().isEmpty());
            assertTrue(fixture.store().readTurnProgress(requestId).orElseThrow().reply().isPresent());
        }
    }

    /**
     * 联网工具在回执已提交或 Worker 超时后的停机未确认时，若保存等待原因失败，
     * 再次确认临时环境停止并传出原存储异常。同批尾项保持未启动。
     *
     * @param workerTimedOut 是否让 Worker 等待超时
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void stopWaitingWriteFailureStillCleansUpNetworkEnvironment(boolean workerTimedOut) throws Exception {
        String networkCall = "call-run-1-t1-b0";
        ToolCallBlock networked = shellCall("provider-shell", "curl https://repo.example/v1",
                List.of("repo.example:443"));
        IllegalStateException writeFailure = new IllegalStateException("测试等待原因保存失败");
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(networked, readCall("provider-read"))))), folder.resolve("store.db"), Map.of(),
                UnaryOperator.identity(), reason -> {
                    assertTrue(reason.startsWith("等待 Sandbox 停止确认"));
                    throw writeFailure;
                })) {
            StartedRun started = fixture.startRun("workspace", "下载依赖并读取文件。");
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.loop().run(started.execution(), update -> {
            }));
            fixture.authorizations().saveDecision(networkCall, Decision.APPROVED, Choice.DIRECTORY_ONCE);
            if (workerTimedOut) {
                fixture.sandbox().plan(networkCall, RecordingSandbox.ExecutionPlan.timeout());
            }
            // 停止确认器的首次尝试和一次退避重试均失败，等待原因写入失败后第三次停止成功。
            fixture.sandbox().failStops(2);
            assertSame(writeFailure, assertThrows(IllegalStateException.class,
                    () -> fixture.loop().run(started.execution(), update -> {
                    })));
            String containerName = fixture.sandbox().environmentOf(networkCall).registration().containerName();
            assertEquals(3, fixture.sandbox().stopCount(containerName));
            assertTrue(fixture.sandbox().events().contains("remove:" + containerName));
            List<ToolProgress> positions = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(!workerTimedOut, positions.getFirst().result().isPresent());
            assertTrue(positions.get(1).attempts().isEmpty());
            assertEquals(List.of("mr-run-1-t1"), fixture.adapter().attempted());
        }
    }

    /**
     * 为目录缺项补写失败回执时，存储故障与其他非法状态原样退出 Loop，期间不启动同批尾项。
     *
     * @param storageFailure 是否注入存储写入故障，另一次测试注入普通非法状态
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failureReceiptWritePropagatesNonConflict(boolean storageFailure) throws Exception {
        ToolCallBlock missing = new ToolCallBlock("provider-missing", "missing_tool",
                JsonNodeFactory.instance.objectNode());
        IllegalStateException failure = storageFailure
                ? new StorageException("注入工具回执写入故障", new SQLException("写入失败"))
                : new IllegalStateException("注入无法开启写入事务");
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(missing, readCall("provider-read"))))))) {
            StartedRun started = fixture.startRun("workspace", "完成工具批次。");
            AtomicInteger writes = new AtomicInteger();
            fixture.beforeToolResult = result -> {
                if (writes.getAndIncrement() == 0) {
                    assertEquals("call-run-1-t1-b0", result.toolCallId());
                    assertEquals(ToolResult.Status.FAILURE, result.status());
                    throw failure;
                }
            };
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> fixture.loop().run(started.execution(), update -> {
                    })));
            assertEquals(1, writes.get());
            List<ToolProgress> calls = fixture.store().readToolProgress("reply-run-1-t1");
            assertTrue(calls.stream().allMatch(call -> call.result().isEmpty()));
            assertTrue(calls.getLast().attempts().isEmpty());
            assertEquals(List.of("mr-run-1-t1"), fixture.adapter().attempted());
        }
    }

    /**
     * 回读批次之后，若另一条路径已提交当前调用的最终结果，补写失败回执遇到冲突并保留原回执。
     *
     * @throws Exception 执行循环或关闭测试资源时失败
     */
    @Test
    void failureReceiptConflictKeepsCommittedResult() throws Exception {
        ToolCallBlock missing = new ToolCallBlock("provider-missing", "missing_tool",
                JsonNodeFactory.instance.objectNode());
        String callId = "call-run-1-t1-b0";
        ToolResult committed = new ToolResult(callId, ToolResult.Status.FAILURE, "已保存的失败原因。",
                ToolResult.Source.HARNESS, Optional.empty());
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(missing)))))) {
            StartedRun started = fixture.startRun("workspace", "处理当前调用。");
            fixture.beforeToolResult = pending -> {
                assertEquals(callId, pending.toolCallId());
                assertTrue(pending.output().contains("当前工具目录没有"));
                // 在 Loop 读过未完成断点与原调用尝试补写之间提交首条回执。
                fixture.store().saveToolResult(committed);
            };
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            assertEquals(Optional.of(committed),
                    fixture.store().readToolProgress("reply-run-1-t1").getFirst().result());
            assertEquals(List.of("mr-run-1-t1", "mr-run-1-t2"), fixture.adapter().attempted());
        }
    }

    /**
     * 未预授权的离线 Shell 停在授权请求上；拒绝保存失败结果并继续，批准后执行原调用。
     */
    @Test
    void offlineShellApprovalWaitsForDecisionThenExecutesOrDenies() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm -rf /tmp/x", null))),
                "mr-run-2-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm -rf /tmp/x", null))))))) {
            StartedRun denied = fixture.startRun("workspace", "清理临时目录。");
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.loop().run(denied.execution(), update -> {
            }));
            ToolAuthorizationStore.Approval waiting = fixture.authorizations().findApproval("call-run-1-t1-b0")
                    .orElseThrow();
            assertEquals(List.of(), waiting.networkTargets());
            assertEquals(Optional.of("等待授权决定"),
                    fixture.store().findRun(denied.runId()).orElseThrow().run().reason());
            fixture.authorizations().saveDecision("call-run-1-t1-b0", Decision.DENIED, Choice.DIRECTORY_ONCE);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(denied.execution(), update -> {
            }));
            ToolResult deniedResult = fixture.store().readToolProgress("reply-run-1-t1").getFirst().result()
                    .orElseThrow();
            assertEquals(ToolResult.Status.FAILURE, deniedResult.status());
            assertEquals(ToolResult.Source.HARNESS, deniedResult.source());
            assertTrue(deniedResult.output().contains("拒绝"));
            assertTrue(fixture.sandbox().events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
            // 批准路径：同一条调用按原 ID 执行
            StartedRun approved = fixture.startRun("workspace-2", "再次清理。");
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.loop().run(approved.execution(), update -> {
            }));
            fixture.authorizations().saveDecision("call-run-2-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(approved.execution(), update -> {
            }));
            assertEquals(1, fixture.store().readToolProgress("reply-run-2-t1").getFirst().attempts().size());
            assertTrue(fixture.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-2-t1-b0")));
        }
    }

    /**
     * 预授权清单命中的离线 Shell 与 YOLO 模式下的离线 Shell 都直接执行，不产生授权记录。
     */
    @Test
    void preapprovedAndYoloShellExecuteWithoutApproval() throws Exception {
        Path workspace = folder.resolve("workspace");
        try (BatchFixture fixture = new BatchFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell", "mvn test", null))),
                "mr-run-2-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm x", null))))),
                Map.of(workspace, List.of("mvn test")))) {
            StartedRun normal = fixture.startRun("workspace", "运行构建。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(normal.execution(), update -> {
            }));
            assertTrue(fixture.authorizations().findApproval("call-run-1-t1-b0").isEmpty());
            assertTrue(fixture.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
            // YOLO 模式下未预授权的离线 Shell 也自动放行，run 沿用受理时的模式
            StartedRun yolo = fixture.startYoloRun("workspace-2", "删除文件。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(yolo.execution(), update -> {
            }));
            assertEquals(Optional.of(Mode.YOLO), fixture.authorizations().readRunMode(yolo.runId()));
            assertTrue(fixture.authorizations().findApproval("call-run-2-t1-b0").isEmpty());
            assertTrue(fixture.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-2-t1-b0")));
        }
    }

    /**
     * 声明联网目标的 Shell 即使在 YOLO 下也逐次审批，批准后在绑定该调用的临时环境中执行并清理。
     */
    @Test
    void networkedShellAlwaysRequiresApprovalAndUsesTemporarySandbox() throws Exception {
        ToolCallBlock networked = shellCall("provider-shell", "curl https://repo.example/v1",
                List.of("repo.example:443"));
        try (BatchFixture fixture = new BatchFixture(
                script(Map.of("mr-run-1-t1", List.of(replyWithCalls(networked)))))) {
            StartedRun started = fixture.startYoloRun("workspace", "下载依赖。");
            assertEquals(Optional.of(Mode.YOLO), fixture.authorizations().readRunMode(started.runId()));
            assertEquals(StopReason.WAITING_FOR_APPROVAL, fixture.loop().run(started.execution(), update -> {
            }));
            ToolAuthorizationStore.Approval waiting = fixture.authorizations().findApproval("call-run-1-t1-b0")
                    .orElseThrow();
            assertEquals(List.of("repo.example:443"), waiting.networkTargets());
            fixture.authorizations().saveDecision("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            // 临时联网环境绑定该调用，只创建临时环境，调用后停止并清理
            List<String> events = fixture.sandbox().events();
            assertEquals(1, events.stream().filter(event -> event.startsWith("create:")).count());
            assertTrue(events.getFirst().contains("-net-call-run-1-t1-b0"));
            assertTrue(events.stream().anyMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
            assertEquals(1, events.stream().filter(event -> event.startsWith("stop:")).count());
            assertEquals(1, events.stream().filter(event -> event.startsWith("remove:")).count());
            assertEquals(Optional.of("call-run-1-t1-b0"), fixture.store().listSandboxEnvironments(started.runId())
                    .getFirst().registration().networkToolCallId());
            assertEquals(List.of("repo.example:443"),
                    fixture.store().listSandboxEnvironments(started.runId()).getFirst().networkTargets());
        }
    }

    /**
     * 文件已写入但回执丢失时，停止环境后按声明内容核对，保存带证据的成功结果且启动次数为一次。
     */
    @Test
    void writeReceiptLossReconcilesFromWorkspace() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(writeCall("provider-write"), readCall("provider-read"))))))) {
            fixture.sandbox().plan("call-run-1-t1-b0", RecordingSandbox.ExecutionPlan.lostReceipt(
                    () -> writeWorkspaceFile(fixture, "notes.txt", "hello\n")));
            StartedRun started = fixture.startRun("workspace", "创建并读取 notes.txt。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            ToolProgress write = fixture.store().readToolProgress("reply-run-1-t1").getFirst();
            assertEquals(ToolResult.Status.SUCCESS, write.result().orElseThrow().status());
            assertEquals(ToolResult.Source.RECONCILIATION, write.result().orElseThrow().source());
            assertTrue(write.result().orElseThrow().evidence().orElseThrow().contains("摘要"));
            assertEquals(1, write.attempts().size());
            // 环境停止后按新登记重建，尾部调用继续执行
            List<String> events = fixture.sandbox().events();
            assertTrue(events.stream().anyMatch(event -> event.startsWith("stop:")));
            assertEquals(2, events.stream().filter(event -> event.startsWith("create:")).count());
            assertTrue(events.stream().anyMatch(event -> event.startsWith("execute:call-run-1-t1-b1")));
            assertEquals(ToolResult.Status.SUCCESS,
                    fixture.store().readToolProgress("reply-run-1-t1").get(1).result().orElseThrow().status());
        }
    }

    /**
     * 无法核对写入时提交结果未知与同批尾部未执行项，尾部调用没有启动记录，批次交回模型重规划。
     */
    @Test
    void unconfirmableWriteYieldsUnknownBatchWithUnstartedTail() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(writeCall("provider-write"), readCall("provider-read"))))))) {
            fixture.sandbox().plan("call-run-1-t1-b0",
                    RecordingSandbox.ExecutionPlan.lostReceipt(() -> {
                    }));
            StartedRun started = fixture.startRun("workspace", "创建并读取 notes.txt。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            List<ToolProgress> progress = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(ToolResult.Status.OUTCOME_UNKNOWN, progress.getFirst().result().orElseThrow().status());
            assertEquals(ToolResult.Status.NOT_EXECUTED, progress.get(1).result().orElseThrow().status());
            assertEquals(1, progress.getFirst().attempts().size());
            assertTrue(progress.get(1).attempts().isEmpty());
            // 未知结果进入第二轮输入，模型按重规划继续
            assertTrue(fixture.sandbox().events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b1")));
            assertTrue(fixture.adapter().attempted().contains("mr-run-1-t2"));
        }
    }

    /**
     * 执行超时先停止整个环境，安全调用按新环境自动重放一次；不可自动重试的调用提交未知结果。
     */
    @Test
    void timeoutStopsEnvironmentAndSafeToolReplaysOnce() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read"))),
                "mr-run-2-t1", List.of(replyWithCalls(shellCall("provider-shell", "rm x", null))))))) {
            StartedRun safe = fixture.startRun("workspace", "读取文件。");
            fixture.sandbox().plan("call-run-1-t1-b0", RecordingSandbox.ExecutionPlan.timeout());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(safe.execution(), update -> {
            }));
            ToolProgress call = fixture.store().readToolProgress("reply-run-1-t1").getFirst();
            assertEquals(2, call.attempts().size());
            assertEquals(ToolResult.Status.SUCCESS, call.result().orElseThrow().status());
            // 停止与重建后第二次尝试使用新的 Sandbox 登记
            assertNotEquals(call.attempts().get(0).sandboxId(), call.attempts().get(1).sandboxId());
            assertTrue(fixture.sandbox().events().stream().anyMatch(event -> event.startsWith("stop:")));
            // 不可自动重试的 Shell 超时后提交未知结果并结束批次
            StartedRun unsafe = fixture.startYoloRun("workspace-2", "删除文件。");
            fixture.sandbox().plan("call-run-2-t1-b0", RecordingSandbox.ExecutionPlan.timeout());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(unsafe.execution(), update -> {
            }));
            ToolProgress shellCall = fixture.store().readToolProgress("reply-run-2-t1").getFirst();
            assertEquals(1, shellCall.attempts().size());
            assertEquals(ToolResult.Status.OUTCOME_UNKNOWN, shellCall.result().orElseThrow().status());
            assertTrue(fixture.adapter().attempted().contains("mr-run-2-t2"));
        }
    }

    /**
     * 重启后续接批次：旧实例环境确认停止，核对已产生的写入并复用，尾部调用在新环境执行。
     */
    @Test
    void restartResumesBatchReusingSavedResultsAndReconciles() throws Exception {
        Path file = folder.resolve("store.db");
        String runId;
        String sessionId;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), "request-1",
                    "创建并读取 notes.txt。", 8));
            runId = receipt.runId();
            sessionId = session.id();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            store.saveExecutorTurn(new ModelRequest("mr-run-1-t1", runId, Optional.empty(), 1,
                    fixtureInput()), List.of(receipt.messageId()), Optional.empty(), Optional.empty());
            String replyId = "reply-run-1-t1";
            ToolCall write = new ToolCall("call-run-1-t1-b0", replyId, 0);
            ToolCall read = new ToolCall("call-run-1-t1-b1", replyId, 2);
            ModelAttemptFixture.saveReply(database, new StoredModelReply(replyId, "mr-run-1-t1", new Message(
                    Message.Role.ASSISTANT,
                    List.of(writeCall("provider-write"), new com.jadecode.harness.model.ContentBlock.TextBlock(
                            "写入后读取。"), readCall("provider-read")),
                    Optional.empty()),
                    List.of(write, read)), Optional.empty());
            com.jadecode.harness.tool.Sandbox.Registration oldRegistration = new com.jadecode.harness.tool.Sandbox.Registration(
                    "sb-old", runId, "execution-old", "jadecodeii-sb-old", "test-image", Optional.empty());
            store.saveSandboxRegistration(new com.jadecode.harness.tool.Sandbox.Environment(oldRegistration,
                    folder.resolve("workspace"), List.of(), List.of(), Optional.empty()));
            store.recordToolAttempt(new ToolAttempt(write.id(), Optional.of("sb-old"), 1,
                    Instant.parse("2026-01-01T00:00:00Z")));
            // 旧执行已经写入目标文件，回执缺失
            Files.createDirectories(folder.resolve("workspace"));
            writeWorkspaceFile(folder.resolve("workspace"), "notes.txt", "hello\n");
        }
        try (BatchFixture fixture = new BatchFixture(script(Map.of()), file)) {
            Execution execution = new Execution(sessionId, runId, Optional.empty(),
                    folder.resolve("workspace"), 8, folder.resolve("workspace"),
                    fixture.settings().executor());
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(execution, update -> {
            }));
            // 旧环境确认停止并清理，写入按声明内容核对成功且不重复执行
            assertTrue(fixture.sandbox().events().stream()
                    .anyMatch(event -> event.equals("stop:jadecodeii-sb-old")));
            assertTrue(fixture.sandbox().events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
            ToolProgress write = fixture.store().readToolProgress("reply-run-1-t1").getFirst();
            assertEquals(1, write.attempts().size());
            assertEquals(ToolResult.Source.RECONCILIATION, write.result().orElseThrow().source());
            // 尾部调用在新默认环境中执行
            assertTrue(fixture.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-1-t1-b1")));
            assertEquals(1, fixture.store().readToolProgress("reply-run-1-t1").get(1).attempts().size());
            assertTrue(fixture.adapter().attempted().contains("mr-run-1-t2"));
        }
    }

    /**
     * 停止确认失败时按退避重试；Docker 恢复后无需用户操作即可续接，耗尽则保留状态等待重启。
     */
    @Test
    void stopConfirmationBackoffRetriesThenResumesOnRecovery() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read"))),
                "mr-run-2-t1", List.of(replyWithCalls(readCall("provider-read-2"))))))) {
            StartedRun started = fixture.startRun("workspace", "读取文件。");
            // Docker 在重试期间恢复：第一次停止失败，重试成功后重放并完成
            fixture.sandbox().plan("call-run-1-t1-b0", RecordingSandbox.ExecutionPlan.timeout());
            fixture.sandbox().failStops(1);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            // 第一次尝试失败后立即重试成功；计数只针对该环境，完成前的收尾不计入
            String firstContainer = fixture.store().readToolProgress("reply-run-1-t1").getFirst()
                    .attempts().getFirst().sandboxId().orElseThrow();
            assertEquals(2, fixture.sandbox().events().stream()
                    .filter(event -> event.equals("stop:" + containerNameOf(fixture, firstContainer))).count());
            assertEquals(2, fixture.store().readToolProgress("reply-run-1-t1").getFirst().attempts().size());
            // 重试耗尽：保留进行中状态与执行资格，等待原因持久化
            StartedRun stuck = fixture.startRun("workspace-2", "读取另一份文件。");
            fixture.sandbox().plan("call-run-2-t1-b0", RecordingSandbox.ExecutionPlan.timeout());
            fixture.sandbox().failStops(20);
            assertEquals(StopReason.WAITING_FOR_SANDBOX_STOP,
                    fixture.loop().run(stuck.execution(), update -> {
                    }));
            assertEquals(Run.Status.RUNNING, fixture.store().findRun(stuck.runId()).orElseThrow().run().status());
            assertTrue(fixture.store().findRun(stuck.runId()).orElseThrow().run().reason().orElseThrow()
                    .contains("等待 Sandbox 停止确认"));
            // Docker 恢复后同一进程内再次推进即可续接
            fixture.sandbox().failStops(0);
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(stuck.execution(), update -> {
            }));
            assertEquals(ToolResult.Status.SUCCESS,
                    fixture.store().readToolProgress("reply-run-2-t1").getFirst().result().orElseThrow().status());
            assertTrue(fixture.adapter().attempted().contains("mr-run-2-t2"));
        }
    }

    /**
     * 本地缺少登记镜像时记录镜像版本并中止 run。
     */
    @Test
    void imageMissingAbortsRunWithImageIdentity() throws Exception {
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(writeCall("provider-write"))))))) {
            fixture.sandbox().reportImageMissing();
            StartedRun started = fixture.startRun("workspace", "创建 notes.txt。");
            assertEquals(StopReason.ABORTED, fixture.loop().run(started.execution(), update -> {
            }));
            Run aborted = fixture.store().findRun(started.runId()).orElseThrow().run();
            assertEquals(Run.Status.ABORTED, aborted.status());
            assertTrue(aborted.reason().orElseThrow().contains("缺少 Sandbox 镜像: test-image"));
            assertTrue(fixture.store().readToolProgress("reply-run-1-t1").getFirst().attempts().isEmpty());
        }
    }

    /**
     * 参数不符合工具契约时保存结构化失败结果并继续批次。
     */
    @Test
    void argumentErrorsSaveStructuredFailureAndContinueBatch() throws Exception {
        ObjectNode unknownTool = JsonNodeFactory.instance.objectNode().put("target", "prod");
        try (BatchFixture fixture = new BatchFixture(script(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(new ToolCallBlock("provider-deploy", "deploy", unknownTool),
                        readCall("provider-read"))))))) {
            StartedRun started = fixture.startRun("workspace", "部署并读取。");
            assertEquals(StopReason.FINAL_REPLY, fixture.loop().run(started.execution(), update -> {
            }));
            List<ToolProgress> progress = fixture.store().readToolProgress("reply-run-1-t1");
            assertEquals(ToolResult.Status.FAILURE, progress.getFirst().result().orElseThrow().status());
            assertEquals(ToolResult.Source.HARNESS, progress.getFirst().result().orElseThrow().source());
            assertTrue(progress.getFirst().result().orElseThrow().output().contains("当前工具目录没有"));
            assertEquals(ToolResult.Status.SUCCESS, progress.get(1).result().orElseThrow().status());
            assertTrue(fixture.sandbox().events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
        }
    }

    /**
     * 读取指定 Sandbox 登记对应的容器名。
     *
     * @param fixture 测试设施
     * @param sandboxId Sandbox 登记 ID
     * @return 该登记的容器名
     */
    private static String containerNameOf(BatchFixture fixture, String sandboxId) {
        return fixture.store().listSandboxEnvironments("run-1").stream()
                .filter(environment -> environment.registration().id().equals(sandboxId))
                .map(environment -> environment.registration().containerName())
                .findFirst().orElseThrow();
    }

    /**
     * 查找第一项带指定前缀的事件下标。
     *
     * @param events 事件列表
     * @param prefix 事件前缀
     * @return 匹配事件的下标，没有匹配时为一
     */
    private static int indexOfPrefix(List<String> events, String prefix) {
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).startsWith(prefix)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 查找指定调用执行事件在事件列表中的下标。
     *
     * @param events 事件列表
     * @param toolCallId 调用的持久 ID
     * @return 执行事件的下标
     */
    private static int indexOfExecute(List<String> events, String toolCallId) {
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).startsWith("execute:" + toolCallId + ":")) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 构造一个按请求位置交付固定回复的适配器，并记录实际发起的请求。
     *
     * @param results 每个请求按尝试序号排列的结果
     * @return 记录请求位置的适配器
     */
    private static RecordingScriptedAdapter script(Map<String, List<AttemptResult>> results) {
        return new RecordingScriptedAdapter(results, textReply("已完成。"));
    }

    /**
     * 构造一条带两个调用块的完整回复。
     *
     * @param blocks 按内容块顺序排列的调用块
     * @return 助手角色的完整回复
     */
    private static Success replyWithCalls(ToolCallBlock... blocks) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造一条纯文本完整回复。
     *
     * @param text 回复正文
     * @return 助手角色的文本回复
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT,
                List.of(new com.jadecode.harness.model.ContentBlock.TextBlock(text)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造 write_file 调用块。
     *
     * @param providerId 供应商调用 ID
     * @return 声明创建 notes.txt 的调用块
     */
    private static ToolCallBlock writeCall(String providerId) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("path", "notes.txt")
                .put("content", "hello\n");
        return new ToolCallBlock(providerId, "write_file", arguments);
    }

    /**
     * 构造 read_file 调用块。
     *
     * @param providerId 供应商调用 ID
     * @return 读取 notes.txt 的调用块
     */
    private static ToolCallBlock readCall(String providerId) {
        return new ToolCallBlock(providerId, "read_file",
                JsonNodeFactory.instance.objectNode().put("path", "notes.txt"));
    }

    /**
     * 构造 shell 调用块，可选携带联网目标。
     *
     * @param providerId 供应商调用 ID
     * @param command 命令正文
     * @param networkTargets 申请的联网目标，离线调用为空
     * @return Shell 调用块
     */
    private static ToolCallBlock shellCall(String providerId, String command, List<String> networkTargets) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("command", command);
        if (networkTargets != null) {
            ArrayNode targets = JsonNodeFactory.instance.arrayNode();
            networkTargets.forEach(targets::add);
            arguments.set("networkTargets", targets);
        }
        return new ToolCallBlock(providerId, "shell", arguments);
    }

    /**
     * 读取受理回执中的稳定回执部分。
     *
     * @param acceptance 受理结果
     * @return 首次受理的稳定回执
     */
    private static MessageReceipt receipt(ExecutionStore.MessageAcceptance acceptance) {
        return assertInstanceOf(MessageReceipt.class, acceptance);
    }

    /**
     * 在指定工作目录写入一个文件。
     *
     * @param fixture 提供工作目录的测试设施
     * @param name 文件名
     * @param content 文件内容
     */
    private static void writeWorkspaceFile(BatchFixture fixture, String name, String content) {
        writeWorkspaceFile(fixture.workspace(), name, content);
    }

    /**
     * 在指定工作目录写入一个文件。
     *
     * @param workspace 工作目录
     * @param name 文件名
     * @param content 文件内容
     */
    private static void writeWorkspaceFile(Path workspace, String name, String content) {
        try {
            Files.writeString(workspace.resolve(name), content);
        } catch (IOException failure) {
            throw new IllegalStateException("测试无法写入工作目录文件", failure);
        }
    }

    /**
     * 构造保存输入快照所需的最小模型输入。
     *
     * @return 含供应商路由与系统指令的输入
     */
    private static ModelInput fixtureInput() {
        return new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "在当前 Workspace 内处理用户请求。", List.of(), List.of());
    }

    /**
     * 保存一次测试启动的 run 身份。
     *
     * @param sessionId 会话 ID
     * @param runId run ID
     * @param execution 本次推进使用的执行描述
     */
    private record StartedRun(String sessionId, String runId, Execution execution) {
    }

    /**
     * 记录实际发起的请求并按脚本交付结果的适配器。
     */
    private static final class RecordingScriptedAdapter implements ModelAdapter {

        /** 按请求位置交付结果的脚本适配器。 */
        private final ScriptedModelAdapter delegate;

        /** 实际发起过的请求 ID，按发起顺序记录。 */
        private final List<String> attempted = new CopyOnWriteArrayList<>();

        private RecordingScriptedAdapter(Map<String, List<AttemptResult>> results, AttemptResult fallback) {
            delegate = new ScriptedModelAdapter(results, fallback);
        }

        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber,
                Consumer<com.jadecode.harness.model.ModelAdapter.StreamUpdate> onUpdate) {
            attempted.add(request.id());
            return delegate.complete(request, attemptNumber, onUpdate);
        }

        private List<String> attempted() {
            return attempted;
        }
    }

    /**
     * 建立批次推进验收所需的存储、替身与循环。关闭时释放资源。
     */
    private final class BatchFixture implements AutoCloseable {

        /** 测试使用的数据库文件。 */
        private final Path file;

        /** 测试使用的真实 SQLite 数据库。 */
        private final SqliteDatabase database;

        /** 执行存储。 */
        private final SqliteExecutionStore store;

        /** 记录请求的脚本适配器。 */
        private final RecordingScriptedAdapter adapter;

        /** 可控 Sandbox 替身。 */
        private final RecordingSandbox sandbox;

        /** 立即重试的停止确认器。 */
        private final EnvironmentStopper stopper;

        /** 待验证的执行循环。 */
        private final StandardAgentLoop loop;

        /** 本轮生效的预授权 Shell 命令，构造时固定。 */
        private final Map<Path, List<String>> preapproved;

        /** 当前夹具使用的运行设置。 */
        private final AgentRuntimeSettings settings;

        /** 提交工具回执前调用的测试动作，缺省不干预写入。 */
        private Consumer<ToolResult> beforeToolResult = result -> {
        };

        private BatchFixture(RecordingScriptedAdapter adapter) {
            this(adapter, folder.resolve("store.db"), Map.of());
        }

        private BatchFixture(RecordingScriptedAdapter adapter, Path file) {
            this(adapter, file, Map.of());
        }

        private BatchFixture(RecordingScriptedAdapter adapter, Map<Path, List<String>> preapprovedCommands) {
            this(adapter, folder.resolve("store.db"), preapprovedCommands);
        }

        /**
         * 使用默认断点读取规则装配工具批次测试。
         *
         * @param adapter 固定模型回复及请求记录
         * @param file SQLite 数据库文件
         * @param preapprovedCommands 各 Workspace 的预授权 Shell 命令
         */
        private BatchFixture(RecordingScriptedAdapter adapter, Path file, Map<Path, List<String>> preapprovedCommands) {
            this(adapter, file, preapprovedCommands, UnaryOperator.identity(), reason -> {
            });
        }

        /**
         * 装配工具批次测试，可改变 Loop 读取的最新 Executor 断点以及等待原因、工具回执的写入。
         *
         * @param adapter 固定模型回复及请求记录
         * @param file SQLite 数据库文件
         * @param preapprovedCommands 各 Workspace 的预授权 Shell 命令
         * @param executorCheckpoint 返回给 Loop 的最新 Executor 断点
         * @param beforeWaitingReason 保存非空等待原因前接收原因的测试回调
         */
        private BatchFixture(RecordingScriptedAdapter adapter, Path file, Map<Path, List<String>> preapprovedCommands,
                UnaryOperator<Optional<ModelProgress>> executorCheckpoint, Consumer<String> beforeWaitingReason) {
            this.file = file;
            this.adapter = adapter;
            database = SqliteDatabase.open(file);
            store = database.executionStore();
            sandbox = new RecordingSandbox();
            stopper = new EnvironmentStopper(sandbox, Duration.ofSeconds(5), List.of(Duration.ofMillis(1)),
                    wait -> {
                    });
            preapproved = preapprovedCommands;
            StandardCodingTools tools = new StandardCodingTools(3600);
            ExecutionModelOptions modelOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "test-database");
            var limits = new com.jadecode.harness.context.ContextAssembler.Limits(100000, 80000, 4000);
            settings = new AgentRuntimeSettings(8, 2,
                    new RoleSettings("在当前 Workspace 内处理用户请求。", limits, modelOptions,
                            TestCatalogs.executor(tools.definitions())),
                    new RoleSettings("独立 Verifier。", limits, modelOptions,
                            TestCatalogs.verifier(tools.definitions())),
                    "test-image", Map.of(), Duration.ofSeconds(30));
            ExecutionStore loopStore = LoopProgressStore.guard(store, executorCheckpoint, beforeWaitingReason,
                    result -> beforeToolResult.accept(result));
            SandboxToolExecutor sandboxTools = new SandboxToolExecutor(loopStore, database.toolAuthorizationStore(),
                    sandbox, new CodingToolAuthorizationPolicy(tools, preapproved), tools, tools, stopper,
                    settings::workspaceExecution, settings.toolTimeout(), FaultHook.NONE);
            loop = new StandardAgentLoop(loopStore,
                    new ModelCalls(adapter, database.modelAttemptStore()),
                    new LinearContextAssembler(database.historyReader()), unusedCompactor(),
                    new HarnessContextTools(database.historyReader()), sandboxTools, stopper,
                    settings.modelRetryLimit(),
                    database.verificationStore(), TaskTestSupport.maintainer(), TaskTestSupport.tools(database),
                    Duration.ZERO);
        }

        /**
         * 创建会话、受理首条消息并启动 run。
         *
         * @param workspaceName 工作目录名
         * @param body 用户消息正文
         * @return 已启动的 run 及其身份
         */
        private StartedRun startRun(String workspaceName, String body) {
            return startRun(workspaceName, body, 8);
        }

        /**
         * 创建会话并以指定额度启动 Run，循环沿用受理时保存的回复额度。
         *
         * @param workspaceName 工作目录名
         * @param body 用户消息正文
         * @param replyLimit 完整回复条数上限
         * @return 已启动的 Run 及其身份
         */
        private StartedRun startRun(String workspaceName, String body, int replyLimit) {
            Path workspace = folder.resolve(workspaceName);
            try {
                Files.createDirectories(workspace);
            } catch (IOException failure) {
                throw new IllegalStateException("测试无法创建工作目录", failure);
            }
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), "request-" + workspaceName,
                    body, replyLimit));
            String runId = receipt.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            Execution execution = new Execution(session.id(), runId, Optional.empty(), workspace, replyLimit, workspace,
                    settings.executor());
            return new StartedRun(session.id(), runId, execution);
        }

        /**
         * 以 YOLO 模式创建会话、受理首条消息并启动 run，模式随受理持久化。
         *
         * @param workspaceName 工作目录名
         * @param body 用户消息正文
         * @return 已启动的 run 及其身份
         */
        private StartedRun startYoloRun(String workspaceName, String body) {
            Path workspace = folder.resolve(workspaceName);
            try {
                Files.createDirectories(workspace);
            } catch (IOException failure) {
                throw new IllegalStateException("测试无法创建工作目录", failure);
            }
            Session session = TaskSessions.create(database, workspace);
            assertTrue(authorizations().setSessionMode(session.id(), Mode.YOLO));
            MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), "request-" + workspaceName,
                    body, 8));
            String runId = receipt.runId();
            assertEquals(StartResult.STARTED, store.tryStartRun(runId));
            Execution execution = new Execution(session.id(), runId, Optional.empty(), workspace, 8, workspace,
                    settings.executor());
            return new StartedRun(session.id(), runId, execution);
        }

        private Path workspace() {
            return folder.resolve("workspace");
        }

        private SqliteExecutionStore store() {
            return store;
        }

        private RecordingSandbox sandbox() {
            return sandbox;
        }

        private StandardAgentLoop loop() {
            return loop;
        }

        private AgentRuntimeSettings settings() {
            return settings;
        }

        private com.jadecode.harness.storage.SqliteToolAuthorizationStore authorizations() {
            return database.toolAuthorizationStore();
        }

        private RecordingScriptedAdapter adapter() {
            return adapter;
        }

        @Override
        public void close() {
            stopper.close();
            database.close();
        }
    }

    /**
     * 提供不应被触发的压缩器，模型请求推进的既有验收不涉及压缩。
     *
     * @return 被调用时直接失败的压缩器
     */
    private static ContextCompactor unusedCompactor() {
        return (execution, maxAttempts) -> {
            throw new AssertionError("模型请求推进不应触发上下文压缩");
        };
    }
}
