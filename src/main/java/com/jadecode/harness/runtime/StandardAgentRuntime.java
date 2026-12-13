package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Approval;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.verifier.VerificationCoordinator;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import com.jadecode.harness.verifier.VerificationStore;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 接收 Session 的执行请求并协调 run 的启动、中止与恢复。
 * 受理在存储事务内去重并确定归属，空闲 Session 创建排队 run，未结束 run 接收追加消息。
* 排队项由本类按受理顺序逐个尝试启动，存储在同一事务内复核全部执行资格。
 * run 的推进任务在注入的执行器上运行，每个 run 同时至多一个任务；
 * 等待授权、等待停止确认或中止终态时任务结束，由决定、恢复或新的受理事件重新调度。
 * 中止意图先持久化，再中断在途任务或提交独立的收尾任务：确认环境停止后提交终态并推进队列。
 * 重启恢复先完成已登记的中止，再续接进行中的 run，最后推进排队项。
 */
public final class StandardAgentRuntime implements AgentRuntime {

    /** 记录推进任务中未预期异常的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardAgentRuntime.class.getName());

    /** 提供受理、排队、中止和完成边界的执行存储。 */
    private final ExecutionStore store;

    /** 保存授权模式与逐次授权决定。 */
    private final ToolAuthorizationStore authorizations;

    /** 从断点推进单个 run 的执行循环。 */
    private final AgentLoop loop;

    /** 以有限退避确认环境停止。 */
    private final EnvironmentStopper stopper;

    /** 判断交付完成条件并受理验收提交。 */
    private final VerificationCoordinator coordinator;

    /** 读取在途验收，供重启后按验收阶段续接。 */
    private final VerificationStore verifications;

    /** Runtime 使用的本地设置。 */
    private final AgentRuntimeSettings settings;

    /** 在 run 终结后触发 Task 整理。 */
    private final TaskMaintainer taskMaintainer;

    /** 承载 run 推进任务的执行器。 */
    private final Executor executor;

    /** 保护调度槽与补跑标记的监视器。 */
    private final Object schedulingLock = new Object();

    /** 当前有推进任务的 run，防止同一 run 重复调度。 */
    private final Set<String> scheduledRuns = new java.util.HashSet<>();

    /** 任务执行期间到达的唤醒请求，任务交回控制权后按标记补跑一次。 */
    private final Set<String> resubmitRequested = new java.util.HashSet<>();

    /** 每个有任务的 run 的执行线程，供中止时中断。 */
    private final ConcurrentHashMap<String, Thread> taskThreads = new ConcurrentHashMap<>();

    /** 接收实时模型片段的订阅方。 */
    private final CopyOnWriteArrayList<Consumer<ModelUpdate>> updateListeners = new CopyOnWriteArrayList<>();

    /** 同步通知验收中止意图已提交的边界。 */
    private final FaultHook faultHook;

    /**
     * 创建协调 run 生命周期的 Runtime。
     *
     * @param store 提供受理、排队、中止和完成边界的执行存储
     * @param authorizations 保存授权模式与逐次授权决定
     * @param loop 从断点推进单个 run 的执行循环
     * @param stopper 以有限退避确认环境停止
     * @param coordinator 判断交付完成条件并受理验收提交
     * @param verifications 读取在途验收，供验收阶段续接
     * @param settings Runtime 使用的本地设置
     * @param taskMaintainer 在 run 终结后触发 Task 整理
     * @param executor 承载 run 推进任务的执行器
     * @param faultHook 同步接收中止意图持久化边界的回调
     */
    public StandardAgentRuntime(ExecutionStore store, ToolAuthorizationStore authorizations, AgentLoop loop,
            EnvironmentStopper stopper, VerificationCoordinator coordinator, VerificationStore verifications,
            AgentRuntimeSettings settings, TaskMaintainer taskMaintainer, Executor executor, FaultHook faultHook) {
        this.store = Objects.requireNonNull(store, "store");
        this.authorizations = Objects.requireNonNull(authorizations, "authorizations");
        this.loop = Objects.requireNonNull(loop, "loop");
        this.stopper = Objects.requireNonNull(stopper, "stopper");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.taskMaintainer = Objects.requireNonNull(taskMaintainer, "taskMaintainer");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
    }

    /**
     * 持久化用户消息后安排后续执行。空闲 Session 创建 run，已有未结束的 run 接收追加消息。
     * 重复的请求 ID 和正文返回原回执，重复使用 ID 提交不同正文时返回冲突。
     *
     * @param sessionId 接收消息的 Session ID
     * @param requestId 客户端请求 ID
     * @param body 用户消息正文
     * @return 已提交的受理回执或请求 ID 冲突
     * @throws NoSuchElementException 指定的 Session 不存在
     */
    @Override
    public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(body, "body");
        MessageAcceptance acceptance = store.acceptUserMessage(sessionId, requestId, body,
                settings.defaultExecutorReplyLimit());
        advanceQueue();
        return acceptance;
    }

    /**
     * 先持久化中止意图，再安排停止发起新调用并结束在途执行。
     * 有推进任务时中断该任务，由任务确认环境停止后提交中止终态；
     * 没有任务时提交独立的收尾任务。确认在途执行已结束后提交终态并推进队列，
     * 未纳入模型请求的用户追加消息保留在原 run。
     *
     * @param runId 待中止的 run ID
     * @param reason 需要持久保存的中止原因
     * @return 已登记意图时返回首次有效原因，run 已终结时为空
     * @throws NoSuchElementException 指定的 run 不存在
     */
    @Override
    public Optional<String> requestAbort(String runId, String reason) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(reason, "reason");
        Optional<String> effective = store.recordAbortIntent(runId, reason);
        if (effective.isEmpty()) {
            return Optional.empty();
        }
        faultHook.reached(CrashPoint.AFTER_ABORT_INTENT_COMMIT_BEFORE_TOOL_STOP, runId);
        Thread task = taskThreads.get(runId);
        if (task != null) {
            task.interrupt();
        } else {
            submitAbortCompletion(runId);
        }
        return effective;
    }

    /**
     * 保存用户对原 Tool Call 的批准或拒绝，并安排仍在等待的 run 继续推进。
     * 批准后执行授权所指的原调用。拒绝后提交拒绝执行的工具结果，再推进同批下一项。
     *
     * @param toolCallId 等待决定的原 Tool Call ID
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 对已登记授权范围作出的决定
     * @return 已持久化的请求和决定
     * @throws NoSuchElementException 指定调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或者调用所属的 run 正在中止或已经终结
     */
    @Override
    public Approval decideToolCall(String toolCallId, Decision decision, Choice directoryChoice) {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(decision, "decision");
        Approval approval = authorizations.saveDecision(toolCallId, decision, directoryChoice);
        submitRunTask(approval.runId());
        return approval;
    }

    /**
     * 处理启动时已登记的中止意图，确认终态或保存 Sandbox 停止等待原因后再安排其他
     * 进行中及排队的 run。旧环境由各执行循环在续接时确认停止。
     *
     * @throws InterruptedException 启动恢复期间当前线程被中断
     */
    @Override
    public void recoverAfterRestart() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException("启动恢复已中断");
        }
        coordinator.recoverCleanup();
        List<RunProgress> recoverable = store.listRecoverableRuns();
        for (RunProgress progress : recoverable) {
            if (progress.abortIntentReason().isPresent()
                    && completeAbort(progress.run().id()) == StopReason.ABORTED) {
                triggerTaskMaintenanceIfAborted(progress.run().id());
            }
        }
        if (Thread.interrupted()) {
            throw new InterruptedException("启动恢复已中断");
        }
        for (RunProgress progress : recoverable) {
            if (progress.abortIntentReason().isEmpty() && progress.run().status() == Run.Status.RUNNING) {
                submitRunTask(progress.run().id());
            }
        }
        advanceQueue();
    }

    /**
     * 登记接收实时模型片段的订阅方，供交互层转发。
     *
     * @param listener 接收片段的订阅方
     */
    public void addUpdateListener(Consumer<ModelUpdate> listener) {
        updateListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * 按受理顺序尝试启动排队 run。存储在同一事务内复核全部资格，
     * 启动成功后调度推进任务，已登记中止意图的候选项交给收尾任务。
     */
    private void advanceQueue() {
        for (Run candidate : store.listQueuedRuns()) {
            StartResult result = store.tryStartRun(candidate.id());
            switch (result) {
                case STARTED -> submitRunTask(candidate.id());
                case ABORT_REQUESTED -> submitAbortCompletion(candidate.id());
                case RESOURCES_OCCUPIED, EARLIER_ELIGIBLE_TURN, NOT_QUEUED -> {
                    // 保持排队或已被并发处理，等待后续事件重新推进
                }
            }
        }
    }

    /**
     * 调度一个 run 的推进任务，已有任务时保持原任务。
     *
     * @param runId 待推进的 run ID
     */
    private void submitRunTask(String runId) {
        synchronized (schedulingLock) {
            if (!scheduledRuns.add(runId)) {
                // 任务仍在运行，记录补跑请求，交回控制权时再按最新提交推进
                resubmitRequested.add(runId);
                return;
            }
        }
        executor.execute(() -> {
            taskThreads.put(runId, Thread.currentThread());
            StopReason stop = null;
            try {
                stop = driveLoopFromCheckpoint(runId);
                if (stop != null) {
                    handleStopReason(runId, stop);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                LOGGER.log(Level.WARNING, "run 收尾处理失败: " + runId, failure);
            } finally {
                // 完成条件检查、结果处理或队列推进抛出异常时同样释放调度槽
                taskThreads.remove(runId);
                releaseRunSlot(runId);
                if (!abortAlreadySettled(stop)) {
                    // 任务被中断但未在可中断调用中抛出时，中止意图仍需交给收尾任务；
                    // 已交出停止等待或中止终态的结论时不再重开一轮停止尝试
                    drainPendingAbort(runId);
                }
            }
        });
    }

    /**
     * 判断本次任务交回的结论是否已经处理过中止意图。等待 Sandbox 停止确认时，
     * 停止重试额度已经用尽，run 保留进行中状态与执行资格，等外部事件或重启再试。
     *
     * @param stop 本次任务交回的停止原因，没有交回结论时为空
     * @return 已处理过中止意图时为 true
     */
    private static boolean abortAlreadySettled(StopReason stop) {
        return stop == StopReason.ABORTED || stop == StopReason.WAITING_FOR_SANDBOX_STOP;
    }

    /**
     * 驱动执行循环，并把中断或未预期异常转换为本次任务的结论。
     * 被中断且有中止意图时完成中止收尾；其余情况记录日志后交回控制权。
     *
     * @param runId 待推进的 run ID
     * @return 本次推进的停止原因，没有可交回的结论时为空
     */
    private StopReason driveLoopFromCheckpoint(String runId) {
        try {
            return driveLoop(runId);
        } catch (InterruptedException interrupted) {
            try {
                return completeAbort(runId);
            } catch (InterruptedException again) {
                // 收尾期间再次被中断，保留中止意图等待重启完成
                Thread.currentThread().interrupt();
                return null;
            }
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "run 推进任务失败: " + runId, failure);
            return null;
        }
    }

    /**
     * 任务退出后检查是否仍有待处理的中止意图：进行中的 run 交给收尾任务，
     * 避免取消请求在任务未于可中断调用中止步时无人消费。
     *
     * @param runId 刚结束任务的 run ID
     */
    private void drainPendingAbort(String runId) {
        RunProgress progress = store.findRun(runId).orElse(null);
        if (progress != null && progress.run().status() == Run.Status.RUNNING
                && progress.abortIntentReason().isPresent()) {
            submitAbortCompletion(runId);
        }
    }

    /**
     * 任务交回控制权：先释放调度槽，再按期间收到的唤醒请求补跑一次。
     * 释放与补跑在同一监视器内判定，避免与并发的唤醒请求重复调度。
     *
     * @param runId 已完成任务的 run ID
     */
    private void releaseRunSlot(String runId) {
        boolean resubmit;
        synchronized (schedulingLock) {
            scheduledRuns.remove(runId);
            resubmit = resubmitRequested.remove(runId);
        }
        if (resubmit) {
            submitRunTask(runId);
        }
    }

    /**
     * 调度一个 run 的中止收尾任务，已有任务时由该任务自行完成。
     *
     * @param runId 正在中止的 run ID
     */
    private void submitAbortCompletion(String runId) {
        synchronized (schedulingLock) {
            if (!scheduledRuns.add(runId)) {
                resubmitRequested.add(runId);
                return;
            }
        }
        executor.execute(() -> {
            taskThreads.put(runId, Thread.currentThread());
            try {
                completeAbort(runId);
                triggerTaskMaintenanceIfAborted(runId);
            } catch (InterruptedException interrupted) {
                LOGGER.log(Level.WARNING, "中止收尾被中断，保留断点: " + runId, interrupted);
            } catch (RuntimeException failure) {
                LOGGER.log(Level.WARNING, "中止收尾失败: " + runId, failure);
            } finally {
                try {
                    advanceQueue();
                } catch (RuntimeException failure) {
                    LOGGER.log(Level.WARNING, "队列推进失败: " + runId, failure);
                } finally {
                    taskThreads.remove(runId);
                    releaseRunSlot(runId);
                }
            }
        });
    }

    /**
     * 从已提交断点读取 Run 阶段，选定对应角色设置、工作目录和持久回复额度，再驱动执行循环。
     * Run 已完成或已中止时，本次唤醒无需再次推进。
     *
     * @param runId 待推进的 run ID
     * @return 本次推进停止的原因，Run 已完成或已中止时为空
     * @throws InterruptedException 模型、工具或环境操作中线程被中断
     * @throws NoSuchElementException 指定的 Run 或其 Session 不存在
     * @throws IllegalStateException 处于验收阶段但缺少在途验收
     */
    private StopReason driveLoop(String runId) throws InterruptedException {
        RunProgress progress = store.findRun(runId)
                .orElseThrow(() -> new NoSuchElementException("Run " + runId));
        Run run = progress.run();
        if (run.status() == Run.Status.COMPLETED || run.status() == Run.Status.ABORTED) {
            return null;
        }
        Session session = store.findSession(run.sessionId())
                .orElseThrow(() -> new NoSuchElementException("Session " + run.sessionId()));
        Execution execution;
        if (run.phase().orElse(null) == Run.Phase.VERIFICATION) {
            VerificationRun verification = verifications.findActive(runId)
                    .orElseThrow(() -> new IllegalStateException("验收阶段缺少在途验收: " + runId));
            execution = new Execution(session.id(), runId, Optional.of(verification.id()),
                    verification.copy().directory(), verification.replyLimit(), session.workspace(),
                    settings.verifier());
        } else {
            execution = new Execution(session.id(), runId, Optional.empty(), session.workspace(),
                    progress.executorReplyLimit(), session.workspace(), settings.executor());
        }
        return loop.run(execution, this::broadcastUpdate);
    }

    /**
     * 处理执行循环交回的停止原因，安排完成、续接、中止收尾或队列推进。
     *
     * @param runId 停止的 run ID
     * @param stop 本次推进停止的原因
     */
    private void handleStopReason(String runId, StopReason stop) throws InterruptedException {
        switch (stop) {
            case FINAL_REPLY -> handleFinalReply(runId);
            case ABORTED -> {
                cleanupEnded(runId);
                triggerTaskMaintenanceIfAborted(runId);
                advanceQueue();
            }
            case WAITING_FOR_APPROVAL, WAITING_FOR_SANDBOX_STOP -> {
                // 挂起等待用户决定或停止确认，由外部事件重新调度
            }
            case PHASE_CHANGED -> {
                cleanupEnded(runId);
                RunProgress progress = store.findRun(runId).orElse(null);
                if (progress != null && progress.run().status() == Run.Status.RUNNING) {
                    submitRunTask(runId);
                } else {
                    triggerTaskMaintenance(runId);
                    advanceQueue();
                }
            }
        }
    }

    /**
     * 在 run 已停止执行后清理验收副本。清理失败保留待清理记录，不阻塞 run 推进。
     *
     * @param runId 已停止执行的 run ID
     */
    private void cleanupEnded(String runId) {
        try {
            coordinator.cleanupEnded(runId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOGGER.log(Level.WARNING, "验收副本清理被中断，保留待清理记录: " + runId, interrupted);
        }
    }

    /**
     * 处理 Executor 的最终答复：核对完成条件后尝试提交完成，
     * 待处理的用户补充由原 run 继续处理，有目标时将完工回复绑定到独立验收。
     *
     * @param runId 给出最终答复的 run ID
     * @throws InterruptedException 准备副本时线程被中断
     */
    private void handleFinalReply(String runId) throws InterruptedException {
        faultHook.reached(FaultHook.CrashPoint.AFTER_EXECUTOR_FINAL_REPLY, runId);
        switch (coordinator.checkCompletion(runId)) {
            case READY -> {
                switch (store.tryCompleteRun(runId)) {
                    case COMPLETED -> {
                        triggerTaskMaintenance(runId);
                        advanceQueue();
                    }
                    case USER_MESSAGES_PENDING, GOAL_REQUIRES_VERIFICATION -> submitRunTask(runId);
                    case ABORT_REQUESTED -> submitAbortCompletion(runId);
                    case NOT_RUNNING -> LOGGER.warning("完成提交遇到未启动的 run: " + runId);
                }
            }
            case USER_MESSAGES_PENDING -> submitRunTask(runId);
            case ABORT_REQUESTED -> submitAbortCompletion(runId);
            case VERIFICATION_IN_PROGRESS -> submitRunTask(runId);
        }
    }

    /**
     * 在 run 终结后异步触发 Task 整理。整理失败只记录日志，不影响已完成或已中止的 run。
     *
     * @param runId 刚进入终态的 run ID
     */
    private void triggerTaskMaintenance(String runId) {
        try {
            RunProgress progress = store.findRun(runId).orElse(null);
            if (progress == null) {
                return;
            }
            Session session = store.findSession(progress.run().sessionId()).orElse(null);
            if (session == null) {
                return;
            }
            taskMaintainer.maintain(session.taskId()).whenComplete((snapshot, failure) -> {
                if (failure != null) {
                    LOGGER.log(Level.WARNING, "Task 整理触发失败: " + session.taskId(), failure);
                }
            });
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 整理触发失败: " + runId, failure);
        }
    }

    /**
     * 在确认 run 已提交为中止终态后触发 Task 整理。
     * 仍等待 Sandbox 停止确认的 run 继续走原确认流程，不提前触发。
     *
     * @param runId 可能已中止的 run ID
     */
    private void triggerTaskMaintenanceIfAborted(String runId) {
        try {
            RunProgress progress = store.findRun(runId).orElse(null);
            if (progress != null && progress.run().status() == Run.Status.ABORTED) {
                triggerTaskMaintenance(runId);
            }
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "无法确认中止终态，跳过 Task 整理触发: " + runId, failure);
        }
    }

    /**
     * 完成已登记的中止流程。排队项尚未取得任何环境，直接提交中止终态；
     * 进行中的 run 先确认全部已登记环境停止并清理，再提交中止终态。
     * 环境停止无法确认时保留进行中状态和执行资格，等外部事件或重启后继续完成。
     *
     * @param runId 已登记中止意图的 run ID
     * @return 中止终态已提交时为 {@link StopReason#ABORTED}，等待环境停止时为
     *         {@link StopReason#WAITING_FOR_SANDBOX_STOP}，没有待处理中止意图或 run 已终结时为空
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason completeAbort(String runId) throws InterruptedException {
        RunProgress progress = store.findRun(runId).orElse(null);
        if (progress == null || progress.abortIntentReason().isEmpty()) {
            return null;
        }
        if (progress.run().status() == Run.Status.RUNNING) {
            for (Environment environment : store.listSandboxEnvironments(runId)) {
                EnvironmentStopper.Confirmation confirmation = stopper.destroyConfirmed(environment.registration());
                if (!confirmation.confirmed()) {
                    SandboxStopWaiting.record(store, runId, environment.registration().containerName(),
                            confirmation.detail());
                    return StopReason.WAITING_FOR_SANDBOX_STOP;
                }
            }
        } else if (progress.run().status() != Run.Status.QUEUED) {
            // 已终结的 run 没有可收尾的工作
            return null;
        }
        cleanupEnded(runId);
        store.commitAbortedRun(runId);
        return StopReason.ABORTED;
    }

    /**
     * 把执行循环传出的实时片段转发给全部订阅方。
     *
     * @param update 执行循环交出的模型片段
     */
    private void broadcastUpdate(ModelUpdate update) {
        for (Consumer<ModelUpdate> listener : updateListeners) {
            listener.accept(update);
        }
    }
}
