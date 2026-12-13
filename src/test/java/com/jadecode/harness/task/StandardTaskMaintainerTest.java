package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelCalls;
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
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteHistoryReader;
import com.jadecode.harness.storage.SqliteTaskStore;
import com.jadecode.harness.storage.SqliteVerificationStore;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskMaintenanceSettings.ExtractionSettings;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryFact;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolCall;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 用真实临时 SQLite 和固定提炼器/整理器核对 rollout 分组、摘要复用、版本发布、用户编辑冲突和有限等待。
 */
class StandardTaskMaintainerTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 新证据按 turn 装入并按窗口拆分，所有成功摘要由 Curator 整理后发布。
     */
    @Test
    void groupsRolloutByCompleteTurnsAndPublishesAllSuccessfulGroups() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 4, "第 ");
            TaskMaintenanceSettings settings = fixture.settings(1);
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            StandardTaskMaintainer maintainer = fixture.maintainer(settings, extractor, defaultCurator(),
                    Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            List<RolloutRequest> requests = fixture.store().readRolloutRequests(seed.session().taskId());
            assertTrue(requests.size() > 1);
            assertEquals(requests.size(), snapshot.memory().size());
            assertEquals(1, snapshot.coveredHistory().size());
            assertEquals(requests.size(), extractor.requests().size());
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
                    groups(seed.session().id(), 8), 1, 200);
            assertEquals(4, requests.size());
            FakeExtractor failing = new FakeExtractor(request -> {
                if (request.range().afterEvidenceSequence() == 2) {
                    return Optional.empty();
                }
                return Optional.of(summary(request, "组"));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), failing,
                    defaultCurator(), Runnable::run);
            TaskSnapshot published = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(3, published.memory().size());
            assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2),
                    new HistoryRange(seed.session().id(), 4, 8)), published.coveredHistory());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).requests().size());
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            String taskId = reopened.store().findSessionsByTask("task-1").getFirst().taskId();
            FakeExtractor succeeding = new FakeExtractor(request -> Optional.of(summary(request, "补偿")));
            StandardTaskMaintainer maintainer = reopened.maintainer(reopened.settings(100000), succeeding,
                    defaultCurator(), Runnable::run);
            TaskSnapshot completed = maintainer.maintain(taskId).toCompletableFuture().get();
            assertEquals(List.of(new HistoryRange("session-1", 0, 8)), completed.coveredHistory());
            assertEquals(4, completed.memory().size());
            assertTrue(reopened.store().readPendingMaintenance(taskId).requests().isEmpty());
            assertEquals(1, succeeding.requests().size());
        }
    }

    /**
     * 较旧摘要晚到时由 Curator 保留较新结论，独立事实按自己的主题和证据保存。
     */
    @Test
    void lateOlderSummaryKeepsNewerConclusionAndIndependentFinding() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed older = fixture.seedSession("session-older", 1, "旧 ");
            RolloutRequest olderRequest = fixture.store().registerRolloutGroups(older.session().id(),
                    List.of(new HistoryRange(older.session().id(), 0, 2)), 1, 200).getFirst();
            Seed newer = fixture.seedSession("session-newer", older.session().taskId(), 1, "新 ");
            RolloutRequest newerRequest = fixture.store().registerRolloutGroups(newer.session().id(),
                    List.of(new HistoryRange(newer.session().id(), 0, 4)), 1, 200).getFirst();
            long newerEvidence = newer.latestEvidence();
            MemoryItem newerStatus = new MemoryItem("状态", Scope.shared(), "核对进度时读", "完成", List.of(newerEvidence));
            fixture.store().saveRolloutSummary(newerRequest.id(), List.of(new MemoryFact(newerStatus.topic(),
                    newerStatus.scope(), newerStatus.text(), newerStatus.evidenceSequences())));
            fixture.store().publish(new Publication(older.session().taskId(), 1, List.of(newerStatus),
                    List.of(MemoryEdit.add("状态", Scope.shared(), "核对进度时读", "完成", List.of(newerEvidence), List.of())),
                    List.of(newerRequest.id()), List.of(), List.of(), "发布较新结论")).orElseThrow();
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(new RolloutSummary(request.id(),
                    List.of(new MemoryFact("状态", Scope.shared(), "发送失败",
                            List.of(request.range().throughEvidenceSequence())),
                            new MemoryFact("排查", Scope.shared(), "测试环境必须固定发件人地址",
                                    List.of(request.range().throughEvidenceSequence()))))));
            FakeCurator curator = new FakeCurator(context -> {
                String materialId = TaskMaterialIds.rollout(olderRequest.id());
                return Optional.of(new CurationSubmission(context.base().version(),
                        List.of(MemoryEdit.add("排查", Scope.shared(), "排查邮件发送时读", "测试环境必须固定发件人地址",
                                List.of(olderRequest.range().throughEvidenceSequence()), List.of(materialId))),
                        List.of(materialId)));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, curator,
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
            assertTrue(fixture.store().readRolloutRequests(older.session().taskId()).stream()
                    .anyMatch(request -> request.id().equals(olderRequest.id()) && request.completed()));
        }
    }

    /**
     * 整理期间用户修改定义时旧提案不发布，下一轮复用摘要并基于新版重新提交。
     */
    @Test
    void userDefinitionEditDuringCurationRejectsStaleProposalAndNextRoundReusesSummary() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            FakeCurator blocking = new FakeCurator(context -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
                return Optional.of(reviewAndAdd(context));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, blocking,
                    pool);
            CompletableFuture<TaskSnapshot> first = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            fixture.store().updateDefinition(seed.session().taskId(),
                    new TaskDefinition("用户新目标", List.of("用户新约束")));
            release.countDown();
            TaskSnapshot afterConflict = first.get(5, TimeUnit.SECONDS);
            assertEquals("用户新目标", afterConflict.definition().goal());
            assertTrue(afterConflict.memory().isEmpty());
            assertEquals(2, afterConflict.version());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).requests().size());
            StandardTaskMaintainer second = fixture.maintainer(fixture.settings(100000), extractor,
                    defaultCurator(), Runnable::run);
            TaskSnapshot published = second.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals("用户新目标", published.definition().goal());
            assertEquals(List.of("用户新约束"), published.definition().constraints());
            assertEquals(1, published.memory().size());
            assertEquals(3, published.version());
            assertEquals(1, extractor.requests().size());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 等待超时先返回已发布版本，后台完成后可读取新版本。
     */
    @Test
    void refreshTimeoutReturnsPublishedVersionWhileMaintenanceContinues() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            FakeCurator blocking = new FakeCurator(context -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
                return Optional.of(reviewAndAdd(context));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, blocking,
                    pool);
            CompletableFuture<TaskSnapshot> future = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            TaskMaintainer.ContextRefresh timedOut = maintainer.refreshForContext(seed.session().id(),
                    Duration.ofMillis(50));
            assertEquals(TaskMaintainer.WaitOutcome.TIMED_OUT, timedOut.outcome());
            assertTrue(timedOut.waitedMs() >= 50);
            assertEquals(1, timedOut.snapshot().orElseThrow().version());
            release.countDown();
            future.get(5, TimeUnit.SECONDS);
            assertEquals(2, maintainer.readForSession(seed.session().id()).orElseThrow().version());
            CountDownLatch drained = new CountDownLatch(1);
            pool.execute(drained::countDown);
            assertTrue(drained.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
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
                    defaultCurator(), Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(1, fixture.store().readRolloutRequests(seed.session().taskId()).size());
            assertFalse(snapshot.coveredHistory().isEmpty());
            assertEquals(1, snapshot.memory().size());
        }
    }

    /**
     * 提炼成功但没有新增事实时仍由 Curator 审阅并计入覆盖。
     */
    @Test
    void successfulEmptySummaryStillAdvancesCoverage() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            RolloutRequest request = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
            FakeExtractor extractor = new FakeExtractor(
                    ignored -> Optional.of(new RolloutSummary(request.id(), List.of())));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    defaultCurator(), Runnable::run);
            TaskSnapshot snapshot = maintainer.maintain(seed.session().taskId()).toCompletableFuture().get();
            assertTrue(snapshot.memory().isEmpty());
            assertEquals(List.of(new HistoryRange(seed.session().id(), 0, 2)), snapshot.coveredHistory());
            assertEquals(1, snapshot.contentVersion());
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
                    List.of(new MemoryFact("进展-" + request.range().sessionId(), Scope.shared(), "完成",
                            List.of(request.range().throughEvidenceSequence()))))));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    defaultCurator(), Runnable::run);
            TaskMaintainer.ContextRefresh refresh = maintainer.refreshForContext(second.session().id(),
                    Duration.ofSeconds(1));
            assertEquals(TaskMaintainer.WaitOutcome.ROUND_FINISHED, refresh.outcome());
            Optional<TaskSnapshot> snapshot = refresh.snapshot();
            assertTrue(snapshot.isPresent());
            List<String> topics = snapshot.orElseThrow().memory().stream().map(MemoryItem::topic).toList();
            assertTrue(topics.contains("进展-" + first.session().id()));
            assertTrue(topics.contains("进展-" + second.session().id()));
            assertEquals(snapshot, maintainer.readForSession(second.session().id()));
        }
    }

    /**
     * 验证已登记区间在重启及新版定义发布后仍使用原版本和原主题预算。
     *
     * @throws Exception 建库、写入或重启后提炼失败
     */
    @Test
    void registeredGroupsKeepTheirTopicVersionAndBudgetAfterReopen() throws Exception {
        String taskId;
        String expectedDirectory;
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            taskId = seed.session().taskId();
            TaskSnapshot base = fixture.store().findLatest(taskId).orElseThrow();
            List<MemoryItem> topics = IntStream.range(0, 50)
                    .mapToObj(
                            index -> new MemoryItem("主题" + index, Scope.shared(), "核对主题时读", "内容" + index, List.of(1L)))
                    .toList();
            List<MemoryEdit> edits = topics.stream()
                    .map(topic -> MemoryEdit.add(topic.topic(), topic.scope(), topic.readWhen(), topic.text(),
                            topic.evidenceSequences(), List.of()))
                    .toList();
            fixture.store().publish(new Publication(taskId, base.version(), topics, edits,
                    List.of(), List.of(), List.of(), "登记前发布主题")).orElseThrow();
            var settings = new TaskMaintenanceSettings(Duration.ZERO,
                    new ExtractionSettings(1, 10_000, 4000, 30, 20, "提炼 Task 记忆。", options()),
                    fixture.settings(10_000).curation());
            fixture.maintainer(settings, new FakeExtractor(ignored -> Optional.empty()), defaultCurator(),
                    Runnable::run)
                    .maintain(taskId).toCompletableFuture().get();
            RolloutRequest request = fixture.store().readPendingMaintenance(taskId).requests().getFirst();
            assertEquals(2, request.baselineVersion());
            assertEquals(30, request.topicBudgetTokens());
            expectedDirectory = TaskRolloutPrompts.topics(topics, request.topicBudgetTokens());
            assertFalse(expectedDirectory.contains("省略0）"));
            fixture.store().updateDefinition(taskId, new TaskDefinition("登记之后才发布的定义", List.of()));
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            TaskMaintenanceSettings settings = reopened.settings(10_000);
            ObjectNode empty = JsonNodeFactory.instance.objectNode();
            empty.putArray("items");
            var record = new ToolCallBlock("record", TaskRolloutPrompts.RECORD_TOOL, empty);
            var extractor = new StandardTaskMemoryExtractor(new ModelCalls((request, attempt, updates) -> {
                TextBlock text = (TextBlock) request.input().messages().getFirst().content().getFirst();
                assertTrue(text.text().contains("Task " + taskId + " 版本 2\n"));
                assertTrue(text.text().contains(expectedDirectory));
                assertFalse(text.text().contains("登记之后才发布的定义"));
                return new Success(new Message(Message.Role.ASSISTANT, List.of(record), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            }, reopened.database.modelAttemptStore()), settings.extraction());
            TaskSnapshot snapshot = reopened.maintainer(settings, extractor, defaultCurator(), Runnable::run)
                    .maintain(taskId).toCompletableFuture().get();
            assertEquals("登记之后才发布的定义", snapshot.definition().goal());
            assertEquals(List.of(new HistoryRange("session-1", 0, 2)), snapshot.coveredHistory());
            assertTrue(reopened.store().readPendingMaintenance(taskId).requests().isEmpty());
        }
    }

    /**
     * 同一次维护只尝试失败请求一次，并在追赶时处理新登记的请求。
     */
    @Test
    void sameMaintenanceAttemptsFailedRequestOnceAndPicksUpNewRequest() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed first = fixture.seedSession("session-a", 1, "A ");
            RolloutRequest firstRequest = fixture.store().registerRolloutGroups(first.session().id(),
                    List.of(new HistoryRange(first.session().id(), 0, 2)), 1, 200).getFirst();
            Seed second = fixture.seedSession("session-b", first.session().taskId(), 1, "B ");
            AtomicInteger firstAttempts = new AtomicInteger();
            FakeExtractor extractor = new FakeExtractor(request -> {
                if (request.id().equals(firstRequest.id())) {
                    if (firstAttempts.incrementAndGet() == 1) {
                        fixture.store().registerRolloutGroups(second.session().id(),
                                List.of(new HistoryRange(second.session().id(), 0, 2)), 1, 200);
                        return Optional.empty();
                    }
                }
                return Optional.of(summary(request, "进展"));
            });
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    defaultCurator(), Runnable::run);
            TaskSnapshot firstRound = maintainer.maintain(first.session().taskId()).toCompletableFuture().get();
            assertEquals(1, firstAttempts.get());
            List<RolloutRequest> afterFirst = fixture.store().readRolloutRequests(first.session().taskId());
            String secondRequestId = afterFirst.stream()
                    .filter(request -> request.range().sessionId().equals(second.session().id()))
                    .findFirst().orElseThrow().id();
            assertEquals(List.of(firstRequest.id(), secondRequestId),
                    extractor.requests().stream().map(RolloutRequest::id).toList());
            assertTrue(firstRound.memory().stream()
                    .anyMatch(item -> item.topic().equals("进展-" + secondRequestId)));
            assertEquals(1, fixture.store().readPendingMaintenance(first.session().taskId()).requests().size());
            TaskSnapshot secondRound = maintainer.maintain(first.session().taskId()).toCompletableFuture().get();
            assertEquals(2, firstAttempts.get());
            assertTrue(secondRound.memory().stream()
                    .anyMatch(item -> item.topic().equals("进展-" + firstRequest.id())));
            assertTrue(fixture.store().readPendingMaintenance(first.session().taskId()).requests().isEmpty());
        }
    }

    /**
     * 轮进行中收到的多次触发合并为一次后续维护。等待空闲时须连同后续轮一起等待。
     *
     * @throws Exception 测试材料、后台整理或限时等待失败
     */
    @Test
    void triggerDuringRoundIsCoalescedIntoOneFollowUp() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger rounds = new AtomicInteger();
            FakeCurator curator = new FakeCurator(context -> {
                int round = rounds.incrementAndGet();
                if (round == 1) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return Optional.empty();
                    }
                }
                return Optional.of(reviewAndAdd(context));
            });
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, curator,
                    pool);
            CompletableFuture<TaskSnapshot> first = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletableFuture<TaskSnapshot> followOne = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            CompletableFuture<TaskSnapshot> followTwo = maintainer.maintain(seed.session().taskId())
                    .toCompletableFuture();
            assertSame(followOne, followTwo);
            assertFalse(maintainer.awaitIdle(Duration.ofMillis(1)));
            Seed followUpSeed = fixture.seedSession("session-b", seed.session().taskId(), 1, "B ");
            RolloutRequest followUpRequest = fixture.store().registerRolloutGroups(followUpSeed.session().id(),
                    List.of(new HistoryRange(followUpSeed.session().id(), 0, 2)), 1, 200).getFirst();
            fixture.store().saveRolloutSummary(followUpRequest.id(), List.of(new MemoryFact("跟进",
                    Scope.shared(), "完成", List.of(2L))));
            release.countDown();
            assertEquals(2, first.get(5, TimeUnit.SECONDS).version());
            assertTrue(maintainer.awaitIdle(Duration.ofSeconds(5)));
            assertTrue(followOne.isDone());
            assertEquals(3, followOne.get(5, TimeUnit.SECONDS).version());
            assertEquals(2, rounds.get());
            CountDownLatch drained = new CountDownLatch(1);
            pool.execute(drained::countDown);
            assertTrue(drained.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 停机时尚未派发的合并轮读取已发布版本并完成所有等待，重开后补扫原先登记的待处理区间。
     *
     * @param interruptActiveRound 是否中断已派发的整理轮
     * @throws Exception 无法保存或读取任务材料，或后台任务未在时限内退出
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void shutdownCompletesCoalescedWaitersAndLeavesRegisteredRolloutForRecovery(boolean interruptActiveRound)
            throws Exception {
        String taskId;
        RolloutRequest firstRequest;
        RolloutRequest laterRequest;
        AtomicInteger rejected = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture(folder);
                ExecutorService pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                        (command, executor) -> {
                            rejected.incrementAndGet();
                            throw new RejectedExecutionException("测试维护执行器已关闭");
                        })) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            taskId = seed.session().taskId();
            firstRequest = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, seed.latestEvidence())), 1, 200).getFirst();
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            MemoryCurator curator = context -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return Optional.of(reviewAndAdd(context));
            };
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor, curator, pool);
            CompletableFuture<TaskSnapshot> first = maintainer.maintain(taskId).toCompletableFuture();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                CompletableFuture<TaskSnapshot> followOne = maintainer.maintain(taskId).toCompletableFuture();
                CompletableFuture<TaskSnapshot> followTwo = maintainer.maintain(taskId).toCompletableFuture();
                assertSame(followOne, followTwo);
                assertFalse(followOne.isDone());

                Seed later = fixture.seedSession("session-b", taskId, 1, "后续 ");
                laterRequest = fixture.store().registerRolloutGroups(later.session().id(),
                        List.of(new HistoryRange(later.session().id(), 0, later.latestEvidence())), 1, 200).getFirst();
                if (interruptActiveRound) {
                    pool.shutdownNow();
                } else {
                    pool.shutdown();
                    release.countDown();
                }

                assertEquals(interruptActiveRound ? 1 : 2, first.get(5, TimeUnit.SECONDS).version());
                TaskSnapshot published = fixture.store().findLatest(taskId).orElseThrow();
                assertEquals(published, followOne.get(5, TimeUnit.SECONDS));
                assertEquals(published, followTwo.get(5, TimeUnit.SECONDS));
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
                assertEquals(published, maintainer.maintain(taskId).toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals(0, rejected.get());
                assertEquals(List.of(firstRequest), extractor.requests());
                var pending = fixture.store().readPendingMaintenance(taskId);
                assertEquals(interruptActiveRound ? List.of(firstRequest, laterRequest) : List.of(laterRequest),
                        pending.requests());
                assertEquals(interruptActiveRound ? List.of(firstRequest.id()) : List.of(),
                        pending.summaries().stream().map(RolloutSummary::requestId).toList());
                assertEquals(interruptActiveRound ? List.of() : List.of(firstRequest.range()),
                        published.coveredHistory());
            } finally {
                release.countDown();
            }
        }

        try (Fixture reopened = new Fixture(folder, true)) {
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "补扫")));
            StandardTaskMaintainer maintainer = reopened.maintainer(reopened.settings(100000), extractor,
                    defaultCurator(), Runnable::run);
            maintainer.recoverPendingMaintenance();

            assertEquals(List.of(laterRequest), extractor.requests());
            TaskSnapshot published = reopened.store().findLatest(taskId).orElseThrow();
            assertEquals(interruptActiveRound ? 2 : 3, published.version());
            assertTrue(published.coveredHistory().contains(firstRequest.range()));
            assertTrue(published.coveredHistory().contains(laterRequest.range()));
            assertTrue(reopened.store().tasksWithPendingMaintenance().isEmpty());
        }
    }

    /**
     * 提交过程中关闭执行器时使用已发布版本结束；执行器仍可运行时回传真实拒绝。
     * 两种结果都结束轮次登记，供后续调用重新判断执行器状态。
     *
     * @param shutdownDuringSubmit 拒绝前是否关闭执行器
     * @throws Exception 测试数据库操作失败或等待维护结果超时
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void treatsOnlyConfirmedShutdownRejectionAsFallback(boolean shutdownDuringSubmit) throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        RejectedExecutionException rejection = new RejectedExecutionException("测试维护提交被拒");
        try (Fixture fixture = new Fixture(folder);
                ExecutorService pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {

                    /**
                     * 在执行器收到提交时模拟拒绝，按用例选择是否先关闭执行器。
                     *
                     * @param command 待派发的维护轮
                     * @throws RejectedExecutionException 始终拒绝该次提交
                     */
                    @Override
                    public void execute(Runnable command) {
                        submissions.incrementAndGet();
                        if (shutdownDuringSubmit) {
                            shutdown();
                        }
                        throw rejection;
                    }
                }) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            String taskId = seed.session().taskId();
            TaskSnapshot published = fixture.store().findLatest(taskId).orElseThrow();
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "未派发")));
            StandardTaskMaintainer maintainer = fixture.maintainer(fixture.settings(100000), extractor,
                    defaultCurator(), pool);

            CompletableFuture<TaskSnapshot> first = maintainer.maintain(taskId).toCompletableFuture();
            assertEquals(1, submissions.get());
            if (shutdownDuringSubmit) {
                assertEquals(published, first.get(5, TimeUnit.SECONDS));
                assertEquals(published, maintainer.maintain(taskId).toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals(1, submissions.get());
            } else {
                assertSame(rejection, assertThrows(ExecutionException.class,
                        () -> first.get(5, TimeUnit.SECONDS)).getCause());
                CompletableFuture<TaskSnapshot> next = maintainer.maintain(taskId).toCompletableFuture();
                assertSame(rejection, assertThrows(ExecutionException.class,
                        () -> next.get(5, TimeUnit.SECONDS)).getCause());
                assertEquals(2, submissions.get());
            }
            assertTrue(extractor.requests().isEmpty());
            assertEquals(published, fixture.store().findLatest(taskId).orElseThrow());
        }
    }

    /**
     * 摘要保存后、发布前中断时，重启复用摘要并在发布成功后才推进覆盖。
     */
    @Test
    void summarySavedBeforePublishIsReusedAfterReopen() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200);
            FakeExtractor extractor = new FakeExtractor(request -> Optional.of(summary(request, "进展")));
            FakeCurator interrupted = new FakeCurator(ignored -> Optional.empty());
            TaskSnapshot beforeRestart = fixture.maintainer(fixture.settings(100000), extractor, interrupted,
                    Runnable::run).maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(1, beforeRestart.version());
            assertTrue(beforeRestart.coveredHistory().isEmpty());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).summaries().size());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).requests().size());
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            String taskId = reopened.store().findSessionsByTask("task-1").getFirst().taskId();
            FakeExtractor extractor = new FakeExtractor(ignored -> Optional.empty());
            TaskSnapshot published = reopened.maintainer(reopened.settings(100000), extractor, defaultCurator(),
                    Runnable::run).maintain(taskId).toCompletableFuture().get();
            assertEquals(2, published.version());
            assertEquals(1, published.memory().size());
            assertEquals(1, published.coveredHistory().size());
            assertEquals(0, extractor.requests().size());
            assertTrue(reopened.store().readPendingMaintenance(taskId).requests().isEmpty());
        }
    }

    /**
     * 关库时只有待审阅笔记，重启主动送审。舍弃重复笔记后沿用当前版本。
     *
     * @throws Exception 建库、重开数据库或审阅笔记失败
     */
    @Test
    void reviewingOnlyNotesKeepsCurrentVersion() throws Exception {
        String taskId;
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedNote("session-a");
            taskId = seed.session().taskId();
            assertTrue(fixture.store().readPendingMaintenance(taskId).requests().isEmpty());
            assertEquals(1, fixture.store().readPendingMaintenance(taskId).notes().size());
            assertTrue(fixture.store().readUnfinishedCuration(taskId).isEmpty());
        }
        try (Fixture fixture = new Fixture(folder, true)) {
            FakeExtractor extractor = new FakeExtractor(ignored -> Optional.empty());
            FakeCurator curator = new FakeCurator(context -> Optional.of(new CurationSubmission(
                    context.base().version(), List.of(),
                    context.notes().stream().map(note -> TaskMaterialIds.note(note.toolCallId())).toList())));
            fixture.maintainer(fixture.settings(100000), extractor, curator, Runnable::run).recoverPendingMaintenance();
            TaskSnapshot snapshot = fixture.store().findLatest(taskId).orElseThrow();
            assertEquals(1, snapshot.version());
            assertTrue(snapshot.memory().isEmpty());
            assertTrue(fixture.store().readPendingMaintenance(taskId).notes().isEmpty());
        }
    }

    /**
     * 借单个 Workspace 的证据发布共享记忆时整份提交被拒绝，快照和材料保持原状。
     */
    @Test
    void localEvidenceCannotPublishSharedMemoryAndMaterialsRemainPending() throws Exception {
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            RolloutRequest request = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
            FakeExtractor extractor = new FakeExtractor(
                    rollout -> Optional.of(new RolloutSummary(rollout.id(),
                            List.of(new MemoryFact("后端状态", Scope.of(seed.session().workspace()), "通过",
                                    List.of(rollout.range().throughEvidenceSequence()))))));
            String materialId = TaskMaterialIds.rollout(request.id());
            FakeCurator curator = new FakeCurator(context -> Optional.of(new CurationSubmission(
                    context.base().version(),
                    List.of(MemoryEdit.add("共享结论", Scope.shared(), "核对共享规则时读", "适用于所有 Workspace", List.of(2L),
                            List.of(materialId))),
                    List.of(materialId))));
            TaskSnapshot snapshot = fixture.maintainer(fixture.settings(100000), extractor, curator,
                    Runnable::run).maintain(seed.session().taskId()).toCompletableFuture().get();
            assertEquals(1, snapshot.version());
            assertTrue(snapshot.memory().isEmpty());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).requests().size());
            assertEquals(1, fixture.store().readPendingMaintenance(seed.session().taskId()).summaries().size());
        }
    }

    /**
     * 在接受提交后重开数据库，按原材料完成发布，版本和回放记录都归属原整理轮。
     *
     * @throws Exception 建库、整理或发布失败
     */
    @Test
    void resumesPendingCurationPublicationAfterReopening() throws Exception {
        String taskId;
        var runId = new java.util.concurrent.atomic.AtomicReference<String>();
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("source", 1, "结论 ");
            taskId = seed.session().taskId();
            RolloutRequest request = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
            RolloutSummary summary = fixture.store().saveRolloutSummary(request.id(), List.of());
            TaskSnapshot base = fixture.store().findLatest(taskId).orElseThrow();
            CurationContext context = new CurationContext(base,
                    List.of(new SummaryMaterial(request, seed.session().workspace(), summary)), List.of());
            String material = TaskMaterialIds.rollout(request.id());
            var factory = JsonNodeFactory.instance;
            var read = new ToolCallBlock("read", TaskCuratorTools.READ_MATERIAL,
                    factory.objectNode().put("materialId", material));
            var arguments = factory.objectNode().put("baselineVersion", base.version());
            arguments.putArray("reviewedMaterials").add(material);
            arguments.put("draftRevision", 0);
            var submit = new ToolCallBlock("submit", TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments);
            var curator = new StandardMemoryCurator(new ModelCalls((modelRequest, attempt, updates) -> {
                runId.set(modelRequest.runId());
                var block = modelRequest.turnNumber() == 1 ? read : submit;
                return new Success(new Message(Message.Role.ASSISTANT, List.of(block), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            }, fixture.database.modelAttemptStore()), fixture.settings(100000).curation(),
                    fixture.database.curatorRunStore());
            assertTrue(curator.curate(context).isPresent());
            assertEquals(List.of(taskId), fixture.store().tasksWithPendingMaintenance());
            assertEquals(1, fixture.store().findLatest(taskId).orElseThrow().version());
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            var settings = reopened.settings(100000);
            var curator = new StandardMemoryCurator(new ModelCalls((request, attempt, updates) -> {
                throw new AssertionError("已经接受的提交不再调用模型");
            }, reopened.database.modelAttemptStore()), settings.curation(), reopened.database.curatorRunStore());
            var maintainer = reopened.maintainer(settings, new FakeExtractor(request -> Optional.empty()),
                    curator, Runnable::run);
            maintainer.recoverPendingMaintenance();
            assertEquals(2, reopened.store().findLatest(taskId).orElseThrow().version());
            assertTrue(reopened.store().tasksWithPendingMaintenance().isEmpty());
            var replay = reopened.database.curatorRunStore().readReplayAfter(runId.get(), 0);
            assertEquals(1, replay.stream().filter(entry -> entry.recordKind().equals("publication")).count());
            assertTrue(replay.getLast().recordJson().contains("\"publishedVersion\":2"));
        }
    }

    /**
     * 重启时先用原整理轮发布已冻结的区间，再提炼并发布冻结之后登记的区间。
     *
     * @throws Exception 临时数据库或测试会话创建失败
     */
    @Test
    void startupRecoversFrozenCurationThenProcessesLaterRollout() throws Exception {
        String sessionId;
        String taskId;
        String frozenRunId;
        RolloutRequest frozen;
        RolloutRequest later;
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("source", 2, "结论 ");
            sessionId = seed.session().id();
            taskId = seed.session().taskId();
            List<HistoryRange> ranges = groups(sessionId, seed.latestEvidence());
            frozen = fixture.store().registerRolloutGroups(sessionId, List.of(ranges.getFirst()), 1, 200).getFirst();
            RolloutSummary summary = fixture.store().saveRolloutSummary(frozen.id(), List.of());
            TaskSnapshot base = fixture.store().findLatest(taskId).orElseThrow();
            CurationContext context = new CurationContext(base,
                    List.of(new SummaryMaterial(frozen, seed.session().workspace(), summary)), List.of());
            frozenRunId = fixture.database.curatorRunStore().open(context, fixture.settings(100000).curation()).runId();
            later = fixture.store().registerRolloutGroups(sessionId, List.of(ranges.getLast()), 1, 200).getFirst();
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            var settings = reopened.settings(100000);
            var extractor = new FakeExtractor(request -> Optional.of(new RolloutSummary(request.id(), List.of())));
            var curator = new StandardMemoryCurator(new ModelCalls((request, attempt, updates) -> {
                boolean resuming = frozenRunId.equals(request.runId());
                String material = TaskMaterialIds.rollout(resuming ? frozen.id() : later.id());
                ToolCallBlock block;
                if (request.turnNumber() == 1) {
                    block = new ToolCallBlock("read", TaskCuratorTools.READ_MATERIAL,
                            JsonNodeFactory.instance.objectNode().put("materialId", material));
                } else {
                    var arguments = JsonNodeFactory.instance.objectNode().put("baselineVersion", resuming ? 1 : 2);
                    arguments.putArray("reviewedMaterials").add(material);
                    arguments.put("draftRevision", 0);
                    block = new ToolCallBlock("submit", TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments);
                }
                return new Success(new Message(Message.Role.ASSISTANT, List.of(block), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            }, reopened.database.modelAttemptStore()), settings.curation(), reopened.database.curatorRunStore());
            var maintainer = reopened.maintainer(settings, extractor, curator, Runnable::run);

            maintainer.recoverPendingMaintenance();

            assertEquals(List.of(later), extractor.requests());
            assertEquals(List.of(frozen.range()),
                    reopened.store().findVersion(taskId, 2).orElseThrow().coveredHistory());
            TaskSnapshot latest = reopened.store().findLatest(taskId).orElseThrow();
            assertEquals(3, latest.version());
            assertEquals(List.of(new HistoryRange(sessionId, 0, later.range().throughEvidenceSequence())),
                    latest.coveredHistory());
            assertTrue(reopened.store().tasksWithPendingMaintenance().isEmpty());
        }
    }

    /**
     * 普通维护与重启续接均在 Curator 耗尽本轮额度时保留材料，等待下次触发。
     *
     * @param resumeFrozen 是否在关闭数据库前冻结整理轮，再由启动扫描续接
     * @throws Exception 创建测试会话或执行普通维护失败
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void curatorTurnLimitLeavesMaterialsPending(boolean resumeFrozen) throws Exception {
        String taskId;
        RolloutRequest request;
        TaskMaintenanceSettings settings;
        try (Fixture fixture = new Fixture(folder)) {
            Seed seed = fixture.seedSession("session-a", 1, "第 ");
            taskId = seed.session().taskId();
            request = fixture.store().registerRolloutGroups(seed.session().id(),
                    List.of(new HistoryRange(seed.session().id(), 0, 2)), 1, 200).getFirst();
            settings = new TaskMaintenanceSettings(Duration.ofSeconds(2),
                    fixture.extraction(100000),
                    new CurationSettings(2, 3, 100_000, 0, 0, 0,
                            "整理 Task 记忆。", options()));
            if (resumeFrozen) {
                var summary = fixture.store().saveRolloutSummary(request.id(), List.of());
                var context = new CurationContext(fixture.store().findLatest(taskId).orElseThrow(),
                        List.of(new SummaryMaterial(request, seed.session().workspace(), summary)), List.of());
                fixture.database.curatorRunStore().open(context, settings.curation());
            }
        }
        try (Fixture reopened = new Fixture(folder, true)) {
            FakeExtractor extractor = new FakeExtractor(
                    ignored -> Optional.of(new RolloutSummary(request.id(), List.of())));
            ToolCallBlock call = new ToolCallBlock("provider-read", TaskCuratorTools.LIST_MATERIALS,
                    JsonNodeFactory.instance.objectNode());
            Success readReply = new Success(new Message(Message.Role.ASSISTANT, List.of(call), Optional.empty()),
                    TokenUsage.UNKNOWN, Optional.empty());
            List<Long> modelTurns = new ArrayList<>();
            StandardMemoryCurator curator = new StandardMemoryCurator(new ModelCalls((turn, attempt, updates) -> {
                modelTurns.add(turn.turnNumber());
                assertTrue(modelTurns.size() <= settings.curation().turnLimit(), "同一批材料已耗尽本轮额度");
                return readReply;
            }, reopened.database.modelAttemptStore()), settings.curation(), reopened.database.curatorRunStore());
            var maintainer = reopened.maintainer(settings, extractor, curator, Runnable::run);
            if (resumeFrozen) {
                maintainer.recoverPendingMaintenance();
            } else {
                maintainer.maintain(taskId).toCompletableFuture().get();
            }
            assertEquals(List.of(1L, 2L), modelTurns);
            assertEquals(resumeFrozen ? List.of() : List.of(request), extractor.requests());
            assertTrue(reopened.store().readUnfinishedCuration(taskId).isEmpty());
            var pending = reopened.store().readPendingMaintenance(taskId);
            assertEquals(1, pending.base().version());
            assertEquals(List.of(request), pending.requests());
            assertEquals(List.of(new RolloutSummary(request.id(), List.of())), pending.summaries());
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
        List<HistoryRange> groups = new ArrayList<>();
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
        return new RolloutSummary(request.id(), List.of(new MemoryFact(prefix + "-" + request.id(),
                Scope.shared(), "完成 " + request.range().throughEvidenceSequence(),
                List.of(request.range().throughEvidenceSequence()))));
    }

    /**
     * 审阅本轮全部材料，并把尚未存在的条目作为新增提交。
     *
     * @param context Curator 输入
     * @return 提交
     */
    private static CurationSubmission reviewAndAdd(CurationContext context) {
        List<String> reviewed = new ArrayList<>();
        List<MemoryEdit> edits = new ArrayList<>();
        for (SummaryMaterial material : context.summaries()) {
            String materialId = TaskMaterialIds.rollout(material.request().id());
            reviewed.add(materialId);
            for (MemoryFact item : material.summary().items()) {
                if (contains(context.base().memory(), item)) {
                    continue;
                }
                edits.add(MemoryEdit.add(item.topic(), item.scope(), "核对此项进展时读", item.text(), item.evidenceSequences(),
                        List.of(materialId)));
            }
        }
        for (TaskStore.MemoryNote note : context.notes()) {
            String materialId = TaskMaterialIds.note(note.toolCallId());
            reviewed.add(materialId);
            MemoryFact item = note.candidate();
            if (!contains(context.base().memory(), item)) {
                edits.add(MemoryEdit.add(item.topic(), item.scope(), "核对此项进展时读", item.text(), item.evidenceSequences(),
                        List.of(materialId)));
            }
        }
        return new CurationSubmission(context.base().version(), edits, reviewed);
    }

    /**
     * 判断基线中是否已有同主题、同作用域的条目。
     *
     * @param memory 基线记忆
     * @param item 待检查条目
     * @return 已存在时为 true
     */
    private static boolean contains(List<MemoryItem> memory, MemoryFact item) {
        return memory.stream()
                .anyMatch(existing -> existing.topic().equals(item.topic())
                        && existing.scope().equals(item.scope()));
    }

    /**
     * 创建默认整理器。
     *
     * @return 默认整理器
     */
    private static FakeCurator defaultCurator() {
        return new FakeCurator(context -> Optional.of(reviewAndAdd(context)));
    }

    /**
     * 返回默认文本回复。
     *
     * @return 成功结果
     */
    private static Success textReply() {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock("默认回复")),
                Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
    }

    /**
     * 返回测试模型配置。
     *
     * @return 模型配置
     */
    private static ModelInput.Options options() {
        return new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty());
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
                    ? store.createSession(workspace,
                            new NewTask(new TaskDefinition("测试目标", List.of("测试约束"))))
                    : store.createSession(workspace, new TaskStore.ExistingTask(taskId));
            MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                    "开始工作。", 32);
            String runId = first.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
            for (int turn = 1; turn <= turns; turn++) {
                List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
                String requestId = "mr-" + runId + "-t" + turn;
                ModelInput input = new ModelInput(options(), "固定输入", List.of(), List.of());
                executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn,
                        input), pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
                StoredModelReply reply = new StoredModelReply("reply-" + runId + "-t" + turn, requestId,
                        new Message(Message.Role.ASSISTANT, List.of(new TextBlock(prefix + turn + " 轮。")),
                                Optional.empty()),
                        List.of());
                ModelAttemptFixture.saveReply(database, reply, Optional.empty());
                if (turn < turns) {
                    executions.acceptUserMessage(session.id(), "request-" + (turn + 1),
                            "继续第 " + (turn + 1) + " 轮。", 32);
                }
            }
            executions.tryCompleteRun(runId);
            return new Seed(session, runId, store.readRolloutState(session.id()).latestEvidenceSequence());
        }

        /**
         * 创建一个带 memory_note 候选笔记的 Session。
         *
         * @param workspaceName 工作目录名
         * @return 种子数据
         * @throws Exception 创建工作目录失败
         */
        private Seed seedNote(String workspaceName) throws Exception {
            Path workspace = folder.resolve(workspaceName);
            Files.createDirectories(workspace);
            Session session = store.createSession(workspace,
                    new NewTask(new TaskDefinition("测试目标", List.of("测试约束"))));
            MessageReceipt first = (MessageReceipt) executions.acceptUserMessage(session.id(), "request-1",
                    "记录重复笔记。", 32);
            String runId = first.runId();
            assertEquals(ExecutionStore.StartResult.STARTED, executions.tryStartRun(runId));
            List<SessionMessage> pending = executions.readPendingExecutorMessages(runId);
            String requestId = "mr-" + runId + "-t1";
            executions.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), 1,
                    new ModelInput(options(), "固定输入", List.of(), List.of())),
                    pending.stream().map(SessionMessage::id).toList(), Optional.empty(), Optional.empty());
            ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("topic", "重复")
                    .put("text", "重复笔记");
            Message message = new Message(Message.Role.ASSISTANT, List.of(new ToolCallBlock("provider-note",
                    TaskToolNames.MEMORY_NOTE, arguments)), Optional.empty());
            String callId = "call-" + runId + "-t1-b0";
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-" + runId + "-t1", requestId, message,
                    List.of(new ToolCall(callId, "reply-" + runId + "-t1", 0))), Optional.empty());
            store.saveMemoryNote(callId, new MemoryFact("重复", Scope.of(workspace), "重复笔记", List.of()));
            executions.tryCompleteRun(runId);
            return new Seed(session, runId, store.readRolloutState(session.id()).latestEvidenceSequence());
        }

        /**
         * 创建维护器。
         *
         * @param settings 维护配置
         * @param extractor 提炼器
         * @param curator 整理器
         * @param executor 执行器
         * @return 维护器
         */
        private StandardTaskMaintainer maintainer(TaskMaintenanceSettings settings, TaskMemoryExtractor extractor,
                MemoryCurator curator, Executor executor) {
            return new StandardTaskMaintainer(store, executions, history, verifications, extractor, curator,
                    settings, executor);
        }

        /**
         * 构造维护配置。
         *
         * @param window 提炼输入窗口
         * @return 配置
         */
        private TaskMaintenanceSettings settings(int window) {
            return new TaskMaintenanceSettings(Duration.ofSeconds(2), extraction(window),
                    new CurationSettings(12, 3, 100_000, 0, 0, 0, "整理 Task 记忆。", options()));
        }

        /**
         * 构造提炼配置。
         *
         * @param window 提炼输入窗口
         * @return 配置
         */
        private ExtractionSettings extraction(int window) {
            return new ExtractionSettings(1, window, 4000, 200, 20, "提炼 Task 记忆。", options());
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
        private final List<RolloutRequest> requests = new ArrayList<>();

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

    /** 可配置行为的整理器。 */
    private static final class FakeCurator implements MemoryCurator {

        /** 输入处理逻辑。 */
        private final Function<CurationContext, Optional<CurationSubmission>> handler;

        /** 已收到的输入。 */
        private final List<CurationContext> contexts = new ArrayList<>();

        /**
         * 创建整理器。
         *
         * @param handler 输入处理逻辑
         */
        private FakeCurator(Function<CurationContext, Optional<CurationSubmission>> handler) {
            this.handler = handler;
        }

        /**
         * 记录并处理输入。
         *
         * @param context 冻结输入
         * @return 提交
         */
        @Override
        public Optional<CurationSubmission> curate(CurationContext context) {
            contexts.add(context);
            return handler.apply(context);
        }

        /**
         * 返回已收到的输入。
         *
         * @return 输入列表
         */
        private List<CurationContext> contexts() {
            return List.copyOf(contexts);
        }
    }
}
