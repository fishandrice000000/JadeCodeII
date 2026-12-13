package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.LinearContextAssembler;
import com.jadecode.harness.fixture.RecordingSandbox;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.verifier.VerificationCoordinator;
import com.jadecode.harness.verifier.VerificationCoordinator.CompletionDecision;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用固定回复、可控 Sandbox 替身与真实 SQLite 验证 Runtime 的受理排队、资格争用、
 * 审批续接、中止中断、完成条件与重启恢复。
 */
class StandardAgentRuntimeTest {

    /** 每个测试独立的临时目录，存放 SQLite 文件与 Workspace。 */
    @TempDir
    Path folder;

    /**
     * 争用同一 Workspace 的候选按受理顺序推进，受 Task 资格阻塞的候选等资格释放后启动。
     */
    @Test
    void contendingRunsStartByEligibilityAndAcceptanceOrder() throws Exception {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-a"))),
                "mr-run-2-t1", List.of(replyWithCalls(shellCall("provider-d"))));
        try (RuntimeFixture fixture = new RuntimeFixture(script, 8)) {
            Session holderA = fixture.createSession("workspace-a");
            Session holderD = fixture.createSession("workspace-b");
            Session queuedB = fixture.createSession("workspace-a");
            Session taskC = fixture.createSessionWithTask("workspace-c", holderD.taskId());
            // A 启动并等待审批，占用第一个 Workspace；D 启动并等待审批，占用 Task
            String runA = fixture.submit(holderA.id(), "request-a", "清理 A。");
            assertEquals(Run.Status.RUNNING, fixture.statusOf(runA));
            String runD = fixture.submit(holderD.id(), "request-d", "清理 D。");
            assertEquals(Run.Status.RUNNING, fixture.statusOf(runD));
            // 同 Workspace 的 B 与同 Task 的 C 均排队
            String runB = fixture.submit(queuedB.id(), "request-b", "接着处理。");
            assertEquals(Run.Status.QUEUED, fixture.statusOf(runB));
            String runC = fixture.submit(taskC.id(), "request-c", "处理 Task。");
            assertEquals(Run.Status.QUEUED, fixture.statusOf(runC));
            assertTrue(fixture.store().readExecutionOccupancy(runB).orElseThrow().workspaceHolderRunId()
                    .isPresent());
            // A 拒绝后完成释放 Workspace，B 按受理顺序自动启动并完成
            fixture.runtime().decideToolCall("call-run-1-t1-b0", Decision.DENIED, Choice.DIRECTORY_ONCE);
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runA));
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runB));
            assertEquals(Run.Status.QUEUED, fixture.statusOf(runC));
            // D 完成释放 Task 后，C 自动启动并完成
            fixture.runtime().decideToolCall("call-run-2-t1-b0", Decision.DENIED, Choice.DIRECTORY_ONCE);
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runD));
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runC));
        }
    }

    /**
     * 审批批准后原 run 沿原调用继续执行到完成，实时片段按 run 与请求身份转发。
     */
    @Test
    void approvalDecisionResumesRunAndForwardsUpdates() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(
                Map.of("mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell")))), 8)) {
            List<ModelUpdate> updates = new CopyOnWriteArrayList<>();
            fixture.runtime().addUpdateListener(updates::add);
            Session session = fixture.createSession("workspace");
            String runId = fixture.submit(session.id(), "request-1", "清理临时目录。");
            assertEquals(Run.Status.RUNNING, fixture.statusOf(runId));
            assertTrue(fixture.authorizations().findPendingApproval(runId).isPresent());
            fixture.runtime().decideToolCall("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(runId));
            assertEquals(1, fixture.store().readToolProgress("reply-run-1-t1").getFirst().attempts().size());
            // 续接后的请求片段携带 run 与请求身份
            assertTrue(updates.stream().anyMatch(update -> update.runId().equals(runId)
                    && "mr-run-1-t2".equals(update.modelRequestId()) && update.attemptNumber() == 1));
        }
    }

    /**
     * 重启恢复沿用原授权请求与已保存的工具结果，批准后从原调用位置续接到完成。
     */
    @Test
    void restartRecoversApprovalAndReusesSettledResults() throws Exception {
        Path file = folder.resolve("store.db");
        try (RuntimeFixture fixture = new RuntimeFixture(
                Map.of("mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read"), shellCall("provider-shell")))),
                8, file, Runnable::run)) {
            Session session = fixture.createSession("workspace");
            String runId = fixture.submit(session.id(), "request-1", "读取并清理。");
            // 首条调用已执行并保存结果，第二条停在授权等待
            assertEquals(1, fixture.store().readToolProgress("reply-run-1-t1").getFirst().attempts().size());
            assertTrue(fixture.authorizations().findPendingApproval(runId).isPresent());
        }
        try (RuntimeFixture reopened = new RuntimeFixture(Map.of(), 8, file, Runnable::run)) {
            reopened.runtime().recoverAfterRestart();
            String runId = "run-1";
            // 恢复后已保存的结果直接复用，不重复执行首条调用
            assertEquals(1, reopened.store().readToolProgress("reply-run-1-t1").getFirst().attempts().size());
            assertTrue(reopened.sandbox().events().stream()
                    .noneMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
            assertEquals(Run.Status.RUNNING, reopened.statusOf(runId));
            reopened.runtime().decideToolCall("call-run-1-t1-b1", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(Run.Status.COMPLETED, reopened.statusOf(runId));
            assertTrue(reopened.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-1-t1-b1")));
        }
    }

    /**
     * 中止意图先持久化，再中断在途执行并确认环境停止；资格释放后排队项自动推进，
     * 未纳入模型请求的追加消息随同 Session 的下一个 run 带入。
     */
    @Test
    void requestAbortInterruptsInflightExecutionAndCarriesPendingMessages() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            CountDownLatch release = new CountDownLatch(1);
            try (RuntimeFixture fixture = new RuntimeFixture(Map.of("mr-run-1-t1",
                    List.of(replyWithCalls(readCall("provider-read")))), 8, pool)) {
                fixture.sandbox().plan("call-run-1-t1-b0", RecordingSandbox.ExecutionPlan.blocked(release,
                        new com.jadecode.harness.tool.Sandbox.WorkerResult(
                                com.jadecode.harness.tool.Sandbox.WorkerStatus.SUCCESS, "工具输出完成。")));
                Session session = fixture.createSession("workspace");
                String runId = fixture.submit(session.id(), "request-1", "读取文件。");
                // 同 Workspace 的排队候选与执行中的追加消息
                Session contender = fixture.createSession("workspace");
                String queued = fixture.submit(contender.id(), "request-b", "接着读取。");
                assertEquals(Run.Status.QUEUED, fixture.statusOf(queued));
                receipt(fixture.store().acceptUserMessage(session.id(), "request-2", "读取后告诉我内容。", 8));
                // 在途执行阻塞时登记中止意图并中断，环境停止后提交终态并释放资格
                await(() -> fixture.sandbox().events().stream()
                        .anyMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
                assertTrue(fixture.runtime().requestAbort(runId, "用户取消").isPresent());
                await(() -> fixture.statusOf(runId) == Run.Status.ABORTED);
                assertTrue(fixture.sandbox().events().stream().anyMatch(event -> event.startsWith("stop:")));
                // 资格释放后排队候选自动启动并完成
                await(() -> fixture.statusOf(queued) == Run.Status.COMPLETED);
                // 新的用户请求开启下一个 run，未处理的追加消息随首个请求带入
                receipt(fixture.runtime().submitMessage(session.id(), "request-3", "继续处理。"));
                String nextRun = "run-3";
                await(() -> fixture.statusOf(nextRun) == Run.Status.COMPLETED);
                String input = textOf(fixture.store().readLatestExecutorTurn(nextRun).orElseThrow()
                        .request().input());
                assertTrue(input.contains("读取后告诉我内容。"));
                assertTrue(input.contains("继续处理。"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 回复额度用尽时批次先收尾，仍需模型推进才中止；下一个 run 使用新额度正常完成。
     */
    @Test
    void quotaExhaustionAbortsAfterBatchAndNextRunUsesFreshQuota() throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture(
                Map.of("mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read")))), 1)) {
            Session session = fixture.createSession("workspace");
            String runId = fixture.submit(session.id(), "request-1", "读取文件。");
            assertEquals(Run.Status.ABORTED, fixture.statusOf(runId));
            assertTrue(fixture.store().findRun(runId).orElseThrow().run().reason().orElseThrow()
                    .contains("额度已用尽"));
            // 批次已收尾，结果保存后 run 才中止
            assertEquals(1, fixture.store().readToolProgress("reply-run-1-t1").getFirst().attempts().size());
            // 新请求开启下一个 run，额度按 run 重新计算
            receipt(fixture.runtime().submitMessage(session.id(), "request-2", "再读一次。"));
            assertEquals(Run.Status.COMPLETED, fixture.statusOf("run-2"));
        }
    }

    /**
     * 结束事务中仍有用户补充时 run 继续处理：补充随下一次请求纳入后才完成。
     */
    @Test
    void pendingUserMessagesContinueRunBeforeCompletion() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            CountDownLatch release = new CountDownLatch(1);
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1", List.of(replyWithCalls(shellCall("provider-shell"))),
                    "mr-run-1-t2", List.of(replyWithCalls(readCall("provider-read"))));
            try (RuntimeFixture fixture = new RuntimeFixture(script, 8, pool)) {
                fixture.sandbox().plan("call-run-1-t2-b0", RecordingSandbox.ExecutionPlan.blocked(release,
                        new com.jadecode.harness.tool.Sandbox.WorkerResult(
                                com.jadecode.harness.tool.Sandbox.WorkerStatus.SUCCESS, "工具输出完成。")));
                Session session = fixture.createSession("workspace");
                String runId = fixture.submit(session.id(), "request-1", "先清理再读取。");
                // 等待授权期间收到的补充随续接后的请求纳入
                receipt(fixture.store().acceptUserMessage(session.id(), "request-2", "顺便看看内容。", 8));
                await(() -> fixture.authorizations().findPendingApproval(runId).isPresent());
                fixture.runtime().decideToolCall("call-run-1-t1-b0", Decision.APPROVED, Choice.DIRECTORY_ONCE);
                // 第二轮工具执行期间收到的补充阻止完成，run 继续处理
                await(() -> fixture.sandbox().events().stream()
                        .anyMatch(event -> event.startsWith("execute:call-run-1-t2-b0")));
                receipt(fixture.store().acceptUserMessage(session.id(), "request-3", "还要检查格式。", 8));
                release.countDown();
                await(() -> fixture.statusOf(runId) == Run.Status.COMPLETED);
                assertTrue(textOf(fixture.store().readLatestExecutorTurn("run-1").orElseThrow()
                        .request().input()).contains("还要检查格式。"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 重启恢复先完成已登记的中止：遗留环境确认停止后提交终态，排队项随后自动推进。
     */
    @Test
    void restartCompletesAbortIntentAndStopsLeftoverEnvironment() throws Exception {
        Path file = folder.resolve("store.db");
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            SqliteExecutionStore store = database.executionStore();
            Session session = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt first = receipt(store.acceptUserMessage(session.id(), "request-1", "清理文件。", 8));
            assertEquals(StartResult.STARTED, store.tryStartRun(first.runId()));
            store.saveSandboxRegistration(new com.jadecode.harness.tool.Sandbox.Environment(
                    new Registration("sb-old", first.runId(), "execution-old", "jadecodeii-sb-old", "test-image",
                            Optional.empty()),
                    folder.resolve("workspace"), List.of(), List.of(), Optional.empty()));
            assertTrue(store.recordAbortIntent(first.runId(), "重启前的取消").isPresent());
            Session contender = TaskSessions.create(database, folder.resolve("workspace"));
            MessageReceipt queued = receipt(store.acceptUserMessage(contender.id(), "request-b", "接着处理。", 8));
            assertEquals(Run.Status.QUEUED, store.findRun(queued.runId()).orElseThrow().run().status());
        }
        List<Runnable> scheduled = new ArrayList<>();
        try (RuntimeFixture reopened = new RuntimeFixture(Map.of(), 8, file, scheduled::add)) {
            reopened.sandbox().failStops(50);
            reopened.runtime().recoverAfterRestart();
            assertEquals(Run.Status.RUNNING, reopened.statusOf("run-1"));
            assertTrue(reopened.store().findRun("run-1").orElseThrow().run().reason().orElseThrow()
                    .contains("等待 Sandbox 停止确认"));
            assertEquals(Run.Status.QUEUED, reopened.statusOf("run-2"));
            assertTrue(scheduled.isEmpty());

            reopened.sandbox().failStops(0);
            reopened.runtime().recoverAfterRestart();
            assertEquals(Run.Status.ABORTED, reopened.statusOf("run-1"));
            assertTrue(reopened.sandbox().events().stream()
                    .anyMatch(event -> event.equals("stop:jadecodeii-sb-old")));
            assertEquals(Run.Status.RUNNING, reopened.statusOf("run-2"));
            assertEquals(1, scheduled.size());
            scheduled.getFirst().run();
            assertEquals(Run.Status.COMPLETED, reopened.statusOf("run-2"));
        }
    }

    /**
     * 停止确认等待不阻塞其他 Workspace 的 run；服务重启后由恢复流程发起新一轮停止尝试并续接。
     */
    @Test
    void stopWaitingDoesNotBlockOtherRunsAndRecoversAfterRestart() throws Exception {
        Path file = folder.resolve("store.db");
        try (RuntimeFixture fixture = new RuntimeFixture(Map.of("mr-run-1-t1",
                List.of(replyWithCalls(readCall("provider-read")))), 8, file, Runnable::run)) {
            fixture.sandbox().plan("call-run-1-t1-b0", RecordingSandbox.ExecutionPlan.timeout());
            fixture.sandbox().failStops(50);
            Session stuck = fixture.createSession("workspace-a");
            String stuckRun = fixture.submit(stuck.id(), "request-1", "读取文件。");
            assertEquals(Run.Status.RUNNING, fixture.statusOf(stuckRun));
            assertTrue(fixture.store().findRun(stuckRun).orElseThrow().run().reason().orElseThrow()
                    .contains("等待 Sandbox 停止确认"));
            // 其他 Workspace 的 run 不受影响，照常完成
            Session other = fixture.createSession("workspace-b");
            assertEquals(Run.Status.COMPLETED, fixture.statusOf(fixture.submit(other.id(), "request-2", "正常处理。")));
        }
        try (RuntimeFixture reopened = new RuntimeFixture(Map.of(), 8, file, Runnable::run)) {
            reopened.runtime().recoverAfterRestart();
            assertEquals(Run.Status.COMPLETED, reopened.statusOf("run-1"));
            assertTrue(reopened.sandbox().events().stream()
                    .anyMatch(event -> event.startsWith("execute:call-run-1-t1-b0")));
        }
    }

    /**
     * Loop 自动中止 run 并提交终态后触发 Task 整理，不等待新的用户操作。
     */
    @Test
    void automaticAbortTriggersTaskMaintenanceAfterTerminalCommit() throws Exception {
        RecordingMaintainer maintainer = new RecordingMaintainer();
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(replyWithCalls(readCall("provider-read"))),
                "mr-run-1-t2", List.of(new Failure(FailureKind.REQUEST_FAILED, true, "重试", Optional.empty()),
                        new Failure(FailureKind.REQUEST_FAILED, true, "重试", Optional.empty())));
        try (RuntimeFixture fixture = new RuntimeFixture(script, 8, Runnable::run, maintainer)) {
            Session session = fixture.createSession("workspace");
            String runId = fixture.submit(session.id(), "request-1", "先读取再继续。");
            await(() -> fixture.statusOf(runId) == Run.Status.ABORTED);
            assertTrue(maintainer.await());
            assertEquals(session.taskId(), maintainer.taskId());
            assertEquals(Run.Status.ABORTED, fixture.statusOf(runId));
            assertFalse(fixture.store().readToolProgress("reply-run-1-t1").isEmpty());
        }
    }

    /**
     * 构造一条带调用块的完整回复。
     *
     * @param blocks 按内容块顺序排列的调用块
     * @return 助手角色的完整回复
     */
    private static Success replyWithCalls(ToolCallBlock... blocks) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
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
     * 构造离线 shell 调用块。
     *
     * @param providerId 供应商调用 ID
     * @return 清理命令的调用块
     */
    private static ToolCallBlock shellCall(String providerId) {
        return new ToolCallBlock(providerId, "shell",
                JsonNodeFactory.instance.objectNode().put("command", "rm -rf /tmp/scratch"));
    }

    /**
     * 读取受理回执中的稳定回执部分。
     *
     * @param acceptance 受理结果
     * @return 首次受理的稳定回执
     */
    private static MessageReceipt receipt(MessageAcceptance acceptance) {
        return assertInstanceOf(MessageReceipt.class, acceptance);
    }

    /** 记录 maintain 调用和 Task ID 的维护器。 */
    private static final class RecordingMaintainer implements TaskMaintainer {

        /** 首次维护调用通知。 */
        private final CountDownLatch maintained = new CountDownLatch(1);

        /** 被触发的 Task ID。 */
        private final AtomicReference<String> taskId = new AtomicReference<>();

        /**
         * 记录并完成维护。
         *
         * @param taskId Task ID
         * @return 占位快照
         */
        @Override
        public CompletionStage<TaskSnapshot> maintain(String taskId) {
            this.taskId.set(taskId);
            maintained.countDown();
            return CompletableFuture.completedFuture(new TaskSnapshot(taskId, 1, 1,
                    new TaskDefinition("测试任务", List.of()), List.of(), List.of()));
        }

        /**
         * 测试不提供上下文记忆。
         *
         * @param sessionId Session ID
         * @param maxWait 最长等待时间
         * @return 测试使用的立即刷新结果
         */
        @Override
        public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
            return new ContextRefresh("task-1", 0, WaitOutcome.SKIPPED, Optional.empty());
        }

        /**
         * 测试不提供上下文记忆。
         *
         * @param sessionId Session ID
         * @return 空值
         */
        @Override
        public Optional<TaskSnapshot> readForSession(String sessionId) {
            return Optional.empty();
        }

        /**
         * 测试不提供历史版本。
         *
         * @param sessionId Session ID
         * @param version 版本号
         * @return 空值
         */
        @Override
        public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
            return Optional.empty();
        }

        /**
         * 等待维护触发。
         *
         * @return 五秒内触发时为 true
         * @throws InterruptedException 等待被中断
         */
        private boolean await() throws InterruptedException {
            return maintained.await(5, TimeUnit.SECONDS);
        }

        /**
         * 返回被触发的 Task ID。
         *
         * @return Task ID，尚未触发时为空
         */
        private String taskId() {
            return taskId.get();
        }
    }

    /**
     * 拼接模型输入中的全部文本与结果正文，供包含断言使用。
     *
     * @param input 待检查的模型输入
     * @return 按顺序拼接的文本
     */
    private static String textOf(ModelInput input) {
        StringBuilder text = new StringBuilder();
        for (Message message : input.messages()) {
            for (var block : message.content()) {
                if (block instanceof TextBlock textBlock) {
                    text.append(textBlock.text()).append('\n');
                } else if (block instanceof ToolResultContent result) {
                    text.append(result.content()).append('\n');
                }
            }
        }
        return text.toString();
    }

    /**
     * 在限时内等待一个条件成立。
     *
     * @param condition 待成立的条件
     */
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待条件超时");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断", interrupted);
            }
        }
    }

    /**
     * 判断交付完成条件的固定替身：普通咨询 run 恒可提交完成，验收提交随 Verifier 模块接入。
     */
    private record ConstantCoordinator() implements VerificationCoordinator {

        @Override
        public CompletionDecision checkCompletion(String runId) {
            return CompletionDecision.READY;
        }

        @Override
        public void cleanupEnded(String runId) {
            // 没有验收副本
        }

        @Override
        public void recoverCleanup() {
            // 没有验收副本
        }
    }

    /**
     * 建立调度验收所需的存储、替身、循环与 Runtime。关闭时释放资源。
     */
    private final class RuntimeFixture implements AutoCloseable {

        /** 测试使用的数据库文件。 */
        private final Path file;

        /** 测试使用的真实 SQLite 数据库。 */
        private final SqliteDatabase database;

        /** 执行存储。 */
        private final SqliteExecutionStore store;

        /** 可控 Sandbox 替身。 */
        private final RecordingSandbox sandbox;

        /** 立即重试的停止确认器。 */
        private final EnvironmentStopper stopper;

        /** 待验证的 Runtime。 */
        private final StandardAgentRuntime runtime;

        /** 造任务绑定使用的执行器是否需要随关闭释放。 */
        private final ExecutorService ownedPool;

        private RuntimeFixture(Map<String, List<AttemptResult>> script, int replyLimit) {
            this(script, replyLimit, folder.resolve("store.db"), Runnable::run, TaskTestSupport.maintainer());
        }

        private RuntimeFixture(Map<String, List<AttemptResult>> script, int replyLimit, Executor executor) {
            this(script, replyLimit, folder.resolve("store.db"), executor, TaskTestSupport.maintainer());
        }

        private RuntimeFixture(Map<String, List<AttemptResult>> script, int replyLimit, Executor executor,
                TaskMaintainer maintainer) {
            this(script, replyLimit, folder.resolve("store.db"), executor, maintainer);
        }

        private RuntimeFixture(Map<String, List<AttemptResult>> script, int replyLimit, Path file,
                Executor executor) {
            this(script, replyLimit, file, executor, TaskTestSupport.maintainer());
        }

        /**
         * 在指定数据库上用固定模型和环境替身装配分角色 Runtime。
         *
         * @param script 按请求 ID 提供的固定模型结果
         * @param replyLimit 新 Run 的 Executor 回复额度
         * @param file SQLite 文件
         * @param executor 推进 Run 的执行器
         * @param taskMaintainer 测试注入的 Task 维护器
         */
        private RuntimeFixture(Map<String, List<AttemptResult>> script, int replyLimit, Path file, Executor executor,
                TaskMaintainer taskMaintainer) {
            this.file = file;
            this.ownedPool = executor instanceof ExecutorService service ? service : null;
            database = SqliteDatabase.open(file);
            store = database.executionStore();
            sandbox = new RecordingSandbox();
            stopper = new EnvironmentStopper(sandbox, Duration.ofSeconds(5), List.of(Duration.ofMillis(1)),
                    wait -> {
                    });
            StandardCodingTools tools = new StandardCodingTools(3600);
            ExecutionModelOptions modelOptions = new ExecutionModelOptions(
                    new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                    "test-database");
            var limits = new com.jadecode.harness.context.ContextAssembler.Limits(100000, 80000, 4000);
            AgentRuntimeSettings settings = new AgentRuntimeSettings(replyLimit, 2,
                    new RoleSettings("在当前 Workspace 内处理用户请求。", limits, modelOptions,
                            TestCatalogs.executor(tools.definitions())),
                    new RoleSettings("独立 Verifier。", limits, modelOptions,
                            TestCatalogs.verifier(tools.definitions())),
                    "test-image", Map.of(), Duration.ofSeconds(30));
            SandboxToolExecutor sandboxTools = new SandboxToolExecutor(store, database.toolAuthorizationStore(),
                    sandbox, new CodingToolAuthorizationPolicy(tools, Map.of()), tools, tools, stopper,
                    settings::workspaceExecution, settings.toolTimeout(), FaultHook.NONE);
            StandardAgentLoop loop = new StandardAgentLoop(store,
                    new ModelCalls(new ScriptedModelAdapter(script, new Success(
                            new Message(Message.Role.ASSISTANT, List.of(new TextBlock("已完成。")), Optional.empty()),
                            TokenUsage.UNKNOWN, Optional.empty())), database.modelAttemptStore()),
                    new LinearContextAssembler(database.historyReader()), unusedCompactor(),
                    new HarnessContextTools(database.historyReader()), sandboxTools, stopper,
                    settings.modelRetryLimit(),
                    database.verificationStore(),
                    taskMaintainer, new TaskTools(database.taskStore(), taskMaintainer),
                    Duration.ZERO);
            runtime = new StandardAgentRuntime(store, database.toolAuthorizationStore(), loop, stopper,
                    new ConstantCoordinator(), database.verificationStore(), settings, taskMaintainer, executor,
                    FaultHook.NONE);
        }

        /**
         * 创建使用指定工作目录的会话。
         *
         * @param workspaceName 工作目录名
         * @return 已提交的会话
         */
        private Session createSession(String workspaceName) {
            Path workspace = folder.resolve(workspaceName);
            try {
                Files.createDirectories(workspace);
            } catch (IOException failure) {
                throw new IllegalStateException("测试无法创建工作目录", failure);
            }
            return TaskSessions.create(database, workspace);
        }

        /**
         * 受理一条用户消息并返回创建或追加的 run ID。
         *
         * @param sessionId 会话 ID
         * @param requestId 客户端请求 ID
         * @param body 消息正文
         * @return run ID
         */
        private String submit(String sessionId, String requestId, String body) {
            return receipt(runtime().submitMessage(sessionId, requestId, body)).runId();
        }

        /**
         * 读取 run 当前状态。
         *
         * @param runId run ID
         * @return 当前运行状态
         */
        private Run.Status statusOf(String runId) {
            return store.findRun(runId).orElseThrow().run().status();
        }

        /**
         * 创建复用指定 Task 的会话。
         *
         * @param workspaceName 工作目录名
         * @param taskId 已有 Task ID
         * @return 已提交的会话
         */
        private Session createSessionWithTask(String workspaceName, String taskId) {
            Path workspace = folder.resolve(workspaceName);
            try {
                Files.createDirectories(workspace);
            } catch (IOException failure) {
                throw new IllegalStateException("测试无法创建工作目录", failure);
            }
            return TaskSessions.createBound(database, workspace, taskId);
        }

        private SqliteExecutionStore store() {
            return store;
        }

        private RecordingSandbox sandbox() {
            return sandbox;
        }

        private com.jadecode.harness.storage.SqliteToolAuthorizationStore authorizations() {
            return database.toolAuthorizationStore();
        }

        private StandardAgentRuntime runtime() {
            return runtime;
        }

        @Override
        public void close() {
            if (ownedPool != null) {
                ownedPool.shutdownNow();
                try {
                    ownedPool.awaitTermination(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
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
