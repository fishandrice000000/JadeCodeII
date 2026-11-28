package com.jadecode.harness.fixture;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.tool.Sandbox;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 供 Runtime 验收使用的可控 Sandbox 替身。
 * 按调用登记可编程的执行计划：Worker 回执、超时、环境异常或先产生真实文件副作用再丢失回执。
 * 停止可配置失败次数或挂起，创建可模拟缺少镜像，容器名可预置观察结果。
 * 全部操作记录在事件列表中，并按调用记录每次执行收到的等待时限，供测试按顺序断言。
 */
public final class RecordingSandbox implements Sandbox {

    /** 按发生顺序记录的环境操作事件。 */
    private final List<String> events = new CopyOnWriteArrayList<>();

    /** 每次执行按调用 ID 记录收到的等待时限，按尝试顺序排列。 */
    private final Map<String, List<Duration>> timeoutsByCall = new java.util.concurrent.ConcurrentHashMap<>();

    /** 每次执行按调用 ID 记录使用的环境，供核对挂载目录和缓存。 */
    private final Map<String, Environment> environmentsByCall = new java.util.concurrent.ConcurrentHashMap<>();

    /** 按登记 ID 保存创建时使用的环境，供执行时关联调用与挂载目录。 */
    private final Map<String, Environment> environmentsByRegistration = new java.util.concurrent.ConcurrentHashMap<>();

    /** 每条调用按尝试序号排列的执行计划，超出计划后使用默认成功回执。 */
    private final Map<String, List<ExecutionPlan>> plansByCall = new java.util.concurrent.ConcurrentHashMap<>();

    /** 剩余的停止失败次数，每次停止消耗一次。 */
    private final AtomicInteger stopFailuresRemaining = new AtomicInteger();

    /** 按容器名预置的观察结果。 */
    private final Map<String, Observation> observations = new java.util.concurrent.ConcurrentHashMap<>();

    /** 创建环境时是否报告缺少本地镜像。 */
    private volatile boolean imageMissing;

    /** 模拟创建容器命令失败时返回的错误。 */
    private volatile String creationFailure;

    /** 当前正在执行的停止操作数。 */
    private final AtomicInteger stopInFlight = new AtomicInteger();

    /** 观察到的停止操作最大并发数。 */
    private final AtomicInteger stopConcurrency = new AtomicInteger();

    /** 停止操作开始时的观察回调，用于核对停止发生的时点。 */
    private volatile Consumer<Registration> stopObserver;

    /** 是否让停止操作忽略中断并挂起，直到测试显式释放。 */
    private volatile boolean hangStops;

    /** 释放挂起停止操作的闩锁。 */
    private final java.util.concurrent.CountDownLatch hangRelease = new java.util.concurrent.CountDownLatch(1);

    /**
     * 创建可控的 Sandbox 替身。
     */
    public RecordingSandbox() {
    }

    /**
     * 按已持久化的登记创建环境，记录事件并按配置返回结果。
     *
     * @param environment 容器登记、工作目录、缓存与网络设置
     * @return 创建结果
     * @throws IOException 已配置的创建命令错误
     */
    @Override
    public CreationResult create(Environment environment) throws IOException {
        Objects.requireNonNull(environment, "environment");
        environmentsByRegistration.put(environment.registration().id(), environment);
        events.add("create:" + environment.registration().containerName() + ":"
                + environment.registration().imageIdentity());
        String failure = creationFailure;
        if (failure != null) {
            throw new IOException(failure);
        }
        return imageMissing ? CreationResult.IMAGE_MISSING : CreationResult.CREATED;
    }

    /**
     * 按容器名返回预置的观察结果，未预置时视为不存在。
     *
     * @param containerName 已持久化的容器名
     * @return 预置的实例状态，确认不存在时为空
     */
    @Override
    public Optional<Observation> find(String containerName) {
        Objects.requireNonNull(containerName, "containerName");
        return Optional.ofNullable(observations.get(containerName));
    }

    /**
     * 在登记的环境中执行一条调用，按调用计划产生回执、超时或环境异常。
     *
     * @param registration 执行使用的 Sandbox 登记
     * @param toolCallId 已授权且已有启动记录的持久调用 ID
     * @param block 从完整模型回复中读取的原始调用块
     * @param timeout 等待 Worker 回执的时限
     * @param excerptChars 单页回执字符额度
     * @param edit 已登记编辑计划
     * @return 计划配置的执行结果
     * @throws IOException 计划配置的环境异常
     * @throws TimeoutException 计划配置的超时
     * @throws InterruptedException 计划配置的中断
     */
    @Override
    public WorkerResult execute(Registration registration, String toolCallId, ToolCallBlock block, Duration timeout,
            int excerptChars, Optional<com.jadecode.harness.tool.FileEditIntentStore.Intent> edit)
            throws IOException, TimeoutException, InterruptedException {
        Objects.requireNonNull(registration, "registration");
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        events.add("execute:" + toolCallId + ":" + registration.id());
        Environment environment = environmentsByRegistration.get(registration.id());
        if (environment != null) {
            environmentsByCall.put(toolCallId, environment);
        }
        timeoutsByCall.computeIfAbsent(toolCallId, ignored -> new CopyOnWriteArrayList<>()).add(timeout);
        List<ExecutionPlan> plans = plansByCall.get(toolCallId);
        int attempt = (int) events.stream().filter(event -> event.startsWith("execute:" + toolCallId + ":")).count();
        ExecutionPlan plan = plans != null && attempt <= plans.size() ? plans.get(attempt - 1)
                : new ExecutionPlan(() -> {
                }, new WorkerOutcome(new WorkerResult(WorkerStatus.SUCCESS, "工具输出完成。")));
        plan.sideEffect().run();
        Outcome outcome = plan.outcome();
        while (outcome instanceof BlockedOutcome blocked) {
            // 闩锁释放后交付后续结果，线程被中断时直接抛出中断
            blocked.release().await();
            outcome = blocked.after();
        }
        if (outcome instanceof WorkerOutcome worker) {
            return worker.result();
        }
        if (outcome instanceof TimeoutOutcome) {
            throw new TimeoutException("计划超时: " + toolCallId);
        }
        throw new IOException("计划环境异常: " + toolCallId);
    }

    /**
     * 停止环境并记录事件，按剩余失败次数抛出异常。
     *
     * @param registration 需要停止的 Sandbox 登记
     * @throws IOException 配置的停止失败次数未耗尽时抛出
     */
    @Override
    public void stop(Registration registration) throws IOException, InterruptedException {
        Objects.requireNonNull(registration, "registration");
        int active = stopInFlight.incrementAndGet();
        stopConcurrency.accumulateAndGet(active, Math::max);
        try {
            events.add("stop:" + registration.containerName());
            Consumer<Registration> observer = stopObserver;
            if (observer != null) {
                observer.accept(registration);
            }
            if (hangStops) {
                // 模拟无视中断的停止操作：只有测试显式释放时才退出
                while (hangRelease.getCount() > 0) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ignored) {
                        // 刻意忽略中断，用于验证停止重试不会重叠
                    }
                }
            }
            if (stopFailuresRemaining.getAndUpdate(remaining -> remaining > 0 ? remaining - 1 : 0) > 0) {
                throw new IOException("Docker 不可达: " + registration.containerName());
            }
        } finally {
            stopInFlight.decrementAndGet();
        }
    }

    /**
     * 清理已停止的环境并记录事件。
     *
     * @param registration 需要清理的 Sandbox 登记
     */
    @Override
    public void remove(Registration registration) {
        Objects.requireNonNull(registration, "registration");
        events.add("remove:" + registration.containerName());
    }

    /**
     * 为一条调用按尝试序号登记执行计划，计划耗尽后使用默认成功回执。
     *
     * @param toolCallId 调用的持久 ID
     * @param plans 按尝试序号排列的执行计划
     */
    public void plan(String toolCallId, ExecutionPlan... plans) {
        plansByCall.put(toolCallId, List.of(plans));
    }

    /**
     * 配置接下来的停止失败次数。
     *
     * @param count 仍会失败的停止次数
     */
    public void failStops(int count) {
        stopFailuresRemaining.set(count);
    }

    /**
     * 预置一个容器名的观察结果。
     *
     * @param containerName 容器名
     * @param observation 预置的归属与运行状态
     */
    public void observe(String containerName, Observation observation) {
        observations.put(containerName, observation);
    }

    /**
     * 配置创建环境时报告缺少本地镜像。
     */
    public void reportImageMissing() {
        imageMissing = true;
    }

    /**
     * 配置后续容器创建返回 I/O 故障。
     *
     * @param message 容器创建错误
     */
    public void failCreation(String message) {
        creationFailure = Objects.requireNonNull(message, "message");
    }

    /**
     * 让停止操作忽略中断并挂起，直到调用 {@link #releaseHangingStops()}。
     */
    public void hangStops() {
        hangStops = true;
    }

    /**
     * 释放所有挂起的停止操作。
     */
    public void releaseHangingStops() {
        hangRelease.countDown();
    }

    /**
     * 登记停止操作开始时的观察回调。
     *
     * @param observer 接收本次停止登记的观察回调
     */
    public void observeStop(Consumer<Registration> observer) {
        stopObserver = observer;
    }

    /**
     * 读取当前仍在执行的停止操作数。
     *
     * @return 尚未退出的停止操作数量
     */
    public int stopOperationsInFlight() {
        return stopInFlight.get();
    }

    /**
     * 读取观察到的停止操作最大并发数。
     *
     * @return 同时执行的停止操作最大数量
     */
    public int maxStopConcurrency() {
        return stopConcurrency.get();
    }

    /**
     * 统计指定容器名已发起的停止操作次数。
     *
     * @param containerName 容器名
     * @return 已记录的停止事件数
     */
    public long stopCount(String containerName) {
        return events.stream().filter(event -> event.equals("stop:" + containerName)).count();
    }

    /**
     * 读取一条调用执行时使用的环境。
     *
     * @param toolCallId 持久调用 ID
     * @return 该调用使用的环境，尚未执行时为空
     */
    public Environment environmentOf(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return environmentsByCall.get(toolCallId);
    }

    /**
     * 读取一条调用收到的等待时限，按尝试顺序排列。
     *
     * @param toolCallId 持久调用 ID
     * @return 每次执行传入的时限，尚未执行时为空列表
     */
    public List<Duration> executionTimeouts(String toolCallId) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        return List.copyOf(timeoutsByCall.getOrDefault(toolCallId, List.of()));
    }

    /**
     * 读取按发生顺序记录的环境操作事件。
     *
     * @return 事件文本列表
     */
    public List<String> events() {
        return new ArrayList<>(events);
    }

    /**
     * 一次执行计划的副作用与结果：副作用先发生，再交付回执或异常。
     *
     * @param sideEffect 执行前发生的真实副作用
     * @param outcome 本次执行的结果
     */
    public record ExecutionPlan(Runnable sideEffect, Outcome outcome) {

        /**
         * 固定一次执行计划的副作用和结果。
         *
         * @param sideEffect 执行前发生的真实副作用
         * @param outcome 本次执行的结果
         */
        public ExecutionPlan {
            Objects.requireNonNull(sideEffect, "sideEffect");
            Objects.requireNonNull(outcome, "outcome");
        }

        /**
         * 创建一个直接成功的计划。
         *
         * @param result Worker 回执
         * @return 无副作用的成功计划
         */
        public static ExecutionPlan success(WorkerResult result) {
            return new ExecutionPlan(() -> {
            }, new WorkerOutcome(result));
        }

        /**
         * 创建一个先产生副作用再丢失回执的计划。
         *
         * @param sideEffect 执行中发生的真实副作用
         * @return 产生副作用后抛出环境异常的计划
         */
        public static ExecutionPlan lostReceipt(Runnable sideEffect) {
            return new ExecutionPlan(sideEffect, new FailureOutcome());
        }

        /**
         * 创建一个超时的计划。
         *
         * @return 抛出超时的计划
         */
        public static ExecutionPlan timeout() {
            return new ExecutionPlan(() -> {
            }, new TimeoutOutcome());
        }

        /**
         * 创建一个阻塞至闩锁释放的计划，线程被中断时直接抛出中断。
         *
         * @param release 解除阻塞的闩锁
         * @param after 闩锁释放后交付的回执
         * @return 等待闩锁的计划
         */
        public static ExecutionPlan blocked(java.util.concurrent.CountDownLatch release, WorkerResult after) {
            return new ExecutionPlan(() -> {
            }, new BlockedOutcome(release, new WorkerOutcome(after)));
        }
    }

    /** 表示一次执行尝试的结束方式。 */
    public sealed interface Outcome permits WorkerOutcome, TimeoutOutcome, FailureOutcome, BlockedOutcome {
    }

    /**
     * 表示 Worker 返回回执。
     *
     * @param result 结构化执行回执
     */
    public record WorkerOutcome(WorkerResult result) implements Outcome {
    }

    /** 表示执行等待超时，容器内进程可能仍在运行。 */
    record TimeoutOutcome() implements Outcome {
    }

    /** 表示环境异常，实际结果待确认。 */
    record FailureOutcome() implements Outcome {
    }

    /**
     * 表示执行阻塞到闩锁释放，线程被中断时直接抛出中断。
     *
     * @param release 解除阻塞的闩锁
     * @param after 释放后交付的后续结果
     */
    record BlockedOutcome(java.util.concurrent.CountDownLatch release, Outcome after) implements Outcome {
    }
}
