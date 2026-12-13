package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextSummaryStore.ContextSummary;
import com.jadecode.harness.context.ContextSummaryStore.SummaryAppendix;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.fixture.ContextExecutionFixture;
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
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 从真实 Runtime 和 SQLite 核对 Task 注入位置、重放、刷新回退及用量请求边界。
 */
class TaskMemoryContextTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 自动装入共享和当前 Workspace 记忆，其他 Workspace 通过只读工具读取。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void contextLoadsLocalDirectoryAndDirectReadCanSelectAnotherWorkspace() throws Exception {
        Map<String, List<AttemptResult>> script = Map.of(
                "mr-run-1-t1", List.of(readReply(2, folder.resolve("other-workspace").toString(), "其他")),
                "mr-run-1-t2", List.of(textReply("完成")));
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(script, textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            publishMemory(fixture.database().taskStore(), started.session(), "共享内容", "当前内容", "其他内容");
            fixture.configureTask(new StoreMaintainer(fixture.database().taskStore(),
                    fixture.database().executionStore()), Duration.ZERO);
            StopReason stop = fixture.advance(started.execution());
            assertTrue(stop == StopReason.FINAL_REPLY || stop == StopReason.PHASE_CHANGED);
            ModelInput firstInput = savedInput(fixture, "mr-run-1-t1");
            String first = text(firstInput.messages().getFirst());
            assertTrue(first.contains("共享目标"));
            assertTrue(first.contains("[共享] 核对共享规则时读"));
            assertTrue(first.contains("[当前] 操作当前工作区时读"));
            assertFalse(first.contains("检查其他工作区时读"));
            assertFalse(first.contains("共享内容"));
            assertFalse(first.contains("当前内容"));
            assertFalse(first.contains("证据 #1"));
            assertFalse(first.contains("覆盖范围:"));
            assertFalse(firstInput.systemInstructions().contains("共享内容"));
            assertEquals(Optional.of(SessionMessage.Source.HARNESS), firstInput.messages().getFirst().source());
            assertEquals("开始。", text(firstInput.messages().get(1)));
            ToolResult read = fixture.history().readToolResult("call-" + started.run().id() + "-t1-b0")
                    .orElseThrow();
            assertTrue(read.output().contains("其他内容"), read.output());
            assertTrue(read.output().contains("检查其他工作区时读"), read.output());
            assertEquals(firstInput.messages(), savedInput(fixture, "mr-run-1-t2").messages().subList(0, 2));
        }
    }

    /**
     * 连续 Run 复用同版自动注入，删除和作用域调整后的新版本追加在新消息之前。
     * 旧请求保留原目录，新请求移除旧目录，完整保留主动读取的历史回执。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void reusesSameDirectoryAndReplacesOnlyOldDirectoryOnVersionChange() throws Exception {
        ScriptedModelAdapter adapter = new ScriptedModelAdapter(Map.of(
                "mr-run-2-t1", List.of(readReply(2, "shared", "共享"))), textReply("完成"));
        try (ContextExecutionFixture fixture = fixture(adapter)) {
            var first = fixture.startRun("第一个要求", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, session, "原先共享正文", "后续删除正文", "始终仅其他 Workspace");
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            ModelInput old = savedInput(fixture, "mr-run-1-t1");

            var same = fixture.startRun("同版要求", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(same.execution()));
            fixture.complete(same.run().id());
            ModelInput reused = savedInput(fixture, "mr-run-2-t2");
            assertPrefix(old, reused);
            assertEquals(List.of("mr-run-1-t1"),
                    List.copyOf(fixture.history().readTaskContextInjections(session.id(), Optional.empty()).keySet()));

            changeMemoryScope(store, session);
            var next = fixture.startRun("新版要求", 8);
            fixture.appendHarnessMessage(next.run().id(), "已受理的提示");
            fixture.appendUserMessage("随后受理的补充");
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            ModelInput updated = savedInput(fixture, "mr-run-3-t1");
            var previousWithoutDirectory = reused.messages().subList(1, reused.messages().size());
            assertEquals(previousWithoutDirectory, updated.messages().subList(0, previousWithoutDirectory.size()));
            assertFalse(updated.messages().contains(old.messages().getFirst()));
            assertEquals(old, savedInput(fixture, "mr-run-1-t1"));
            var injections = fixture.history().readTaskContextInjections(session.id(), Optional.empty());
            assertEquals(List.of("mr-run-1-t1", "mr-run-3-t1"), List.copyOf(injections.keySet()));
            assertEquals(old.messages().getFirst(), injections.firstEntry().getValue().message());
            var fresh = injections.lastEntry().getValue();
            assertEquals(3, fresh.version());
            assertEquals(fresh.message(), updated.messages().get(updated.messages().size() - 4));
            assertEquals(List.of("新版要求", "已受理的提示", "随后受理的补充"),
                    updated.messages().subList(updated.messages().size() - 3, updated.messages().size()).stream()
                            .map(TaskMemoryContextTest::text).toList());
            assertTrue(text(old.messages().getFirst()).contains("[共享]"));
            assertTrue(text(old.messages().getFirst()).contains("[当前]"));
            assertFalse(text(fresh.message()).contains("[共享]"));
            assertFalse(text(fresh.message()).contains("[当前]"));
            assertFalse(text(fresh.message()).contains("原先共享正文"));
            assertFalse(text(fresh.message()).contains("后续删除正文"));
            assertFalse(text(fresh.message()).contains("始终仅其他 Workspace"));
            assertFalse(fixture.history().readHistory(session.id()).orElseThrow().messages().stream()
                    .anyMatch(message -> message.value().body().contains("原先共享正文")));
        }
    }

    /**
     * 核对同一 Task、同一版本的原目录可被读取视图排除，且原模型输入不受影响。
     *
     * @throws Exception 测试运行或持久化失败
     */
    @Test
    void disallowedSavedDirectoryCannotReturnThroughSameVersionOrFallback() throws Exception {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            var first = fixture.startRun("共同消息", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, session, "共享正文", "当前正文", "其他正文");
            var maintainer = new StoreMaintainer(store, fixture.store());
            fixture.configureTask(maintainer, Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            var original = savedInput(fixture, "mr-run-1-t1");
            TaskSnapshot published = store.findLatest(session.taskId()).orElseThrow();
            TaskSnapshot hidden = new TaskSnapshot(published.taskId(), published.version(), published.contentVersion(),
                    published.definition(), List.of(), published.coveredHistory());
            TaskContextSnapshot allowed = TaskContextSnapshot.render(hidden, session.workspace());
            TaskMemoryView view = new TaskMemoryView() {
                /** {@inheritDoc} */
                @Override
                public boolean permitsReplay(TaskContextSnapshot previous) {
                    return allowed.equals(previous);
                }

                /** {@inheritDoc} */
                @Override
                public boolean permitsRead(String tool, TaskSnapshot latest, long requestedVersion) {
                    return false;
                }
            };
            var assembler = new StandardContextAssembler(fixture.history(), fixture.summaries(), view);
            assertTrue(assembler.lastVisibleTaskContext(session.id()).isEmpty());
            var next = fixture.startRun("后续消息", 8);
            var role = next.execution().roleSettings();
            var assembly = assembler.assemble(new ContextAssembler.Request(next.execution(),
                    role.modelOptions().forRole(session.id(), Optional.empty()), role.systemInstructions(),
                    role.toolCatalog().definitions(), fixture.store().readPendingExecutorMessages(next.run().id()),
                    Optional.of(allowed), role.contextLimits(), Optional.empty(), Optional.empty()));
            assertTrue(assembly.taskInjection().orElseThrow().firstUse());
            assertTrue(assembly.input().messages().contains(allowed.message()));
            assertFalse(assembly.input().messages().contains(original.messages().getFirst()));
            assertEquals(original, savedInput(fixture, "mr-run-1-t1"));

            ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("version", published.version())
                    .put("scope", "shared").put("topic", "共享");
            var call = new ToolCallBlock("blocked-memory", TaskToolNames.READ_TASK_MEMORY, arguments);
            var result = new TaskTools(store, maintainer, view).execute("blocked", call, next.execution(), 1200,
                    OptionalLong.empty());
            assertEquals(ToolResult.Status.FAILURE, result.status());
            assertFalse(result.output().contains("共享正文"));

            var request = new ModelRequest("mr-run-2-t1", next.run().id(), Optional.empty(), 1, assembly.input());
            fixture.store().saveExecutorTurn(request, assembly.includedMessageIds(), Optional.empty(),
                    assembly.taskInjection());
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            fixture.complete(next.run().id());
            assertEquals(Optional.of(allowed), assembler.lastVisibleTaskContext(session.id()));

            var continuation = fixture.startRun("同版继续", 8);
            var replayed = assembler.assemble(new ContextAssembler.Request(continuation.execution(),
                    role.modelOptions().forRole(session.id(), Optional.empty()), role.systemInstructions(),
                    role.toolCatalog().definitions(),
                    fixture.store().readPendingExecutorMessages(continuation.run().id()),
                    Optional.of(allowed), role.contextLimits(), Optional.empty(), Optional.empty()));
            assertFalse(replayed.taskInjection().orElseThrow().firstUse());
            assertTrue(replayed.input().messages().contains(allowed.message()));
            assertFalse(replayed.input().messages().contains(original.messages().getFirst()));
        }
    }

    /**
     * 仅推进覆盖范围时，普通续轮静默。下次正式装载注入新发布版本，即使已用工具读过该版本。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void loadsCoverageOnlyVersionAtNextRunDespiteToolRead() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(readReply(3, "shared", "共享"))), textReply("完成"));
        try (ContextExecutionFixture fixture = fixture(script)) {
            var first = fixture.startRun("开始", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, session, "正文", "局部", "其他");
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            fixture.useAdapter(new PublishingAdapter(script, List.of(() -> publishCoverageOnly(store, session))));
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            assertTrue(fixture.history().readToolResult("call-run-1-t1-b0").orElseThrow().output().contains("版本 3"));
            assertFalse(fixture.history().readHistory(session.id()).orElseThrow().messages().stream()
                    .anyMatch(message -> message.value().body().startsWith(TaskToolNames.TASK_REMINDER_PREFIX)));
            assertEquals(1, fixture.history().readTaskContextInjections(session.id(), Optional.empty()).size());

            var next = fixture.startRun("续接", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            var injections = fixture.history().readTaskContextInjections(session.id(), Optional.empty());
            assertEquals(List.of(2L, 3L), injections.values().stream().map(TaskContextSnapshot::version).toList());
            assertEquals(List.of(2L, 2L),
                    injections.values().stream().map(TaskContextSnapshot::contentVersion).toList());
            var previous = savedInput(fixture, "mr-run-1-t2").messages();
            var refreshed = savedInput(fixture, "mr-run-2-t1").messages();
            assertFalse(refreshed.contains(previous.getFirst()));
            assertEquals(previous.subList(1, previous.size()), refreshed.subList(0, previous.size() - 1));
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
                    Duration.ZERO);
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1", List.of(readReply(2, "shared", "共享")),
                    "mr-run-1-t2", List.of(readReply(2, "shared", "共享")),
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
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void retryKeepsOriginalSnapshotWhenTaskAdvances() throws Exception {
        try (ContextExecutionFixture fixture = fixture(
                new ScriptedModelAdapter(Map.of(), textReply("默认")))) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, started.session(), "初始内容", "当前内容", "其他内容");
            fixture.configureTask(new StoreMaintainer(store, fixture.database().executionStore()),
                    Duration.ZERO);
            Map<String, List<AttemptResult>> script = Map.of(
                    "mr-run-1-t1",
                    List.of(new Failure(FailureKind.REQUEST_FAILED, true, "重试", Optional.empty()), textReply("完成")));
            PublishingAdapter publishing = new PublishingAdapter(new ScriptedModelAdapter(script, textReply("默认")),
                    List.of(() -> publishContentChange(store, started.session())));
            fixture.useAdapter(publishing);
            fixture.advance(started.execution());
            ModelInput first = savedInput(fixture, "mr-run-1-t1");
            assertTrue(text(first.messages().getFirst()).contains("版本 2"));
            assertEquals(List.of(first, first), publishing.requests.stream().map(ModelRequest::input).toList());
            assertEquals(1,
                    fixture.history().readTaskContextInjections(started.session().id(), Optional.empty()).size());
        }
    }

    /**
     * 压缩后刷新失败时，等待记录与下一请求沿用的 Task 快照一致。
     *
     * @throws Exception 执行测试 run 失败
     */
    @Test
    void waitTraceKeepsThePreviouslyLoadedVersionOnRefreshFailure() throws Exception {
        ScriptedModelAdapter script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(toolCallReply(HarnessContextTools.COMPACT_CONTEXT)),
                "mr-run-1-t2", List.of(textReply("完成"))), textReply("摘要"));
        PublishingAdapter adapter = new PublishingAdapter(script, List.of());
        try (ContextExecutionFixture fixture = new ContextExecutionFixture(folder,
                new ContextAssembler.Limits(200_000, 160_000, 4000), 0,
                database -> database.contextSummaryStore(), adapter)) {
            ContextExecutionFixture.StartedRun started = fixture.startRun("开始。", 8);
            SqliteTaskStore store = fixture.database().taskStore();
            Session session = started.session();
            publishMemory(store, session, "原共享内容", "当前内容", "其他内容");
            TaskSnapshot original = store.findLatest(session.taskId()).orElseThrow();
            Duration contextWait = Duration.ofMillis(250);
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
                    assertEquals(contextWait, maxWait);
                    if (++refreshes == 1) {
                        return super.refreshForContext(sessionId, maxWait);
                    }
                    return new ContextRefresh(session.taskId(), 17, WaitOutcome.FAILED, Optional.empty());
                }
            }, contextWait);
            fixture.advance(started.execution());

            TaskContextWait wait = fixture.history().readSnapshot(session.id()).orElseThrow().timelineEvents()
                    .taskWaits().stream().filter(entry -> entry.trigger() == TaskWaitTrigger.AFTER_COMPACTION)
                    .findFirst().orElseThrow();
            assertEquals(2, wait.turnNumber());
            assertEquals(WaitOutcome.FAILED, wait.outcome());
            assertEquals(contextWait.toMillis(), wait.waitLimitMs());
            assertEquals(17, wait.waitedMs());
            assertEquals(original.version(), wait.taskVersionUsed());
            assertEquals(original.contentVersion(), wait.taskContentVersionUsed());
            ModelInput compacted = savedInput(fixture, "mr-run-1-t2");
            assertEquals(savedInput(fixture, "mr-run-1-t1").messages().getFirst(), compacted.messages().get(1));
            var retained = fixture.history().readTaskContextInjections(session.id(), Optional.of("mr-run-1-t1"));
            assertEquals(List.of("mr-run-1-t2"), List.copyOf(retained.keySet()));
            ModelRequest summary = adapter.requests.stream().filter(request -> request.id().startsWith("compact-"))
                    .findFirst().orElseThrow();
            assertTrue(text(summary.input().messages().getFirst()).contains("开始。"));
            assertFalse(text(summary.input().messages().getFirst()).contains("原共享内容"));
        }
    }

    /**
     * 新 Run 的刷新抛出异常时，从有效历史复用原文并记录实际回退版本。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void fallsBackToVisibleHistoryWhenNewRunRefreshFails() throws Exception {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            var first = fixture.startRun("开始", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            ModelInput original = savedInput(fixture, "mr-run-1-t1");
            publishContentChange(store, session);
            fixture.configureTask(new StoreMaintainer(store, fixture.store()) {

                /**
                 * 模拟刷新尚未返回结果便失败。
                 *
                 * @param sessionId 需要刷新快照的会话
                 * @param maxWait 最长等待时间
                 * @return 调用总是抛出异常
                 * @throws IllegalStateException 模拟 Task 存储读取失败
                 */
                @Override
                public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
                    throw new IllegalStateException("模拟 Task 快照读取失败");
                }
            }, Duration.ZERO);
            var next = fixture.startRun("继续", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            assertPrefix(original, savedInput(fixture, "mr-run-2-t1"));
            var injections = fixture.history().readTaskContextInjections(session.id(), Optional.empty());
            assertEquals(List.of("mr-run-1-t1"), List.copyOf(injections.keySet()));
            TaskContextWait wait = fixture.history().readSnapshot(session.id()).orElseThrow().timelineEvents()
                    .taskWaits().stream().filter(entry -> entry.runId().equals(next.run().id())).findFirst()
                    .orElseThrow();
            assertEquals(WaitOutcome.FAILED, wait.outcome());
            assertEquals(1L, wait.taskVersionUsed());
            assertEquals(1L, wait.taskContentVersionUsed());
        }
    }

    /**
     * 摘要覆盖旧 Turn 后保留较新的自动快照，下一 Run 复用该位置。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void reusesVersionWhenItsInjectionSurvivesCompaction() throws Exception {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            var first = fixture.startRun("开始", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            publishContentChange(store, session);

            var second = fixture.startRun("加载新版", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(second.execution()));
            fixture.complete(second.run().id());
            var summary = new ContextSummary(session.id(), Optional.empty(), "mr-run-1-t1", "旧历史摘要",
                    SummaryAppendix.EMPTY);
            assertTrue(fixture.database().contextSummaryStore().publish(summary, Optional.empty()));

            var third = fixture.startRun("重放保留的新版", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(third.execution()));
            var injections = fixture.history().readTaskContextInjections(session.id(), Optional.empty());
            assertEquals(List.of("mr-run-1-t1", "mr-run-2-t1"), List.copyOf(injections.keySet()));
            List<Message> messages = savedInput(fixture, "mr-run-3-t1").messages();
            assertTrue(text(messages.getFirst()).contains("旧历史摘要"));
            assertEquals(injections.lastEntry().getValue().message(), messages.get(1));
            assertFalse(messages.contains(injections.firstEntry().getValue().message()));
        }
    }

    /**
     * 以 J1 的四个版本号复现跨 Run 组装，检查历史目录仅在原请求中可见，
     * 并保留内容与目录标记相似的用户消息。
     *
     * @throws Exception 保存版本或执行固定回复失败
     */
    @Test
    void r20KeepsOnlyVersion38AndPreservesOriginalRequests() throws Exception {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            String quoted = "【Harness Task 自动快照】用户在讨论目录格式";
            var run = fixture.startRun(quoted, 8);
            Session session = run.session();
            SqliteTaskStore store = fixture.database().taskStore();
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            for (int version = 2; version <= 38; version++) {
                store.updateDefinition(session.taskId(), new TaskDefinition("版本目标 " + version, List.of()));
                if (version < 32 || version % 2 != 0) {
                    continue;
                }
                assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
                fixture.complete(run.run().id());
                if (version < 38) {
                    run = fixture.startRun("继续", 8);
                }
            }
            var injections = fixture.history().readTaskContextInjections(session.id(), Optional.empty());
            assertEquals(List.of(32L, 34L, 36L, 38L),
                    injections.values().stream().map(TaskContextSnapshot::version).toList());
            List<Message> latest = savedInput(fixture, "mr-run-4-t1").messages();
            for (var entry : injections.entrySet()) {
                var original = savedInput(fixture, entry.getKey());
                assertTrue(original.messages().contains(entry.getValue().message()));
                assertEquals(entry.getValue().version() == 38, latest.contains(entry.getValue().message()));
            }
            assertTrue(latest.stream().anyMatch(message -> message.role() == Message.Role.USER
                    && text(message).equals(quoted)));
        }
    }

    /**
     * 搜索以调用所属 Turn 的已存目录为准，即便普通续轮已经收到新版本提醒。
     * 下一次成功摘要覆盖搜索批次后，旧页仅能在原请求和原工具记录中回放。
     *
     * @throws Exception 运行脚本、发布版本或压缩边界写入失败
     */
    @Test
    void searchUsesPersistedDirectoryAndRetainsItsPageUntilCovered() throws Exception {
        var searchCall = new ToolCallBlock("search", TaskToolNames.SEARCH_TASK_MEMORY,
                JsonNodeFactory.instance.objectNode().put("query", "共享"));
        var searchReply = new Success(new Message(Message.Role.ASSISTANT, List.of(searchCall), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
        var script = new ScriptedModelAdapter(Map.of(
                "mr-run-1-t1", List.of(readReply(2, "shared", "共享")),
                "mr-run-1-t2", List.of(searchReply)), textReply("完成"));
        try (ContextExecutionFixture fixture = fixture(script)) {
            var first = fixture.startRun("查看规则", 8);
            Session session = first.session();
            SqliteTaskStore store = fixture.database().taskStore();
            publishMemory(store, session, "原共享正文", "原局部正文", "另一个工作区");
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            fixture.useAdapter(new PublishingAdapter(script, List.of(() -> changeMemoryScope(store, session))));
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(first.execution()));
            fixture.complete(first.run().id());
            assertEquals(2, fixture.store().readTaskDirectoryVersion("mr-run-1-t2").orElseThrow());
            var result = fixture.history().readToolResult("call-run-1-t2-b0").orElseThrow();
            assertEquals(ToolResult.Status.SUCCESS, result.status());
            assertTrue(result.output().contains("版本 2"), result.output());
            assertTrue(result.output().contains("- [共享] 核对共享规则时读"), result.output());
            ModelInput observed = savedInput(fixture, "mr-run-1-t3");
            Message page = observed.messages().stream().filter(message -> message.content().stream().anyMatch(
                    block -> block instanceof ToolResultContent content && content.content().contains(result.output())))
                    .findFirst().orElseThrow();
            var summaries = fixture.database().contextSummaryStore();
            assertTrue(summaries.publish(new ContextSummary(session.id(), Optional.empty(), "mr-run-1-t1",
                    "只覆盖第一批工具", SummaryAppendix.EMPTY), Optional.empty()));
            var next = fixture.startRun("继续", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            fixture.complete(next.run().id());
            assertTrue(savedInput(fixture, "mr-run-2-t1").messages().contains(page));
            assertTrue(summaries.publish(new ContextSummary(session.id(), Optional.empty(), "mr-run-1-t2",
                    "已读 V2 共享规则", SummaryAppendix.EMPTY), Optional.of("mr-run-1-t1")));
            var last = fixture.startRun("重新装入", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(last.execution()));
            assertFalse(savedInput(fixture, "mr-run-3-t1").messages().contains(page));
            assertEquals(observed, savedInput(fixture, "mr-run-1-t3"));
        }
    }

    /**
     * 在已提交摘要、尚未提交补注入 Turn 的状态重开 SQLite。
     * 第一次刷新失败时缺少完整快照，下一次新请求重新刷新并注入。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void retriesTaskLoadAfterRestartWithNoVisibleSnapshot() throws Exception {
        ScriptedModelAdapter initial = new ScriptedModelAdapter(Map.of(), textReply("第一条回复"));
        try (ContextExecutionFixture fixture = fixture(initial)) {
            var run = fixture.startRun("起始请求", 8);
            String sessionId = run.session().id();
            fixture.configureTask(new StoreMaintainer(fixture.database().taskStore(), fixture.store()),
                    Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(run.execution()));
            fixture.appendUserMessage("补充请求");
            assertTrue(fixture.database().contextSummaryStore().publish(
                    new ContextSummary(sessionId, Optional.empty(), "mr-run-1-t1", "已提交摘要", SummaryAppendix.EMPTY),
                    Optional.empty()));
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t2").isEmpty());
            fixture.reopen(new ScriptedModelAdapter(Map.of(
                    "mr-run-1-t2", List.of(readReply(2, "shared", "共享"))), textReply("完成")));
            AtomicInteger refreshes = new AtomicInteger();
            fixture.configureTask(new StoreMaintainer(fixture.database().taskStore(), fixture.store()) {

                /**
                 * 重启后的第一次刷新返回失败，后续从重新打开的存储读取快照。
                 *
                 * @param id 当前会话 ID
                 * @param maxWait 最长等待时间
                 * @return 本次刷新结果
                 */
                @Override
                public ContextRefresh refreshForContext(String id, Duration maxWait) {
                    if (refreshes.getAndIncrement() == 0) {
                        return new ContextRefresh(run.session().taskId(), 2, WaitOutcome.FAILED, Optional.empty());
                    }
                    return super.refreshForContext(id, maxWait);
                }
            }, Duration.ZERO);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(fixture.execution(run.run().id(), 8)));
            var saved = fixture.history().readTaskContextInjections(sessionId, Optional.of("mr-run-1-t1"));
            assertEquals(List.of("mr-run-1-t3"), List.copyOf(saved.keySet()));
            assertEquals(2, refreshes.get());
            var waits = fixture.history().readSnapshot(sessionId).orElseThrow().timelineEvents().taskWaits();
            assertEquals(TaskWaitTrigger.CONTEXT_RELOAD, waits.get(1).trigger());
            assertEquals(WaitOutcome.FAILED, waits.get(1).outcome());
            assertNull(waits.get(1).taskVersionUsed());
            assertEquals(1L, waits.get(2).taskVersionUsed());
            assertEquals(List.of("上下文摘要:\n已提交摘要", "补充请求"),
                    savedInput(fixture, "mr-run-1-t2").messages().stream().map(TaskMemoryContextTest::text).toList());
        }
    }

    /**
     * 过大的 Task 快照参与窗口估算，使组装后的请求在提交 Turn 前中止。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void keepsInjectionUncommittedWhenAssemblyExceedsWindow() throws Exception {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            var run = fixture.startRun("开始", 8);
            Session session = run.session();
            SqliteTaskStore store = fixture.database().taskStore();
            store.updateDefinition(session.taskId(), new TaskDefinition("大".repeat(30_000), List.of()));
            fixture.configureTask(new StoreMaintainer(store, fixture.store()), Duration.ZERO);
            var pending = fixture.store().readPendingExecutorMessages(run.run().id());
            int beforeTask = fixture.estimate(run.execution(), pending, fixture.limits()).estimatedInputTokens();
            fixture.applyLimits(new ContextAssembler.Limits(beforeTask + 1000, beforeTask + 500, 4000));

            assertEquals(StopReason.ABORTED,
                    fixture.advance(fixture.execution(run.run().id(), run.execution().replyLimit())));
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t1").isEmpty());
            assertTrue(fixture.history().readTaskContextInjections(session.id(), Optional.empty()).isEmpty());
            var history = fixture.history().readHistory(session.id()).orElseThrow();
            assertTrue(history.turns().isEmpty());
            assertTrue(history.messages().getFirst().value().includedModelRequestId().isEmpty());
        }
    }

    /**
     * 已登记注入的 Turn 即使没有正式回复，也在原位置重放快照和用户要求。
     *
     * @throws Exception 测试 Run 推进失败
     */
    @Test
    void replaysCommittedInjectionWhenTurnHasNoReply() throws Exception {
        var script = new ScriptedModelAdapter(Map.of("mr-run-1-t1", List.of(
                new Failure(FailureKind.REQUEST_FAILED, false, "调用失败", Optional.empty()))), textReply("完成"));
        try (ContextExecutionFixture fixture = fixture(script)) {
            var failed = fixture.startRun("第一次要求", 8);
            fixture.configureTask(new StoreMaintainer(fixture.database().taskStore(), fixture.store()),
                    Duration.ZERO);
            assertEquals(StopReason.ABORTED, fixture.advance(failed.execution()));
            assertTrue(fixture.store().readTurnProgress("mr-run-1-t1").orElseThrow().reply().isEmpty());

            var next = fixture.startRun("新的要求", 8);
            assertEquals(StopReason.FINAL_REPLY, fixture.advance(next.execution()));
            assertPrefix(savedInput(fixture, "mr-run-1-t1"), savedInput(fixture, "mr-run-2-t1"));
            var saved = fixture.history().readTaskContextInjections(failed.session().id(), Optional.empty());
            assertEquals(List.of("mr-run-1-t1"), List.copyOf(saved.keySet()));
        }
    }

    /**
     * 引用未发布版本时，注入定位写入失败，Executor Turn 和消息纳入关系一起回滚。
     */
    @Test
    void rollsBackTurnWhenInjectionCannotBeSaved() {
        try (ContextExecutionFixture fixture = fixture(new ScriptedModelAdapter(Map.of(), textReply("完成")))) {
            var run = fixture.startRun("开始", 8);
            String taskId = run.session().taskId();
            var pending = fixture.store().readPendingExecutorMessages(run.run().id());
            var base = fixture.estimate(run.execution(), pending, fixture.limits()).input();
            var snapshot = TaskContextSnapshot.render(fixture.database().taskStore().findLatest(taskId).orElseThrow(),
                    run.session().workspace());
            List<Message> messages = new ArrayList<>(base.messages());
            messages.addFirst(snapshot.message());
            var input = new ModelInput(base.options(), base.systemInstructions(), messages, base.tools());
            var request = new ModelRequest("mr-run-1-t1", run.run().id(), Optional.empty(), 1, input);
            List<String> included = pending.stream().map(SessionMessage::id).toList();

            var invalid = new TaskContextSnapshot.Injection(taskId, snapshot.version() + 1, 0, true);
            assertThrows(IllegalStateException.class, () -> fixture.store().saveExecutorTurn(request, included,
                    Optional.empty(), Optional.of(invalid)));
            assertTrue(fixture.store().readTurnProgress(request.id()).isEmpty());
            assertEquals(pending, fixture.store().readPendingExecutorMessages(run.run().id()));
            assertTrue(fixture.history().readTaskContextInjections(run.session().id(), Optional.empty()).isEmpty());

            var valid = new TaskContextSnapshot.Injection(taskId, snapshot.version(), 0, true);
            fixture.store().saveExecutorTurn(request, included, Optional.empty(), Optional.of(valid));
            assertEquals(snapshot, fixture.history().readTaskContextInjections(run.session().id(), Optional.empty())
                    .get(request.id()));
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
     * 读取正式提交的指定 Turn 输入。
     *
     * @param fixture 当前 SQLite 和 Runtime 测试设施
     * @param requestId 待读取的 Turn ID
     * @return 该 Turn 保存的完整模型输入
     */
    private static ModelInput savedInput(ContextExecutionFixture fixture, String requestId) {
        return fixture.store().readTurnProgress(requestId).orElseThrow().request().input();
    }

    /**
     * 比较同一路由和摘要边界下两次请求的系统指令、配置和消息前缀。
     *
     * @param earlier 上一次实际保存的模型输入
     * @param later 后续 Run 保存的模型输入
     */
    private static void assertPrefix(ModelInput earlier, ModelInput later) {
        assertEquals(earlier.systemInstructions(), later.systemInstructions());
        assertEquals(earlier.options(), later.options());
        assertEquals(earlier.tools(), later.tools());
        assertEquals(earlier.messages(), later.messages().subList(0, earlier.messages().size()));
    }

    /**
     * 读取单块文本消息正文。
     *
     * @param message 自动快照、用户要求、待处理提示或摘要消息
     * @return 消息的正文
     */
    private static String text(Message message) {
        return ((TextBlock) message.content().getFirst()).text();
    }

    /**
     * 发布一版删除当前条目并将旧共享条目移到另一个 Workspace 的快照。
     *
     * @param store 负责发布不可变快照的存储
     * @param session 原先可见共享条目的会话
     */
    private void changeMemoryScope(SqliteTaskStore store, Session session) {
        TaskSnapshot base = store.findLatest(session.taskId()).orElseThrow();
        List<MemoryEdit> edits = List.of(
                MemoryEdit.remove("当前", Scope.of(session.workspace()), "条目已过期", List.of(1L), List.of()),
                MemoryEdit.remove("共享", Scope.shared(), "改为局部记忆", List.of(1L), List.of()),
                MemoryEdit.add("共享", Scope.of(folder.resolve("other-workspace")), "检查其他工作区时读", "原先共享正文", List.of(1L),
                        List.of()));
        store.publish(new Publication(session.taskId(), base.version(), TaskMemoryEditor.apply(base.memory(), edits),
                edits, List.of(), List.of(), List.of(), "调整记忆作用域")).orElseThrow();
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
                new MemoryItem("共享", Scope.shared(), "核对共享规则时读", shared, List.of(1L)),
                new MemoryItem("当前", Scope.of(session.workspace()), "操作当前工作区时读", current, List.of(1L)),
                new MemoryItem("其他", Scope.of(folder.resolve("other-workspace")), "检查其他工作区时读", other, List.of(1L)));
        List<MemoryEdit> edits = memory.stream()
                .map(item -> MemoryEdit.add(item.topic(), item.scope(), item.readWhen(), item.text(),
                        item.evidenceSequences(),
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
        MemoryItem added = new MemoryItem("运行中", Scope.shared(), "核对执行进度时读", "内容更新", List.of(2L));
        List<MemoryItem> memory = new ArrayList<>(current.memory());
        memory.add(added);
        store.publish(new Publication(session.taskId(), current.version(), memory,
                List.of(MemoryEdit.add("运行中", Scope.shared(), added.readWhen(), added.text(), List.of(2L), List.of())),
                List.of(),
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
                List.of(new HistoryRange(session.id(), 0, latest)), 1, 200).getFirst();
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
     * 构造已知主题的精读请求。
     *
     * @param version 读取的已发布版本
     * @param scope 目标作用域
     * @param topic 完整主题
     * @return 固定模型的工具调用回复
     */
    private static Success readReply(long version, String scope, String topic) {
        var args = JsonNodeFactory.instance.objectNode().put("version", version).put("scope", scope).put("topic",
                topic);
        return new Success(new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("read", TaskToolNames.READ_TASK_MEMORY, args)),
                Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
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

        /** 发送到脚本适配器的原请求，用于核对重试与摘要输入。 */
        private final List<ModelRequest> requests = new ArrayList<>();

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
            requests.add(request);
            AttemptResult result = delegate.complete(request, attemptNumber, onUpdate);
            int next = index.getAndIncrement();
            if (next < actions.size()) {
                actions.get(next).run();
            }
            return result;
        }
    }
}
