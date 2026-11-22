package com.jadecode.app.web.service;

import com.jadecode.app.web.ModelPreviewSource;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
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

    /** 接收 Runtime 预览。 */
    private final ModelPreviewSource previews;

    /** 提交补读间隔。 */
    private final Duration pollInterval;

    /** 单个订阅允许保留的预览上限。 */
    private final int previewQueueLimit;

    /** 执行提交补读的调度器。 */
    private final ScheduledExecutorService scheduler;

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
        this.previews = Objects.requireNonNull(previews, "previews");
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
        previews.addListener(this::onModelUpdate);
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
                : initial.get(initial.size() - 1).cursor().commitPosition();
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
    }

    /**
     * 接收 Runtime 片段并按 Session 分发给活跃订阅。
     *
     * @param update 当前模型片段
     */
    private void onModelUpdate(ModelUpdate update) {
        if (closed || connections.isEmpty()) {
            return;
        }
        String sessionId = sessionOf(update.runId());
        if (sessionId == null) {
            return;
        }
        for (Connection connection : connections) {
            connection.offerPreview(update, sessionId);
        }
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
            drain();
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
            drain();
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
                drain();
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
                previewQueue.removeIf(event -> event.update().runId().equals(update.runId())
                        && event.update().modelRequestId().equals(update.modelRequestId()));
                while (previewQueue.size() >= previewQueueLimit) {
                    previewQueue.removeFirst();
                }
                previewQueue.addLast(new Preview(update));
            }
            drain();
        }

        /**
         * 向下游发送可交付的事件。已提交更新优先于预览。
         */
        private void drain() {
            if (wip.getAndIncrement() != 0) {
                return;
            }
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
