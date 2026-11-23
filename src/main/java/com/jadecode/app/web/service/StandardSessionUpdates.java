package com.jadecode.app.web.service;

import com.jadecode.app.web.ModelPreviewSource;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 以 SQLite 提交日志和 Runtime 模型片段实现会话实时更新。
 * 每个订阅先从给定游标补发已提交更新，再按固定间隔补读后续提交；
 * 模型片段通过独立的有界队列转发，不等待数据库或网络写入。
 */
public final class StandardSessionUpdates implements SessionUpdates, AutoCloseable {

    /** 默认的提交补读间隔。 */
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(200);

    /** 默认的单订阅预览队列上限。 */
    public static final int DEFAULT_PREVIEW_QUEUE_LIMIT = 256;

    /** 记录订阅轮询和预览转发异常。 */
    private static final System.Logger LOGGER = System.getLogger(StandardSessionUpdates.class.getName());

    /** 读取已提交更新和会话存在性。 */
    private final HistoryReader history;

    /** 读取 run 与 Session 的归属，用于过滤模型片段。 */
    private final ExecutionStore store;

    /** 提交补读间隔。 */
    private final Duration pollInterval;

    /** 单个订阅允许保留的预览上限。 */
    private final int previewQueueLimit;

    /** 执行提交补读的调度器。 */
    private final ScheduledExecutorService scheduler;

    /** 执行预览交接和网络写出的执行器。 */
    private final ExecutorService writerExecutor;

    /** Runtime 片段交接队列，避免在模型回调线程上查询 SQLite 或写网络。 */
    private final Queue<ModelUpdate> previewHandoff = new ConcurrentLinkedQueue<>();

    /** 预览交接的串行化计数。 */
    private final AtomicInteger previewWip = new AtomicInteger();

    /** 当前活跃订阅。 */
    private final CopyOnWriteArraySet<Connection> connections = new CopyOnWriteArraySet<>();

    /** run 到 Session 的短期映射，避免每个片段重复查询。 */
    private final ConcurrentHashMap<String, String> runSessions = new ConcurrentHashMap<>();

    /** 是否已经关闭。 */
    private volatile boolean closed;

    /**
     * 使用默认补读间隔和预览队列上限创建会话更新。
     *
     * @param history 提交历史读取器
     * @param store 执行存储
     * @param previews Runtime 模型片段来源
     */
    public StandardSessionUpdates(HistoryReader history, ExecutionStore store, ModelPreviewSource previews) {
        this(history, store, previews, DEFAULT_POLL_INTERVAL, DEFAULT_PREVIEW_QUEUE_LIMIT);
    }

    /**
     * 使用指定补读间隔和预览队列上限创建会话更新。
     *
     * @param history 提交历史读取器
     * @param store 执行存储
     * @param previews Runtime 模型片段来源
     * @param pollInterval 提交补读间隔
     * @param previewQueueLimit 单订阅预览队列上限
     * @throws IllegalArgumentException 补读间隔不是正数或预览上限小于一
     */
    public StandardSessionUpdates(HistoryReader history, ExecutionStore store, ModelPreviewSource previews,
            Duration pollInterval, int previewQueueLimit) {
        this.history = Objects.requireNonNull(history, "history");
        this.store = Objects.requireNonNull(store, "store");
        ModelPreviewSource source = Objects.requireNonNull(previews, "previews");
        Objects.requireNonNull(pollInterval, "pollInterval");
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("补读间隔必须为正数");
        }
        if (previewQueueLimit < 1) {
            throw new IllegalArgumentException("预览队列上限必须大于零");
        }
        this.pollInterval = pollInterval;
        this.previewQueueLimit = previewQueueLimit;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "session-updates");
            thread.setDaemon(true);
            return thread;
        });
        this.writerExecutor = Executors.newVirtualThreadPerTaskExecutor();
        source.addListener(this::onModelUpdate);
    }

    /**
     * 从客户端已经应用的排他游标创建订阅。
     * 在返回前完成游标校验和第一次补读，非法游标直接拒绝，不建立 SSE 响应。
     *
     * @param after 指定会话与已应用提交位置的游标
     * @return 按订阅需求发送事件的发布者
     * @throws NoSuchElementException 游标对应的会话不存在
     * @throws IllegalArgumentException 游标位置超出可读范围或所属会话不一致
     * @throws IllegalStateException 更新组件已经关闭
     */
    @Override
    public Flow.Publisher<Event> updatesAfter(ReplayCursor after) {
        Objects.requireNonNull(after, "after");
        if (closed) {
            throw new IllegalStateException("会话更新组件已经关闭");
        }
        List<CommittedUpdate> initial = history.readUpdatesAfter(after);
        long cursor = initial.isEmpty() ? after.commitPosition()
                : initial.getLast().cursor().commitPosition();
        return subscriber -> {
            Objects.requireNonNull(subscriber, "subscriber");
            Connection connection = new Connection(subscriber, after.sessionId(), cursor, initial);
            subscriber.onSubscribe(connection);
            connection.start();
        };
    }

    /**
     * 停止调度器并结束所有订阅。
     * 已提交记录仍保留在 SQLite，重连时从快照重新读取。
     */
    @Override
    public void close() {
        closed = true;
        for (Connection connection : connections) {
            connection.fail(new IllegalStateException("会话更新组件已经关闭"));
        }
        connections.clear();
        scheduler.shutdownNow();
        writerExecutor.shutdownNow();
        awaitTermination(scheduler, "会话提交补读");
        awaitTermination(writerExecutor, "会话实时写出");
    }

    /**
     * 等待执行器退出，避免关闭 SQLite 后仍有后台线程访问数据库。
     *
     * @param executor 已请求停止的执行器
     * @param label 日志说明
     */
    private static void awaitTermination(java.util.concurrent.ExecutorService executor, String label) {
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.log(System.Logger.Level.WARNING, label + "执行器未在关闭时限内退出");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 接收 Runtime 片段并交接给 Web 侧执行器。
     * 本方法不查询 SQLite，也不等待任何订阅者写出。
     *
     * @param update 当前模型片段
     */
    private void onModelUpdate(ModelUpdate update) {
        if (closed || connections.isEmpty()) {
            return;
        }
        previewHandoff.add(update);
        schedulePreviewDispatch();
    }

    /**
     * 安排一次预览交接任务。
     * Runtime 回调只负责入队和安排，实际 Session 查询与订阅分发在 Web 侧执行。
     */
    private void schedulePreviewDispatch() {
        if (previewWip.getAndIncrement() != 0) {
            return;
        }
        try {
            writerExecutor.execute(this::drainPreviewHandoff);
        } catch (RejectedExecutionException closedExecutor) {
            previewWip.decrementAndGet();
        }
    }

    /**
     * 串行交接队列中的模型片段，直到队列暂时为空。
     */
    private void drainPreviewHandoff() {
        int missed = 1;
        for (;;) {
            ModelUpdate update;
            while ((update = previewHandoff.poll()) != null) {
                dispatchPreview(update);
            }
            missed = previewWip.addAndGet(-missed);
            if (missed == 0) {
                return;
            }
        }
    }

    /**
     * 查询片段所属 Session 并交给各订阅入队。
     *
     * @param update 当前模型片段
     */
    private void dispatchPreview(ModelUpdate update) {
        try {
            String sessionId = sessionOf(update.runId());
            if (sessionId == null) {
                return;
            }
            for (Connection connection : connections) {
                connection.offerPreview(update, sessionId);
            }
        } catch (RuntimeException failure) {
            LOGGER.log(System.Logger.Level.WARNING, "分发模型片段失败", failure);
        }
    }

    /**
     * 判断片段交接队列是否已经空闲。
     * 供同包测试在请求下游事件前确认所有预览已入队。
     *
     * @return 没有待交接片段且没有正在执行的交接任务时为 true
     */
    boolean previewHandoffIdle() {
        return previewHandoff.isEmpty() && previewWip.get() == 0;
    }

    /**
     * 查询 run 所属 Session，并缓存结果。
     *
     * @param runId run ID
     * @return 所属 Session ID，run 尚不可读时为空
     */
    private String sessionOf(String runId) {
        String known = runSessions.get(runId);
        if (known != null) {
            return known;
        }
        Optional<RunProgress> progress = store.findRun(runId);
        if (progress.isEmpty()) {
            return null;
        }
        String sessionId = progress.orElseThrow().run().sessionId();
        runSessions.put(runId, sessionId);
        return sessionId;
    }

    /**
     * 表示一个 SSE 订阅，按需求顺序发送已提交更新和模型预览。
     * 已提交更新进入不受预览上限影响的队列；预览按同一请求替换旧尝试。
     */
    private final class Connection implements Flow.Subscription {

        /** 下游订阅方。 */
        private final Flow.Subscriber<? super Event> subscriber;

        /** 订阅所属 Session ID。 */
        private final String sessionId;

        /** 已提交更新队列。 */
        private final Deque<Event> committed = new ArrayDeque<>();

        /** 模型预览队列。 */
        private final Deque<Preview> previewQueue = new ArrayDeque<>();

        /** 当前可用的请求数量。 */
        private final AtomicLong demand = new AtomicLong();

        /** 串行化下游发送的唤醒计数。 */
        private final AtomicInteger wip = new AtomicInteger();

        /** 已应用或已排队的最后提交位置。 */
        private long cursor;

        /** 订阅是否已经取消或失败。 */
        private volatile boolean cancelled;

        /** 固定间隔补读任务。 */
        private ScheduledFuture<?> pollTask;

        /** 是否已经加入活跃订阅集合。 */
        private boolean started;

        /**
         * 创建订阅并接收首次补读结果。
         *
         * @param subscriber 下游订阅方
         * @param sessionId 订阅所属 Session ID
         * @param cursor 首次补读后的游标
         * @param initial 首次补读得到的已提交更新
         */
        Connection(Flow.Subscriber<? super Event> subscriber, String sessionId, long cursor,
                List<CommittedUpdate> initial) {
            this.subscriber = subscriber;
            this.sessionId = sessionId;
            this.cursor = cursor;
            for (CommittedUpdate update : initial) {
                committed.addLast(new Committed(update));
            }
        }

        /**
         * 开始订阅，加入活跃集合并安排补读。
         */
        void start() {
            synchronized (this) {
                if (cancelled || started) {
                    return;
                }
                started = true;
            }
            connections.add(this);
            try {
                pollTask = scheduler.scheduleWithFixedDelay(this::poll,
                        Math.max(1, pollInterval.toMillis()), Math.max(1, pollInterval.toMillis()),
                        TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException closedScheduler) {
                fail(closedScheduler);
                return;
            }
            scheduleDrain();
        }

        /**
         * 接收下游请求数量。
         *
         * @param count 本次请求的事件数量
         */
        @Override
        public void request(long count) {
            if (count <= 0) {
                fail(new IllegalArgumentException("请求数量必须大于零"));
                return;
            }
            if (cancelled) {
                return;
            }
            demand.getAndUpdate(current -> current > Long.MAX_VALUE - count ? Long.MAX_VALUE : current + count);
            scheduleDrain();
        }

        /**
         * 取消订阅并停止补读。
         */
        @Override
        public void cancel() {
            stop();
        }

        /**
         * 按固定间隔补读已提交更新。
         */
        private void poll() {
            long after;
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                after = cursor;
            }
            try {
                List<CommittedUpdate> updates = history.readUpdatesAfter(new ReplayCursor(sessionId, after));
                for (CommittedUpdate update : updates) {
                    synchronized (this) {
                        if (cancelled) {
                            return;
                        }
                        cursor = update.cursor().commitPosition();
                        committed.addLast(new Committed(update));
                    }
                }
                scheduleDrain();
            } catch (NoSuchElementException | IllegalArgumentException terminal) {
                fail(terminal);
            } catch (RuntimeException failure) {
                LOGGER.log(System.Logger.Level.WARNING, "读取会话提交更新失败", failure);
                fail(failure);
            }
        }

        /**
         * 接收一个模型片段；只保留匹配 Session 的订阅。
         *
         * @param update 模型片段
         * @param updateSessionId 片段所属 Session ID
         */
        void offerPreview(ModelUpdate update, String updateSessionId) {
            if (!sessionId.equals(updateSessionId)) {
                return;
            }
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                int attempt = update.attemptNumber();
                previewQueue.removeIf(event -> samePreviewRequest(event.update(), update)
                        && event.update().attemptNumber() < attempt);
                for (Preview event : previewQueue) {
                    if (samePreviewRequest(event.update(), update)
                            && event.update().attemptNumber() > attempt) {
                        return;
                    }
                }
                while (previewQueue.size() >= previewQueueLimit) {
                    previewQueue.removeFirst();
                }
                previewQueue.addLast(new Preview(update));
            }
            scheduleDrain();
        }

        /**
         * 判断两个片段是否属于同一 run 和逻辑模型请求。
         *
         * @param existing 已入队的片段
         * @param incoming 新片段
         * @return 属于同一预览序列时为 true
         */
        private boolean samePreviewRequest(ModelUpdate existing, ModelUpdate incoming) {
            return existing.runId().equals(incoming.runId())
                    && existing.modelRequestId().equals(incoming.modelRequestId());
        }

        /**
         * 安排一次下游写出。网络写出不在 Runtime 回调或补读调度线程上执行。
         */
        private void scheduleDrain() {
            if (wip.getAndIncrement() != 0) {
                return;
            }
            try {
                writerExecutor.execute(this::drain);
            } catch (RejectedExecutionException closedExecutor) {
                fail(closedExecutor);
            }
        }

        /**
         * 向下游发送可交付的事件。已提交更新优先于预览。
         */
        private void drain() {
            int missed = 1;
            for (;;) {
                if (isCancelled()) {
                    return;
                }
                long requested = demand.getAndSet(0);
                long emitted = 0;
                while (emitted < requested) {
                    Event event = pollEvent();
                    if (event == null) {
                        break;
                    }
                    try {
                        subscriber.onNext(event);
                    } catch (RuntimeException failure) {
                        fail(failure);
                        return;
                    }
                    emitted++;
                }
                if (emitted < requested) {
                    demand.addAndGet(requested - emitted);
                }
                missed = wip.addAndGet(-missed);
                if (missed == 0) {
                    return;
                }
            }
        }

        /**
         * 判断订阅是否已经停止。
         *
         * @return 已取消或失败时为 true
         */
        private synchronized boolean isCancelled() {
            return cancelled;
        }

        /**
         * 从已提交队列或预览队列取出下一项。
         *
         * @return 下一项事件，两个队列均为空时为空
         */
        private synchronized Event pollEvent() {
            if (cancelled) {
                return null;
            }
            Event event = committed.pollFirst();
            if (event != null) {
                return event;
            }
            return previewQueue.pollFirst();
        }

        /**
         * 结束订阅并通知下游。
         *
         * @param failure 终止原因
         */
        void fail(Throwable failure) {
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                committed.clear();
                previewQueue.clear();
                if (pollTask != null) {
                    pollTask.cancel(false);
                }
            }
            connections.remove(this);
            subscriber.onError(failure);
        }

        /**
         * 正常停止订阅并清理资源。
         */
        private void stop() {
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                committed.clear();
                previewQueue.clear();
                if (pollTask != null) {
                    pollTask.cancel(false);
                }
            }
            connections.remove(this);
        }
    }
}
