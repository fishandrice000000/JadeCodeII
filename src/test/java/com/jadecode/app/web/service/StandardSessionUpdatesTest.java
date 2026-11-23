package com.jadecode.app.web.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.app.web.ModelPreviewSource;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.SqliteDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实 SQLite 和固定模型片段验证会话更新的补发、实时提交、预览替换和游标错误。
 * 场景对应 SPEC 08 的快照游标衔接和实时片段契约。
 */
class StandardSessionUpdatesTest {

    /** 每次测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 验证快照之后的已提交更新会先按顺序补发。
     *
     * @throws Exception 创建临时目录或等待事件失败
     */
    @Test
    void replaysCommittedUpdatesAfterCursor() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            Session session = TaskSessions.create(database, workspace);
            store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();
            store.acceptUserMessage(session.id(), "request-2", "第二份", 8);

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, new FakePreviews(),
                    Duration.ofMillis(20), 16)) {
                TestSubscriber subscriber = new TestSubscriber(true);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                SessionUpdates.Event event = subscriber.awaitEvent();
                SessionUpdates.Committed committed = assertInstanceOf(SessionUpdates.Committed.class, event);
                assertEquals(cursor + 1, committed.update().cursor().commitPosition());
                assertEquals(1, committed.update().changes().messages().size());
                assertEquals("第二份", committed.update().changes().messages().get(0).value().body());
            }
        }
    }

    /**
     * 验证订阅之后的新提交会在轮询中实时送达。
     *
     * @throws Exception 创建临时目录或等待事件失败
     */
    @Test
    void deliversLiveCommittedUpdates() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            Session session = TaskSessions.create(database, workspace);
            store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, new FakePreviews(),
                    Duration.ofMillis(20), 16)) {
                TestSubscriber subscriber = new TestSubscriber(true);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                store.acceptUserMessage(session.id(), "request-2", "实时追加", 8);

                SessionUpdates.Event event = subscriber.awaitEvent();
                SessionUpdates.Committed committed = assertInstanceOf(SessionUpdates.Committed.class, event);
                assertEquals(cursor + 1, committed.update().cursor().commitPosition());
                assertEquals("实时追加", committed.update().changes().messages().get(0).value().body());
            }
        }
    }

    /**
     * 验证同一请求的新尝试替换旧预览，并过滤其他 Session 的片段。
     *
     * @throws Exception 创建临时目录或等待事件失败
     */
    @Test
    void replacesPreviewAttemptsAndFiltersOtherSessions() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Path otherWorkspace = Files.createDirectories(folder.resolve("other"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            FakePreviews previews = new FakePreviews();
            Session session = TaskSessions.create(database, workspace);
            Session other = TaskSessions.create(database, otherWorkspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            MessageReceipt otherReceipt = (MessageReceipt) store.acceptUserMessage(other.id(), "request-2", "另一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, previews,
                    Duration.ofMillis(20), 16)) {
                TestSubscriber subscriber = new TestSubscriber(false);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                previews.emit(new ModelUpdate(otherReceipt.runId(), Optional.empty(), "mr-other", 1,
                        new ModelAdapter.TextDelta("其他会话")));
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 1,
                        new ModelAdapter.TextDelta("第一次尝试")));
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 2,
                        new ModelAdapter.TextDelta("第二次尝试")));
                awaitPreviewIdle(updates);
                subscriber.request(Long.MAX_VALUE);

                SessionUpdates.Event event = subscriber.awaitEvent();
                SessionUpdates.Preview preview = assertInstanceOf(SessionUpdates.Preview.class, event);
                assertEquals(2, preview.update().attemptNumber());
                assertEquals("第二次尝试",
                        assertInstanceOf(ModelAdapter.TextDelta.class, preview.update().update()).text());
                assertNull(subscriber.awaitEvent(Duration.ofMillis(100)));
            }
        }
    }

    /**
     * 验证同一次尝试的片段按到达顺序保留，而不是后一个覆盖前一个。
     *
     * @throws Exception 创建临时目录或等待事件失败
     */
    @Test
    void preservesSameAttemptPreviewOrder() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            FakePreviews previews = new FakePreviews();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, previews,
                    Duration.ofMillis(20), 16)) {
                TestSubscriber subscriber = new TestSubscriber(false);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 1,
                        new ModelAdapter.TextDelta("A")));
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 1,
                        new ModelAdapter.TextDelta("B")));
                awaitPreviewIdle(updates);
                subscriber.request(Long.MAX_VALUE);

                SessionUpdates.Preview first = assertInstanceOf(SessionUpdates.Preview.class,
                        subscriber.awaitEvent());
                assertEquals("A", assertInstanceOf(ModelAdapter.TextDelta.class, first.update().update()).text());
                SessionUpdates.Preview second = assertInstanceOf(SessionUpdates.Preview.class,
                        subscriber.awaitEvent());
                assertEquals("B", assertInstanceOf(ModelAdapter.TextDelta.class, second.update().update()).text());
                assertNull(subscriber.awaitEvent(Duration.ofMillis(100)));
            }
        }
    }

    /**
     * 验证慢订阅者不会阻塞 Runtime 片段回调，也不会阻塞同一 Session 的其他连接。
     *
     * @throws Exception 创建临时目录、等待事件或释放闩锁失败
     */
    @Test
    void slowSubscriberDoesNotBlockPreviewCallbackOrOtherConnection() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            FakePreviews previews = new FakePreviews();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, previews,
                    Duration.ofMillis(20), 16)) {
                BlockingSubscriber blocking = new BlockingSubscriber();
                TestSubscriber normal = new TestSubscriber(true);
                var publisher = updates.updatesAfter(new ReplayCursor(session.id(), cursor));
                publisher.subscribe(blocking);
                publisher.subscribe(normal);

                long started = System.nanoTime();
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 1,
                        new ModelAdapter.TextDelta("慢连接")));
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue(elapsedMillis < 1_000, "模型片段回调被慢订阅者阻塞: " + elapsedMillis + "ms");
                assertTrue(blocking.entered.await(2, TimeUnit.SECONDS));
                SessionUpdates.Preview preview = assertInstanceOf(SessionUpdates.Preview.class,
                        normal.awaitEvent());
                assertEquals("慢连接",
                        assertInstanceOf(ModelAdapter.TextDelta.class, preview.update().update()).text());
                blocking.release.countDown();
            }
        }
    }

    /**
     * 验证预览队列上限只保留最新的不同请求。
     *
     * @throws Exception 创建临时目录或等待事件失败
     */
    @Test
    void boundsPreviewQueue() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            FakePreviews previews = new FakePreviews();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, previews,
                    Duration.ofMillis(20), 2)) {
                TestSubscriber subscriber = new TestSubscriber(false);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                for (int attempt = 1; attempt <= 4; attempt++) {
                    previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-" + attempt, 1,
                            new ModelAdapter.TextDelta("片段 " + attempt)));
                }
                awaitPreviewIdle(updates);
                subscriber.request(Long.MAX_VALUE);
                SessionUpdates.Preview first = assertInstanceOf(SessionUpdates.Preview.class,
                        subscriber.awaitEvent());
                SessionUpdates.Preview second = assertInstanceOf(SessionUpdates.Preview.class,
                        subscriber.awaitEvent());
                assertEquals("mr-3", first.update().modelRequestId());
                assertEquals("mr-4", second.update().modelRequestId());
                assertNull(subscriber.awaitEvent(Duration.ofMillis(100)));
            }
        }
    }

    /**
     * 验证不存在的 Session 和越界游标在建立订阅前被拒绝。
     *
     * @throws Exception 创建临时目录失败
     */
    @Test
    void rejectsMissingSessionAndFutureCursor() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            Session session = TaskSessions.create(database, workspace);
            store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, new FakePreviews(),
                    Duration.ofMillis(20), 16)) {
                assertThrows(NoSuchElementException.class,
                        () -> updates.updatesAfter(new ReplayCursor("session-missing", 0)));
                assertThrows(IllegalArgumentException.class,
                        () -> updates.updatesAfter(new ReplayCursor(session.id(), cursor + 100)));
            }
        }
    }

    /**
     * 验证取消后不再接收片段。
     *
     * @throws Exception 创建临时目录失败
     */
    @Test
    void cancelStopsPreviewDelivery() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            HistoryReader history = database.historyReader();
            FakePreviews previews = new FakePreviews();
            Session session = TaskSessions.create(database, workspace);
            MessageReceipt receipt = (MessageReceipt) store.acceptUserMessage(session.id(), "request-1", "第一份", 8);
            long cursor = history.readSnapshot(session.id()).orElseThrow().cursor().commitPosition();

            try (StandardSessionUpdates updates = new StandardSessionUpdates(history, store, previews,
                    Duration.ofMillis(20), 16)) {
                TestSubscriber subscriber = new TestSubscriber(true);
                updates.updatesAfter(new ReplayCursor(session.id(), cursor)).subscribe(subscriber);
                subscriber.cancel();
                previews.emit(new ModelUpdate(receipt.runId(), Optional.empty(), "mr-1", 1,
                        new ModelAdapter.TextDelta("取消后")));
                assertNull(subscriber.awaitEvent(Duration.ofMillis(100)));
            }
        }
    }

    /**
     * 等待预览交接队列清空，避免异步分发与下游请求竞争。
     *
     * @param updates 标准会话更新
     * @throws InterruptedException 等待时被中断
     */
    private static void awaitPreviewIdle(StandardSessionUpdates updates) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!updates.previewHandoffIdle()) {
            assertTrue(System.nanoTime() < deadline, "预览交接未在时限内空闲");
            Thread.sleep(5);
        }
    }

    /** 保存 Runtime 片段监听器并允许测试主动发送。 */
    private static final class FakePreviews implements ModelPreviewSource {

        /** 已登记的监听器。 */
        private final List<Consumer<ModelUpdate>> listeners = new CopyOnWriteArrayList<>();

        @Override
        public void addListener(Consumer<ModelUpdate> listener) {
            listeners.add(listener);
        }

        /**
         * 向所有监听器发送一个片段。
         *
         * @param update 模型片段
         */
        void emit(ModelUpdate update) {
            for (Consumer<ModelUpdate> listener : listeners) {
                listener.accept(update);
            }
        }
    }

    /** 在收到预览后阻塞的订阅者，用于验证 Runtime 回调与网络写出解耦。 */
    private static final class BlockingSubscriber implements Flow.Subscriber<SessionUpdates.Event> {

        /** 已进入 onNext 的通知。 */
        private final CountDownLatch entered = new CountDownLatch(1);

        /** 允许 onNext 返回的闩锁。 */
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(SessionUpdates.Event event) {
            if (event instanceof SessionUpdates.Preview) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void onError(Throwable failure) {
        }

        @Override
        public void onComplete() {
        }
    }

    /** 收集会话更新事件并提供等待方法。 */
    private static final class TestSubscriber implements Flow.Subscriber<SessionUpdates.Event> {

        /** 收到的事件。 */
        private final LinkedBlockingQueue<SessionUpdates.Event> events = new LinkedBlockingQueue<>();

        /** 是否在 onSubscribe 时请求全部事件。 */
        private final boolean requestOnSubscribe;

        /** 上游订阅。 */
        private Flow.Subscription subscription;

        /**
         * 创建测试订阅。
         *
         * @param requestOnSubscribe 是否在 onSubscribe 时请求全部事件
         */
        TestSubscriber(boolean requestOnSubscribe) {
            this.requestOnSubscribe = requestOnSubscribe;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (requestOnSubscribe) {
                subscription.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(SessionUpdates.Event event) {
            events.add(event);
        }

        @Override
        public void onError(Throwable failure) {
        }

        @Override
        public void onComplete() {
        }

        /**
         * 请求指定数量的事件。
         *
         * @param count 事件数量
         */
        void request(long count) {
            assertNotNull(subscription);
            subscription.request(count);
        }

        /**
         * 取消订阅。
         */
        void cancel() {
            if (subscription != null) {
                subscription.cancel();
            }
        }

        /**
         * 等待下一个事件。
         *
         * @return 收到的事件
         * @throws InterruptedException 等待时被中断
         */
        SessionUpdates.Event awaitEvent() throws InterruptedException {
            SessionUpdates.Event event = events.poll(2, TimeUnit.SECONDS);
            assertNotNull(event);
            return event;
        }

        /**
         * 在指定时间内等待下一个事件。
         *
         * @param timeout 最长等待时间
         * @return 收到的事件，超时返回空
         * @throws InterruptedException 等待时被中断
         */
        SessionUpdates.Event awaitEvent(Duration timeout) throws InterruptedException {
            return events.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }
    }
}
