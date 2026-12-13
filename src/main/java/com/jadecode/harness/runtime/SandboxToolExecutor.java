package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Binding;
import com.jadecode.harness.tool.FileEditIntentStore;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.Sandbox.CreationResult;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolRecovery;
import com.jadecode.harness.tool.ToolRecovery.RetryPolicy;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolTimeoutPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 推进一条已路由至 Sandbox 的持久工具调用。首次启动前检查参数与授权并登记环境和尝试，
 * 中断后先确认原环境停止，再按策略重放或核对同一调用。结果、编辑计划和尝试通过执行存储持久化。
 * 批次顺序、未知结果的原子提交以及角色切换由调用方处理。
 */
public final class SandboxToolExecutor {

    /** 保存调用的尝试、编辑计划、环境和最终结果。 */
    private final ExecutionStore store;

    /** 提供原 Run 的授权模式以及按调用登记的授权。 */
    private final ToolAuthorizationStore authorizations;

    /** 创建环境并向 Worker 派发工具调用。 */
    private final Sandbox sandbox;

    /** 核对原工具的参数和审批要求。 */
    private final ToolAuthorizationPolicy policy;

    /** 选择安全重放或核对文件的恢复方式。 */
    private final ToolRecovery toolRecovery;

    /** 解析首次执行的显式时限，并读取恢复时应沿用的显式时限。 */
    private final ToolTimeoutPolicy timeoutPolicy;

    /** 与 Loop 共用的环境停止确认器。 */
    private final EnvironmentStopper stopper;

    /** 按原 Workspace 查找包括缺省配置在内的执行环境。 */
    private final Function<Path, WorkspaceExecution> workspaceSettings;

    /** 未指定显式时限时使用的工具等待时限。 */
    private final Duration defaultTimeout;

    /** 在关键工具执行和提交边界同步通知故障注入。 */
    private final FaultHook faultHook;

    /**
     * 装配单条 Sandbox 工具执行，使用 Loop 同一个执行存储和停止确认器。
     *
     * @param store 保存调用的尝试、编辑计划、环境和最终结果
     * @param authorizations 提供原 Run 的模式和按调用登记的授权
     * @param sandbox 创建环境并向 Worker 派发调用
     * @param policy 核对工具参数和审批要求
     * @param toolRecovery 选择安全重放或核对文件的恢复方式
     * @param timeoutPolicy 解析首次时限并读取已经批准的显式时限
     * @param stopper 与 Loop 共用的环境停止确认器
     * @param workspaceSettings 按原 Workspace 查找执行配置，未登记目录使用缺省配置
     * @param defaultTimeout 缺少显式时限时的等待时限
     * @param faultHook 在工具执行和提交边界同步调用的故障注入回调
     */
    public SandboxToolExecutor(ExecutionStore store, ToolAuthorizationStore authorizations,
            Sandbox sandbox, ToolAuthorizationPolicy policy, ToolRecovery toolRecovery, ToolTimeoutPolicy timeoutPolicy,
            EnvironmentStopper stopper, Function<Path, WorkspaceExecution> workspaceSettings, Duration defaultTimeout,
            FaultHook faultHook) {
        this.store = Objects.requireNonNull(store, "store");
        this.authorizations = Objects.requireNonNull(authorizations, "authorizations");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.toolRecovery = Objects.requireNonNull(toolRecovery, "toolRecovery");
        this.timeoutPolicy = Objects.requireNonNull(timeoutPolicy, "timeoutPolicy");
        this.stopper = Objects.requireNonNull(stopper, "stopper");
        this.workspaceSettings = Objects.requireNonNull(workspaceSettings, "workspaceSettings");
        this.defaultTimeout = Objects.requireNonNull(defaultTimeout, "defaultTimeout");
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
    }

    /**
     * 按持久调用记录，仅处理当前已路由到 Sandbox 且无最终结果的一项。
     * 有启动记录时先结束旧环境，首次执行先检查工作目录、参数和审批。
     *
     * @param execution 当前角色、原 Workspace 和实际工作目录
     * @param reply 包含原调用块的已提交回复
     * @param progress 属于该回复的单条待完成调用及其启动记录
     * @param state 本角色执行实例中共享的默认环境与登记序号
     * @return 当前调用本次推进的结果，供 Loop 决定是否继续批次
     * @throws IllegalArgumentException 持久调用引用不属于传入的回复
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    Outcome executeOrRecover(Execution execution, StoredModelReply reply, ToolProgress progress, SandboxState state)
            throws InterruptedException {
        String runId = execution.runId();
        ToolCall call = progress.call();
        ToolCallBlock block = reply.resolveToolCall(call);
        if (!progress.attempts().isEmpty()) {
            return resumeInterruptedCall(execution, reply, call, block, state, progress.attempts());
        }
        ToolAuthorizationStore.Mode runMode = authorizations.readRunMode(runId).orElseThrow();
        WorkingDirectory directory;
        try {
            directory = resolveDirectory(execution, call, block);
        } catch (IllegalArgumentException | IOException failure) {
            ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(),
                    "工作目录不可用: " + failure.getMessage());
            return Decision.SETTLED;
        }
        ToolAuthorizationPolicy.Assessment assessment = policy.assess(block, runMode, directory.path());
        if (assessment instanceof ToolAuthorizationPolicy.RejectArguments rejected) {
            ToolResults.save(store, execution, block.name(), new ToolResult(call.id(), ToolResult.Status.FAILURE,
                    "参数错误: " + rejected.reason(), ToolResult.Source.HARNESS, Optional.empty()));
            return Decision.SETTLED;
        }
        List<String> networkTargets = List.of();
        if (assessment instanceof ToolAuthorizationPolicy.RequireApproval || directory.needsApproval()
                || block.arguments().has("workdir") && authorizations.findApproval(call.id()).isPresent()) {
            var targets = assessment instanceof ToolAuthorizationPolicy.RequireApproval required
                    ? required.networkTargets()
                    : List.<String>of();
            ToolAuthorizationStore.Approval approval = authorizations.requestApproval(call.id(), targets);
            if (approval.decision().isEmpty()) {
                return Decision.WAITING_FOR_APPROVAL;
            }
            if (approval.decision().orElseThrow() == ToolAuthorizationStore.Decision.DENIED) {
                ToolResults.save(store, execution, block.name(),
                        new ToolResult(call.id(), ToolResult.Status.FAILURE, deniedOutput(approval),
                                ToolResult.Source.HARNESS, Optional.empty()));
                return Decision.SETTLED;
            }
            networkTargets = approval.networkTargets();
        }
        Duration timeout = timeoutPolicy.explicitTimeout(block).orElse(defaultTimeout);
        return executeCall(execution, reply, call, block, state, networkTargets, true, timeout);
    }

    /** 一条 Sandbox 调用交给 Loop 处理的结果。 */
    sealed interface Outcome permits Decision, WaitingForStop, Unknown, CreationFailed {
    }

    /** 已结束或仍待审批的调用。 */
    enum Decision implements Outcome {
        /** 最终回执已提交，必要的停机和撤权已确认。 */
        SETTLED,
        /** 原调用已登记审批请求，尚无用户决定。 */
        WAITING_FOR_APPROVAL
    }

    /**
     * 等待旧环境停机或接管确认，交由 Loop 保存等待原因。
     *
     * @param containerName 尚待确认的容器名
     * @param detail 未能确认停止或接管的原因
     * @param cleanupOnFailure 保存等待原因失败时需再次停止的调用专属环境，无需清理时为空
     */
    record WaitingForStop(String containerName, String detail, Optional<Registration> cleanupOnFailure)
            implements Outcome {
    }

    /**
     * 旧环境已停止，无法重放或核对出原调用结果，由 Loop 原子提交未知结果和未启动尾项。
     *
     * @param note 原调用结果未知的说明
     */
    record Unknown(String note) implements Outcome {
    }

    /**
     * 环境创建失败，由 Loop 按当前角色收尾。
     *
     * @param registration 创建前已保存的环境登记
     * @param reason 包含镜像标识的创建失败原因
     */
    record CreationFailed(Registration registration, String reason) implements Outcome {
    }

    /**
     * Shell 策略使用的真实宿主目录及其待审批状态。
     *
     * @param path 本次执行的目录
     * @param needsApproval 此调用是否尚缺外部目录授权
     */
    private record WorkingDirectory(Path path, boolean needsApproval) {
    }

    /**
     * 解析调用的工作目录，外部请求使用首次登记的路径快照。
     *
     * @param execution 当前角色及主工作区
     * @param call 持久调用
     * @param block 模型给出的工具与参数
     * @return 本次 Shell 策略使用的真实目录及审批状态
     * @throws IOException 宿主目录不存在或无法读取
     * @throws IllegalArgumentException 当前角色、工具或参数格式不支持选择工作目录
     * @throws InterruptedException Git 工作树查询被中断
     */
    private WorkingDirectory resolveDirectory(Execution execution, ToolCall call, ToolCallBlock block)
            throws IOException, InterruptedException {
        var argument = block.arguments().get("workdir");
        if (argument == null) {
            return new WorkingDirectory(execution.workspace(), false);
        }
        if (execution.verificationId().isPresent() || !List.of("shell", "read_file", "grep").contains(block.name())) {
            throw new IllegalArgumentException("此工具或角色不支持 workdir");
        }
        if (!argument.isTextual() || !Path.of(argument.asText()).isAbsolute()) {
            throw new IllegalArgumentException("workdir 必须是宿主目录的绝对路径");
        }
        var directories = authorizations.externalWorkspaces();
        var recorded = directories.request(call.id());
        if (recorded.isEmpty()) {
            Path requested = Path.of(argument.asText()).toRealPath();
            if (!Files.isDirectory(requested)) {
                throw new IOException("workdir 必须指向目录");
            }
            if (requested.startsWith(execution.workspace().toRealPath())) {
                return new WorkingDirectory(requested, false);
            }
            recorded = Optional.of(directories.prepare(execution.runId(), call.id(), requested));
        }
        var request = recorded.orElseThrow();
        return new WorkingDirectory(Path.of(request.requested()), request.grantId() == null);
    }

    /**
     * 恢复一条有启动记录但缺少最终结果的调用。先确认最近一次尝试的环境停止，
     * 再按恢复策略重放安全调用、核对结构化写入，或把未知结果交回 Loop。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 待恢复的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param state 当前角色执行实例的 Sandbox 状态
     * @param attempts 当前调用在批次断点中已有的启动记录，按尝试序号排列
     * @return 调用收尾、等待停止确认或恢复执行的结果
     * @throws InterruptedException 停止环境或核对文件时线程被中断
     */
    private Outcome resumeInterruptedCall(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, SandboxState state, List<ToolAttempt> attempts) throws InterruptedException {
        String runId = execution.runId();
        // 进入恢复前未登记新的尝试，按当前批次断点定位上一次启动。
        String lastSandboxId = attempts.getLast().sandboxId().orElseThrow();
        Optional<Environment> lastEnvironment = store.listSandboxEnvironments(runId).stream()
                .filter(environment -> environment.registration().id().equals(lastSandboxId)).findFirst();
        if (lastEnvironment.isPresent()) {
            Environment environment = lastEnvironment.orElseThrow();
            EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
            if (!confirmation.confirmed()) {
                return new WaitingForStop(environment.registration().containerName(), confirmation.detail(),
                        Optional.empty());
            }
            SandboxStopWaiting.clear(store, runId);
            if (environment.registration().networkToolCallId().isEmpty()
                    && environment.externalToolCallId().isEmpty()) {
                // 默认环境已确认停止，重放前按新登记重建
                state.clearDefaultEnvironment();
            }
        }
        // 已有两次以上启动记录说明自动重放额度已经用过，只核对或按未知结果收尾
        store.finishToolAttempt(call.id(), "OUTCOME_UNKNOWN", "旧环境已停止");
        boolean mayReplay = attempts.size() == 1;
        return settleByRecoveryPolicy(execution, reply, call, block, state, "恢复", mayReplay);
    }

    /**
     * 执行一条已获准的调用。Executor 为外部目录或联网创建调用专属接管登记，普通调用使用主环境。
     * Verifier 的联网调用使用本次专属容器。调用方在登记本次尝试之前确定等待时限，
     * 每次尝试独立计时；启动记录提交后再交给 Worker，
     * Worker 回执映射为最终结果。调用专属环境确认停机后才可继续派发。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 待执行的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param state 当前角色执行实例的 Sandbox 状态
     * @param networkTargets 联网授权批准的目标，离线调用为空列表
     * @param allowSafeRetry 本次执行失败后是否允许安全调用自动重放一次
     * @param timeout 本次尝试等待 Worker 回执的时限
     * @return 调用完成、等待停止确认、环境创建失败或异常恢复的结果
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private Outcome executeCall(Execution execution, StoredModelReply reply, ToolCall call, ToolCallBlock block,
            SandboxState state, List<String> networkTargets, boolean allowSafeRetry, Duration timeout)
            throws InterruptedException {
        String runId = execution.runId();
        Optional<Binding> external = Optional.empty();
        if (block.arguments().has("workdir") && authorizations.externalWorkspaces().request(call.id()).isPresent()) {
            try {
                external = Optional.of(authorizations.externalWorkspaces().binding(runId, call.id()));
            } catch (IOException invalid) {
                ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(), invalid.getMessage());
                return Decision.SETTLED;
            }
        }
        boolean perCall = !networkTargets.isEmpty() || external.isPresent();
        if (perCall && execution.verificationId().isEmpty()
                && state.defaultEnvironment().isPresent()) {
            Registration previous = state.defaultEnvironment().orElseThrow().registration();
            var parked = stopper.stopConfirmed(previous);
            if (!parked.confirmed()) {
                return new WaitingForStop(previous.containerName(), parked.detail(), Optional.empty());
            }
            state.clearDefaultEnvironment();
        }
        PreparedEnvironment prepared = !perCall
                ? ensureDefaultEnvironment(execution, state)
                : createCallEnvironment(execution, call, networkTargets, state, timeout, external);
        if (prepared.issue() == PreparationIssue.HANDOFF_PENDING) {
            return new WaitingForStop(prepared.environment().registration().containerName(),
                    prepared.failure().orElseThrow(), Optional.empty());
        }
        if (prepared.issue() == PreparationIssue.EXPIRED) {
            ToolResults.save(store, execution, block.name(), new ToolResult(call.id(), ToolResult.Status.NOT_EXECUTED,
                    prepared.failure().orElseThrow(), ToolResult.Source.HARNESS, Optional.empty()));
            return Decision.SETTLED;
        }
        if (prepared.failure().isPresent()) {
            return new CreationFailed(prepared.environment().registration(), prepared.failure().orElseThrow());
        }
        Environment environment = prepared.environment();
        boolean executorNetwork = execution.verificationId().isEmpty() && !networkTargets.isEmpty();
        try {
            int attemptNumber = callAttempts(reply, call).size() + 1;
            store.recordToolAttempt(
                    new ToolAttempt(call.id(), Optional.of(environment.registration().id()), attemptNumber,
                            Instant.now()));
            if (execution.verificationId().isPresent()) {
                faultHook.reached(CrashPoint.AFTER_VERIFIER_TOOL_START_BEFORE_RESULT_COMMIT, call.id());
            }
            WorkerResult worker;
            try {
                worker = executeWorker(execution, call, block, environment, timeout);
            } catch (TimeoutException | IOException failure) {
                store.finishToolAttempt(call.id(), failure instanceof TimeoutException ? "TIMEOUT" : "FAILURE",
                        failure.getMessage());
                return handleExecutionFailure(execution, reply, call, block, state, environment, allowSafeRetry,
                        failure);
            }
            if (execution.verificationId().isEmpty()
                    && ("write_file".equals(block.name()) || "edit_file".equals(block.name()))
                    && worker.status() == WorkerStatus.SUCCESS) {
                faultHook.reached(CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT, call.id());
            }
            if (executorNetwork) {
                faultHook.reached(CrashPoint.BEFORE_EXECUTOR_NETWORK_RESULT, call.id());
            }
            ToolResults.save(store, execution, block.name(), workerResult(call.id(), worker));
            if (executorNetwork) {
                faultHook.reached(CrashPoint.AFTER_EXECUTOR_NETWORK_RESULT, call.id());
            }
            if (perCall) {
                // 必须确认本次网络和旧写入进程已停止，才能派发下一项。
                EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
                if (!confirmation.confirmed()) {
                    return new WaitingForStop(environment.registration().containerName(), confirmation.detail(),
                            Optional.of(environment.registration()));
                }
                SandboxStopWaiting.clear(store, runId);
            }
            return Decision.SETTLED;
        } catch (RuntimeException | InterruptedException failure) {
            if (perCall) {
                stopper.stopConfirmed(environment.registration());
            }
            throw failure;
        }
    }

    /**
     * 交付读取预算并执行 Worker。编辑先取得只读准备结果，在 SQLite 提交前后摘要，
     * 再用剩余时间提交同一计划。准备失败时直接返回该回执。
     *
     * @param execution 当前角色的执行描述
     * @param call 持久调用引用
     * @param block 模型调用块
     * @param environment 已启动的执行环境
     * @param timeout 整次尝试的 Worker 等待时限
     * @return 实际执行或准备失败的回执
     * @throws IOException Worker 回执无效或编辑计划未能提交
     * @throws TimeoutException 尝试的等待时限耗尽
     * @throws InterruptedException 等待期间线程被中断
     */
    private WorkerResult executeWorker(Execution execution, ToolCall call, ToolCallBlock block,
            Environment environment, Duration timeout) throws IOException, TimeoutException, InterruptedException {
        int budget = execution.roleSettings().contextLimits().toolResultExcerptChars();
        long start = System.nanoTime();
        WorkerResult prepared = sandbox.execute(environment.registration(), call.id(), block, timeout, budget,
                Optional.empty());
        if (!"edit_file".equals(block.name()) || prepared.status() != WorkerStatus.SUCCESS) {
            return prepared;
        }
        FileEditIntentStore.Intent intent = prepared.edit().orElseThrow(() -> new IOException("缺少编辑准备回执"));
        if (!intent.path().equals(block.arguments().path("path").asText())) {
            throw new IOException("编辑计划路径与调用参数不一致");
        }
        try {
            store.save(call.id(), intent);
        } catch (IllegalStateException failure) {
            throw new IOException("无法提交编辑计划", failure);
        }
        faultHook.reached(CrashPoint.AFTER_FILE_EDIT_INTENT_BEFORE_WRITE, call.id());
        Duration remaining = timeout.minusNanos(System.nanoTime() - start);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new TimeoutException("准备编辑后已达到等待时限: " + call.id());
        }
        return sandbox.execute(environment.registration(), call.id(), block, remaining, budget, Optional.of(intent));
    }

    /**
     * 处理一次执行中发生的超时或环境异常。先确认整个环境停止并清理，
     * 再按恢复策略决定：安全调用自动重放一次，结构化写入核对声明内容，
     * 其余情况把未知结果交回 Loop。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 执行中断的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param state 当前角色执行实例的 Sandbox 状态
     * @param environment 该次执行使用的环境
     * @param allowSafeRetry 是否允许安全调用自动重放一次
     * @param failure 执行中发生的异常
     * @return 等待停止确认或按恢复策略推进的结果
     * @throws InterruptedException 停止环境或核对文件时线程被中断
     */
    private Outcome handleExecutionFailure(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, SandboxState state, Environment environment, boolean allowSafeRetry, Exception failure)
            throws InterruptedException {
        String runId = execution.runId();
        Registration registration = environment.registration();
        boolean perCall = registration.networkToolCallId().isPresent() || environment.externalToolCallId().isPresent();
        EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(registration);
        if (!confirmation.confirmed()) {
            Optional<Registration> cleanup = perCall ? Optional.of(registration) : Optional.empty();
            return new WaitingForStop(registration.containerName(), confirmation.detail(), cleanup);
        }
        SandboxStopWaiting.clear(store, runId);
        if (!perCall) {
            // 默认环境已停止，重放时按新登记重建
            state.clearDefaultEnvironment();
        }
        return settleByRecoveryPolicy(execution, reply, call, block, state, failure.getMessage(), allowSafeRetry);
    }

    /**
     * 按恢复策略结束一条结果待定的调用。安全策略允许时自动重放一次，
     * 结构化写入先核对声明内容，核对不到或策略不允许重放时由 Loop 处理未知结果。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 结果待定的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param state 当前角色执行实例的 Sandbox 状态
     * @param cause 结果待定的原因说明
     * @param allowSafeRetry 是否允许安全调用自动重放一次
     * @return 重放的结果、已提交核对回执，或无法确定原调用结果
     * @throws InterruptedException 重放执行或核对文件时线程被中断
     */
    private Outcome settleByRecoveryPolicy(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, SandboxState state, String cause, boolean allowSafeRetry)
            throws InterruptedException {
        RetryPolicy retryPolicy = toolRecovery.retryPolicy(block);
        if (retryPolicy == RetryPolicy.SAFE_RETRY && allowSafeRetry) {
            // 已有启动记录的调用在首次执行前已校验，重放直接沿用持久化限时
            Duration timeout = timeoutPolicy.persistedTimeout(block).orElse(defaultTimeout);
            return executeCall(execution, reply, call, block, state, List.of(), false, timeout);
        }
        if (retryPolicy == RetryPolicy.RECONCILE) {
            Optional<ToolResult> reconciled;
            try {
                reconciled = toolRecovery.reconcile(call.id(), block, execution.workingDirectory(),
                        "edit_file".equals(block.name()) ? store.find(call.id()) : Optional.empty());
            } catch (IOException unreadable) {
                // 核对所需的状态无法读取，按无法确认处理
                reconciled = Optional.empty();
            }
            if (reconciled.isPresent()) {
                store.saveToolResult(reconciled.orElseThrow());
                return Decision.SETTLED;
            }
        }
        return new Unknown("旧 Sandbox 已停止，原调用可能已执行并产生副作用: " + cause);
    }

    /**
     * 取得当前执行实例的默认环境，首次使用时登记并创建。
     * 已有默认环境登记时沿用镜像及缓存挂载，工作目录仍取当前持久角色对应的目录。
     * 创建失败时保留原登记和原因。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param state 当前角色执行实例的 Sandbox 状态
     * @return 已登记的默认环境，以及创建未成功时的故障原因
     * @throws InterruptedException 创建环境时线程被中断
     */
    private PreparedEnvironment ensureDefaultEnvironment(Execution execution, SandboxState state)
            throws InterruptedException {
        Optional<Environment> existing = state.defaultEnvironment();
        if (existing.isPresent()) {
            return new PreparedEnvironment(existing.orElseThrow(), Optional.empty(), PreparationIssue.NONE);
        }
        Optional<Environment> defaultDefinition = registeredDefaultDefinition(execution);
        String image = defaultDefinition.map(environment -> environment.registration().imageIdentity())
                .or(() -> registeredImageIdentity(execution))
                .orElseGet(() -> workspaceSettings.apply(execution.workspace()).image());
        List<Sandbox.CacheMount> mounts = defaultDefinition.map(Environment::cacheMounts)
                .orElseGet(() -> cacheMountsFor(execution));
        String sandboxId = state.nextSandboxId();
        Registration registration = new Registration(sandboxId, execution.runId(), state.executionId(),
                "jadecodeii-" + sandboxId, image, Optional.empty());
        Environment environment = new Environment(registration, execution.workingDirectory(), mounts,
                List.of(), Optional.empty());
        PreparedEnvironment prepared = createEnvironment(execution, environment, defaultTimeout);
        if (prepared.failure().isEmpty()) {
            state.replaceDefaultEnvironment(environment);
        }
        return prepared;
    }

    /**
     * 准备调用专属的环境登记。外部目录只挂载批准根，联网调用另附批准目标。
     * 恢复使用原调用登记的镜像和挂载，其次使用该角色的默认环境定义。
     * 创建失败时返回实际镜像标识和原因，由调用方按角色收尾。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param call 申请联网或外部目录的调用引用
     * @param networkTargets 该调用获准访问的目标
     * @param state 当前角色执行实例的 Sandbox 状态
     * @param timeout 本次工具等待时限
     * @param external 只读外部工作目录授权，主容器为空
     * @return 本次登记及准备结果，失败时记录镜像与具体原因
     * @throws InterruptedException 创建环境时线程被中断
     */
    private PreparedEnvironment createCallEnvironment(Execution execution, ToolCall call,
            List<String> networkTargets, SandboxState state, Duration timeout, Optional<Binding> external)
            throws InterruptedException {
        Optional<Environment> definition = store.listSandboxEnvironments(execution.runId(), execution.verificationId())
                .stream()
                .filter(environment -> environment.registration().networkToolCallId().filter(call.id()::equals)
                        .isPresent())
                .findFirst()
                .or(() -> registeredDefaultDefinition(execution));
        String sandboxId = state.nextSandboxId() + (external.isPresent() ? "-ext-" : "-net-") + call.id();
        String image = definition.map(environment -> environment.registration().imageIdentity())
                .or(() -> registeredImageIdentity(execution))
                .orElseGet(() -> workspaceSettings.apply(execution.workspace()).image());
        Registration registration = new Registration(sandboxId, execution.runId(), state.executionId(),
                "jadecodeii-" + sandboxId, image, networkTargets.isEmpty() ? Optional.empty() : Optional.of(call.id()));
        Environment environment = new Environment(registration,
                external.map(binding -> Path.of(binding.grant().root())).orElse(execution.workingDirectory()),
                external.isPresent() ? List.of()
                        : definition.map(Environment::cacheMounts).orElseGet(() -> cacheMountsFor(execution)),
                networkTargets, external.map(binding -> call.id()));
        return createEnvironment(execution, environment, timeout);
    }

    /**
     * 先提交环境登记，再请求创建容器，并返回实际尝试的镜像和已知故障。
     *
     * @param execution 当前执行角色
     * @param environment 本次准备创建的环境
     * @param timeout 本次审批的有效时限
     * @return 环境登记及可向用户展示的创建故障
     * @throws InterruptedException 创建环境时线程被中断
     */
    private PreparedEnvironment createEnvironment(Execution execution, Environment environment, Duration timeout)
            throws InterruptedException {
        store.saveSandboxRegistration(environment);
        String image = environment.registration().imageIdentity();
        try {
            if ((execution.verificationId().isEmpty() ? sandbox.acquireExecutor(environment, timeout)
                    : sandbox.create(environment)) == CreationResult.CREATED) {
                return new PreparedEnvironment(environment, Optional.empty(), PreparationIssue.NONE);
            }
            return new PreparedEnvironment(environment, Optional.of("缺少 Sandbox 镜像: " + image),
                    PreparationIssue.CREATE_FAILED);
        } catch (IOException failure) {
            return new PreparedEnvironment(environment,
                    Optional.of("Sandbox 创建失败: " + image + "（" + failure.getMessage() + "）"),
                    failure instanceof Sandbox.HandoffPending ? PreparationIssue.HANDOFF_PENDING
                            : failure instanceof Sandbox.NetworkDeadlineExpired
                                    || failure instanceof Sandbox.DirectoryAccessExpired ? PreparationIssue.EXPIRED
                                            : PreparationIssue.CREATE_FAILED);
        }
    }

    /** 创建环境后的派发、等待、未执行或中止分支。 */
    private enum PreparationIssue {
        /** 环境已就绪。 */
        NONE,
        /** 旧容器状态尚未确认。 */
        HANDOFF_PENDING,
        /** 未派发的原调用已经到期。 */
        EXPIRED,
        /** 创建失败，按角色报告。 */
        CREATE_FAILED
    }

    /**
     * 保存已登记的环境和对应的创建结果。
     *
     * @param environment 恢复和故障报告使用的环境登记
     * @param failure 创建未成功时的原因，创建成功时为空
     * @param issue 调用执行时采用的处置分支
     */
    private record PreparedEnvironment(Environment environment, Optional<String> failure, PreparationIssue issue) {
    }

    /**
     * 把 Worker 回执映射为该调用的最终结果。
     *
     * @param toolCallId 结果对应的调用 ID
     * @param worker Worker 返回的结构化回执
     * @return 可提交的最终结果
     */
    private static ToolResult workerResult(String toolCallId, WorkerResult worker) {
        if (worker.status() == WorkerStatus.SUCCESS) {
            return new ToolResult(toolCallId, ToolResult.Status.SUCCESS, worker.payload(),
                    ToolResult.Source.WORKER, Optional.empty(), worker.exitCode());
        }
        return new ToolResult(toolCallId, ToolResult.Status.FAILURE,
                worker.status() + ": " + worker.payload(), ToolResult.Source.WORKER, Optional.empty());
    }

    /**
     * 生成拒绝执行调用的结构化说明。
     *
     * @param approval 被拒绝的授权记录
     * @return 含联网目标的拒绝说明
     */
    private static String deniedOutput(ToolAuthorizationStore.Approval approval) {
        String text = "用户拒绝执行该调用。";
        return approval.networkTargets().isEmpty() ? text : text + "申请的联网目标: " + approval.networkTargets();
    }

    /**
     * 读取一条调用已登记的启动记录。
     *
     * @param reply 调用所属的完整模型回复
     * @param call 待读取的调用引用
     * @return 按尝试序号排列的启动记录
     */
    private List<ToolAttempt> callAttempts(StoredModelReply reply, ToolCall call) {
        return store.readToolProgress(reply.id()).stream()
                .filter(progress -> progress.call().id().equals(call.id())).findFirst()
                .orElseThrow(() -> new NoSuchElementException("Tool call " + call.id())).attempts();
    }

    /**
     * 读取该 run 首次登记的非联网默认环境定义，供重启恢复沿用原镜像与挂载。
     * 边界取首次登记：登记写入后容器尚未创建就崩溃时，重建仍按这份定义进行。
     * 首次登记按环境的写入顺序识别，后续重建的登记沿用同一份镜像与挂载，
     * 因此该 run 的默认环境定义始终不变。
     *
     * @param execution 当前执行描述，用于限定 Executor 或某次验收的环境
     * @return 首次登记的默认环境定义，该角色从未登记默认环境时为空
     */
    private Optional<Environment> registeredDefaultDefinition(Execution execution) {
        return store.listSandboxEnvironments(execution.runId(), execution.verificationId()).stream()
                .filter(environment -> environment.registration().networkToolCallId().isEmpty())
                .filter(environment -> environment.networkTargets().isEmpty()
                        && environment.externalToolCallId().isEmpty())
                .findFirst();
    }

    /**
     * 读取该 run 和角色已登记的任意环境镜像 ID。首次建立的是临时联网环境时，
     * 后续默认环境仍沿用同一不可变镜像，不随当前标签配置改变。
     *
     * @param execution 当前执行描述
     * @return 已登记环境的镜像 ID，该角色尚无环境登记时为空
     */
    private Optional<String> registeredImageIdentity(Execution execution) {
        return store.listSandboxEnvironments(execution.runId(), execution.verificationId()).stream()
                .map(environment -> environment.registration().imageIdentity())
                .findFirst();
    }

    /**
     * 生成当前角色使用的缓存挂载。Verifier 使用副本时，原 Workspace 内的缓存源重映射到副本对应位置。
     *
     * @param execution 当前执行描述
     * @return 当前角色使用的缓存挂载
     */
    private List<Sandbox.CacheMount> cacheMountsFor(Execution execution) {
        List<Sandbox.CacheMount> configured = workspaceSettings.apply(execution.workspace()).cacheMounts();
        Path workspace = execution.workspace().toAbsolutePath().normalize();
        Path working = execution.workingDirectory().toAbsolutePath().normalize();
        if (workspace.equals(working)) {
            return configured;
        }
        List<Sandbox.CacheMount> mounts = new ArrayList<>();
        for (Sandbox.CacheMount mount : configured) {
            Path source = mount.source().toAbsolutePath().normalize();
            if (source.startsWith(workspace)) {
                Path remapped = working.resolve(workspace.relativize(source)).normalize();
                mounts.add(new Sandbox.CacheMount(remapped, mount.destination()));
            } else {
                mounts.add(mount);
            }
        }
        return List.copyOf(mounts);
    }

}
