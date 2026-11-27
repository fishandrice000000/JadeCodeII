package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.TaskWaitTrigger;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.task.TaskMaintainer.WaitOutcome;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 核对 Task 记忆自动装入、按需读取、内容版本提醒去重和重试快照。
 */
class TaskMemoryContextTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 自动装入共享和当前 Workspace 记忆，其他 Workspace 通过只读工具读取。
     */
    @Test
    void contextLoadsSharedAndCurrentWorkspaceWhileToolReadsAll() throws Exception {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(toolCallReply(TaskToolNames.READ_TASK_MEMORY)),
                "mr-run-1-t2", List.of(textReply("完成")));
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(script, textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            publishMemory(fixture.database().taskStore(), started.session(), "共享内容", "当前内容", "其他内容");
            fixture.configureTask(new StoreMaintainer(fixture.database().taskStore(),
                    fixture.database().executionStore()), TaskTestSupport.DEFAULT_SETTINGS);
            StopReason stop = fixture.advance(started.execution());
            assertTrue(stop == StopReason.FINAL_REPLY || stop == StopReason.PHASE_CHANGED);
            String first = fixture.store().readTurnProgress("mr-" + started.run().id() + "-t1")
                    .orElseThrow().request().input().systemInstructions();
            assertTrue(first.contains("共享目标"));
            assertTrue(first.contains("共享内容"));
            assertTrue(first.contains("当前内容"));
            assertFalse(first.contains("其他内容"));
            ToolResult read = fixture.history().readToolResult("call-" + started.run().id() + "-t1-b0")
                    .orElseThrow();
            assertTrue(read.output().contains("其他内容"), read.output());
        }
    }

    /**
     * 普通 turn 只在内容版本变化时提示一次，覆盖-only 版本不再重复提醒。
     */
    @Test
    void contentVersionReminderIsDeduplicatedPerRun() throws Exception {
        try (ContextExecutionFixture fixture = fixture(
                new ScriptedModelAdapter(Map.of(), textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, started.session(), "初始内容", "当前内容", "其他内容");
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()),
                    TaskTestSupport.DEFAULT_SETTINGS);
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1", List.of(toolCallReply(TaskToolNames.READ_TASK_MEMORY)),
                    "mr-run-1-t2", List.of(toolCallReply(TaskToolNames.READ_TASK_MEMORY)),
                    "mr-run-1-t3", List.of(textReply("完成")));
            ModelAdapter publishing = new PublishingAdapter(new ScriptedModelAdapter(script, textReply("默认")),
                    List.of(() -> {
                        publishContentChange(store, started.session());
                        publishCoverageOnly(store, started.session());
                    }));
            fixture.useAdapter(publishing);
            fixture.advance(started.execution());
            SessionHistory history = fixture.history().readHistory(started.session().id()).orElseThrow();
            List<Evidence<SessionMessage>> reminders = history.messages().stream()
                    .filter(message -> message.value().source() == SessionMessage.Source.HARNESS
                            && message.value().body().startsWith(TaskToolNames.TASK_REMINDER_PREFIX))
                    .toList();
            assertEquals(1, reminders.size());
            assertEquals(Optional.of("mr-" + started.run().id() + "-t2"),
                    reminders.getFirst().value().includedModelRequestId());
            assertTrue(reminders.getFirst().value().body().contains("最新版本 4"));
            assertTrue(reminders.getFirst().value().body().contains("内容版本 3"));
            assertEquals(4, store.findLatest(started.session().taskId()).orElseThrow().version());
            assertEquals(3, store.findLatest(started.session().taskId()).orElseThrow().contentVersion());
        }
    }

    /**
     * 可重试错误重放同一请求时沿用原输入快照，Task 新版本不改变已保存请求。
     */
    @Test
    void retryKeepsOriginalSnapshotWhenTaskAdvances() throws Exception {
        try (ContextExecutionFixture fixture = fixture(
                new ScriptedModelAdapter(Map.of(), textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, started.session(), "初始内容", "当前内容", "其他内容");
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()),
                    TaskTestSupport.DEFAULT_SETTINGS);
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1",
                    List.of(new Failure(FailureKind.REQUEST_FAILED, true, "重试", Optional.empty()), textReply("完成")));
            ModelAdapter publishing = new PublishingAdapter(new ScriptedModelAdapter(script, textReply("默认")),
                    List.of(() -> publishContentChange(store, started.session())));
            fixture.useAdapter(publishing);
            fixture.advance(started.execution());
            String first = fixture.store().readTurnProgress("mr-" + started.run().id() + "-t1")
                    .orElseThrow().request().input().systemInstructions();
            assertTrue(first.contains("版本 2"));
            assertFalse(first.contains(TaskToolNames.TASK_REMINDER_PREFIX));
        }
    }

    /**
     * 压缩后刷新失败时，等待记录与下一请求沿用的 Task 快照一致。
     *
     * @throws Exception 执行测试 run 失败
     */
    @Test
    void waitTraceKeepsThePreviouslyLoadedVersionOnRefreshFailure() throws Exception {
        ScriptedModelAdapter adapter = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolCallReply(HarnessContextTools.COMPACT_CONTEXT)),
                "mr-run-1-t2", List.of(textReply("完成"))), textReply("摘要"));
        try (ContextExecutionFixture fixture = new ContextExecutionFixture(folder,
                new ContextAssembler.Limits(200_000, 160_000, 4000), 0,
                database -> database.contextSummaryStore(), adapter)) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            Session session = started.session();
            publishMemory(store, session, "原共享内容", "当前内容", "其他内容");
            TaskSnapshot original = store.findLatest(session.taskId()).orElseThrow();
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()) {

                /** 当前 run 已进入的刷新次数。 */
                private int refreshes;

                /**
                 * 首次成功装入快照，后续模拟发布期间的读取失败。
                 *
                 * @param sessionId Session ID
                 * @param maxWait 最长等待时间
                 * @return 该次刷新结果
                 */
                @Override
                public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
                    if (++refreshes == 1) {
                        return super.refreshForContext(sessionId, maxWait);
                    }
                    return new ContextRefresh(session.taskId(), 17, WaitOutcome.FAILED, Optional.empty());
                }
            }, TaskTestSupport.DEFAULT_SETTINGS);
            fixture.advance(started.execution());

            TaskContextWait wait = fixture.history().readSnapshot(session.id()).orElseThrow().timelineEvents()
                    .taskWaits().stream().filter(entry -> entry.trigger() == TaskWaitTrigger.AFTER_COMPACTION)
                    .findFirst().orElseThrow();
            assertEquals(2, wait.turnNumber());
            assertEquals(WaitOutcome.FAILED, wait.outcome());
            assertEquals(17, wait.waitedMs());
            assertEquals(original.version(), wait.taskVersionUsed());
            assertEquals(original.contentVersion(), wait.taskContentVersionUsed());
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t2").orElseThrow().request()
                    .input().systemInstructions().contains("原共享内容"));
        }
    }

    /**
     * 打开测试设施。
     *
     * @param adapter 模型适配器
     * @return 测试设施
     */
    private ContextExecutionFixture fixture(ModelAdapter adapter) {
        return new ContextExecutionFixture(folder, new ContextAssembler.Limits(200000, 160000, 4000), 2,
                database -> database.contextSummaryStore(), adapter);
    }

    /**
     * 发布包含共享、当前 Workspace 和其他 Workspace 的 Task 记忆。
     *
     * @param store Task 存储
     * @param session 当前会话
     * @param shared 共享内容
     * @param current 当前 Workspace 内容
     * @param other 其他 Workspace 内容
     */
    private void publishMemory(SqliteTaskStore store, Session session, String shared, String current, String other) {
        TaskSnapshot base = store.findLatest(session.taskId()).orElseThrow();
        List<MemoryItem> memory = List.of(
                new MemoryItem("共享", Scope.shared(), shared, List.of(1L)),
                new MemoryItem("当前", Scope.of(session.workspace()), current, List.of(1L)),
                new MemoryItem("其他", Scope.of(folder.resolve("other-workspace")), other, List.of(1L)));
        List<MemoryEdit> edits = memory.stream()
                .map(item -> MemoryEdit.add(item.topic(), item.scope(), item.text(), item.evidenceSequences(),
                        List.of()))
                .toList();
        store.publish(new Publication(session.taskId(), base.version(), memory, edits, List.of(), List.of(),
                List.of(), "准备记忆")).orElseThrow();
    }

    /**
     * 发布一次内容变化，保留已有记忆并新增一个共享条目。
     *
     * @param store Task 存储
     * @param session 当前会话
     */
    private void publishContentChange(SqliteTaskStore store, Session session) {
        TaskSnapshot current = store.findLatest(session.taskId()).orElseThrow();
        MemoryItem added = new MemoryItem("运行中", Scope.shared(), "内容更新", List.of(2L));
        List<MemoryItem> memory = new ArrayList<>(current.memory());
        memory.add(added);
        store.publish(new Publication(session.taskId(), current.version(), memory,
                List.of(MemoryEdit.add("运行中", Scope.shared(), "内容更新", List.of(2L), List.of())), List.of(),
                List.of(), List.of(), "运行中内容更新")).orElseThrow();
    }

    /**
     * 发布一次只推进覆盖的版本。
     *
     * @param store Task 存储
     * @param session 当前会话
     */
    private void publishCoverageOnly(SqliteTaskStore store, Session session) {
        long latest = store.readRolloutState(session.id()).latestEvidenceSequence();
        var request = store.registerRolloutGroups(session.id(),
                List.of(new HistoryRange(session.id(), 0, latest))).getFirst();
        store.saveRolloutSummary(request.id(), List.of());
        TaskSnapshot current = store.findLatest(session.taskId()).orElseThrow();
        store.publish(new Publication(session.taskId(), current.version(), current.memory(), List.of(),
                List.of(request.id()), List.of(), List.of(), "仅推进覆盖")).orElseThrow();
    }

    /**
     * 构造文本回复。
     *
     * @param text 正文
     * @return 成功结果
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 构造带工具调用的回复。
     *
     * @param tool 工具名
     * @return 成功结果
     */
    private static Success toolCallReply(String tool) {
        return new Success(new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("provider-" + tool, tool, JsonNodeFactory.instance.objectNode())),
                Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
    }

    /** 直接读取 TaskStore 的维护器。 */
    private static class StoreMaintainer implements TaskMaintainer {

        /** Task 存储。 */
        private final TaskStore store;

        /** 执行存储。 */
        private final ExecutionStore executions;

        /**
         * 创建维护器。
         *
         * @param store Task 存储
         * @param executions 执行存储
         */
        private StoreMaintainer(TaskStore store, ExecutionStore executions) {
            this.store = store;
            this.executions = executions;
        }

        /**
         * 读取最新版本。
         *
         * @param sessionId Session ID
         * @param maxWait 最长等待时间
         * @return 测试使用的立即刷新结果
         */
        @Override
        public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
            var snapshot = readForSession(sessionId);
            return new ContextRefresh(snapshot.orElseThrow().taskId(), 0,
                    maxWait.isZero() ? WaitOutcome.SKIPPED : WaitOutcome.ROUND_FINISHED, snapshot);
        }

        /**
         * 读取最新版本。
         *
         * @param sessionId Session ID
         * @return 最新版本
         */
        @Override
        public Optional<TaskSnapshot> readForSession(String sessionId) {
            Session session = executions.findSession(sessionId).orElseThrow();
            return store.findLatest(session.taskId());
        }

        /**
         * 读取指定历史版本。
         *
         * @param sessionId Session ID
         * @param version 版本号
         * @return 历史版本
         */
        @Override
        public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
            Session session = executions.findSession(sessionId).orElseThrow();
            return store.findVersion(session.taskId(), version);
        }

        /**
         * 直接返回最新版本。
         *
         * @param taskId Task ID
         * @return 已完成结果
         */
        @Override
        public CompletionStage<TaskSnapshot> maintain(String taskId) {
            return CompletableFuture.completedFuture(store.findLatest(taskId).orElseThrow());
        }
    }

    /** 在每次模型调用返回后执行一次动作的适配器。 */
    private static final class PublishingAdapter implements ModelAdapter {

        /** 实际适配器。 */
        private final ModelAdapter delegate;

        /** 按调用顺序执行的动作。 */
        private final List<Runnable> actions;

        /** 已执行的动作数。 */
        private final AtomicInteger index = new AtomicInteger();

        /**
         * 创建包装适配器。
         *
         * @param delegate 实际适配器
         * @param actions 按调用顺序执行的动作
         */
        private PublishingAdapter(ModelAdapter delegate, List<Runnable> actions) {
            this.delegate = delegate;
            this.actions = List.copyOf(actions);
        }

        /**
         * 委托实际适配器，返回后执行下一个动作。
         *
         * @param request 模型请求
         * @param attemptNumber 尝试序号
         * @param onUpdate 片段回调
         * @return 适配器结果
         * @throws InterruptedException 等待被中断
         */
        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber,
                java.util.function.Consumer<StreamUpdate> onUpdate) throws InterruptedException {
            AttemptResult result = delegate.complete(request, attemptNumber, onUpdate);
            int next = index.getAndIncrement();
            if (next < actions.size()) {
                actions.get(next).run();
            }
            return result;
        }
    }
}
