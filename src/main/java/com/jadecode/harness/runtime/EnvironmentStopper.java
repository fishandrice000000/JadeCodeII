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
 * 每次尝试在独立线程上执行；超时后先请求中断，并等待该操作实际退出后才开始下一次尝试，
 * 因此同一登记的两次停止操作不会重叠。等待实际退出同样有时限，超期视为无法确认并结束本轮尝试。
 * 已经确认停止并清理的登记在本进程内不再重复核对。
 * 重试计数保存在当前进程内，耗尽后由调用方保留 run 状态并记录最后的失败原因。
 * 同一个 run 的停止确认由其执行线程串行发起，天然满足一次只允许一个确认流程。
 */
public final class EnvironmentStopper {

    /** 单次停止尝试的默认超时。 */
    private static final Duration DEFAULT_ATTEMPT_TIMEOUT = Duration.ofSeconds(15);

    /** 默认的重试等待序列：5、10、20、40、80 秒。 */
    private static final List<Duration> DEFAULT_RETRY_WAITS = List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofSeconds(80));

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

    /**
     * 以默认退避参数创建停止确认器。
     *
     * @param sandbox 停止与清理使用的 Sandbox
     */
    public EnvironmentStopper(Sandbox sandbox) {
        this(sandbox, DEFAULT_ATTEMPT_TIMEOUT, DEFAULT_RETRY_WAITS, Delayer::sleep);
    }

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
        if (confirmedRegistrations.contains(registration.id())) {
            return new Confirmation(true, "此前已确认停止并清理");
        }
        String detail = "尚未尝试";
        for (int attempt = 0; attempt <= retryWaits.size(); attempt++) {
            if (attempt > 0) {
                delayer.delay(retryWaits.get(attempt - 1));
            }
            AttemptResult result = attemptStop(registration);
            if (result.stopError() == null) {
                confirmedRegistrations.add(registration.id());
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
     * 在独立线程上执行一次停止与清理，并在超时后等待该操作实际退出。
     * 停止与清理抛出异常时记录为首个失败原因；超时后请求中断并等待退出。
     *
     * @param registration 需要停止并清理的环境登记
     * @return 本次尝试的结果，包含是否已实际退出和失败原因
     * @throws InterruptedException 等待停止操作退出时线程被中断
     */
    private AttemptResult attemptStop(Registration registration) throws InterruptedException {
        String[] failure = new String[1];
        Thread operation = new Thread(() -> {
            try {
                sandbox.stop(registration);
                sandbox.remove(registration);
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
        operation.setDaemon(true);
        operation.start();
        operation.join(attemptTimeout.toMillis());
        if (!operation.isAlive()) {
            return new AttemptResult(failure[0], false);
        }
        // 只发中断请求不足以结束操作，必须等到它真正退出
        operation.interrupt();
        operation.join(attemptTimeout.toMillis());
        if (operation.isAlive()) {
            return new AttemptResult(failure[0] == null ? "停止操作未在时限内退出" : failure[0], true);
        }
        return new AttemptResult(failure[0] == null ? "停止操作被中断" : failure[0], false);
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
