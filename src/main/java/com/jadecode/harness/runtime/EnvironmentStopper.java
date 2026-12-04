package com.jadecode.harness.runtime;

import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 以有限次数的指数退避确认一个 Sandbox 环境已经停止并清理。
 * 首次尝试立即执行，失败后按配置的等待序列自动重试，单次尝试设有超时。
 * 每次尝试在独立线程上执行；超时后先请求中断，并等待该操作实际退出后才开始下一次尝试。
 * 同一登记同时只允许一次停止操作：占位检查与发起操作在按登记 ID 取得的独占监视器内完成，
 * 并发调用不会各自起一次停止；超时后仍未退出的操作保留在案，再次进入时若该操作仍在运行，
 * 直接返回尚未确认，等它实际退出后才允许发起下一次。等待实际退出同样有时限，超期视为无法确认。
 * 已经确认停止并清理的登记在本进程内不再重复核对。
 * 重试计数保存在当前进程内，耗尽后由调用方保留 run 状态并记录最后的失败原因。
 * 同一个 run 的停止确认由其执行线程串行发起，天然满足一次只允许一个确认流程。
 */
public final class EnvironmentStopper {

    /** 停止与清理使用的 Sandbox。 */
    private final Sandbox sandbox;

    /** 单次停止尝试的超时，也用于等待超时尝试的实际退出。 */
    private final Duration attemptTimeout;

    /** 失败后的重试等待序列。 */
    private final List<Duration> retryWaits;

    /** 重试间隔的等待实现，测试可替换。 */
    private final Delayer delayer;

    /** 本进程内已确认停止并清理的 Sandbox 登记 ID。 */
    private final Set<String> confirmedRegistrations = ConcurrentHashMap.newKeySet();

    /** 每个登记当前已发起且尚未退出的停止操作，用于保证同一登记不会出现重叠的停止操作。 */
    private final java.util.Map<String, InFlightStop> inFlightStops = new java.util.concurrent.ConcurrentHashMap<>();

    /** 每个登记的独占监视器，使占位检查与发起操作在同一临界区内完成。 */
    private final java.util.Map<String, Object> registrationMonitors = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 以指定参数创建停止确认器。
     *
     * @param sandbox 停止与清理使用的 Sandbox
     * @param attemptTimeout 单次停止尝试的超时，也用于等待超时尝试的实际退出
     * @param retryWaits 失败后的重试等待序列
     * @param delayer 重试间隔的等待实现
     * @throws IllegalArgumentException 任一时长非正数
     */
    public EnvironmentStopper(Sandbox sandbox, Duration attemptTimeout, List<Duration> retryWaits, Delayer delayer) {
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.attemptTimeout = Objects.requireNonNull(attemptTimeout, "attemptTimeout");
        this.retryWaits = List.copyOf(retryWaits);
        this.delayer = Objects.requireNonNull(delayer, "delayer");
        if (attemptTimeout.isZero() || attemptTimeout.isNegative()) {
            throw new IllegalArgumentException("Attempt timeout must be positive");
        }
        for (Duration wait : this.retryWaits) {
            if (wait.isZero() || wait.isNegative()) {
                throw new IllegalArgumentException("Retry waits must be positive");
            }
        }
    }

    /**
     * 确认指定环境已经停止并完成清理。首次尝试立即执行，失败后按等待序列重试，
     * 每次重试都等上一次停止操作实际退出后才开始。
     * 全部尝试耗尽仍无法确认时返回未确认结果，由调用方记录原因并保留 run 状态。
     *
     * @param registration 需要停止并清理的环境登记
     * @return 确认结果，无法确认时包含最后一次失败的具体原因
     * @throws InterruptedException 等待重试间隔或等待停止操作退出时线程被中断
     */
    public Confirmation stopConfirmed(Registration registration) throws InterruptedException {
        Objects.requireNonNull(registration, "registration");
        // 同一登记同时只允许一个调用方占位并发起停止，避免两个线程各起一次操作
        synchronized (registrationMonitors.computeIfAbsent(registration.id(), ignored -> new Object())) {
            return confirmStopped(registration, false);
        }
    }

    /**
     * 中止时销毁当前 Run 所认领的容器，复用独占停止流程。
     * @param registration 对应的使用代次
     * @return 销毁确认
     * @throws InterruptedException 等待清理被中断
     */
    public Confirmation destroyConfirmed(Registration registration) throws InterruptedException {
        synchronized (registrationMonitors.computeIfAbsent(registration.id(), ignored -> new Object())) {
            Confirmation release = confirmStopped(registration, false);
            if (!release.confirmed())
                return release;
            return confirmStopped(registration, true);
        }
    }

    /**
     * 在已取得该登记独占监视器的前提下确认停止。先查已确认记录和在途操作，
     * 再按退避序列发起尝试。
     *
     * @param destroy 本次要求销毁容器时为真
     * @param registration 需要停止并清理的环境登记
     * @return 确认结果，无法确认时包含最后一次失败的具体原因
     * @throws InterruptedException 等待重试间隔或等待停止操作退出时线程被中断
     */
    private Confirmation confirmStopped(Registration registration, boolean destroy) throws InterruptedException {
        String key = destroy ? registration.id() + "/discard" : registration.id();
        if (confirmedRegistrations.contains(key)) {
            return new Confirmation(true, "此前已确认停止并清理");
        }
        Confirmation settled = settlePreviousOperation(key);
        if (settled != null) {
            return settled;
        }
        String detail = "尚未尝试";
        for (int attempt = 0; attempt <= retryWaits.size(); attempt++) {
            if (attempt > 0) {
                delayer.delay(retryWaits.get(attempt - 1));
            }
            AttemptResult result = attemptStop(registration, key, destroy);
            if (result.stopError() == null) {
                confirmedRegistrations.add(key);
                return new Confirmation(true, "已确认停止并清理");
            }
            if (result.operationStillRunning()) {
                // 停止操作未退出时不能开始下一次尝试，否则两次停止会重叠
                return new Confirmation(false,
                        "第 " + (attempt + 1) + " 次停止操作超时且未退出: " + result.stopError());
            }
            detail = "第 " + (attempt + 1) + " 次尝试失败: " + result.stopError();
        }
        return new Confirmation(false, detail);
    }

    /**
     * 处理该登记上一次仍未退出的停止操作。操作仍在运行时返回尚未确认，
     * 已经退出时按记录的结果确认成功或移除句柄以允许下一次尝试。
     *
     * @param key 本代停止或销毁操作的键
     * @return 需要直接返回的结论，可以发起新的停止尝试时为空
     */
    private Confirmation settlePreviousOperation(String key) {
        InFlightStop previous = inFlightStops.get(key);
        if (previous == null) {
            return null;
        }
        if (previous.operation().isAlive()) {
            return new Confirmation(false, "上一次停止操作仍在运行，尚未确认退出");
        }
        inFlightStops.remove(key, previous);
        if (previous.failureReason() == null) {
            // 上次超时后操作自行成功退出，沿用其成功结果
            confirmedRegistrations.add(key);
            return new Confirmation(true, "上一次停止操作已在超时后完成");
        }
        return null;
    }

    /**
     * 在独立线程上执行一次停止与清理，并在超时后等待该操作实际退出。
     * 停止与清理抛出异常时记录为首个失败原因；超时后请求中断并等待退出。
     *
     * @param registration 需要停止并清理的环境登记
     * @param key 本代操作的键
     * @param destroy 本次要求销毁容器时为真
     * @return 本次尝试的结果，包含是否已实际退出和失败原因
     * @throws InterruptedException 等待停止操作退出时线程被中断
     */
    private AttemptResult attemptStop(Registration registration, String key, boolean destroy)
            throws InterruptedException {
        String[] failure = new String[1];
        Thread operation = new Thread(() -> {
            try {
                if (destroy)
                    sandbox.remove(registration);
                else
                    sandbox.release(registration);
            } catch (InterruptedException interrupted) {
                // 超时后的中断请求在此结束本次停止，实际退出由外层等待
                Thread.currentThread().interrupt();
                failure[0] = "停止操作被中断";
            } catch (java.io.IOException stopFailure) {
                failure[0] = stopFailure.getMessage() == null ? stopFailure.toString() : stopFailure.getMessage();
            } catch (RuntimeException unexpected) {
                failure[0] = unexpected.toString();
            }
        }, "sandbox-stop-attempt");
        InFlightStop inFlight = new InFlightStop(operation, failure);
        inFlightStops.put(key, inFlight);
        operation.setDaemon(true);
        operation.start();
        operation.join(attemptTimeout.toMillis());
        if (!operation.isAlive()) {
            inFlightStops.remove(key, inFlight);
            return new AttemptResult(failure[0], false);
        }
        // 只发中断请求不足以结束操作，必须等到它真正退出
        operation.interrupt();
        operation.join(attemptTimeout.toMillis());
        if (!operation.isAlive()) {
            inFlightStops.remove(key, inFlight);
            return new AttemptResult(failure[0] == null ? "停止操作被中断" : failure[0], false);
        }
        // 操作仍未退出，保留句柄，下一次进入时据此拒绝发起新的停止
        return new AttemptResult(failure[0] == null ? "停止操作未在时限内退出" : failure[0], true);
    }

    /**
     * 释放停止确认器持有的资源。当前实现不保留后台线程，调用后不再使用即可。
     */
    public void close() {
        // 每次尝试使用独立线程，且都会等待其退出，无需额外释放
    }

    /**
     * 表示一次停止确认的结论。
     *
     * @param confirmed 已确认停止并清理时为 true
     * @param detail 确认依据或最后一次失败的具体原因
     */
    public record Confirmation(boolean confirmed, String detail) {

        /**
         * 保存停止确认结论和说明。
         *
         * @param confirmed 已确认停止并清理时为 true
         * @param detail 确认依据或最后一次失败的具体原因
         */
        public Confirmation {
            Objects.requireNonNull(detail, "detail");
        }
    }

    /**
     * 保存一次已发起且尚未退出的停止操作。
     *
     * @param operation 执行停止与清理的线程
     * @param failure 长度为一的失败原因容器，成功时保持空值
     */
    private record InFlightStop(Thread operation, String[] failure) {

        /**
         * 读取该操作记录的失败原因。
         *
         * @return 失败原因，成功时为空
         */
        private String failureReason() {
            return failure[0];
        }
    }

    /**
     * 保存一次停止尝试的结果。
     *
     * @param stopError 停止或清理的失败原因，成功时为空
     * @param operationStillRunning 超时后停止操作仍未退出
     */
    private record AttemptResult(String stopError, boolean operationStillRunning) {
    }

    /** 提供重试间隔的等待实现，生产使用线程休眠，测试可替换。 */
    @FunctionalInterface
    public interface Delayer {

        /**
         * 等待一段重试间隔。
         *
         * @param wait 配置的间隔时长
         * @throws InterruptedException 等待期间线程被中断
         */
        void delay(Duration wait) throws InterruptedException;

        /**
         * 以线程休眠实现等待。
         *
         * @param wait 配置的间隔时长
         * @throws InterruptedException 等待期间线程被中断
         */
        static void sleep(Duration wait) throws InterruptedException {
            Thread.sleep(wait.toMillis());
        }
    }
}
