package com.jadecode.harness.task;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.task.TaskCurationValidator.CurationPlan;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskStore.CurationReview;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MaintenanceBatch;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutState;
import com.jadecode.harness.task.TaskStore.RolloutSummary;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.verifier.VerificationStore;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * 按 Task 独立协调后台记忆整理。
 * 同一 Task 同时至多一轮；每轮先补登记关联 Session 的遗漏区间，对尚无摘要的请求各提炼一次，
 * 再冻结基线与材料并运行一次 Memory Curator。提炼和整理都在数据库事务之外执行，
 * 发布时校验基线版本并原子提交新版、变更记录和材料标记。
 * 轮的运行期间收到的维护触发合并为一次后续维护，当前轮结束后再启动。执行器已关闭时，未派发轮使用已发布快照结束等待。
 */
public final class StandardTaskMaintainer implements TaskMaintainer {

    /** 记录后台维护失败的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardTaskMaintainer.class.getName());

    /** 保存 Task、rollout、摘要和笔记的存储。 */
    private final TaskStore store;

    /** 读取 Session 和 Workspace。 */
    private final ExecutionStore executions;

    /** 读取已提交历史。 */
    private final HistoryReader history;

    /** 读取验收报告。 */
    private final VerificationStore verifications;

    /** 提炼单个 rollout 区间。 */
    private final TaskMemoryExtractor extractor;

    /** 整理冻结的本轮材料。 */
    private final MemoryCurator curator;

    /** 维护配置。 */
    private final TaskMaintenanceSettings settings;

    /** 承载后台维护任务的执行器。 */
    private final Executor executor;

    /** 每个 Task 当前进行中的一轮维护。 */
    private final Map<String, CompletableFuture<TaskSnapshot>> rounds = new HashMap<>();

    /** 每个 Task 在当前轮结束后需要启动的一次后续维护。 */
    private final Map<String, CompletableFuture<TaskSnapshot>> followUps = new HashMap<>();

    /**
     * 创建 Task 维护器。
     *
     * @param store 保存 Task、rollout、摘要和笔记的存储
     * @param executions 读取 Session 和 Workspace
     * @param history 读取已提交历史
     * @param verifications 读取验收报告
     * @param extractor 提炼单个 rollout 区间
     * @param curator 整理冻结的本轮材料
     * @param settings 维护配置
     * @param executor 承载后台维护任务的执行器，须与 Runtime 的阻塞等待隔离
     */
    public StandardTaskMaintainer(TaskStore store, ExecutionStore executions, HistoryReader history,
            VerificationStore verifications, TaskMemoryExtractor extractor, MemoryCurator curator,
            TaskMaintenanceSettings settings, Executor executor) {
        this.store = Objects.requireNonNull(store, "store");
        this.executions = Objects.requireNonNull(executions, "executions");
        this.history = Objects.requireNonNull(history, "history");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
        this.curator = Objects.requireNonNull(curator, "curator");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * 安排一轮异步整理。相同 Task 同时至多有一轮；轮进行中再次触发时合并为一次后续维护。
     *
     * @param taskId 需要追赶执行记录的 Task ID
     * @return 完成本轮维护后可读取的最新版本，执行器关闭且本轮未派发时为当时的已发布快照
     */
    @Override
    public CompletionStage<TaskSnapshot> maintain(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        store.findLatest(taskId).orElseThrow(() -> new NoSuchElementException("Task " + taskId));
        CompletableFuture<TaskSnapshot> future;
        synchronized (rounds) {
            if (rounds.containsKey(taskId)) {
                future = followUps.computeIfAbsent(taskId, ignored -> new CompletableFuture<>());
                return future;
            }
            future = new CompletableFuture<>();
            rounds.put(taskId, future);
        }
        startRound(taskId, future);
        return future;
    }

    /** 服务启动时，为有待处理材料、在途整理或待发布提交的每个 Task 安排一次后台维护。 */
    public void recoverPendingMaintenance() {
        store.tasksWithPendingMaintenance().forEach(this::maintain);
    }

    /**
     * 等待当前维护和已合并的后续轮退出。调用方先停止会触发新维护的生产者。
     *
     * @param timeout 最长等待时间
     * @return 当前登记的轮次均已退出时为真
     * @throws InterruptedException 等待被中断
     */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long started = System.nanoTime();
        long limit = timeout.toNanos();
        synchronized (rounds) {
            while (!rounds.isEmpty()) {
                long remaining = limit - (System.nanoTime() - started);
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(rounds, remaining);
            }
            return true;
        }
    }

    /**
     * 在开始、续接或 Compaction 后重组上下文时触发整理并有限等待。
     *
     * @param sessionId 正在组装上下文的 Session ID
     * @param maxWait 允许等待后台维护的最长时间，零表示立即读取
     * @return 实际阻塞时长、等待结束原因与已发布快照
     * @throws java.util.NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 最长等待时间为负
     */
    @Override
    public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(maxWait, "maxWait");
        if (maxWait.isNegative()) {
            throw new IllegalArgumentException("Task context wait cannot be negative");
        }
        Session session = executions.findSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        String taskId = session.taskId();
        CompletableFuture<TaskSnapshot> round = maintain(taskId).toCompletableFuture();
        long waitedMs = 0;
        WaitOutcome outcome = WaitOutcome.SKIPPED;
        if (!maxWait.isZero()) {
            long start = System.nanoTime();
            try {
                round.get(maxWait.toNanos(), TimeUnit.NANOSECONDS);
                outcome = WaitOutcome.ROUND_FINISHED;
            } catch (TimeoutException timeout) {
                // 超时后使用当时已发布的版本，后台继续完成本轮
                outcome = WaitOutcome.TIMED_OUT;
            } catch (ExecutionException failure) {
                outcome = WaitOutcome.FAILED;
                LOGGER.log(Level.WARNING, "Task 维护失败，沿用已发布版本: " + taskId, failure);
            } catch (InterruptedException interrupted) {
                return new ContextRefresh(taskId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                        WaitOutcome.INTERRUPTED, Optional.empty());
            }
            waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        }
        try {
            return new ContextRefresh(taskId, waitedMs, outcome, store.findLatest(taskId));
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 记忆读取失败: " + taskId, failure);
            return new ContextRefresh(taskId, waitedMs, WaitOutcome.FAILED, Optional.empty());
        }
    }

    /**
     * 查询该 Session 绑定 Task 的最新已发布版本。
     *
     * @param sessionId 查询共享记忆的 Session ID
     * @return 已发布的快照和覆盖范围
     * @throws java.util.NoSuchElementException Session 不存在
     */
    @Override
    public Optional<TaskSnapshot> readForSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Session session = executions.findSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        return store.findLatest(session.taskId());
    }

    /**
     * 按版本号查询该 Session 绑定 Task 的历史快照。
     *
     * @param sessionId 查询历史版本的 Session ID
     * @param version 要读取的版本号
     * @return 指定版本的快照，Task 或版本不存在时为空
     * @throws java.util.NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 版本号小于一
     */
    @Override
    public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
        Objects.requireNonNull(sessionId, "sessionId");
        Session session = executions.findSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        return store.findVersion(session.taskId(), version);
    }

    /**
     * 读取当前已发布版本并向执行器派发本轮。执行器已关闭时直接完成等待，
     * 提交时被拒且确认已关闭时读取最新快照完成等待。其他读库或提交失败回传本轮 future。
     *
     * @param taskId Task ID
     * @param result 本轮结果
     */
    private void startRound(String taskId, CompletableFuture<TaskSnapshot> result) {
        try {
            TaskSnapshot initial = store.findLatest(taskId)
                    .orElseThrow(() -> new NoSuchElementException("Task " + taskId));
            if (executorIsShutdown()) {
                result.complete(initial);
            } else {
                try {
                    executor.execute(() -> runRound(taskId, result, initial));
                    return;
                } catch (RejectedExecutionException rejected) {
                    if (!executorIsShutdown()) {
                        throw rejected;
                    }
                    result.complete(latestOrFallback(taskId, initial));
                }
            }
        } catch (RuntimeException failure) {
            finishRound(taskId, result);
            result.completeExceptionally(failure);
            return;
        }
        finishRound(taskId, result);
    }

    /**
     * 查询注入的执行器服务是否已开始关闭。
     *
     * @return 当前执行器是已关闭的 ExecutorService 时为 true
     */
    private boolean executorIsShutdown() {
        return executor instanceof ExecutorService service && service.isShutdown();
    }

    /**
     * 执行一轮后台维护并完成 future，随后启动本轮期间合并的后续维护。
     *
     * @param taskId Task ID
     * @param result 本轮结果
     * @param fallback 本轮开始时的已发布版本
     */
    private void runRound(String taskId, CompletableFuture<TaskSnapshot> result, TaskSnapshot fallback) {
        try {
            result.complete(runOnce(taskId, fallback));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            safeComplete(result, taskId, fallback);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 维护失败: " + taskId, failure);
            safeComplete(result, taskId, fallback);
        } finally {
            finishRound(taskId, result);
        }
    }

    /**
     * 在锁内移除当前轮并登记合并的后续轮，离开锁后再派发后续轮。
     * 正常退出、提交失败和停机回退都走同一交接。
     *
     * @param taskId Task ID
     * @param result 结束的当前轮结果
     */
    private void finishRound(String taskId, CompletableFuture<TaskSnapshot> result) {
        CompletableFuture<TaskSnapshot> next;
        synchronized (rounds) {
            rounds.remove(taskId, result);
            next = followUps.remove(taskId);
            if (next != null) {
                rounds.put(taskId, next);
            }
            rounds.notifyAll();
        }
        if (next != null) {
            startRound(taskId, next);
        }
    }

    /**
     * 读取最新版本完成 future，读取失败时仍完成回退版本。
     *
     * @param result 待完成的结果
     * @param taskId Task ID
     * @param fallback 回退版本
     */
    private void safeComplete(CompletableFuture<TaskSnapshot> result, String taskId, TaskSnapshot fallback) {
        try {
            result.complete(latestOrFallback(taskId, fallback));
        } catch (RuntimeException failure) {
            result.complete(fallback);
        }
    }

    /**
     * 续接已冻结的整理轮，并为冻结范围之外的材料安排后续维护。
     * 没有在途整理时，补登记并提炼尚无摘要的请求，再冻结材料交给 Memory Curator。
     *
     * @param taskId Task ID
     * @param fallback 读取失败时使用的已发布版本
     * @return 最新已发布版本
     * @throws InterruptedException 提炼或整理被中断
     */
    private TaskSnapshot runOnce(String taskId, TaskSnapshot fallback) throws InterruptedException {
        Optional<CurationContext> unfinished = store.readUnfinishedCuration(taskId);
        if (unfinished.isPresent()) {
            CurationContext frozen = unfinished.orElseThrow();
            TaskSnapshot resumed = curateAndPublish(frozen);
            // 原整理轮只能处理其冻结材料，其他已登记材料交给同一 Task 的下一轮。
            if (hasMaterialsOutside(frozen, store.readPendingMaintenance(taskId))) {
                maintain(taskId);
            }
            return resumed;
        }
        catchUp(taskId);
        Set<String> attempted = new HashSet<>();
        Map<String, SessionHistory> histories = new HashMap<>();
        Map<String, List<Evidence<VerificationReport>>> reports = new HashMap<>();
        while (true) {
            // 新请求可能带来新的 Session 证据和验收报告，每轮重新读取完整历史
            histories.clear();
            reports.clear();
            MaintenanceBatch extraction = store.readPendingMaintenance(taskId);
            Set<String> summarized = new HashSet<>();
            for (RolloutSummary summary : extraction.summaries()) {
                summarized.add(summary.requestId());
            }
            List<RolloutRequest> pending = extraction.requests().stream()
                    .filter(request -> !summarized.contains(request.id()))
                    .filter(request -> !attempted.contains(request.id()))
                    .toList();
            if (pending.isEmpty()) {
                break;
            }
            TaskSnapshot base = extraction.base();
            for (RolloutRequest request : pending) {
                // 同批区间复用登记时选定的版本。重启或其他轮次发布后，从不可变快照回读。
                if (base.version() != request.baselineVersion()) {
                    base = store.findVersion(taskId, request.baselineVersion()).orElseThrow();
                }
                attempted.add(request.id());
                summarize(request, base, histories, reports);
            }
        }
        MaintenanceBatch frozen = store.readPendingMaintenance(taskId);
        if (frozen.summaries().isEmpty() && frozen.notes().isEmpty()) {
            return latestOrFallback(taskId, fallback);
        }
        return curateAndPublish(curationContext(frozen));
    }

    /**
     * 检查当前待处理材料是否有旧整理轮未冻结的请求或笔记，用于恢复中断前尚未安排的后续维护。
     *
     * @param frozen 续接的整理轮及其原始材料
     * @param pending 恢复原整理轮后仍待处理的请求和笔记
     * @return 存在原整理轮之外的材料时为 true
     */
    private static boolean hasMaterialsOutside(CurationContext frozen, MaintenanceBatch pending) {
        Set<String> requestIds = frozen.summaries().stream().map(material -> material.request().id())
                .collect(Collectors.toSet());
        Set<String> noteIds = frozen.notes().stream().map(note -> note.toolCallId()).collect(Collectors.toSet());
        return pending.requests().stream().anyMatch(request -> !requestIds.contains(request.id()))
                || pending.notes().stream().anyMatch(note -> !noteIds.contains(note.toolCallId()));
    }

    /**
     * 完成或恢复整理提交，并将发布结局归到原整理轮。
     *
     * @param context 本轮冻结的材料和基线
     * @return 最新 Task 版本
     * @throws InterruptedException 整理执行被中断
     */
    private TaskSnapshot curateAndPublish(CurationContext context) throws InterruptedException {
        String taskId = context.base().taskId();
        long baseVersion = context.base().version();
        Optional<CurationSubmission> submission = curator.curate(context);
        if (submission.isEmpty()) {
            return latestOrFallback(taskId, context.base());
        }
        CurationPlan plan;
        try {
            Optional<CurationReview> review = store.pendingCurationReview(taskId, baseVersion);
            plan = TaskCurationValidator.validate(context, submission.orElseThrow(),
                    review.map(CurationReview::presentedMaterials).orElse(null),
                    review.map(CurationReview::maxEdits).orElse(settings.curation().maxEdits()));
        } catch (IllegalArgumentException invalid) {
            store.endCurationPublication(taskId, baseVersion, TaskStore.CurationPublicationOutcome.REJECTED,
                    invalid.getMessage());
            LOGGER.warning("Memory Curator 提交未通过维护校验: " + taskId + " " + invalid.getMessage());
            return latestOrFallback(taskId, context.base());
        }
        boolean memoryChanged = !plan.memory().equals(context.base().memory());
        boolean coverageChanged = !plan.completedRolloutIds().isEmpty();
        if (!memoryChanged && !coverageChanged) {
            List<String> reviewedNotes = new ArrayList<>(plan.incorporatedNoteIds());
            reviewedNotes.addAll(plan.reviewedNoteIds());
            try {
                store.markNotesReviewed(taskId, baseVersion, reviewedNotes);
            } catch (RuntimeException failure) {
                store.endCurationPublication(taskId, baseVersion, TaskStore.CurationPublicationOutcome.FAILED,
                        failure.getMessage());
                LOGGER.log(Level.WARNING, "Task 笔记审阅标记失败: " + taskId, failure);
            }
            return latestOrFallback(taskId, context.base());
        }
        Publication publication = new Publication(taskId, context.base().version(), plan.memory(), plan.edits(),
                plan.completedRolloutIds(), plan.incorporatedNoteIds(), plan.reviewedNoteIds(),
                description(plan, memoryChanged, coverageChanged));
        try {
            Optional<TaskSnapshot> published = store.publish(publication);
            if (published.isEmpty()) {
                LOGGER.info("Task 基线在整理期间变化，本轮提案未发布: " + taskId);
                return latestOrFallback(taskId, context.base());
            }
            return published.orElseThrow();
        } catch (RuntimeException failure) {
            store.endCurationPublication(taskId, baseVersion, TaskStore.CurationPublicationOutcome.FAILED,
                    failure.getMessage());
            LOGGER.log(Level.WARNING, "Task 发布失败: " + taskId, failure);
            return latestOrFallback(taskId, context.base());
        }
    }

    /**
     * 为一条请求提炼并保存摘要。提炼失败时保持请求待处理，同一次维护不再立即重试。
     *
     * @param request 待提炼请求
     * @param base 规划该区间时记录的不可变 Task 版本
     * @param histories 按 Session 缓存的完整历史
     * @param reports 按 Session 缓存的验收报告
     * @throws InterruptedException 提炼被中断
     */
    private void summarize(RolloutRequest request, TaskSnapshot base, Map<String, SessionHistory> histories,
            Map<String, List<Evidence<VerificationReport>>> reports) throws InterruptedException {
        Session session = executions.findSession(request.range().sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + request.range().sessionId()));
        SessionHistory rangeHistory = history.readHistoryRange(session.id(),
                request.range().afterEvidenceSequence(), request.range().throughEvidenceSequence())
                .orElseThrow(() -> new NoSuchElementException("Session " + session.id()));
        SessionHistory full = histories.get(session.id());
        if (full == null) {
            full = history.readHistory(session.id())
                    .orElseThrow(() -> new NoSuchElementException("Session " + session.id()));
            histories.put(session.id(), full);
        }
        List<Evidence<VerificationReport>> sessionReports = reports.get(session.id());
        if (sessionReports == null) {
            sessionReports = reportsForSession(full);
            reports.put(session.id(), sessionReports);
        }
        List<Evidence<VerificationReport>> rangeReports = sessionReports.stream()
                .filter(report -> report.sequence() > request.range().afterEvidenceSequence()
                        && report.sequence() <= request.range().throughEvidenceSequence())
                .toList();
        RolloutContext context = new RolloutContext(base, session.workspace(), rangeHistory, rangeReports);
        Optional<RolloutSummary> summary;
        try {
            summary = extractor.summarize(request, context);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "rollout 提炼失败: " + request.id(), failure);
            return;
        }
        if (summary.isEmpty()) {
            return;
        }
        try {
            store.saveRolloutSummary(request.id(), summary.orElseThrow().items());
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "rollout 摘要保存失败: " + request.id(), failure);
        }
    }

    /**
     * 补登记同一 Task 下各 Session 尚未登记的完整区间。
     *
     * @param taskId Task ID
     * @throws InterruptedException 查询历史时被中断
     */
    private void catchUp(String taskId) {
        TaskSnapshot base = store.findLatest(taskId)
                .orElseThrow(() -> new NoSuchElementException("Task " + taskId));
        for (Session session : store.findSessionsByTask(taskId)) {
            RolloutState state = store.readRolloutState(session.id());
            if (state.latestEvidenceSequence() <= state.registeredThrough()) {
                continue;
            }
            SessionHistory full = history.readHistory(session.id())
                    .orElseThrow(() -> new NoSuchElementException("Session " + session.id()));
            List<Evidence<VerificationReport>> reports = reportsForSession(full);
            List<HistoryRange> groups = TaskRolloutPlanner.plan(session.id(), full, base, session.workspace(),
                    reports, state, settings.extraction());
            if (!groups.isEmpty()) {
                store.registerRolloutGroups(session.id(), groups, base.version(),
                        settings.extraction().existingTopicBudgetTokens());
            }
        }
    }

    /**
     * 把冻结批次转换为 Curator 输入，并补齐每份摘要的来源 Workspace。
     *
     * @param batch 冻结批次
     * @return Curator 输入
     */
    private CurationContext curationContext(MaintenanceBatch batch) {
        Map<String, RolloutRequest> requests = new HashMap<>();
        for (RolloutRequest request : batch.requests()) {
            requests.put(request.id(), request);
        }
        List<SummaryMaterial> summaries = new ArrayList<>();
        for (RolloutSummary summary : batch.summaries()) {
            RolloutRequest request = requests.get(summary.requestId());
            if (request == null) {
                throw new NoSuchElementException("Rollout request " + summary.requestId());
            }
            Session session = executions.findSession(request.range().sessionId())
                    .orElseThrow(() -> new NoSuchElementException("Session " + request.range().sessionId()));
            summaries.add(new SummaryMaterial(request, session.workspace(), summary));
        }
        return new CurationContext(batch.base(), summaries, batch.notes());
    }

    /**
     * 读取 Session 内全部验收报告。
     *
     * @param full 完整会话历史
     * @return 按证据序号排列的报告
     */
    private List<Evidence<VerificationReport>> reportsForSession(SessionHistory full) {
        List<Evidence<VerificationReport>> reports = new ArrayList<>();
        for (Run run : full.runs()) {
            reports.addAll(verifications.readReports(run.id()));
        }
        reports.sort(Comparator.comparingLong(Evidence::sequence));
        return List.copyOf(reports);
    }

    /**
     * 生成发布说明。
     *
     * @param plan 发布计划
     * @param memoryChanged 记忆是否变化
     * @param coverageChanged 覆盖是否推进
     * @return 简要说明
     */
    private static String description(CurationPlan plan, boolean memoryChanged, boolean coverageChanged) {
        long additions = plan.edits().stream().filter(edit -> edit.kind() == MemoryEdit.Kind.ADD).count();
        long updates = plan.edits().stream().filter(edit -> edit.kind() == MemoryEdit.Kind.UPDATE).count();
        long removals = plan.edits().stream().filter(edit -> edit.kind() == MemoryEdit.Kind.REMOVE).count();
        String edits = "新增 " + additions + "、更新 " + updates + "、移除 " + removals;
        if (coverageChanged && memoryChanged) {
            return "整理记忆（" + edits + "）并纳入 " + plan.completedRolloutIds().size() + " 个 rollout 区间";
        }
        if (coverageChanged) {
            return "纳入 " + plan.completedRolloutIds().size() + " 个 rollout 区间，记忆未变化";
        }
        return "整理记忆（" + edits + "）";
    }

    /**
     * 读取最新版本，失败时返回回退版本。
     *
     * @param taskId Task ID
     * @param fallback 回退版本
     * @return 最新已发布版本
     */
    private TaskSnapshot latestOrFallback(String taskId, TaskSnapshot fallback) {
        return store.findLatest(taskId).orElse(fallback);
    }
}
