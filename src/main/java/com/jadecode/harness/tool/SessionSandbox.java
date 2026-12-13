package com.jadecode.harness.tool;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.storage.ExecutorEnvironmentStore.Use;
import com.jadecode.harness.storage.ExecutorEnvironmentStore;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Binding;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

/** 按持久接管登记管理 Executor 容器，独立验收环境交给原 Docker 生命周期。 */
public final class SessionSandbox implements Sandbox {
    /** 执行并核查物理资源的 Docker 端口。 */
    private final DockerSandbox docker;
    /** 管理跨重启的环境归属。 */
    private final ExecutorEnvironmentStore store;
    /** 调用级故障验收边界。 */
    private final FaultHook faults;
    /** 为主环境及外部池提供固定数量的互斥锁，回收历史目录后无需保留其键。 */
    private final Object[] locks = java.util.stream.IntStream.range(0, 128).mapToObj(i -> new Object()).toArray();
    /** 正在等候回执的外部调用，可被授权撤销中断。 */
    private final ConcurrentHashMap<String, FutureTask<WorkerResult>> workers = new ConcurrentHashMap<>();
    /** 已完成 Run 的容器最长保留时长。 */
    private final Duration idleLimit;
    /** 所有闲置可写层的总字节上限。 */
    private final long byteLimit;

    /** 装配管理器。
     * @param docker Docker 控制器
     * @param store 持久化登记
     * @param faults 故障注入观察者
     * @param idleLimit 闲置期限
     * @param byteLimit 闲置可写层预算
     */
    public SessionSandbox(DockerSandbox docker, ExecutorEnvironmentStore store, Duration idleLimit, long byteLimit,
            FaultHook faults) {
        this.faults = faults;
        this.docker = docker;
        this.store = store;
        this.idleLimit = idleLimit;
        this.byteLimit = byteLimit;
        if (idleLimit.isNegative() || byteLimit < 0)
            throw new IllegalArgumentException("容器保留预算不能为负");
    }

    /** 按主环境或外部池定位生命周期操作锁。
     * @param reg 本次使用登记
     * @return 环境独占锁
     */
    private Object monitor(Registration reg) {
        return lock(store.owner(reg));
    }

    /** 同一逻辑环境始终取用同一把锁。
     * @param owner 环境键
     * @return 该键对应的锁
     */
    private Object lock(String owner) {
        return locks[Math.floorMod(owner.hashCode(), locks.length)];
    }

    /** {@inheritDoc} */
    @Override
    public CreationResult create(Environment env) throws IOException, InterruptedException {
        return docker.create(env);
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Observation> find(String name) throws IOException, InterruptedException {
        return docker.find(name);
    }

    /** {@inheritDoc}
     * 先校验请求环境，物理新建时将当前池归属和逻辑复用签名交给 Docker 创建策略。提交使用代次后确认就绪。
     * @param env 待领取的环境定义
     * @param timeout 首次联网授权所用的时限
     * @return 已领取且可派发的环境结果
     * @throws IOException 容器准备失败、旧代停放未确认或环境范围不符
     * @throws InterruptedException 领取过程被中断
     */
    @Override
    public CreationResult acquireExecutor(Environment env, Duration timeout) throws IOException, InterruptedException {
        synchronized (monitor(env.registration())) {
            docker.validateRetained(env);
            Registration reg = env.registration();
            String owner = store.owner(reg);
            Binding binding;
            try {
                binding = env.externalToolCallId().isPresent()
                        ? store.directories().binding(reg.runId(), env.externalToolCallId().get())
                        : null;
            } catch (IOException invalid) {
                throw new DirectoryAccessExpired(invalid);
            }
            Use previous = binding == null ? store.current(owner).orElse(null) : null;
            String trusted;
            try {
                trusted = docker.resolveImageIdentity(DockerSandbox.PROXY_IMAGE);
            } catch (IOException failure) {
                if (previous != null)
                    throw new HandoffPending(failure);
                throw failure;
            }
            String signature = docker.definition(env, trusted);
            String key = binding == null ? owner : owner + ":" + binding.grant().identity() + ":" + signature;
            if (binding != null) {
                previous = store.current(key).orElse(null);
            }
            if (previous != null) {
                try {
                    if (!previous.phase().equals("PARKED"))
                        throw new IOException("上一代尚未停放: " + previous.use().id());
                    var observation = observe(previous);
                    if (observation.isPresent() && observation.get().running())
                        throw new IOException("停放容器实际仍在运行");
                    boolean expired = !previous.use().runId().equals(reg.runId()) &&
                            System.currentTimeMillis() - previous.parkedAt() >= idleLimit.toMillis();
                    if (observation.isEmpty()) {
                        store.retire(previous, "容器已消失，可写层已丢失");
                        previous = null;
                    } else if (!signature.equals(previous.definition()) || expired) {
                        discard(previous, expired ? "超过闲置期限" : "环境定义变更");
                        previous = null;
                    }
                } catch (IOException failure) {
                    throw new HandoffPending(failure);
                }
            }
            long deadline = reg.networkToolCallId()
                    .map(call -> store.deadline(call, System.currentTimeMillis() + timeout.toMillis())).orElse(0L);
            if (deadline > 0 && deadline <= System.currentTimeMillis())
                throw new NetworkDeadlineExpired();
            Use use;
            try {
                use = store.claim(env, previous, signature, deadline, key);
            } catch (com.jadecode.harness.storage.StateConflictException revoked) {
                throw new DirectoryAccessExpired(revoked);
            }
            String name = use.physical().containerName();
            if (previous == null) {
                docker.createRetained(
                        new Environment(use.physical(), env.workingDirectory(), env.cacheMounts(), List.of(),
                                env.externalToolCallId()),
                        trusted, owner, signature);
            }
            if (observe(use).isEmpty())
                throw new IOException("已登记的物理容器在启动前消失");
            String id = docker.control("inspect", "--format", "{{.Id}}", name);
            store.mark(use, "PREPARING", id);
            if (!docker.endpoints(name).equals(List.of("none")))
                throw new IOException("接管前未确认断网");
            docker.control("start", name);
            if (!docker.control("exec", name, DockerSandbox.TRUSTED_WORKER, "-check-offline").equals("lo"))
                throw new IOException("断网接口检查失败");
            if (binding != null && !binding.grant().identity()
                    .equals(docker.control("exec", name, DockerSandbox.TRUSTED_WORKER, "-workspace-identity")))
                throw new IOException("可信 Worker 未确认批准的只读挂载根");
            if (deadline > 0) {
                faults.reached(FaultHook.CrashPoint.BEFORE_EXECUTOR_NETWORK_OPEN,
                        reg.networkToolCallId().orElseThrow());
                try {
                    docker.openNetwork(env, name, trusted, deadline);
                } catch (IOException failure) {
                    if (System.currentTimeMillis() < deadline)
                        throw failure;
                }
                if (System.currentTimeMillis() >= deadline) {
                    try {
                        release(reg);
                    } catch (IOException unavailable) {
                        throw new HandoffPending(unavailable);
                    }
                    throw new NetworkDeadlineExpired();
                }
            }
            store.mark(use, "ACTIVE", id);
            docker.retainedReady(use.physical(), id);
            return CreationResult.CREATED;
        }
    }

    /** 核对稳定标签和实际容器 ID，再按创建策略复核物理观测。查询失败不会作为容器消失处理。
     * @param use 当前接管
     * @return 容器的运行状态
     * @throws IOException 身份或 Docker 查询不符
     * @throws InterruptedException 查询被中断
     */
    private Optional<Observation> observe(Use use) throws IOException, InterruptedException {
        Registration physical = use.physical();
        var found = docker.find(physical.containerName());
        if (found.isPresent() && (!found.get().sandboxId().equals(physical.id()) ||
                !found.get().executionId().equals(physical.executionId()) ||
                use.dockerId() != null && !use.dockerId()
                        .equals(docker.control("inspect", "--format", "{{.Id}}", physical.containerName()))))
            throw new IOException("容器归属与接管登记不符: " + physical.containerName());
        docker.observeRetained(physical, found);
        return found;
    }

    /** {@inheritDoc} */
    @Override
    public WorkerResult execute(Registration reg, String call, ToolCallBlock block, Duration timeout, int chars,
            Optional<FileEditIntentStore.Intent> edit) throws IOException, TimeoutException, InterruptedException {
        synchronized (monitor(reg)) {
            var stored = store.find(reg.id());
            if (stored.isEmpty())
                return docker.execute(reg, call, block, timeout, chars, edit);
            Use use = stored.get();
            if (!use.phase().equals("ACTIVE") || reg.networkToolCallId().filter(id -> !id.equals(call)).isPresent())
                throw new IOException("执行代次或联网调用不符");
            if (observe(use).filter(Observation::running).isEmpty())
                throw new IOException("登记容器已停止或不存在");
            List<String> options = List.of();
            if (use.deadline() > 0) {
                options = docker.proxyOptions(reg);
                timeout = Duration.ofMillis(Math.min(timeout.toMillis(), use.deadline() - System.currentTimeMillis()));
                if (timeout.isZero() || timeout.isNegative())
                    throw new TimeoutException("调用联网授权已到期");
            }
            if (!block.arguments().has("workdir")) {
                if (store.environment(reg.id()).externalToolCallId().isPresent())
                    throw new IOException("外部环境缺少目标目录");
                return docker.executeWorker(use.physical(), call, block, timeout, chars, edit,
                        DockerSandbox.TRUSTED_WORKER, options, "/workspace", null);
            }
            var environment = store.environment(reg.id());
            Path root = environment.workingDirectory().toRealPath();
            if (environment.externalToolCallId().isEmpty()) {
                Path requested = Path.of(block.arguments().get("workdir").asText()).toRealPath();
                if (!requested.startsWith(root))
                    throw new IOException("工作目录已离开本次主环境");
                return docker.executeWorker(use.physical(), call, block, timeout, chars, edit,
                        DockerSandbox.TRUSTED_WORKER, options,
                        Path.of("/workspace").resolve(root.relativize(requested)).toString(), null);
            }
            if (!environment.externalToolCallId().get().equals(call)
                    || !List.of("shell", "read_file", "grep").contains(block.name()))
                throw new IOException("调用不属于此只读环境");
            final Duration limit = timeout;
            final List<String> flags = options;
            var worker = new FutureTask<WorkerResult>(() -> {
                Binding binding = store.directories().binding(reg.runId(), call);
                if (!root.equals(Path.of(binding.grant().root())))
                    throw new IOException("批准目录与容器不符");
                String cwd = Path.of("/workspace").resolve(root.relativize(binding.requested())).toString();
                return docker.executeWorker(use.physical(), call, block, limit, chars, edit,
                        DockerSandbox.TRUSTED_WORKER, flags, cwd, binding);
            });
            workers.put(reg.id(), worker);
            Thread execution = Thread.startVirtualThread(worker);
            try {
                return worker.get();
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw new IOException("外部目录授权已撤销", cancelled);
            } catch (java.util.concurrent.ExecutionException failure) {
                if (failure.getCause() instanceof TimeoutException timedOut)
                    throw timedOut;
                throw new IOException("外部目录执行失败: " + failure.getCause().getMessage(), failure.getCause());
            } finally {
                worker.cancel(true);
                // Docker 控制线程退出之前不归还锁，旧代不得在下一代启动后再派发。
                boolean interrupted = false;
                while (execution.isAlive()) {
                    try {
                        execution.join();
                    } catch (InterruptedException signal) {
                        interrupted = true;
                    }
                }
                workers.remove(reg.id(), worker);
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }
    }

    /** 撤销后唤醒正在等待回执的调用并确认本代停放。
     * @param reg 关联已撤销授权的使用登记
     * @throws IOException 停机失败或等待被中断
     */
    public void stopRevoked(Registration reg) throws IOException {
        var worker = workers.get(reg.id());
        if (worker != null)
            worker.cancel(true);
        try {
            release(reg);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("撤销目录授权的停机确认被中断", interrupted);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void release(Registration reg) throws IOException, InterruptedException {
        synchronized (monitor(reg)) {
            var row = store.find(reg.id());
            if (row.isEmpty()) {
                docker.release(reg);
                return;
            }
            Use use = row.get();
            if (use.phase().equals("RETIRED") || use.phase().equals("PARKED"))
                return;
            Optional<Observation> obs;
            try {
                obs = observe(use);
            } catch (IOException unavailable) {
                if (reg.networkToolCallId().isPresent())
                    docker.removeOwnedProxy(reg);
                throw unavailable;
            }
            if (reg.networkToolCallId().isPresent()) {
                docker.closeNetwork(reg, use.physical(), obs);
                faults.reached(FaultHook.CrashPoint.BEFORE_EXECUTOR_NETWORK_PARK_COMMIT,
                        reg.networkToolCallId().orElseThrow());
            } else if (obs.isPresent()) {
                docker.stop(use.physical());
                if (!docker.endpoints(use.physical().containerName()).equals(List.of("none"))) {
                    throw new IOException("离线容器的网络端点与登记不符");
                }
            }
            if (obs.isPresent()) {
                String id = docker.control("inspect", "--format", "{{.Id}}", use.physical().containerName());
                store.mark(use, "PARKED", id);
            } else {
                store.retire(use, "容器已消失，可写层已丢失");
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public void stop(Registration reg) throws IOException, InterruptedException {
        synchronized (monitor(reg)) {
            if (store.find(reg.id()).isPresent())
                release(reg);
            else
                docker.stop(reg);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void remove(Registration reg) throws IOException, InterruptedException {
        synchronized (monitor(reg)) {
            var stored = store.find(reg.id());
            if (stored.isEmpty()) {
                docker.remove(reg);
                return;
            }
            if (stored.get().phase().equals("RETIRED"))
                return;
            release(reg);
            Use use = store.find(reg.id()).orElseThrow();
            if (use.phase().equals("PARKED"))
                discard(use, "Run 中止");
        }
    }

    /** 删除本代所指向的停放容器。
     * @param reason 释放可写层的原因
     * @param use 已停止的当前代
     * @throws IOException 归属不符或删除失败
     * @throws InterruptedException 删除被中断
     */
    private void discard(Use use, String reason) throws IOException, InterruptedException {
        if (observe(use).map(Observation::running).orElse(false))
            throw new IOException("待回收环境仍在运行");
        docker.remove(use.physical());
        store.retire(use, reason);
    }

    /** 重置空闲会话的开发环境；有运行资格或仍在交接时返回忙。
     * @param session 被重置的会话 ID
     * @return 已销毁或尚无容器时为真
     * @throws IOException 容器归属或停止状态无法确认
     */
    public boolean reset(String session) throws IOException {
        if (!store.sessionIdle(session))
            return false;
        synchronized (lock("main:" + session)) {
            if (!store.sessionIdle(session))
                return false;
            var use = store.forSession(session);
            if (use.isEmpty())
                return true;
            if (!use.get().phase().equals("PARKED"))
                return false;
            try {
                discard(use.get(), "用户重置");
                return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("重置被中断", interrupted);
            }
        }
    }

    /** 回收超过闲置期限或可写层磁盘预算的终态环境。
     * @throws IOException 无法核对 Docker 状态或占用
     * @throws InterruptedException 扫描被中断
     */
    public void collectIdle() throws IOException, InterruptedException {
        long retained = 0;
        boolean budgetExhausted = false;
        IOException failures = null;
        for (Use use : store.idle()) {
            synchronized (monitor(use.use())) {
                try {
                    if (!store.find(use.use().id()).orElseThrow().phase().equals("PARKED")) {
                        continue;
                    }
                    if (observe(use).isEmpty()) {
                        store.retire(use, "容器已消失，可写层已丢失");
                        continue;
                    }
                    if (System.currentTimeMillis() - use.parkedAt() >= idleLimit.toMillis()) {
                        discard(use, "超过闲置期限");
                        continue;
                    }
                    long bytes = Long.parseLong(docker.control("inspect", "--size", "--format", "{{.SizeRw}}",
                            use.physical().containerName()));
                    if (bytes < 0)
                        throw new IOException("未取得容器可写层大小");
                    if (budgetExhausted || bytes > byteLimit - retained) {
                        budgetExhausted = true;
                        discard(use, "超过可写层预算");
                    } else {
                        retained += bytes;
                    }
                } catch (IOException failure) {
                    if (failures == null)
                        failures = new IOException("部分停放容器未能回收");
                    failures.addSuppressed(failure);
                }
            }
        }
        if (failures != null)
            throw failures;
    }
}
