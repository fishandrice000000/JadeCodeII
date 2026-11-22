package com.jadecode.harness.task;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutSummary;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MaintenanceBatch;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Publication;
import com.jadecode.harness.task.TaskStore.RolloutRequest;
import com.jadecode.harness.task.TaskStore.RolloutState;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 按 Task 独立协调后台记忆整理。
 * 同一 Task 同时至多一轮；每轮先补登记关联 Session 的遗漏区间，再领取当时所有待处理请求和笔记。
 * 提炼在数据库事务之外执行，发布时校验基线版本并原子提交新版、变更历史和完成标记。
 * 版本冲突时基于最新版本重新合并，保留用户编辑；失败请求和笔记留在待处理状态。
 */
public final class StandardTaskMaintainer implements TaskMaintainer {

    /** 记录后台维护失败的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardTaskMaintainer.class.getName());

    /** 发布基线冲突时最多重新合并并提交的次数。 */
    private static final int PUBLISH_ATTEMPTS = 3;

    /** 保存 Task、rollout 和笔记的存储。 */
    private final TaskStore store;

    /** 读取 Session 和 Workspace。 */
    private final ExecutionStore executions;

    /** 读取已提交历史。 */
    private final HistoryReader history;

    /** 读取验收报告。 */
    private final VerificationStore verifications;

    /** 提炼单个 rollout 区间。 */
    private final TaskMemoryExtractor extractor;

    /** 维护配置。 */
    private final TaskMaintenanceSettings settings;

    /** 承载后台维护任务的执行器。 */
    private final Executor executor;

    /** 每个 Task 当前进行中的一轮维护。 */
    private final Map<String, CompletableFuture<TaskSnapshot>> rounds = new HashMap<>();

    /**
     * 创建 Task 维护器。
     *
     * @param store 保存 Task、rollout 和笔记的存储
     * @param executions 读取 Session 和 Workspace
     * @param history 读取已提交历史
     * @param verifications 读取验收报告
     * @param extractor 提炼单个 rollout 区间
     * @param settings 维护配置
     * @param executor 承载后台维护任务的执行器，须与 Runtime 的阻塞等待隔离
     */
    public StandardTaskMaintainer(TaskStore store, ExecutionStore executions, HistoryReader history,
            VerificationStore verifications, TaskMemoryExtractor extractor, TaskMaintenanceSettings settings,
            Executor executor) {
        this.store = Objects.requireNonNull(store, "store");
        this.executions = Objects.requireNonNull(executions, "executions");
        this.history = Objects.requireNonNull(history, "history");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * 安排一轮异步整理。相同 Task 同时至多有一轮，已有整理时等待同一轮结果。
     *
     * @param taskId 需要追赶执行记录的 Task ID
     * @return 本轮结束后可读取的最新发布版本
     */
    @Override
    public CompletionStage<TaskSnapshot> maintain(String taskId) {
        Objects.requireNonNull(taskId, "taskId");
        TaskSnapshot initial = store.findLatest(taskId)
                .orElseThrow(() -> new NoSuchElementException("Task " + taskId));
        CompletableFuture<TaskSnapshot> created;
        synchronized (rounds) {
            CompletableFuture<TaskSnapshot> existing = rounds.get(taskId);
            if (existing != null) {
                return existing;
            }
            created = new CompletableFuture<>();
            rounds.put(taskId, created);
        }
        try {
            executor.execute(() -> runRound(taskId, created, initial));
        } catch (RuntimeException rejected) {
            synchronized (rounds) {
                rounds.remove(taskId, created);
            }
            created.completeExceptionally(rejected);
        }
        return created;
    }

    /**
     * 在开始、续接或 Compaction 后重组上下文时触发整理并有限等待。
     *
     * @param sessionId 正在组装上下文的 Session ID
     * @param maxWait 允许等待后台维护的最长时间，零表示立即读取
     * @return 已发布的 Task 和覆盖范围
     * @throws java.util.NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 最长等待时间为负
     * @throws InterruptedException 等待维护时执行线程被中断
     */
    @Override
    public Optional<TaskSnapshot> refreshForContext(String sessionId, Duration maxWait) throws InterruptedException {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(maxWait, "maxWait");
        if (maxWait.isNegative()) {
            throw new IllegalArgumentException("Task context wait cannot be negative");
        }
        Session session = executions.findSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        CompletableFuture<TaskSnapshot> round = maintain(session.taskId()).toCompletableFuture();
        if (!maxWait.isZero()) {
            try {
                round.get(maxWait.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                // 超时后使用当时已发布的版本，后台继续完成本轮
            } catch (ExecutionException failure) {
                LOGGER.log(Level.WARNING, "Task 维护失败，沿用已发布版本: " + session.taskId(), failure);
            }
        }
        return store.findLatest(session.taskId());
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
     * 执行一轮后台维护并完成 future。
     *
     * @param taskId Task ID
     * @param result 本轮结果
     * @param fallback 本轮开始时的已发布版本
     */
    private void runRound(String taskId, CompletableFuture<TaskSnapshot> result, TaskSnapshot fallback) {
        try {
            result.complete(runRounds(taskId, fallback));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            safeComplete(result, taskId, fallback);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 维护失败: " + taskId, failure);
            safeComplete(result, taskId, fallback);
        } finally {
            synchronized (rounds) {
                rounds.remove(taskId, result);
            }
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
     * 连续执行维护，直到没有新到请求或笔记。
     * 单轮内失败的请求保持待处理，但不在本次调用中立即重试。
     *
     * @param taskId Task ID
     * @param fallback 读取失败时使用的已发布版本
     * @return 最新已发布版本
     * @throws InterruptedException 提炼过程被中断
     */
    private TaskSnapshot runRounds(String taskId, TaskSnapshot fallback) throws InterruptedException {
        Set<String> seenRequests = new HashSet<>();
        Set<String> seenNotes = new HashSet<>();
        TaskSnapshot latest = latestOrFallback(taskId, fallback);
        while (true) {
            catchUp(taskId);
            MaintenanceBatch batch = store.readPendingMaintenance(taskId);
            latest = batch.base();
            if (batch.requests().isEmpty() && batch.notes().isEmpty()) {
                return latest;
            }
            boolean newWork = batch.requests().stream().anyMatch(request -> !seenRequests.contains(request.id()))
                    || batch.notes().stream().anyMatch(note -> !seenNotes.contains(note.toolCallId()));
            if (!newWork) {
                return latest;
            }
            batch.requests().forEach(request -> seenRequests.add(request.id()));
            batch.notes().forEach(note -> seenNotes.add(note.toolCallId()));
            latest = processBatch(batch);
        }
    }

    /**
     * 补登记同一 Task 下各 Session 尚未登记的完整区间。
     *
     * @param taskId Task ID
     * @throws InterruptedException 查询历史时被中断
     */
    private void catchUp(String taskId) throws InterruptedException {
        for (Session session : store.findSessionsByTask(taskId)) {
            RolloutState state = store.readRolloutState(session.id());
            if (state.latestEvidenceSequence() <= state.registeredThrough()) {
                continue;
            }
            SessionHistory full = history.readHistory(session.id())
                    .orElseThrow(() -> new NoSuchElementException("Session " + session.id()));
            List<Evidence<VerificationReport>> reports = reportsForSession(session.id(), full);
            TaskSnapshot base = store.findLatest(taskId)
                    .orElseThrow(() -> new NoSuchElementException("Task " + taskId));
            List<HistoryRange> groups = TaskRolloutPlanner.plan(session.id(), full, base, session.workspace(),
                    reports, state, settings);
            if (!groups.isEmpty()) {
                store.registerRolloutGroups(session.id(), groups);
            }
        }
    }

    /**
     * 提炼一轮请求和笔记，并在需要时发布新版本。
     *
     * @param batch 本轮开始时的基线和材料
     * @return 本轮结束后的最新已发布版本
     * @throws InterruptedException 提炼被中断
     */
    private TaskSnapshot processBatch(MaintenanceBatch batch) throws InterruptedException {
        List<MemoryItem> summaryItems = new ArrayList<>();
        List<String> successfulRequests = new ArrayList<>();
        Map<String, List<Evidence<VerificationReport>>> reportsBySession = new HashMap<>();
        for (RolloutRequest request : batch.requests()) {
            Session session = executions.findSession(request.range().sessionId())
                    .orElseThrow(() -> new NoSuchElementException("Session " + request.range().sessionId()));
            SessionHistory rangeHistory = history.readHistoryRange(session.id(),
                    request.range().afterEvidenceSequence(), request.range().throughEvidenceSequence())
                    .orElseThrow(() -> new NoSuchElementException("Session " + session.id()));
            List<Evidence<VerificationReport>> reports = reportsBySession.computeIfAbsent(session.id(),
                    ignored -> reportsForSession(session.id(), history.readHistory(session.id())
                            .orElseThrow(() -> new NoSuchElementException("Session " + session.id()))))
                    .stream()
                    .filter(report -> report.sequence() > request.range().afterEvidenceSequence()
                            && report.sequence() <= request.range().throughEvidenceSequence())
                    .toList();
            RolloutContext context = new RolloutContext(batch.base(), session.workspace(), rangeHistory, reports);
            Optional<RolloutSummary> summary;
            try {
                summary = extractor.summarize(request, context);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (RuntimeException failure) {
                LOGGER.log(Level.WARNING, "rollout 提炼失败: " + request.id(), failure);
                summary = Optional.empty();
            }
            if (summary.isPresent()) {
                successfulRequests.add(request.id());
                summaryItems.addAll(summary.orElseThrow().items());
            }
        }
        List<MemoryNote> notes = batch.notes();
        if (successfulRequests.isEmpty() && notes.isEmpty()) {
            return latestOrFallback(batch.base().taskId(), batch.base());
        }
        if (successfulRequests.isEmpty()) {
            // 没有成功摘要时仍可发布笔记；先合并并判断是否有实际变化
            MergeOutcome outcome = merge(batch.base().memory(), summaryItems, notes);
            if (outcome.appliedNotes().isEmpty()) {
                store.markNotesReviewed(batch.base().taskId(), outcome.discardedNotes());
                return latestOrFallback(batch.base().taskId(), batch.base());
            }
        }
        return publishWithRetries(batch.base(), successfulRequests, summaryItems, notes);
    }

    /**
     * 按最新基线重新合并并提交，版本冲突时复用已提炼结果重试。
     *
     * @param initial 本轮开始时的基线
     * @param successfulRequests 成功提炼的请求 ID
     * @param summaryItems 已成功提炼的事实
     * @param notes 本轮已领取的笔记
     * @return 最新已发布版本
     */
    private TaskSnapshot publishWithRetries(TaskSnapshot initial, List<String> successfulRequests,
            List<MemoryItem> summaryItems, List<MemoryNote> notes) {
        TaskSnapshot base = initial;
        String taskId = initial.taskId();
        for (int attempt = 0; attempt < PUBLISH_ATTEMPTS; attempt++) {
            MergeOutcome outcome = merge(base.memory(), summaryItems, notes);
            Publication publication = new Publication(taskId, base.version(), outcome.memory(),
                    successfulRequests, outcome.appliedNotes(),
                    description(successfulRequests, summaryItems, outcome.appliedNotes()));
            Optional<TaskSnapshot> published = store.publish(publication);
            if (published.isPresent()) {
                store.markNotesReviewed(taskId, outcome.discardedNotes());
                return published.orElseThrow();
            }
            base = latestOrFallback(taskId, base);
        }
        return latestOrFallback(taskId, base);
    }

    /**
     * 合并事实和笔记，返回合并结果和笔记处理结果。
     *
     * @param base 当前已发布记忆
     * @param summaryItems 本轮摘要事实
     * @param notes 本轮笔记
     * @return 合并结果
     */
    private static MergeOutcome merge(List<MemoryItem> base, List<MemoryItem> summaryItems, List<MemoryNote> notes) {
        List<MemoryItem> merged = new ArrayList<>(base);
        for (MemoryItem item : summaryItems) {
            mergeItem(merged, item);
        }
        List<String> applied = new ArrayList<>();
        List<String> discarded = new ArrayList<>();
        for (MemoryNote note : notes) {
            boolean changed = mergeItem(merged, note.candidate());
            if (changed) {
                applied.add(note.toolCallId());
            } else {
                discarded.add(note.toolCallId());
            }
        }
        return new MergeOutcome(merged, applied, discarded);
    }

    /**
     * 合并一条事实。同一主题、同一适用范围按证据序号取新旧，迟到旧证据追加为补充。
     *
     * @param merged 当前记忆列表
     * @param incoming 待合并事实
     * @return 记忆列表发生变化时为 true
     */
    private static boolean mergeItem(List<MemoryItem> merged, MemoryItem incoming) {
        for (int index = 0; index < merged.size(); index++) {
            MemoryItem existing = merged.get(index);
            if (!existing.topic().equals(incoming.topic()) || !existing.scope().equals(incoming.scope())) {
                continue;
            }
            List<Long> evidence = union(existing.evidenceSequences(), incoming.evidenceSequences());
            long existingMax = maxEvidence(existing);
            long incomingMax = maxEvidence(incoming);
            String text;
            if (incomingMax > existingMax) {
                text = incoming.text();
            } else if (incomingMax < existingMax) {
                text = supplement(existing.text(), incoming.text(), incomingMax);
            } else if (existing.text().equals(incoming.text())) {
                text = existing.text();
            } else {
                text = supplement(existing.text(), incoming.text(), incomingMax);
            }
            MemoryItem updated = new MemoryItem(existing.topic(), existing.scope(), text, evidence);
            merged.set(index, updated);
            return !updated.equals(existing);
        }
        merged.add(incoming);
        return true;
    }

    /**
     * 把迟到旧证据追加到当前结论后，避免覆盖较新的结论。
     *
     * @param current 当前正文
     * @param supplement 较早正文
     * @param sequence 较早证据序号
     * @return 追加后的正文，已包含相同补充时保持原正文
     */
    private static String supplement(String current, String supplement, long sequence) {
        if (supplement.isBlank() || current.contains(supplement)) {
            return current;
        }
        return current + "\n补充（较早证据 #" + sequence + "）：" + supplement;
    }

    /**
     * 合并证据序号。
     *
     * @param left 已有证据
     * @param right 新增证据
     * @return 升序去重后的证据
     */
    private static List<Long> union(List<Long> left, List<Long> right) {
        return java.util.stream.Stream.concat(left.stream(), right.stream()).distinct().sorted().toList();
    }

    /**
     * 读取一条事实中的最大证据序号。
     *
     * @param item 事实
     * @return 最大证据序号，没有证据时为零
     */
    private static long maxEvidence(MemoryItem item) {
        return item.evidenceSequences().stream().mapToLong(Long::longValue).max().orElse(0);
    }

    /**
     * 读取 Session 内全部验收报告。
     *
     * @param sessionId Session ID
     * @param full 完整会话历史
     * @return 按证据序号排列的报告
     */
    private List<Evidence<VerificationReport>> reportsForSession(String sessionId, SessionHistory full) {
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
     * @param summaryItems 摘要事实
     * @param appliedNotes 采用的笔记
     * @return 简要说明
     */
    private static String description(List<String> successfulRequests, List<MemoryItem> summaryItems,
            List<String> appliedNotes) {
        return "纳入 " + successfulRequests.size() + " 个 rollout 区间、" + summaryItems.size()
                + " 条摘要事实，采用 " + appliedNotes.size() + " 条笔记";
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

    /**
     * 保存合并后的记忆和笔记处理结果。
     *
     * @param memory 合并后的完整记忆
     * @param appliedNotes 采用的笔记调用 ID
     * @param discardedNotes 未采用的笔记调用 ID
     */
    private record MergeOutcome(List<MemoryItem> memory, List<String> appliedNotes, List<String> discardedNotes) {

        /**
         * 保存合并结果。
         *
         * @param memory 合并后的完整记忆
         * @param appliedNotes 采用的笔记调用 ID
         * @param discardedNotes 未采用的笔记调用 ID
         */
        private MergeOutcome {
            memory = List.copyOf(memory);
            appliedNotes = List.copyOf(appliedNotes);
            discardedNotes = List.copyOf(discardedNotes);
        }
    }
}
