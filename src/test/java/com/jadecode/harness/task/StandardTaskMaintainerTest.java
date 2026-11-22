package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteHistoryReader;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.storage.SqliteVerificationStore;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutSummary;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 核对 rollout 分组、失败组重试、迟到证据合并、用户编辑冲突和有限等待。
 */
class StandardTaskMaintainerTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 新证据按 turn 装入并按窗口拆分，整段可放下时保持单组。
     */
    @Test
    void groupsRolloutByCompleteTurnsAndPublishesAllSuccessfulGroups() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 4, "第 ");
            TaskMaintenanceSettings settings = fixture.settings(1);
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            StandardTaskMaintainer maintainer = fixture.maintainer(settings, extractor, Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            List<RolloutRequest> requests = fixture.store().readRolloutRequests(seed.session().taskId());
            assertTrue(requests.size() > 1);
            assertEquals(requests.size(), snapshot.memory().size());
            assertEquals(1, snapshot.coveredHistory().size());
            assertTrue(extractor.requests().size() >= requests.size());
        }
    }

    /**
     * 中间组提炼失败时其他组照常发布，重开 SQLite 后只重试失败组。
     */
    @Test
    void failedMiddleGroupRetriesAfterReopenWhileOthersPublish() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 4, "第 ");
            List<RolloutRequest> requests = fixture.store().registerRolloutGroups(seed.session().id(),
                    groups(seed.session().id(), 8));
            assertEquals(4, requests.size());
            FakeExtractor failing = new FakeExtractor(request -> {
                if (request.range().afterEvidenceSequence() == 2) {
                    return Optional.empty();
                }
                return Optional.of(summary(request, "组"));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), failing, Runnable::run);
            TaskSnapshot published = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(3, published.memory().size());
            assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2),
                    new HistoryRange(seed.session().id(), 4, 8)), published.coveredHistory());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).requests().size());
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            String taskId = reopened.store().findSessionsByTask("task-1").getFirst().taskId();
            FakeExtractor succeeding = new FakeExtractor(
                    request -> Optional.of(summary(request, "补偿")));
            StandardTaskMaintainer maintainer = reopened.maintainer(reopened.settings(100000), succeeding,
                    Runnable::run);
            TaskSnapshot completed = maintainer.maintain(taskId).toCompletableFuture().get();
            assertEquals(List.of(new HistoryRange("session-1", 0, 8)), completed.coveredHistory());
            assertEquals(4, completed.memory().size());
            assertTrue(reopened.store().readPendingMaintenance(taskId).requests().isEmpty());
        }
    }

    /**
     * 较旧摘要晚到时跳过同主题旧状态，独立事实按自己的主题和证据保存。
     */
    @Test
    void lateOlderSummaryKeepsNewerConclusionAndIndependentFinding() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed older = fixture.seedSession("session-older", 1, "旧 ");
            RolloutRequest olderRequest = fixture.store().registerRolloutGroups(older.session().id(),
                    List.of(new HistoryRange(older.session().id(), 0, 2))).getFirst();
            Seed newer = fixture.seedSession("session-newer", older.session().taskId(), 1, "新 ");
            RolloutRequest newerRequest = fixture.store().registerRolloutGroups(newer.session().id(),
                    List.of(new HistoryRange(newer.session().id(), 0, 4))).getFirst();
            long newerEvidence = newer.latestEvidence();
            fixture.store().publish(new Publication(older.session().taskId(), 1,
                    List.of(new MemoryItem("状态", Scope.shared(), "完成", List.of(newerEvidence))),
                    List.of(newerRequest.id()), List.of(), "发布较新结论")).orElseThrow();
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(new RolloutSummary(request.id(),
                    List.of(new MemoryItem("状态", Scope.shared(), "发送失败",
                            List.of(request.range().throughEvidenceSequence())),
                            new MemoryItem("排查", Scope.shared(), "测试环境必须固定发件人地址",
                                    List.of(request.range().throughEvidenceSequence()))))));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(older.session().taskId()).toCompletableFuture().get();
            MemoryItem status = snapshot.memory().stream()
                    .filter(item -> item.topic().equals("状态")).findFirst().orElseThrow();
            assertEquals("完成", status.text());
            assertEquals(List.of(newerEvidence), status.evidenceSequences());
            MemoryItem finding = snapshot.memory().stream()
                    .filter(item -> item.topic().equals("排查")).findFirst().orElseThrow();
            assertEquals("测试环境必须固定发件人地址", finding.text());
            assertEquals(List.of(older.latestEvidence()), finding.evidenceSequences());
            assertTrue(snapshot.memory().stream().noneMatch(item -> item.text().contains("发送失败")));
            assertTrue(snapshot.memory().stream().noneMatch(item -> item.text().contains("补充（较早证据")));
            assertTrue(fixture.store().readRolloutRequests(older.session().taskId()).stream()
                    .anyMatch(request -> request.id().equals(olderRequest.id()) && request.completed()));
        }
    }

    /**
     * 整理期间用户修改约束时，后台基于新版重新合并并保留用户编辑。
     */
    @Test
    void userDefinitionEditDuringMaintenanceIsPreserved() throws Exception {
        Executor pool = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)));
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FakeExtractor extractor = new FakeExtractor(request -> {
                try {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
                return Optional.of(summary(request, "进展"));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, pool);
            CompletableFuture<TaskSnapshot> future = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            fixture.store().updateDefinition(seed.session().taskId(),
                    new TaskDefinition("用户新目标", List.of("用户新约束")));
            release.countDown();
            TaskSnapshot snapshot = future.get(5, TimeUnit.SECONDS);
            assertEquals("用户新目标", snapshot.definition().goal());
            assertEquals(List.of("用户新约束"), snapshot.definition().constraints());
            assertEquals(1, snapshot.memory().size());
            assertEquals(3, snapshot.version());
        } finally {
            ((java.util.concurrent.ExecutorService) pool).shutdownNow();
        }
    }

    /**
     * 等待超时先返回已发布版本，后台完成后可读取新版本。
     */
    @Test
    void refreshTimeoutReturnsPublishedVersionWhileMaintenanceContinues() throws Exception {
        Executor pool = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)));
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FakeExtractor extractor = new FakeExtractor(request -> {
                try {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
                return Optional.of(summary(request, "进展"));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, pool);
            CompletableFuture<TaskSnapshot> future = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Optional<TaskSnapshot> timedOut = maintainer.refreshForContext(seed.session().id(),
                    Duration.ofMillis(50));
            assertEquals(1, timedOut.orElseThrow().version());
            release.countDown();
            future.get(5, TimeUnit.SECONDS);
            assertEquals(2, maintainer.readForSession(seed.session().id()).orElseThrow().version());
        } finally {
            ((java.util.concurrent.ExecutorService) pool).shutdownNow();
        }
    }

    /**
     * 终态提交后尚未登记区间时，下一轮维护先补登记再发布。
     */
    @Test
    void catchUpRegistersTerminalEvidenceBeforeMaintenance() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 2, "第 ");
            fixture.executions().tryCompleteRun(seed.runId());
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(1, fixture.store().readRolloutRequests(seed.session().taskId()).size());
            assertTrue(!snapshot.coveredHistory().isEmpty());
            assertTrue(snapshot.memory().size() == 1);
        }
    }

    /**
     * 提炼成功但没有新增事实时仍把区间计入覆盖。
     */
    @Test
    void successfulEmptySummaryStillAdvancesCoverage() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            RolloutRequest request = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2))).getFirst();
            FakeExtractor extractor = new FakeExtractor(
                    ignored -> Optional.of(new RolloutSummary(request.id(), List.of())));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertTrue(snapshot.memory().isEmpty());
            assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2)), snapshot.coveredHistory());
            assertTrue(fixture.store().readPendingMaintenance(seed.session().taskId()).requests().isEmpty());
        }
    }

    /**
     * 补登记其他 Session 的遗漏区间后，当前 Session 可以读取已发布进展。
     */
    @Test
    void catchUpOtherSessionPublishesProgressReadableByCurrentSession() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed first = fixture.seedSession("session-a", 1, "A ");
            Seed second = fixture.seedSession("session-b", first.session().taskId(), 1, "B ");
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(new RolloutSummary(request.id(),
                    List.of(new MemoryItem("进展-" + request.range().sessionId(), Scope.shared(),
                            "完成", List.of(request.range().throughEvidenceSequence()))))));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    Runnable::run);
            Optional<TaskSnapshot> snapshot = maintainer.refreshForContext(second.session().id(),
                    Duration.ofSeconds(1));
            assertTrue(snapshot.isPresent());
            List<String> topics = snapshot.orElseThrow().memory().stream().map(MemoryItem::topic).toList();
            assertTrue(topics.contains("进展-" + first.session().id()));
            assertTrue(topics.contains("进展-" + second.session().id()));
            assertEquals(snapshot, maintainer.readForSession(second.session().id()));
        }
    }

    /**
     * 已发布主题增长后，已登记组仍按固定主题预算提炼并发布。
     */
    @Test
    void existingTopicBudgetKeepsRegisteredGroupExtractable() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            // 232 tokens 是裁剪已有主题后接近上限的窗口；未裁剪的 50 个主题会超出该窗口
            TaskMaintenanceSettings settings = new TaskMaintenanceSettings(Duration.ofSeconds(2), 1, 232, 4000,
                    512, 30, 20, "提炼 Task 记忆。", options());
            FakeExtractor failing = new FakeExtractor(ignored -> Optional.empty());
            fixture.maintainer(settings, failing, Runnable::run).maintain(seed.session().taskId())
                    .toCompletableFuture().get();
            List<RolloutRequest> pending = fixture.store().readPendingMaintenance(seed.session().taskId())
                    .requests();
            assertEquals(1, pending.size());
            String requestId = pending.getFirst().id();
            TaskSnapshot base = fixture.store().findLatest(seed.session().taskId()).orElseThrow();
            List<MemoryItem> topics = java.util.stream.IntStream.range(0, 50)
                    .mapToObj(index -> new MemoryItem("主题" + index, Scope.shared(), "内容" + index,
                            List.of(1L)))
                    .toList();
            fixture.store().publish(new Publication(seed.session().taskId(), base.version(), topics, List.of(),
                    List.of(), "发布大量主题")).orElseThrow();
            ObjectNode root = JsonNodeFactory.instance.objectNode();
            ArrayNode items = root.putArray("items");
            ObjectNode item = items.addObject();
            item.put("topic", "新事实");
            item.put("scope", "shared");
            item.put("text", "完成");
            item.putArray("evidenceSequences").add(2);
            ToolCallBlock call = new ToolCallBlock("provider-record", TaskRolloutPrompts.RECORD_TOOL, root);
            Success reply = new Success(new Message(Message.Role.ASSISTANT, List.of(call), Optional.empty()),
                    Optional.empty(), Optional.empty());
            StandardTaskMemoryExtractor extractor = new StandardTaskMemoryExtractor(
                    new ScriptedModelAdapter(Map.of("task-" + requestId, List.of(reply)), textReply()), settings);
            TaskSnapshot snapshot = fixture.maintainer(settings, extractor, Runnable::run)
                    .maintain(seed.session().taskId()).toCompletableFuture().get();
            assertTrue(snapshot.memory().stream().anyMatch(entry -> entry.topic().equals("新事实")));
            assertTrue(fixture.store().readPendingMaintenance(seed.session().taskId()).requests().isEmpty());
            assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2)), snapshot.coveredHistory());
        }
    }

    /**
     * 构造连续的证据组。
     *
     * @param sessionId 会话 ID
     * @param through 上界
     * @return 每两个证据一条的组
     */
    private static List<HistoryRange> groups(String sessionId, long through) {
        java.util.List<HistoryRange> groups = new java.util.ArrayList<>();
        for (long after = 0; after < through; after += 2) {
            groups.add(new HistoryRange(sessionId, after, after + 2));
        }
        return List.copyOf(groups);
    }

    /**
     * 生成一条包含请求区间证据的摘要。
     *
     * @param request 请求
     * @param prefix 主题前缀
     * @return 摘要
     */
    private static RolloutSummary summary(RolloutRequest request, String prefix) {
        return new RolloutSummary(request.id(), List.of(new MemoryItem(prefix + "-" + request.id(),
                Scope.shared(), "完成 " + request.range().throughEvidenceSequence(),
                List.of(request.range().throughEvidenceSequence()))));
    }

    /** 测试数据库与存储。 */
    private static final class Fixture implements AutoCloseable {

        /** 数据库文件。 */
        private final Path databaseFile;

        /** 临时根目录。 */
        private final Path folder;

        /** 当前数据库。 */
        private SqliteDatabase database;

        /** Task 存储。 */
        private SqliteTaskStore store;

        /** 执行存储。 */
        private SqliteExecutionStore executions;

        /** 历史读取器。 */
        private SqliteHistoryReader history;

        /** 验收存储。 */
        private SqliteVerificationStore verifications;

        /**
         * 打开测试数据库。
         *
         * @param folder 临时目录
         * @throws Exception 创建目录失败
         */
        private Fixture(Path folder) throws Exception {
            this(folder, false);
        }

        /**
         * 打开测试数据库，可选择沿用已存在的文件。
         *
         * @param folder 临时目录
         * @param reopen 是否沿用已有数据库文件
         * @throws Exception 创建目录失败
         */
        private Fixture(Path folder, boolean reopen) throws Exception {
            this.folder = folder;
            Files.createDirectories(folder);
            this.databaseFile = folder.resolve("store.db");
            open();
        }

        /**
         * 打开数据库与存储。
         */
        private void open() {
            database = SqliteDatabase.open(databaseFile);
            store = database.taskStore();
            executions = database.executionStore();
            history = database.historyReader();
            verifications = database.verificationStore();
        }

        /**
         * 创建一个已绑定新 Task 的 Session，并写入指定文本轮数。
         *
         * @param workspaceName 工作目录名
         * @param turns 轮数
         * @param prefix 助手正文前缀
         * @return 种子数据
         * @throws Exception 创建工作目录失败
         */
        private Seed seedSession(String workspaceName, int turns, String prefix) throws Exception {
            return seedSession(workspaceName, null, turns, prefix);
        }

        /**
         * 创建一个绑定指定已有 Task 的 Session，并写入指定文本轮数。
         *
         * @param workspaceName 工作目录名
         * @param taskId 已有 Task ID，空值表示新建 Task
         * @param turns 轮数
         * @param prefix 助手正文前缀
         * @return 种子数据
         * @throws Exception 创建工作目录失败
         */
        private Seed seedSession(String workspaceName, String taskId, int turns, String prefix) throws Exception {
            Path workspace = folder.resolve(workspaceName);
            Files.createDirectories(workspace);
            Session session = taskId == null
                    ? store.createSession(workspace, new NewTask(new TaskDefinition("测试目标", List.of("测试约束"))))
                    : store.createSession(workspace, new TaskStore.ExistingTask(taskId));
            MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                    "开始工作。", 32);
            String runId = first.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
            for (int turn = 1; turn <= turns; turn++) {
                List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
                String requestId = "mr-" + runId + "-t" + turn;
                ModelInput input = new ModelInput(options(), "固定输入", List.of(), List.of());
                executions.saveExecutorModelRequest(new ModelRequest(requestId, runId, Optional.empty(), turn, input),
                        pending.stream().map(SessionMessage::id).toList(), Optional.empty());
                StoredModelReply reply = new StoredModelReply("reply-" + runId + "-t" + turn, requestId,
                        new Message(Message.Role.ASSISTANT, List.of(new TextBlock(prefix + turn + " 轮。")),
                                Optional.empty()),
                        List.of());
                executions.saveModelReply(reply, Optional.empty());
                if (turn < turns) {
                    executions.acceptUserMessage(session.id(), "request-" + (turn + 1),
                            "继续第 " + (turn + 1) + " 轮。", 32);
                }
            }
            executions.tryCompleteRun(runId);
            return new Seed(session, runId, store.readRolloutState(session.id()).latestEvidenceSequence());
        }

        /**
         * 创建维护器。
         *
         * @param settings 维护配置
         * @param extractor 提炼器
         * @param executor 执行器
         * @return 维护器
         */
        private StandardTaskMaintainer maintainer(TaskMaintenanceSettings settings, TaskMemoryExtractor extractor,
                Executor executor) {
            return new StandardTaskMaintainer(store, executions, history, verifications, extractor, settings,
                    executor);
        }

        /**
         * 构造维护配置。
         *
         * @param window 提炼输入窗口
         * @return 配置
         */
        private TaskMaintenanceSettings settings(int window) {
            return new TaskMaintenanceSettings(Duration.ofSeconds(2), 1, window, 4000, 512, 200, 20,
                    "提炼 Task 记忆。", options());
        }

        /**
         * 返回 Task 存储。
         *
         * @return Task 存储
         */
        private SqliteTaskStore store() {
            return store;
        }

        /**
         * 返回执行存储。
         *
         * @return 执行存储
         */
        private SqliteExecutionStore executions() {
            return executions;
        }

        /**
         * 关闭数据库。
         */
        @Override
        public void close() {
            database.close();
        }
    }

    /** 测试种子数据。 */
    private record Seed(Session session, String runId, long latestEvidence) {
    }

    /** 可配置行为的提炼器。 */
    private static final class FakeExtractor implements TaskMemoryExtractor {

        /** 请求处理逻辑。 */
        private final Function<RolloutRequest, Optional<RolloutSummary>> handler;

        /** 已收到的请求。 */
        private final List<RolloutRequest> requests = new java.util.ArrayList<>();

        /**
         * 创建提炼器。
         *
         * @param handler 请求处理逻辑
         */
        private FakeExtractor(Function<RolloutRequest, Optional<RolloutSummary>> handler) {
            this.handler = handler;
        }

        /**
         * 记录并处理请求。
         *
         * @param request 请求
         * @param context 提炼材料
         * @return 处理结果
         */
        @Override
        public Optional<RolloutSummary> summarize(RolloutRequest request, RolloutContext context) {
            requests.add(request);
            return handler.apply(request);
        }

        /**
         * 返回已收到的请求。
         *
         * @return 请求列表
         */
        private List<RolloutRequest> requests() {
            return List.copyOf(requests);
        }
    }

    /**
     * 构造默认文本回复。
     *
     * @return 成功结果
     */
    private static Success textReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("默认回复")),
                Optional.empty()), Optional.empty(), Optional.empty());
    }

    /**
     * 返回测试模型配置。
     *
     * @return 模型配置
     */
    private static ModelInput.Options options() {
        return new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512);
    }
}
