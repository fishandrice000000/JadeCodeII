package com.jadecode.harness.runtime;

import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 以有限次数的指数退避确认一个 Sandbox 环境已经停止并清理。
 * 首次尝试立即执行，失败后按配置的等待序列自动重试，单次尝试设有超时。
 * 重试计数保存在当前进程内，耗尽后由调用方保留 run 状态并记录最后的失败原因。
 * 同一个 run 的停止确认由其执行线程串行发起，天然满足一次只允许一个确认流程。
 */
public final class EnvironmentStopper implements AutoCloseable {

    /** 单次停止尝试的默认超时。 */
    private static final Duration DEFAULT_ATTEMPT_TIMEOUT = Duration.ofSeconds(15);

    /** 默认的重试等待序列：5、10、20、40、80 秒。 */
    private static final List<Duration> DEFAULT_RETRY_WAITS = List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofSeconds(80));

    /** 停止与清理使用的 Sandbox。 */
    private final Sandbox sandbox;

    /** 单次停止尝试的超时。 */
    private final Duration attemptTimeout;

    /** 失败后的重试等待序列。 */
    private final List<Duration> retryWaits;

    /** 重试间隔的等待实现，测试可替换。 */
    private final Delayer delayer;

    /** 承载单次停止尝试的执行服务，关闭时释放。 */
    private final ExecutorService attempts;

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
     * @param attemptTimeout 单次停止尝试的超时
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
        this.attempts = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "sandbox-stop-attempt");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 确认指定环境已经停止并完成清理。首次尝试立即执行，失败后按等待序列重试，
     * 全部尝试耗尽仍无法确认时返回 false，由调用方记录原因并保留 run 状态。
     *
     * @param registration 需要停止并清理的环境登记
     * @return 已确认停止并清理时为 true，重试耗尽仍无法确认时为 false
     * @throws InterruptedException 等待重试间隔时线程被中断
     */
    public boolean stopConfirmed(Registration registration) throws InterruptedException {
        Objects.requireNonNull(registration, "registration");
        for (int attempt = 0; attempt <= retryWaits.size(); attempt++) {
            if (attempt > 0) {
                delayer.delay(retryWaits.get(attempt - 1));
            }
            Future<?> confirmation = attempts.submit(() -> {
                try {
                    sandbox.stop(registration);
                    sandbox.remove(registration);
                    return null;
                } catch (IOException failure) {
                    throw new IllegalStateException("停止确认失败", failure);
                }
            });
            try {
                confirmation.get(attemptTimeout.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException unconfirmed) {
                confirmation.cancel(true);
            } catch (java.util.concurrent.ExecutionException failure) {
                // 停止或清理抛出异常，按本次尝试失败进入退避
            }
        }
        return false;
    }

    /**
     * 释放承载停止尝试的执行服务。
     */
    @Override
    public void close() {
        attempts.shutdownNow();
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
