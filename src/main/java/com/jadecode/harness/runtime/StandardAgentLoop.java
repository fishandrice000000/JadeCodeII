package com.jadecode.harness.runtime;

import com.jadecode.harness.FaultHook.CrashPoint;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.context.ContextAssembler.Assembly;
import com.jadecode.harness.context.ContextAssembler.WindowStatus;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.RunGoal;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Binding;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.TaskWaitTrigger;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskMaintainer.ContextRefresh;
import com.jadecode.harness.task.TaskMaintainer.WaitOutcome;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskMemoryText;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.FileEditIntentStore;
import com.jadecode.harness.tool.Sandbox.CreationResult;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRecovery.RetryPolicy;
import com.jadecode.harness.tool.ToolRecovery;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolResultOutput;
import com.jadecode.harness.tool.ToolRoute;
import com.jadecode.harness.tool.ToolTimeoutPolicy;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import com.jadecode.harness.verifier.VerificationStore;
import com.jadecode.harness.verifier.VerificationTools;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 在持久执行规则下推进 Executor 或某次独立验收的 Verifier。
 * 每次推进从已提交断点定位：先处理已登记的中止意图，再确认旧执行环境停止，然后按最近模型请求的位置
 * 组装新请求、沿用原输入重试或续接工具批次。完整回复与整批调用引用原子提交，提交后才计入额度。
 * 重试复用首次发送前保存的输入快照，尝试次数经存储跨重启累计，可重试错误在上限内重发，
 * 耗尽或不可重试时记录原因并完成中止流程。回复额度用尽后仅在需要新模型请求时中止。
 * 工具按回复中的调用顺序串行处理：先评估授权，等待期间保留进行中状态与执行资格；
 * Harness 直接执行的上下文工具不经过 Sandbox，其余调用获准后登记启动记录再交给 Worker，
 * 结果提交后才推进下一条。执行超时或环境异常时先确认整个
 * 环境停止，安全调用自动重放一次，结构化写入按声明内容核对，无法确认的结果与同批尾部
 * 未执行项原子提交。联网调用使用绑定该调用的临时环境，结束后确认停止并清理。
 * 工具显式声明的执行时限优先于默认值，每次尝试独立计时；未声明时使用运行配置的默认时限。
 * 新请求组装前按窗口阈值或已提交的主动压缩请求执行一轮压缩，失败时回退到上一份已提交摘要；
 * 重新组装仍超出窗口时按 run 约定中止，环境停止无法确认时保留进行中状态与执行资格。
 */
public final class StandardAgentLoop implements AgentLoop {

    /** 记录 Task 记忆读取等非致命问题的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardAgentLoop.class.getName());

    /** 确认旧环境停止失败时写入 run 的等待原因前缀。 */
    private static final String WAITING_FOR_STOP_REASON = "等待 Sandbox 停止确认";

    /** 提供断点、受理和中止边界的执行存储。 */
    private final ExecutionStore store;

    /** 保存授权模式与绑定原 Tool Call 的逐次授权。 */
    private final ToolAuthorizationStore authorizations;

    /** 登记并发送 Executor 和 Verifier 模型尝试的入口。 */
    private final ModelCalls modelCalls;

    /** 为新模型请求组装上下文并报告窗口占用。 */
    private final ContextAssembler assembler;

    /** 在请求边界按阈值或主动请求压缩已提交历史。 */
    private final ContextCompactor compactor;

    /** 由 Harness 直接执行的上下文工具，例如按 ID 回读完整工具结果。 */
    private final HarnessContextTools harnessTools;

    /** 执行、停止和清理工具环境。 */
    private final Sandbox sandbox;

    /** 按当前授权模式评估工具调用。 */
    private final ToolAuthorizationPolicy policy;

    /** 提供工具调用的恢复策略与副作用核对。 */
    private final ToolRecovery toolRecovery;

    /** 读取调用显式声明的执行时限，未声明时使用本地默认值。 */
    private final ToolTimeoutPolicy timeoutPolicy;

    /** 以有限退避确认环境停止。 */
    private final EnvironmentStopper stopper;

    /** 循环使用的本地设置。 */
    private final AgentRuntimeSettings settings;

    /** 提供验收历史、额度和报告提交。 */
    private final VerificationStore verifications;

    /** 按 Task 刷新和维护共享记忆。 */
    private final TaskMaintainer taskMaintainer;

    /** 由 Harness 直接执行的 Task 读写工具。 */
    private final TaskTools taskTools;

    /** 上下文重组时等待 Task 新版本的最长时间，零表示立即读取。 */
    private final Duration contextWait;

    /** 通知验收需要观测的工具执行边界。 */
    private final FaultHook faultHook;

    /** 本进程内每个 run 和角色的执行实例状态。 */
    private final Map<String, ActiveExecution> executions = new ConcurrentHashMap<>();

    /**
     * 创建按持久断点推进的执行循环。
     *
     * @param store 提供断点、受理和中止边界的执行存储
     * @param authorizations 保存授权模式与逐次授权
     * @param modelCalls 登记并发送模型尝试的入口
     * @param assembler 为新模型请求组装上下文
     * @param compactor 在请求边界按阈值或主动请求压缩已提交历史
     * @param harnessTools 由 Harness 直接执行的上下文工具
     * @param sandbox 执行、停止和清理工具环境
     * @param policy 按当前授权模式评估工具调用
     * @param toolRecovery 提供工具调用的恢复策略与副作用核对
     * @param timeoutPolicy 读取调用显式声明的执行时限
     * @param stopper 以有限退避确认环境停止
     * @param settings 循环使用的本地设置
     * @param verifications 提供验收历史、额度和报告提交
     * @param taskMaintainer 按 Task 刷新和维护共享记忆
     * @param taskTools 由 Harness 直接执行的 Task 读写工具
     * @param contextWait 上下文重组时等待 Task 快照的最长时间，零表示立即读取
     * @param faultHook 同步接收工具执行边界的回调
     * @throws IllegalArgumentException Task 快照等待时间为负
     */
    public StandardAgentLoop(ExecutionStore store, ToolAuthorizationStore authorizations, ModelCalls modelCalls,
            ContextAssembler assembler, ContextCompactor compactor, HarnessContextTools harnessTools,
            Sandbox sandbox, ToolAuthorizationPolicy policy, ToolRecovery toolRecovery,
            ToolTimeoutPolicy timeoutPolicy, EnvironmentStopper stopper, AgentRuntimeSettings settings,
            VerificationStore verifications,
            TaskMaintainer taskMaintainer, TaskTools taskTools, Duration contextWait,
            FaultHook faultHook) {
        this.store = Objects.requireNonNull(store, "store");
        this.authorizations = Objects.requireNonNull(authorizations, "authorizations");
        this.modelCalls = Objects.requireNonNull(modelCalls, "modelCalls");
        this.assembler = Objects.requireNonNull(assembler, "assembler");
        this.compactor = Objects.requireNonNull(compactor, "compactor");
        this.harnessTools = Objects.requireNonNull(harnessTools, "harnessTools");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.toolRecovery = Objects.requireNonNull(toolRecovery, "toolRecovery");
        this.timeoutPolicy = Objects.requireNonNull(timeoutPolicy, "timeoutPolicy");
        this.stopper = Objects.requireNonNull(stopper, "stopper");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.taskMaintainer = Objects.requireNonNull(taskMaintainer, "taskMaintainer");
        this.taskTools = Objects.requireNonNull(taskTools, "taskTools");
        this.contextWait = Objects.requireNonNull(contextWait, "contextWait");
        if (contextWait.isNegative()) {
            throw new IllegalArgumentException("Task 快照等待时间不能为负");
        }
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
    }

    /**
     * 从指定角色已提交的断点推进，直到产生最终答复、切换阶段、等待授权或中止。
     * 每次进入先确认其他执行实例遗留的环境停止，再按断点位置推进。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 本次推进停止的原因
     * @throws InterruptedException 当前线程在模型、工具或环境操作中被中断，恢复依据最新已提交断点
     */
    @Override
    public StopReason run(Execution execution, Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(onUpdate, "onUpdate");
        String runId = execution.runId();
        RunProgress progress = store.findRun(runId)
                .orElseThrow(() -> new NoSuchElementException("Run " + runId));
        if (progress.abortIntentReason().isPresent()) {
            return completeAbort(runId);
        }
        if (progress.run().status() != Run.Status.RUNNING) {
            throw new IllegalStateException(
                    "Run " + runId + " 未处于进行中，无法推进: " + progress.run().status());
        }
        Optional<VerificationRun> verification = Optional.empty();
        if (execution.verificationId().isPresent()) {
            if (progress.run().phase().orElse(null) != Run.Phase.VERIFICATION) {
                throw new IllegalStateException("Verifier 执行时 run 不处于验收阶段: " + runId);
            }
            VerificationRun activeVerification = verifications.findActive(runId)
                    .orElseThrow(() -> new IllegalStateException("验收阶段缺少在途验收: " + runId));
            if (!activeVerification.id().equals(execution.verificationId().orElseThrow())) {
                throw new IllegalStateException("执行描述与在途验收不一致: " + runId);
            }
            verifications.markVerifierRunStarted(activeVerification.id());
            verification = Optional.of(activeVerification);
        } else if (progress.run().phase().orElse(null) != Run.Phase.WORK) {
            throw new IllegalStateException("Executor 执行时 run 不处于工作阶段: " + runId);
        }
        ActiveExecution active = executions.computeIfAbsent(executionKey(execution),
                ignored -> new ActiveExecution("exec-" + UUID.randomUUID()));
        // 进入时先确认本实例之外的遗留环境停止，联网调用遗留的临时环境由此挡在后续工具之前
        if (!stopEnvironments(runId, active, false)) {
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        clearStopWaiting(runId);
        while (true) {
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            ModelProgress current = latestModelProgress(execution).orElse(null);
            boolean needNewRequest;
            if (current == null || current.reply().isPresent()) {
                if (current != null) {
                    StoredModelReply reply = current.reply().orElseThrow();
                    if (reply.toolCalls().isEmpty()) {
                        if (verification.isEmpty() && store.readPendingExecutorMessages(runId).isEmpty()) {
                            // 结束前先确认环境停止，确认后才交出最终答复
                            return finishReply(runId, active);
                        }
                        // Executor 仍有补充，或 Verifier 尚未提交报告时组装下一次请求
                    } else {
                        StopReason batch = advanceBatch(execution, reply, active, onUpdate);
                        if (batch != null) {
                            return batch;
                        }
                        // 批次结果齐备，回到模型请求边界
                    }
                }
                needNewRequest = true;
            } else {
                // 已到等待模型回复的位置，沿用原输入重试该请求
                needNewRequest = false;
            }
            if (needNewRequest) {
                if (committedReplyCount(execution) >= execution.replyLimit()) {
                    return abortRun(execution, verification.isPresent()
                            ? "Verifier 回复额度已用尽"
                            : "回复额度已用尽");
                }
                Optional<StopReason> rejected = prepareNewRequest(execution, verification, active);
                if (rejected.isPresent()) {
                    return rejected.orElseThrow();
                }
            }
            current = latestModelProgress(execution).orElseThrow();
            AttemptOutcome completed = driveAttempts(execution, current, onUpdate);
            if (completed.stop().isPresent()) {
                return completed.stop().orElseThrow();
            }
            current = completed.progress().orElseThrow();
            // 循环回到回复处理：最终答复或工具批次
        }
    }

    /**
     * 读取当前角色最近一次模型请求的已提交进度。
     *
     * @param execution 当前执行描述
     * @return 最近请求进度，尚无请求时为空
     */
    private Optional<ModelProgress> latestModelProgress(Execution execution) {
        return execution.verificationId().isPresent()
                ? verifications.readLatestVerifierTurn(execution.verificationId().orElseThrow())
                : store.readLatestExecutorTurn(execution.runId());
    }

    /**
     * 统计当前角色已经提交的完整模型回复。
     *
     * @param execution 当前执行描述
     * @return 当前角色已消耗的回复额度
     */
    private int committedReplyCount(Execution execution) {
        return execution.verificationId().isPresent()
                ? verifications.countCommittedReplies(execution.verificationId().orElseThrow())
                : store.countCommittedExecutorReplies(execution.runId());
    }

    /**
     * 生成本进程内 run 和角色的执行实例键。
     *
     * @param execution 当前执行描述
     * @return 区分 Executor 与各次验收的执行实例键
     */
    private static String executionKey(Execution execution) {
        return execution.runId() + "|" + execution.verificationId().orElse("WORK");
    }

    /**
     * 处理已提交回复中的整批工具调用，按块下标顺序串行推进。
     * 已有最终结果的调用直接复用，批次停止于等待授权、确认停止或中止。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 已提交的完整模型回复
     * @param active 当前 run 的执行实例状态
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 批次结果齐备时为空值，等待授权、确认停止或中止时为对应停止原因
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private StopReason advanceBatch(Execution execution, StoredModelReply reply, ActiveExecution active,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        while (true) {
            ToolProgress callProgress = firstUnsettledCall(reply.id());
            if (callProgress == null) {
                return null;
            }
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            StopReason outcome = processCall(execution, reply, callProgress, active, onUpdate);
            if (outcome != null) {
                return outcome;
            }
            // 每条调用后按最新提交重读批次进度，未知批次会直接结束本轮循环
        }
    }

    /**
     * 读取批次中首条尚无最终结果的调用进度。
     *
     * @param replyId 调用所属的模型回复 ID
     * @return 首条未结束的调用，批次结果齐备时为空
     */
    private ToolProgress firstUnsettledCall(String replyId) {
        return store.readToolProgress(replyId).stream()
                .filter(progress -> progress.result().isEmpty()).findFirst().orElse(null);
    }

    /**
     * 处理批次中的一条调用。有启动记录且缺少结果的调用按恢复分支处理，
     * 未启动的调用先评估授权，再进入执行。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param callProgress 调用的持久执行进度
     * @param active 当前 run 的执行实例状态
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 调用已结束且批次可继续时为空值，等待授权、确认停止或中止时为对应停止原因
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private StopReason processCall(Execution execution, StoredModelReply reply, ToolProgress callProgress,
            ActiveExecution active, Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        ToolCall call = callProgress.call();
        ToolCallBlock block = reply.resolveToolCall(call);
        Optional<ToolCatalog.Entry> entry = execution.roleSettings().toolCatalog().find(block.name());
        if (entry.isEmpty()) {
            saveFailureIfAbsent(execution, block.name(), call.id(), "当前工具目录没有 `" + block.name() + "`");
            return null;
        }
        ToolRoute route = entry.orElseThrow().route();
        if (route == ToolRoute.SUBMIT_VERIFICATION_REPORT) {
            return handleReportCall(execution, reply, call, block, active);
        }
        if (route == ToolRoute.CONTEXT) {
            // 幂等的 Harness 工具在同一调用下重新执行。
            store.recordInProcessToolAttempt(call.id());
            saveToolResult(execution, block.name(), harnessTools.execute(call.id(), block, execution,
                    execution.roleSettings().contextLimits().toolResultExcerptChars()));
            return null;
        }
        if (route == ToolRoute.TASK) {
            // Task 工具同样在进程内执行；参数、绑定或重复写入问题以失败结果交回模型
            store.recordInProcessToolAttempt(call.id());
            ToolResult result;
            try {
                // 目录可能在工具执行前刷新或被摘要覆盖，默认搜索始终绑定发起调用的请求。
                OptionalLong visibleVersion = TaskToolNames.SEARCH_TASK_MEMORY.equals(block.name())
                        ? store.readTaskDirectoryVersion(reply.requestId())
                        : OptionalLong.empty();
                result = taskTools.execute(call.id(), block, execution,
                        execution.roleSettings().contextLimits().toolResultExcerptChars(), visibleVersion);
            } catch (RuntimeException failure) {
                result = new ToolResult(call.id(), ToolResult.Status.FAILURE,
                        "Task 工具执行失败: " + failure.getMessage(), ToolResult.Source.HARNESS, Optional.empty());
            }
            saveToolResult(execution, block.name(), result);
            return null;
        }
        if (!callProgress.attempts().isEmpty()) {
            return resumeInterruptedCall(execution, reply, call, block, active, onUpdate);
        }
        ToolAuthorizationStore.Mode runMode = authorizations.readRunMode(runId).orElseThrow();
        WorkingDirectory directory;
        try {
            directory = resolveDirectory(execution, call, block);
        } catch (IllegalArgumentException | IOException failure) {
            saveFailureIfAbsent(execution, block.name(), call.id(), "工作目录不可用: " + failure.getMessage());
            return null;
        }
        ToolAuthorizationPolicy.Assessment assessment = policy.assess(block, runMode, directory.path());
        if (assessment instanceof ToolAuthorizationPolicy.RejectArguments rejected) {
            saveToolResult(execution, block.name(), new ToolResult(call.id(), ToolResult.Status.FAILURE,
                    "参数错误: " + rejected.reason(), ToolResult.Source.HARNESS, Optional.empty()));
            return null;
        }
        List<String> networkTargets = List.of();
        if (assessment instanceof ToolAuthorizationPolicy.RequireApproval || directory.needsApproval()
                || block.arguments().has("workdir") && authorizations.findApproval(call.id()).isPresent()) {
            var targets = assessment instanceof ToolAuthorizationPolicy.RequireApproval required
                    ? required.networkTargets()
                    : List.<String>of();
            ToolAuthorizationStore.Approval approval = authorizations.requestApproval(call.id(), targets);
            if (approval.decision().isEmpty()) {
                return StopReason.WAITING_FOR_APPROVAL;
            }
            if (approval.decision().get() == ToolAuthorizationStore.Decision.DENIED) {
                saveToolResult(execution, block.name(),
                        new ToolResult(call.id(), ToolResult.Status.FAILURE, deniedOutput(approval),
                                ToolResult.Source.HARNESS, Optional.empty()));
                return null;
            }
            networkTargets = approval.networkTargets();
        }
        Duration timeout = timeoutPolicy.explicitTimeout(block).orElse(settings.toolTimeout());
        return executeCall(execution, reply, call, block, networkTargets, true, timeout, onUpdate);
    }

    /** Shell 策略使用的真实宿主目录及其待审批状态。
     * @param path 本次执行的目录
     * @param needsApproval 此调用是否尚缺外部目录授权
     */
    private record WorkingDirectory(Path path, boolean needsApproval) {
    }

    /** 解析调用的工作目录，外部请求使用首次登记的路径快照。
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
        if (argument == null)
            return new WorkingDirectory(execution.workspace(), false);
        if (execution.verificationId().isPresent() || !List.of("shell", "read_file", "grep").contains(block.name()))
            throw new IllegalArgumentException("此工具或角色不支持 workdir");
        if (!argument.isTextual() || !Path.of(argument.asText()).isAbsolute())
            throw new IllegalArgumentException("workdir 必须是宿主目录的绝对路径");
        var directories = authorizations.externalWorkspaces();
        var recorded = directories.request(call.id());
        if (recorded.isEmpty()) {
            Path requested = Path.of(argument.asText()).toRealPath();
            if (!java.nio.file.Files.isDirectory(requested))
                throw new IOException("workdir 必须指向目录");
            if (requested.startsWith(execution.workspace().toRealPath()))
                return new WorkingDirectory(requested, false);
            recorded = Optional.of(directories.prepare(execution.runId(), call.id(), requested));
        }
        var request = recorded.orElseThrow();
        return new WorkingDirectory(Path.of(request.requested()), request.grantId() == null);
    }

    /**
     * 处理 Verifier 的结构化报告动作。混合批次只保存单独提交提示；
     * 独占批次先确认 Verifier 环境停止，再原子提交报告和报告工具结果。
     *
     * @param execution 当前 Verifier 执行描述
     * @param reply 报告动作所属的完整模型回复
     * @param call 报告动作的持久调用
     * @param block 原调用块
     * @param active 当前验收的执行实例状态
     * @return 报告已提交时为阶段切换，否则为空
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason handleReportCall(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, ActiveExecution active) throws InterruptedException {
        String runId = execution.runId();
        if (reply.toolCalls().size() > 1) {
            saveFailureIfAbsent(execution, block.name(), call.id(),
                    "验收报告动作必须独占工具批次；请单独调用 " + VerificationTools.SUBMIT_VERIFICATION_REPORT + "。");
            return null;
        }
        String verificationId = execution.verificationId()
                .orElseThrow(() -> new IllegalStateException("Executor 不能提交验收报告"));
        VerificationReport report;
        try {
            report = VerificationTools.parseReport(block, verificationId);
        } catch (IllegalArgumentException invalid) {
            saveFailureIfAbsent(execution, block.name(), call.id(), "验收报告参数错误: " + invalid.getMessage());
            return null;
        }
        if (!stopEnvironments(runId, active, true)) {
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        clearStopWaiting(runId);
        active.clearDefaultEnvironment();
        executions.remove(executionKey(execution));
        store.recordInProcessToolAttempt(call.id());
        ToolResult result = new ToolResult(call.id(), ToolResult.Status.SUCCESS,
                "验收报告已提交: " + (report.passed() ? "通过" : "未通过") + "。", ToolResult.Source.HARNESS,
                Optional.empty());
        try {
            verifications.commitReport(report, result);
            return StopReason.PHASE_CHANGED;
        } catch (IllegalArgumentException | IllegalStateException failure) {
            saveFailureIfAbsent(execution, block.name(), call.id(), "无法提交验收报告: " + failure.getMessage());
            return null;
        }
    }

    /**
     * 在调用尚无最终结果时保存一条 Harness 失败结果，已有结果时保持幂等。
     *
     * @param execution 当前角色的执行描述
     * @param name 原调用的工具名
     * @param toolCallId 需要结束的调用 ID
     * @param message 失败原因
     */
    private void saveFailureIfAbsent(Execution execution, String name, String toolCallId, String message) {
        try {
            saveToolResult(execution, name, new ToolResult(toolCallId, ToolResult.Status.FAILURE, message,
                    ToolResult.Source.HARNESS, Optional.empty()));
        } catch (IllegalStateException alreadySettled) {
            // 并发恢复或重试已经提交了结果，保持原结果
        }
    }

    /**
     * 恢复一条有启动记录但缺少最终结果的调用。先确认最近一次尝试的环境停止，
     * 再按恢复策略重放安全调用、核对结构化写入，或提交结果未知与同批尾部未执行项。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 待恢复的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param active 当前 run 的执行实例状态
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 调用已结束且批次可继续时为空值，确认停止或中止时为对应停止原因
     * @throws InterruptedException 停止环境或核对文件时线程被中断
     */
    private StopReason resumeInterruptedCall(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, ActiveExecution active, Consumer<ModelUpdate> onUpdate)
            throws InterruptedException {
        String runId = execution.runId();
        List<ToolAttempt> attempts = callAttempts(reply, call);
        String lastSandboxId = attempts.getLast().sandboxId().orElseThrow();
        Optional<Environment> lastEnvironment = store.listSandboxEnvironments(runId).stream()
                .filter(environment -> environment.registration().id().equals(lastSandboxId)).findFirst();
        if (lastEnvironment.isPresent()) {
            Environment environment = lastEnvironment.orElseThrow();
            EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
            if (!confirmation.confirmed()) {
                recordStopWaiting(runId, environment.registration().containerName(), confirmation.detail());
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
            clearStopWaiting(runId);
            if (environment.registration().networkToolCallId().isEmpty()
                    && environment.externalToolCallId().isEmpty()) {
                // 默认环境已确认停止，重放前按新登记重建
                active.clearDefaultEnvironment();
            }
        }
        // 已有两次以上启动记录说明自动重放额度已经用过，只核对或按未知结果收尾
        store.finishToolAttempt(call.id(), "OUTCOME_UNKNOWN", "旧环境已停止");
        boolean mayReplay = attempts.size() == 1;
        return settleByRecoveryPolicy(execution, reply, call, block, "恢复", mayReplay, null, onUpdate);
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
     * @param networkTargets 联网授权批准的目标，离线调用为空列表
     * @param allowSafeRetry 本次执行失败后是否允许安全调用自动重放一次
     * @param timeout 本次尝试等待 Worker 回执的时限
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 调用已结束且批次可继续时为空值，等待授权、确认停止或中止时为对应停止原因
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private StopReason executeCall(Execution execution, StoredModelReply reply, ToolCall call, ToolCallBlock block,
            List<String> networkTargets, boolean allowSafeRetry, Duration timeout, Consumer<ModelUpdate> onUpdate)
            throws InterruptedException {
        String runId = execution.runId();
        ActiveExecution active = executions.get(executionKey(execution));
        Optional<Binding> external = Optional.empty();
        if (block.arguments().has("workdir") && authorizations.externalWorkspaces().request(call.id()).isPresent()) {
            try {
                external = Optional.of(authorizations.externalWorkspaces().binding(runId, call.id()));
            } catch (IOException invalid) {
                saveFailureIfAbsent(execution, block.name(), call.id(), invalid.getMessage());
                return null;
            }
        }
        boolean perCall = !networkTargets.isEmpty() || external.isPresent();
        if (perCall && execution.verificationId().isEmpty()
                && active.defaultEnvironment().isPresent()) {
            Registration previous = active.defaultEnvironment().orElseThrow().registration();
            var parked = stopper.stopConfirmed(previous);
            if (!parked.confirmed()) {
                recordStopWaiting(runId, previous.containerName(), parked.detail());
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
            active.clearDefaultEnvironment();
        }
        PreparedEnvironment prepared = !perCall
                ? ensureDefaultEnvironment(execution, active)
                : createCallEnvironment(execution, call, networkTargets, active, timeout, external);
        if (prepared.issue() == PreparationIssue.HANDOFF_PENDING) {
            recordStopWaiting(runId, prepared.environment().registration().containerName(),
                    prepared.failure().orElseThrow());
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        if (prepared.issue() == PreparationIssue.EXPIRED) {
            saveToolResult(execution, block.name(), new ToolResult(call.id(), ToolResult.Status.NOT_EXECUTED,
                    prepared.failure().orElseThrow(), ToolResult.Source.HARNESS, Optional.empty()));
            return null;
        }
        if (prepared.failure().isPresent()) {
            return handleCreationFailure(execution, active, call, prepared);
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
                return handleExecutionFailure(execution, reply, call, block, environment, allowSafeRetry, failure,
                        onUpdate);
            }
            if (execution.verificationId().isEmpty()
                    && ("write_file".equals(block.name()) || "edit_file".equals(block.name()))
                    && worker.status() == WorkerStatus.SUCCESS) {
                faultHook.reached(CrashPoint.AFTER_FILE_WRITE_BEFORE_RESULT_COMMIT, call.id());
            }
            if (executorNetwork)
                faultHook.reached(CrashPoint.BEFORE_EXECUTOR_NETWORK_RESULT, call.id());
            saveToolResult(execution, block.name(), workerResult(call.id(), worker));
            if (executorNetwork)
                faultHook.reached(CrashPoint.AFTER_EXECUTOR_NETWORK_RESULT, call.id());
            if (perCall) {
                // 必须确认本次网络和旧写入进程已停止，才能派发下一项。
                EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
                if (!confirmation.confirmed()) {
                    recordStopWaiting(runId, environment.registration().containerName(), confirmation.detail());
                    return StopReason.WAITING_FOR_SANDBOX_STOP;
                }
                clearStopWaiting(runId);
            }
            return null;
        } catch (RuntimeException | InterruptedException failure) {
            if (perCall)
                stopper.stopConfirmed(environment.registration());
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
     * 按角色处理已登记环境的创建故障。Verifier 确认全部旧环境停止后提交 Q80 失败报告，
     * Executor 沿用中止流程。优先处理已登记的用户中止意图。
     *
     * @param execution 当前角色执行描述
     * @param active 当前角色执行实例
     * @param call 需要该环境的原工具调用
     * @param prepared 登记的环境与创建失败原因
     * @return 角色切换、中止或等待环境停止
     * @throws InterruptedException 确认环境停止时线程被中断
     */
    private StopReason handleCreationFailure(Execution execution, ActiveExecution active, ToolCall call,
            PreparedEnvironment prepared) throws InterruptedException {
        String reason = prepared.failure().orElseThrow();
        String runId = execution.runId();
        if (execution.verificationId().isEmpty()) {
            return abortRun(execution, reason);
        }
        if (!stopEnvironments(runId, active, true)) {
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        if (abortPending(runId)) {
            return completeAbort(runId);
        }
        try {
            verifications.commitEnvironmentFailure(execution.verificationId().orElseThrow(), reason,
                    List.of("Tool Call " + call.id(),
                            "Sandbox " + prepared.environment().registration().containerName()));
        } catch (IllegalStateException failure) {
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            throw failure;
        }
        executions.remove(executionKey(execution));
        return StopReason.PHASE_CHANGED;
    }

    /**
     * 处理一次执行中发生的超时或环境异常。先确认整个环境停止并清理，
     * 再按恢复策略决定：安全调用自动重放一次，结构化写入核对声明内容，
     * 其余情况提交结果未知与同批尾部的未执行项。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 执行中断的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param environment 该次执行使用的环境
     * @param allowSafeRetry 是否允许安全调用自动重放一次
     * @param failure 执行中发生的异常
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 调用已结束且批次可继续时为空值，确认停止或中止时为对应停止原因
     * @throws InterruptedException 停止环境或核对文件时线程被中断
     */
    private StopReason handleExecutionFailure(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, Environment environment, boolean allowSafeRetry, Exception failure,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
        if (!confirmation.confirmed()) {
            recordStopWaiting(runId, environment.registration().containerName(), confirmation.detail());
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        clearStopWaiting(runId);
        if (environment.registration().networkToolCallId().isEmpty() && environment.externalToolCallId().isEmpty()) {
            // 默认环境已停止，重放时按新登记重建
            executions.get(executionKey(execution)).clearDefaultEnvironment();
        }
        return settleByRecoveryPolicy(execution, reply, call, block, failure.getMessage(), allowSafeRetry,
                failure, onUpdate);
    }

    /**
     * 按恢复策略结束一条结果待定的调用。安全策略允许时自动重放一次，
     * 结构化写入先核对声明内容，核对不到或策略不允许重放时提交结果未知与同批尾部未执行项。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param call 结果待定的调用引用
     * @param block 根据持久引用读取的原始调用块
     * @param cause 结果待定的原因说明
     * @param allowSafeRetry 是否允许安全调用自动重放一次
     * @param failure 触发本次处理的异常，启动新执行时为空
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 调用已结束且批次可继续时为空值，确认停止或中止时为对应停止原因
     * @throws InterruptedException 重放执行或核对文件时线程被中断
     */
    private StopReason settleByRecoveryPolicy(Execution execution, StoredModelReply reply, ToolCall call,
            ToolCallBlock block, String cause, boolean allowSafeRetry, Exception failure,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        RetryPolicy retryPolicy = toolRecovery.retryPolicy(block);
        if (retryPolicy == RetryPolicy.SAFE_RETRY && allowSafeRetry) {
            // 已有启动记录的调用在首次执行前已校验，重放直接沿用持久化限时
            Duration timeout = timeoutPolicy.persistedTimeout(block).orElse(settings.toolTimeout());
            return executeCall(execution, reply, call, block, List.of(), false, timeout, onUpdate);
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
                return null;
            }
        }
        saveUnknownBatch(execution, reply, call, "旧 Sandbox 已停止，原调用可能已执行并产生副作用: " + cause);
        return null;
    }

    /**
     * 在一个事务中保存结果未知的结论和同批尚未启动调用的未执行结果。
     *
     * @param execution 当前角色的执行描述
     * @param reply 调用所属的完整模型回复
     * @param call 结果未知的调用引用
     * @param note 供 Executor 重规划参考的说明
     */
    private void saveUnknownBatch(Execution execution, StoredModelReply reply, ToolCall call, String note) {
        List<ToolResult> unstartedTail = new ArrayList<>();
        List<ToolCall> calls = reply.toolCalls();
        for (int index = calls.indexOf(call) + 1; index < calls.size(); index++) {
            ToolCall tailCall = calls.get(index);
            ToolResult notExecuted = new ToolResult(tailCall.id(), ToolResult.Status.NOT_EXECUTED,
                    "批次因前一条调用的结果未知而结束。", ToolResult.Source.HARNESS, Optional.empty());
            unstartedTail.add(boundReadError(execution, reply.resolveToolCall(tailCall).name(), notExecuted));
        }
        ToolResult unknown = new ToolResult(call.id(), ToolResult.Status.OUTCOME_UNKNOWN, note,
                ToolResult.Source.HARNESS, Optional.empty());
        store.saveUnknownToolBatch(boundReadError(execution, reply.resolveToolCall(call).name(), unknown),
                unstartedTail);
    }

    /**
     * 取得当前执行实例的默认环境，首次使用时登记并创建。
     * 该 run 已有默认环境登记时沿用其镜像、工作目录与缓存挂载定义，只有没有登记时才使用当前设置，
     * 这样重启恢复使用原环境定义而不是新的配置。创建返回缺少镜像时返回空值，由调用方记录镜像版本并中止。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param active 当前 run 的执行实例状态
     * @return 已登记的默认环境，以及创建未成功时的故障原因
     * @throws InterruptedException 创建环境时线程被中断
     */
    private PreparedEnvironment ensureDefaultEnvironment(Execution execution, ActiveExecution active)
            throws InterruptedException {
        Optional<Environment> existing = active.defaultEnvironment();
        if (existing.isPresent()) {
            return new PreparedEnvironment(existing.orElseThrow(), Optional.empty(), PreparationIssue.NONE);
        }
        Optional<Environment> defaultDefinition = registeredDefaultDefinition(execution);
        String image = defaultDefinition.map(environment -> environment.registration().imageIdentity())
                .or(() -> registeredImageIdentity(execution))
                .orElseGet(() -> settings.workspaceExecution(execution.workspace()).image());
        Environment definition = new Environment(
                new Registration("definition", execution.runId(), active.executionId(), "definition", image,
                        Optional.empty()),
                execution.workingDirectory(), defaultDefinition.map(Environment::cacheMounts)
                        .orElseGet(() -> cacheMountsFor(execution)),
                List.of(), Optional.empty());
        String sandboxId = active.nextSandboxId();
        Registration registration = new Registration(sandboxId, execution.runId(), active.executionId(),
                "jadecodeii-" + sandboxId, definition.registration().imageIdentity(), Optional.empty());
        Environment environment = new Environment(registration, definition.workingDirectory(),
                definition.cacheMounts(), List.of(), Optional.empty());
        PreparedEnvironment prepared = createEnvironment(execution, environment, settings.toolTimeout());
        if (prepared.failure().isEmpty()) {
            active.replaceDefaultEnvironment(environment);
        }
        return prepared;
    }

    /**
     * 准备调用专属的环境登记。外部目录只挂载批准根，联网调用另附批准目标。
     * 恢复使用原调用登记的镜像和挂载，其次使用该角色的默认环境定义。
     * 创建失败时返回实际镜像标识和原因，由调用方按角色收尾。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param external 只读外部工作目录授权，主容器为空
     * @param call 申请联网或外部目录的调用引用
     * @param networkTargets 该调用获准访问的目标
     * @param active 当前 run 的执行实例状态
     * @param timeout 本次工具等待时限
     * @return 本次登记及准备结果，失败时记录镜像与具体原因
     * @throws InterruptedException 创建环境时线程被中断
     */
    private PreparedEnvironment createCallEnvironment(Execution execution, ToolCall call,
            List<String> networkTargets, ActiveExecution active, Duration timeout, Optional<Binding> external)
            throws InterruptedException {
        Optional<Environment> definition = store.listSandboxEnvironments(execution.runId(), execution.verificationId())
                .stream()
                .filter(environment -> environment.registration().networkToolCallId().filter(call.id()::equals)
                        .isPresent())
                .findFirst()
                .or(() -> registeredDefaultDefinition(execution));
        String sandboxId = active.nextSandboxId() + (external.isPresent() ? "-ext-" : "-net-") + call.id();
        String image = definition.map(environment -> environment.registration().imageIdentity())
                .or(() -> registeredImageIdentity(execution))
                .orElseGet(() -> settings.workspaceExecution(execution.workspace()).image());
        Registration registration = new Registration(sandboxId, execution.runId(), active.executionId(),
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
     * @param timeout 本次审批的有效时限
     * @param environment 本次准备创建的环境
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
     * @param issue Runtime 的处置分支
     * @param failure 创建未成功时的原因，创建成功时为空
     */
    private record PreparedEnvironment(Environment environment, Optional<String> failure, PreparationIssue issue) {
    }

    /**
     * 持久化工具结果。读取工具的错误正文先按当前角色额度裁剪，使它与模型看到的正文一致。
     *
     * @param execution 当前角色的执行描述
     * @param name 原调用的工具名
     * @param result 待保存的工具结果
     */
    private void saveToolResult(Execution execution, String name, ToolResult result) {
        store.saveToolResult(boundReadError(execution, name, result));
    }

    /**
     * 裁剪读取工具的失败、结果未知和未执行正文。成功页已在读取时按额度生成。
     *
     * @param execution 当前角色的执行描述
     * @param name 原调用的工具名
     * @param result 待保存的结果
     * @return 正文符合角色额度的读取错误回执，其他结果原样返回
     */
    private ToolResult boundReadError(Execution execution, String name, ToolResult result) {
        if (!ToolResultOutput.isBoundedRead(name) || result.status() == ToolResult.Status.SUCCESS) {
            return result;
        }
        int budget = execution.roleSettings().contextLimits().toolResultExcerptChars();
        if (result.output().length() <= budget) {
            return result;
        }
        return new ToolResult(result.toolCallId(), result.status(), ToolResultOutput.excerpt(result.output(), budget),
                result.source(), result.evidence(), result.exitCode());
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
     * 确认登记的环境已经停止并清理。默认排除当前执行实例正在使用的默认环境，
     * 因此本实例遗留的联网临时环境和已失效的默认环境都会在进入与推进之间被收尾。
     * 全部确认后清除此前因停止失败记录的等待原因。
     *
     * @param runId 待确认的 run ID
     * @param active 当前 run 的执行实例状态
     * @param includeActive 是否连同当前默认环境一起确认
     * @return 全部所需环境已确认停止时为 true，仍有环境无法确认时为 false
     * @throws InterruptedException 停止环境时线程被中断
     */
    private boolean stopEnvironments(String runId, ActiveExecution active, boolean includeActive)
            throws InterruptedException {
        Optional<String> current = active.defaultEnvironment().map(environment -> environment.registration().id());
        for (Environment environment : store.listSandboxEnvironments(runId)) {
            if (!includeActive && current.filter(environment.registration().id()::equals).isPresent()) {
                continue;
            }
            EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
            if (!confirmation.confirmed()) {
                recordStopWaiting(runId, environment.registration().containerName(), confirmation.detail());
                return false;
            }
        }
        return true;
    }

    /**
     * 结束当前 run 的执行：先确认全部已登记环境停止并清理，再交出最终答复。
     * 环境确认失败时保留进行中状态与执行资格，等外部事件或重启再次尝试。
     *
     * @param runId 给出最终答复的 run ID
     * @param active 当前 run 的执行实例状态
     * @return 环境全部确认停止时为 {@link StopReason#FINAL_REPLY}，否则为
     *         {@link StopReason#WAITING_FOR_SANDBOX_STOP}
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason finishReply(String runId, ActiveExecution active) throws InterruptedException {
        if (!stopEnvironments(runId, active, true)) {
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        clearStopWaiting(runId);
        active.clearDefaultEnvironment();
        executions.keySet().removeIf(key -> key.startsWith(runId + "|"));
        return StopReason.FINAL_REPLY;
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
        List<Sandbox.CacheMount> configured = settings.workspaceExecution(execution.workspace()).cacheMounts();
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

    /**
     * 组装并保存下一个模型请求的输入快照和消息关联。
     * Executor 把最终组装选出的 Task 注入位置与 Turn 一起提交。
     * Executor 按本轮实际纳入的消息选择当前 Run 目标，把目标版本与输入快照一起提交。
     * 输入达到压缩阈值或紧邻批次要求主动压缩时，先执行一轮压缩再重新组装；同一次组装最多触发一轮压缩。
     * 主动请求只检查紧邻的已完成批次，本次请求快照保存后触发范围随之退出。
     * 重新组装后仍超出模型窗口时记录原因并完成中止流程，把中止流程的实际结论交回调用方。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param verification 当前正式验收资料，Executor 请求为空
     * @param active 当前执行实例中已选定的 Task 和提醒状态
     * @return 请求已保存时为空值，中止或等待环境停止时为对应的停止原因
     * @throws InterruptedException 压缩、判定、中止或停止环境时线程被中断
     */
    private Optional<StopReason> prepareNewRequest(Execution execution, Optional<VerificationRun> verification,
            ActiveExecution active) throws InterruptedException {
        String runId = execution.runId();
        Optional<ModelProgress> latest = latestModelProgress(execution);
        long nextTurn = latest.map(progress -> progress.request().turnNumber()).orElse(0L) + 1;
        Optional<Reminder> reminder = Optional.empty();
        if (execution.verificationId().isEmpty()) {
            if (latest.isEmpty() || active.taskMemory().isEmpty()) {
                // 开始、重启续接和阶段切换后的首个请求装入最新完整快照
                loadTaskContext(execution, active, nextTurn, latest.isEmpty()
                        ? TaskWaitTrigger.INITIAL_CONTEXT_LOAD
                        : TaskWaitTrigger.CONTEXT_RELOAD);
            } else {
                reminder = taskReminder(execution, active);
            }
        }
        List<SessionMessage> pending = new ArrayList<>(execution.verificationId().isPresent()
                ? List.of()
                : store.readPendingExecutorMessages(runId));
        if (reminder.isPresent()) {
            Optional<SessionMessage> appended = store.appendHarnessMessage(runId, reminder.orElseThrow().text());
            if (appended.isPresent()) {
                pending.add(appended.orElseThrow());
                pending.sort(Comparator.comparingLong(SessionMessage::number));
                active.markReminded(reminder.orElseThrow().contentVersion());
            }
        }
        Optional<RunGoal> goal = verification.isPresent() ? Optional.empty()
                : store.readExecutorInputGoal(runId, pending.stream().map(SessionMessage::id).toList());
        Assembly assembly = assemble(execution, pending, verification, active.taskMemory(), goal);
        if (harnessTools.compactionRequested(execution)
                || assembly.windowStatus() != WindowStatus.WITHIN_THRESHOLD) {
            // 主动请求只在紧邻批次后触发一次；端点仍按完整批次、保留数与窗口规则选择
            ContextCompactor.Result compacted = compactor.compact(execution, settings.modelRetryLimit());
            if (compacted.status() == ContextCompactor.Status.COMMITTED && execution.verificationId().isEmpty()) {
                // Compaction 成功提交后先补登记并装入最新 Task 快照，再重新组装
                loadTaskContext(execution, active, nextTurn, TaskWaitTrigger.AFTER_COMPACTION);
            }
            assembly = assemble(execution, pending, verification, active.taskMemory(), goal);
        }
        if (assembly.windowStatus() == WindowStatus.OVER_LIMIT) {
            return Optional.of(abortRun(execution, "上下文超过模型窗口限制: 估算 "
                    + assembly.estimatedInputTokens() + " tokens，窗口 "
                    + execution.roleSettings().contextLimits().inputWindowTokens() + " tokens"));
        }
        ModelRequest request = new ModelRequest(requestId(execution, nextTurn), runId,
                execution.verificationId(), nextTurn, assembly.input());
        if (execution.verificationId().isPresent()) {
            store.saveVerifierTurn(request);
        } else {
            store.saveExecutorTurn(request, assembly.includedMessageIds(), goal, assembly.taskInjection());
        }
        return Optional.empty();
    }

    /**
     * 用 Runtime 已选定的角色指令、工具目录、上下文限制和供应商会话身份组装新请求。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param pending 本次可纳入的待处理消息
     * @param verification 当前正式验收资料，Executor 请求为空
     * @param taskMemory Runtime 选定的完整 Task 快照，尚未装入或独立验收时为空
     * @param goal 当前 Executor 输入实际可见的 Run 目标
     * @return 组装结果与窗口状态
     */
    private Assembly assemble(Execution execution, List<SessionMessage> pending,
            Optional<VerificationRun> verification, Optional<TaskContextSnapshot> taskMemory, Optional<RunGoal> goal) {
        RoleSettings role = execution.roleSettings();
        return assembler.assemble(new ContextAssembler.Request(execution,
                role.modelOptions().forRole(execution.sessionId(), execution.verificationId()),
                role.systemInstructions(), role.toolCatalog().definitions(), pending, taskMemory,
                role.contextLimits(), verification, goal));
    }

    /**
     * 按配置时间等待 Task 记忆刷新并记录该等待上限、实际结果和选定版本。未读到快照时先沿用本实例已选的版本，
     * 再尝试复用已提交摘要之后仍保留的自动快照。两处皆空时由下一个新请求继续尝试刷新。
     *
     * @param execution 当前 Executor 执行描述
     * @param active 当前执行实例状态
     * @param turnNumber 本次准备的模型 turn
     * @param trigger 触发等待的上下文重组时点
     * @throws InterruptedException 等待维护时线程被中断
     */
    private void loadTaskContext(Execution execution, ActiveExecution active, long turnNumber, TaskWaitTrigger trigger)
            throws InterruptedException {
        long started = System.nanoTime();
        ContextRefresh refresh;
        try {
            refresh = taskMaintainer.refreshForContext(execution.sessionId(), contextWait);
        } catch (RuntimeException failure) {
            long waitedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            LOGGER.log(Level.WARNING, "Task 记忆读取失败: " + execution.sessionId(), failure);
            String taskId = store.findSession(execution.sessionId()).orElseThrow().taskId();
            refresh = new ContextRefresh(taskId, waitedMs, WaitOutcome.FAILED, Optional.empty());
        }
        Optional<TaskContextSnapshot> used = Optional.empty();
        if (refresh.outcome() != WaitOutcome.INTERRUPTED) {
            if (refresh.snapshot().isPresent()) {
                active.replaceTaskMemory(TaskContextSnapshot.render(refresh.snapshot().orElseThrow(),
                        execution.workspace()));
            } else if (active.taskMemory().isEmpty()) {
                assembler.lastVisibleTaskContext(execution.sessionId()).ifPresent(active::replaceTaskMemory);
            }
            used = active.taskMemory();
        }
        try {
            store.recordTaskContextWait(new TaskContextWait(UUID.randomUUID().toString(), execution.runId(),
                    turnNumber, trigger, refresh.taskId(), contextWait.toMillis(), refresh.waitedMs(),
                    refresh.outcome(), used.map(TaskContextSnapshot::version).orElse(null),
                    used.map(TaskContextSnapshot::contentVersion).orElse(null)));
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 等待记录保存失败: " + execution.runId(), failure);
        }
        if (refresh.outcome() == WaitOutcome.INTERRUPTED) {
            throw new InterruptedException("等待 Task 维护时被中断");
        }
    }

    /**
     * 比较最新 Task 的内容版本，对高于该执行实例已选定和已提醒版本的内容生成提醒。
     *
     * @param execution 当前 Executor 执行描述
     * @param active 当前执行实例中已选定的快照和已提醒的版本
     * @return 待写入 Session 的提醒，无需提示时为空
     */
    private Optional<Reminder> taskReminder(Execution execution, ActiveExecution active) {
        if (execution.verificationId().isPresent()) {
            return Optional.empty();
        }
        try {
            Optional<TaskSnapshot> latest = taskMaintainer.readForSession(execution.sessionId());
            if (latest.isPresent()
                    && latest.orElseThrow().contentVersion() > active.remindedContentVersion()) {
                TaskSnapshot value = latest.orElseThrow();
                return Optional.of(new Reminder(value.contentVersion(), TaskMemoryText.reminder(value)));
            }
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Task 版本检查失败: " + execution.sessionId(), failure);
        }
        return Optional.empty();
    }

    /**
     * 保存一条待写入模型的 Task 内容更新提醒。
     *
     * @param contentVersion 最新内容版本
     * @param text 提醒正文
     */
    private record Reminder(long contentVersion, String text) {

        /**
         * 保存提醒内容版本和正文。
         *
         * @param contentVersion 最新内容版本
         * @param text 提醒正文
         */
        private Reminder {
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * 沿用原输入驱动一次逻辑请求，直到提交完整回复或中止。
     * 每次发送前登记持久尝试序号，完整回复提交时保留其来源尝试。
     * 累计尝试达到上限仍缺少完整回复时记录原因并完成中止。
     * 适配器交付的展示片段按请求与尝试身份转发给调用方。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param current 等待完整回复的模型请求进度
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 成功提交后的请求进度，或中止流程实际返回的停止原因
     * @throws InterruptedException 发送模型请求时线程被中断
     */
    private AttemptOutcome driveAttempts(Execution execution, ModelProgress current,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        ModelRequest request = current.request();
        Purpose purpose = execution.verificationId().isPresent() ? Purpose.VERIFIER : Purpose.EXECUTOR;
        int attemptNumber = current.attemptCount();
        while (true) {
            if (abortPending(runId)) {
                return new AttemptOutcome(Optional.empty(), Optional.of(completeAbort(runId)));
            }
            if (attemptNumber >= settings.modelRetryLimit()) {
                return new AttemptOutcome(Optional.empty(), Optional.of(abortRun(execution,
                        "模型请求重试耗尽: " + request.id() + " 已尝试 " + attemptNumber + " 次")));
            }
            var completed = modelCalls.completeTurn(request, purpose,
                    (attempt, update) -> onUpdate.accept(
                            new ModelUpdate(runId, execution.verificationId(), request.id(), attempt, update)));
            attemptNumber = completed.attemptNumber();
            AttemptResult result = completed.result();
            if (result instanceof Success success) {
                store.saveModelReply(storedReply(execution, request, success), completed.attemptId(),
                        success.inputTokens());
                return new AttemptOutcome(store.readTurnProgress(request.id()), Optional.empty());
            }
            Failure failure = (Failure) result;
            if (!failure.retryable()) {
                return new AttemptOutcome(Optional.empty(), Optional.of(abortRun(execution,
                        "模型请求失败: " + failure.kind() + ": " + failure.message())));
            }
            // 可重试错误沿用原输入再尝试，期间新到达的消息留给下一次新的模型请求
        }
    }

    /**
     * 保存一次模型尝试推进的结果：成功时携带已提交进度，中止时携带实际收尾结论。
     *
     * @param progress 成功提交后读取的请求进度
     * @param stop 中止流程实际返回的停止原因
     */
    private record AttemptOutcome(Optional<ModelProgress> progress, Optional<StopReason> stop) {
    }

    /**
     * 为适配器交付的完整回复分配持久回复 ID 和每条调用块的引用 ID。
     *
     * @param execution 回复所属的执行描述
     * @param request 回复对应的模型请求
     * @param success 适配器交付的完整回复
     * @return 含全部有序内容块和调用引用的完整回复
     */
    private static StoredModelReply storedReply(Execution execution, ModelRequest request, Success success) {
        long turn = request.turnNumber();
        String replyId = replyId(execution, turn);
        List<ToolCall> calls = new ArrayList<>();
        List<ContentBlock> blocks = success.reply().content();
        for (int index = 0; index < blocks.size(); index++) {
            if (blocks.get(index) instanceof ToolCallBlock) {
                calls.add(new ToolCall(toolCallId(execution, turn, index), replyId, index));
            }
        }
        return new StoredModelReply(replyId, request.id(), success.reply(), calls);
    }

    /**
     * 生成一个逻辑模型请求的持久 ID。Verifier 使用验收 ID 区分自己的请求空间。
     *
     * @param execution 请求所属的执行描述
     * @param turn 请求在当前角色历史内的序号
     * @return 确定的请求持久 ID
     */
    private static String requestId(Execution execution, long turn) {
        return execution.verificationId()
                .map(verificationId -> "vr-" + verificationId + "-t" + turn)
                .orElseGet(() -> "mr-" + execution.runId() + "-t" + turn);
    }

    /**
     * 生成完整模型回复的持久 ID。
     *
     * @param execution 回复所属的执行描述
     * @param turn 回复对应的请求序号
     * @return 确定的回复持久 ID
     */
    private static String replyId(Execution execution, long turn) {
        return execution.verificationId()
                .map(verificationId -> "vreply-" + verificationId + "-t" + turn)
                .orElseGet(() -> "reply-" + execution.runId() + "-t" + turn);
    }

    /**
     * 生成一条工具调用的持久 ID。Verifier 调用使用验收 ID 区分自己的调用空间。
     *
     * @param execution 调用所属的执行描述
     * @param turn 调用所属回复的请求序号
     * @param blockIndex 调用块在回复中的内容块下标
     * @return 确定的调用持久 ID
     */
    private static String toolCallId(Execution execution, long turn, int blockIndex) {
        return execution.verificationId()
                .map(verificationId -> "vcall-" + verificationId + "-t" + turn + "-b" + blockIndex)
                .orElseGet(() -> "call-" + execution.runId() + "-t" + turn + "-b" + blockIndex);
    }

    /**
     * 查询 run 是否已有待处理的中止意图。
     *
     * @param runId 待查询的 run ID
     * @return 已登记中止意图时为 true
     */
    private boolean abortPending(String runId) {
        return store.findRun(runId).map(RunProgress::abortIntentReason).orElse(Optional.empty()).isPresent();
    }

    /**
     * 登记中止意图并完成中止流程，提交终态后释放执行资格。
     *
     * @param execution 发生故障的工作或验收角色
     * @param reason 需要持久保存的中止原因
     * @return 中止终态、等待停止，或旧验收已结束并返回工作阶段
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason abortRun(Execution execution, String reason) throws InterruptedException {
        String runId = execution.runId();
        if (execution.verificationId().isPresent()) {
            var current = verifications.findActive(runId)
                    .filter(candidate -> execution.verificationId().orElseThrow().equals(candidate.id()));
            if (current.isEmpty()) {
                return StopReason.PHASE_CHANGED;
            }
            VerificationRun candidate = current.orElseThrow();
            ActiveExecution active = Objects.requireNonNull(executions.get(executionKey(execution)));
            if (!stopEnvironments(runId, active, true)) {
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
            boolean abort = verifications.failCandidate(runId, candidate.executorFinalReplyId(),
                    candidate.goalMessageId(),
                    candidate.goal(), reason);
            if (!abort) {
                executions.remove(executionKey(execution));
                return StopReason.PHASE_CHANGED;
            }
        } else {
            store.recordAbortIntent(runId, reason);
        }
        return completeAbort(runId);
    }

    /**
     * 完成已登记的中止流程：先确认该 run 的全部已登记环境停止并清理，再提交中止终态。
     * 环境停止无法确认时保留进行中状态和执行资格，返回等待停止确认。
     *
     * @param runId 正在中止的 run ID
     * @return 中止终态已提交时为 {@link StopReason#ABORTED}，等待环境停止时为
     *         {@link StopReason#WAITING_FOR_SANDBOX_STOP}
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason completeAbort(String runId) throws InterruptedException {
        for (Environment environment : store.listSandboxEnvironments(runId)) {
            EnvironmentStopper.Confirmation confirmation = stopper.destroyConfirmed(environment.registration());
            if (!confirmation.confirmed()) {
                recordStopWaiting(runId, environment.registration().containerName(), confirmation.detail());
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
        }
        store.commitAbortedRun(runId);
        executions.keySet().removeIf(key -> key.startsWith(runId + "|"));
        return StopReason.ABORTED;
    }

    /**
     * 记录因停止确认失败产生的等待原因，包含容器名与最后一次失败的具体原因。
     *
     * @param runId 等待停止确认的 run ID
     * @param containerName 无法确认停止的容器名
     * @param detail 最后一次停止尝试失败的原因
     */
    private void recordStopWaiting(String runId, String containerName, String detail) {
        store.recordWaitingReason(runId,
                Optional.of(WAITING_FOR_STOP_REASON + ": " + containerName + "（" + detail + "）"));
    }

    /**
     * 清除因停止确认失败记录的等待原因，其他原因保持原样。
     *
     * @param runId 待清除等待原因的 run ID
     */
    private void clearStopWaiting(String runId) {
        store.findRun(runId).map(RunProgress::run).flatMap(Run::reason).filter(
                reason -> reason.startsWith(WAITING_FOR_STOP_REASON))
                .ifPresent(ignored -> store.recordWaitingReason(runId, Optional.empty()));
    }

    /**
     * 保存本进程内一个 run 的执行实例身份和默认环境状态。
     */
    private static final class ActiveExecution {

        /** 当前进程内该 run 的执行实例 ID。 */
        private final String executionId;

        /** 已创建的默认环境，尚未创建或已停止待重建时为空。 */
        private Environment defaultEnvironment;

        /** 当前执行实例的 Sandbox 登记序号，创建时递增。 */
        private int sandboxSequence;

        /** 本执行实例选定的 Task 快照，允许压缩后复用原消息。 */
        private Optional<TaskContextSnapshot> taskMemory = Optional.empty();

        /** 当前执行已选定或已提醒的最高 Task 内容版本。 */
        private long remindedContentVersion;

        /**
         * 以指定执行实例身份创建状态。
         *
         * @param executionId 当前进程内该 run 的执行实例 ID
         */
        private ActiveExecution(String executionId) {
            this.executionId = executionId;
        }

        /**
         * 读取当前执行实例身份。
         *
         * @return 本进程内该 run 的执行实例 ID
         */
        private String executionId() {
            return executionId;
        }

        /**
         * 生成本执行实例下一个环境登记的编号。
         *
         * @return 未使用的环境登记 ID
         */
        private String nextSandboxId() {
            sandboxSequence += 1;
            return "sb-" + executionId + "-" + sandboxSequence;
        }

        /**
         * 读取当前默认环境。
         *
         * @return 已创建的默认环境，尚未创建时为空
         */
        private Optional<Environment> defaultEnvironment() {
            return Optional.ofNullable(defaultEnvironment);
        }

        /**
         * 记录新建的默认环境。
         *
         * @param environment 新建的默认环境
         */
        private void replaceDefaultEnvironment(Environment environment) {
            this.defaultEnvironment = environment;
        }

        /**
         * 清除已停止待重建的默认环境。
         */
        private void clearDefaultEnvironment() {
            this.defaultEnvironment = null;
        }

        /**
         * 读取本次执行最后选定的完整 Task 快照。
         *
         * @return 含版本和原消息的快照，尚未选定时为空
         */
        private Optional<TaskContextSnapshot> taskMemory() {
            return taskMemory;
        }

        /**
         * 采用刷新或历史回退选定的完整快照，并记录已知的内容版本。
         *
         * @param snapshot 已选定的 Task 快照和模型可见消息
         */
        private void replaceTaskMemory(TaskContextSnapshot snapshot) {
            this.taskMemory = Optional.of(snapshot);
            this.remindedContentVersion = Math.max(remindedContentVersion, snapshot.contentVersion());
        }

        /**
         * 读取当前执行已选定或已提醒的最高 Task 内容版本。
         *
         * @return 已知的内容版本，尚未选定或提醒时为零
         */
        private long remindedContentVersion() {
            return remindedContentVersion;
        }

        /**
         * 记录已向模型提示的 Task 内容版本。
         *
         * @param contentVersion 已提示内容版本
         */
        private void markReminded(long contentVersion) {
            this.remindedContentVersion = contentVersion;
        }
    }
}
