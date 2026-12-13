package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Approval;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对授权模式切换、逐次授权登记、等待原因和决定提交的事务边界。
 * 场景与断言对应 SPEC 04 授权节和受理排队对模式的依赖。
 */
class SqliteToolAuthorizationStoreTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /** 提供固定模型输入、回复和双调用批次的共享执行案例。 */
    private final SharedExecutionScenario scenario = SharedExecutionScenario
            .create(Path.of("workspace").toAbsolutePath(), "test-image");

    /**
     * 核对新会话默认普通模式，空闲时切换后由后续 run 沿用，被排队或进行中 run 占用时拒绝切换。
     */
    @Test
    void sessionModeDefaultsToNormalAndSwitchesOnlyWhenIdle() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            SqliteToolAuthorizationStore authorizations = database.toolAuthorizationStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            assertEquals(Optional.of(Mode.NORMAL), authorizations.readSessionMode(session.id()));
            assertTrue(authorizations.setSessionMode(session.id(), Mode.YOLO));
            assertEquals(Optional.of(Mode.YOLO), authorizations.readSessionMode(session.id()));
            // 受理后 run 沿用受理时的模式，占用期间不能切换
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "处理文件。", 8));
            assertEquals(Optional.of(Mode.YOLO), authorizations.readRunMode(first.runId()));
            assertFalse(authorizations.setSessionMode(session.id(), Mode.NORMAL));
            assertEquals(StartResult.STARTED, store.tryStartRun(first.runId()));
            assertFalse(authorizations.setSessionMode(session.id(), Mode.NORMAL));
            // run 终结后可以切换，之后的新 run 沿用切换后的值
            assertTrue(store.recordAbortIntent(first.runId(), "取消").isPresent());
            store.commitAbortedRun(first.runId());
            assertTrue(authorizations.setSessionMode(session.id(), Mode.NORMAL));
            MessageReceipt second = receipt(store.acceptUserMessage(session.id(), "request-2", "继续处理。", 8));
            assertEquals(Optional.of(Mode.NORMAL), authorizations.readRunMode(second.runId()));
            assertEquals(Optional.of(Mode.NORMAL), authorizations.readSessionMode(session.id()));
            // 未知身份的读取行为
            assertTrue(authorizations.readSessionMode("session-missing").isEmpty());
            assertTrue(authorizations.readRunMode("run-missing").isEmpty());
            assertThrows(NoSuchElementException.class,
                    () -> authorizations.setSessionMode("session-missing", Mode.YOLO));
        }
    }

    /**
     * 核对授权登记保存目标与等待原因、重复登记幂等、范围冲突拒绝，以及决定提交后清除等待原因。
     */
    @Test
    void approvalLifecyclePersistsTargetsDecisionsAndWaitingReasons() {
        Path file = folder.resolve("store.db");
        String runId;
        String firstCall;
        String secondCall;
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            SqliteToolAuthorizationStore authorizations = database.toolAuthorizationStore();
            RunningBatch batch = runningBatch(database, store);
            runId = batch.runId();
            firstCall = batch.firstCall();
            secondCall = batch.secondCall();
            // 离线调用的授权请求：目标为空，run 进入等待授权
            Approval offline = authorizations.requestApproval(batch.firstCall(), List.of());
            assertEquals(new Approval(batch.firstCall(), runId, List.of(), Optional.empty()), offline);
            assertEquals(Optional.of("等待授权决定"), store.findRun(runId).orElseThrow().run().reason());
            // 重复登记同范围返回原记录，目标变化视为冲突
            assertEquals(offline, authorizations.requestApproval(batch.firstCall(), List.of()));
            assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(batch.firstCall(), List.of("repo.example:443")));
            // 联网调用的授权请求保存申请的目标
            Approval networked = authorizations.requestApproval(secondCall, List.of("repo.example:443"));
            assertEquals(List.of("repo.example:443"), networked.networkTargets());
            assertEquals(runId, networked.runId());
            assertEquals(Optional.of(networked), authorizations.findApproval(secondCall));
            assertEquals(Optional.of(offline), authorizations.findPendingApproval(runId));
            // 批准第一条后清除等待原因，待处理请求轮到下一条
            Approval decided = authorizations.saveDecision(batch.firstCall(), Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(new Approval(batch.firstCall(), runId, List.of(), Optional.of(Decision.APPROVED)),
                    decided);
            assertTrue(store.findRun(runId).orElseThrow().run().reason().isEmpty());
            assertEquals(Optional.of(networked), authorizations.findPendingApproval(runId));
            // 重复提交相同决定返回原记录，不同决定冲突
            assertEquals(decided,
                    authorizations.saveDecision(batch.firstCall(), Decision.APPROVED, Choice.DIRECTORY_ONCE));
            assertThrows(IllegalStateException.class,
                    () -> authorizations.saveDecision(batch.firstCall(), Decision.DENIED, Choice.DIRECTORY_ONCE));
        }
        try (SqliteDatabase reopened = SqliteDatabase.open(file)) {
            SqliteToolAuthorizationStore authorizations = reopened.toolAuthorizationStore();
            // 重新打开数据库后模式、目标与已提交决定保持可用
            Approval offline = authorizations.findApproval(firstCall).orElseThrow();
            assertEquals(Optional.of(Decision.APPROVED), offline.decision());
            assertEquals(List.of("repo.example:443"),
                    authorizations.findApproval(secondCall).orElseThrow().networkTargets());
        }
    }

    /**
     * 核对等待决定的可见条件：run 未进行中、正在中止或调用已启动结束时，授权请求不可登记或不可决定。
     */
    @Test
    void pendingApprovalRequiresRunningRunWithoutAbortIntent() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            SqliteToolAuthorizationStore authorizations = database.toolAuthorizationStore();
            RunningBatch batch = runningBatch(database, store);
            Approval offline = authorizations.requestApproval(batch.firstCall(), List.of());
            // 登记中止意图后不再有可决定的请求，保存决定被拒绝
            assertTrue(store.recordAbortIntent(batch.runId(), "用户取消").isPresent());
            assertTrue(authorizations.findPendingApproval(batch.runId()).isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> authorizations.saveDecision(batch.firstCall(), Decision.APPROVED, Choice.DIRECTORY_ONCE));
            assertEquals(Optional.of(offline), authorizations.findApproval(batch.firstCall()));
            // 提交中止终态后授权流程整体拒绝
            store.commitAbortedRun(batch.runId());
            assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(batch.secondCall(), List.of()));
            assertThrows(IllegalStateException.class,
                    () -> authorizations.saveDecision(batch.firstCall(), Decision.APPROVED, Choice.DIRECTORY_ONCE));
            // 已有启动记录或最终结果的调用不能新登记授权
            RunningBatch fresh = runningBatch(database, store, "fresh");
            store.saveSandboxRegistration(
                    StorageStory.environment("sandbox-fresh", fresh.runId(), folder.resolve("ws")));
            store.recordToolAttempt(new ToolAttempt(fresh.firstCall(), Optional.of("sandbox-fresh"), 1,
                    Instant.parse("2026-01-01T00:00:00Z")));
            assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(fresh.firstCall(), List.of()));
            store.saveToolResult(new ToolResult(fresh.firstCall(), ToolResult.Status.SUCCESS, "已执行。",
                    ToolResult.Source.WORKER, Optional.empty()));
            assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(fresh.firstCall(), List.of()));
            store.saveToolResult(new ToolResult(fresh.secondCall(), ToolResult.Status.NOT_EXECUTED, "未启动。",
                    ToolResult.Source.HARNESS, Optional.empty()));
            IllegalStateException ended = assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(fresh.secondCall(), List.of()));
            assertTrue(ended.getMessage().contains("已有最终结果"));
            assertTrue(authorizations.findPendingApproval(fresh.runId()).isEmpty());
            // 排队中的 run 没有可处理的请求
            Session contender = TaskSessions.create(database, folder.resolve("ws"));
            MessageReceipt queued = receipt(store.acceptUserMessage(contender.id(), "request-q", "稍后处理。", 8));
            assertEquals(Optional.empty(), authorizations.findPendingApproval(queued.runId()));
            // 未知身份的读取与登记行为
            assertThrows(NoSuchElementException.class, () -> authorizations.findPendingApproval("run-missing"));
            assertThrows(NoSuchElementException.class,
                    () -> authorizations.requestApproval("call-missing", List.of()));
            assertThrows(NoSuchElementException.class,
                    () -> authorizations.saveDecision("call-missing", Decision.APPROVED, Choice.DIRECTORY_ONCE));
            assertTrue(authorizations.findApproval("call-missing").isEmpty());
        }
    }

    /**
     * 在登记授权请求和保存决定的提交边界注入事务失败，核对等待原因与决定同生共灭。
     */
    @Test
    void approvalBoundaryRollsBackAtomically() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            SqliteExecutionStore store = database.executionStore();
            SqliteToolAuthorizationStore authorizations = database.toolAuthorizationStore();
            RunningBatch batch = runningBatch(database, store);
            database.armCommitInterceptor(() -> {
                throw new IllegalStateException("提交边界注入失败");
            });
            assertThrows(IllegalStateException.class,
                    () -> authorizations.requestApproval(batch.firstCall(), List.of()));
            assertTrue(authorizations.findApproval(batch.firstCall()).isEmpty());
            assertTrue(store.findRun(batch.runId()).orElseThrow().run().reason().isEmpty());
            // 登记成功后在决定边界注入失败，决定回滚后请求仍处于等待
            authorizations.requestApproval(batch.firstCall(), List.of());
            database.armCommitInterceptor(() -> {
                throw new IllegalStateException("提交边界注入失败");
            });
            assertThrows(IllegalStateException.class,
                    () -> authorizations.saveDecision(batch.firstCall(), Decision.DENIED, Choice.DIRECTORY_ONCE));
            assertTrue(authorizations.findApproval(batch.firstCall()).orElseThrow().decision().isEmpty());
            assertEquals(Optional.of("等待授权决定"), store.findRun(batch.runId()).orElseThrow().run().reason());
        }
    }

    /**
     * 建立一个进行中 run 并提交带双调用批次的完整回复，供授权流程测试定位调用。
     *
     * @param store 执行存储
     * @return 会话、run 与两条调用的持久身份
     */
    private RunningBatch runningBatch(SqliteDatabase database, SqliteExecutionStore store) {
        return runningBatch(database, store, "1");
    }

    /**
     * 建立一个进行中 run 并提交带双调用批次的完整回复，供授权流程测试定位调用。
     *
     * @param store 执行存储
     * @param suffix 批次内模型请求与回复的持久身份后缀
     * @return 会话、run 与两条调用的持久身份
     */
    private RunningBatch runningBatch(SqliteDatabase database, SqliteExecutionStore store, String suffix) {
        Session session = TaskSessions.create(database, folder.resolve("workspace"));
        MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-" + suffix,
                scenario.active().firstMessage().body(), 16));
        String runId = first.runId();
        assertEquals(StartResult.STARTED, store.tryStartRun(runId));
        store.saveExecutorTurn(
                StorageStory.request("model-request-" + suffix, runId, scenario), List.of(first.messageId()),
                Optional.empty(), Optional.empty());
        StoredModelReply fixture = StorageStory.reply("model-reply-" + suffix, "model-request-" + suffix,
                scenario);
        List<ToolCall> calls = fixture.toolCalls().stream()
                .map(call -> new ToolCall(call.id() + "-" + suffix, call.modelResponseId(), call.blockIndex()))
                .toList();
        ModelAttemptFixture.saveReply(database,
                new StoredModelReply(fixture.id(), fixture.requestId(), fixture.message(), calls),
                Optional.empty());
        return new RunningBatch(runId, "tool-call-a1-" + suffix, "tool-call-a2-" + suffix);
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
     * 保存一次测试建立的 run 与调用身份。
     *
     * @param runId 存储分配的 run ID
     * @param firstCall 批次中首条调用的持久 ID
     * @param secondCall 批次中第二条调用的持久 ID
     */
    private record RunningBatch(String runId, String firstCall, String secondCall) {
    }
}
