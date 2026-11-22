package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler;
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
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 核对 Task 记忆自动装入、按需读取、版本提醒去重和重试快照。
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
            String first = fixture.store().readModelProgress("mr-" + started.run().id() + "-t1")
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
     * 普通 turn 沿用旧快照，新版本只提示一次，后续 turn 不重复提醒。
     */
    @Test
    void versionReminderIsDeduplicatedPerRunAndVersion() throws Exception {
        try (ContextExecutionFixture fixture = fixture(
                new ScriptedModelAdapter(Map.of(), textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            TaskSnapshot base = store.findLatest(started.session().taskId()).orElseThrow();
            store.publish(new Publication(started.session().taskId(), base.version(),
                    List.of(new MemoryItem("初始", Scope.shared(), "初始内容", List.of(1L))), List.of(), List.of(),
                    "初始记忆")).orElseThrow();
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()),
                    TaskTestSupport.DEFAULT_SETTINGS);
            AtomicBoolean published = new AtomicBoolean();
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1", List.of(toolCallReply(TaskToolNames.READ_TASK_MEMORY)),
                    "mr-run-1-t2", List.of(toolCallReply(TaskToolNames.READ_TASK_MEMORY)),
                    "mr-run-1-t3", List.of(textReply("完成")));
            ModelAdapter publishing = new PublishingAdapter(new ScriptedModelAdapter(script, textReply("默认")),
                    () -> {
                        if (published.compareAndSet(false, true)) {
                            TaskSnapshot current = store.findLatest(started.session().taskId()).orElseThrow();
                            store.publish(new Publication(started.session().taskId(), current.version(),
                                    current.memory(), List.of(), List.of(), "运行中更新")).orElseThrow();
                        }
                    });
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
            String second = fixture.store().readModelProgress("mr-" + started.run().id() + "-t2")
                    .orElseThrow().request().input().systemInstructions();
            assertTrue(second.contains("版本 2"));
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
            TaskSnapshot base = store.findLatest(started.session().taskId()).orElseThrow();
            store.publish(new Publication(started.session().taskId(), base.version(),
                    List.of(new MemoryItem("初始", Scope.shared(), "初始内容", List.of(1L))), List.of(), List.of(),
                    "初始记忆")).orElseThrow();
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()),
                    TaskTestSupport.DEFAULT_SETTINGS);
            AtomicBoolean published = new AtomicBoolean();
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1", List.of(new Failure(FailureKind.REQUEST_FAILED, true, "重试"), textReply("完成")));
            ModelAdapter publishing = new PublishingAdapter(new ScriptedModelAdapter(script, textReply("默认")),
                    () -> {
                        if (published.compareAndSet(false, true)) {
                            TaskSnapshot current = store.findLatest(started.session().taskId()).orElseThrow();
                            store.publish(new Publication(started.session().taskId(), current.version(),
                                    current.memory(), List.of(), List.of(), "运行中更新")).orElseThrow();
                        }
                    });
            fixture.useAdapter(publishing);
            fixture.advance(started.execution());
            String first = fixture.store().readModelProgress("mr-" + started.run().id() + "-t1")
                    .orElseThrow().request().input().systemInstructions();
            assertTrue(first.contains("版本 2"));
            assertFalse(first.contains(TaskToolNames.TASK_REMINDER_PREFIX));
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
        store.publish(new Publication(session.taskId(), base.version(), memory, List.of(), List.of(), "准备记忆"))
                .orElseThrow();
    }

    /**
     * 构造文本回复。
     *
     * @param text 正文
     * @return 成功结果
     */
    private static Success textReply(String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()),
                Optional.empty(), Optional.empty());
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
                Optional.empty()), Optional.empty(), Optional.empty());
    }

    /** 直接读取 TaskStore 的维护器。 */
    private static final class StoreMaintainer implements TaskMaintainer {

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
         * @return 最新版本
         */
        @Override
        public Optional<TaskSnapshot> refreshForContext(String sessionId, Duration maxWait) {
            return readForSession(sessionId);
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

    /** 在首次调用前执行一次动作的适配器。 */
    private static final class PublishingAdapter implements ModelAdapter {

        /** 实际适配器。 */
        private final ModelAdapter delegate;

        /** 首次调用前动作。 */
        private final AtomicBoolean before = new AtomicBoolean();

        /** 首次调用前执行的动作。 */
        private final Runnable action;

        /**
         * 创建包装适配器。
         *
         * @param delegate 实际适配器
         * @param action 首次调用前动作
         */
        private PublishingAdapter(ModelAdapter delegate, Runnable action) {
            this.delegate = delegate;
            this.action = action;
        }

        /**
         * 首次调用前执行动作，再委托实际适配器。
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
            if (before.compareAndSet(false, true)) {
                action.run();
            }
            return delegate.complete(request, attemptNumber, onUpdate);
        }
    }
}
