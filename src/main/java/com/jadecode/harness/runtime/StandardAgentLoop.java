package com.jadecode.harness.runtime;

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
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.RunGoal;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.RunTimelineEvents.TaskContextWait;
import com.jadecode.harness.storage.RunTimelineEvents.TaskWaitTrigger;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskMaintainer.ContextRefresh;
import com.jadecode.harness.task.TaskMaintainer.WaitOutcome;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskMemoryText;
import com.jadecode.harness.task.TaskMemoryView;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import com.jadecode.harness.verifier.VerificationStore;
import com.jadecode.harness.verifier.VerificationTools;
import java.time.Duration;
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
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 在持久执行规则下推进 Executor 或某次独立验收的 Verifier。
 * 每次推进从已提交断点定位：先处理已登记的中止意图，再确认旧执行环境停止，然后按最近模型请求的位置
 * 组装新请求、沿用原输入重试或续接工具批次。完整回复与整批调用引用原子提交，提交后才计入额度。
 * 重试复用首次发送前保存的输入快照，尝试次数经存储跨重启累计，可重试错误在上限内重发，
 * 耗尽或不可重试时记录原因并完成中止流程。回复额度用尽后仅在需要新模型请求时中止。
 * 工具按回复中的调用顺序串行处理。Loop 执行进程内工具与报告动作，
 * 把路由到 Sandbox 的每条调用交给 {@link SandboxToolExecutor}。等待审批或停止确认期间保留执行资格，
 * 调用结果提交且必要的停机已确认后才可推进下一条。未知结果与同批未执行尾项原子提交。
 * 新请求组装前按窗口阈值或已提交的主动压缩请求执行一轮压缩，失败时回退到上一份已提交摘要；
 * 重新组装仍超出窗口时按 run 约定中止，环境停止无法确认时保留进行中状态与执行资格。
 */
public final class StandardAgentLoop implements AgentLoop {

    /** 记录 Task 记忆读取等非致命问题的日志。 */
    private static final Logger LOGGER = Logger.getLogger(StandardAgentLoop.class.getName());

    /** 提供断点、受理和中止边界的执行存储。 */
    private final ExecutionStore store;

    /** 登记并发送 Executor 和 Verifier 模型尝试的入口。 */
    private final ModelCalls modelCalls;

    /** 为新模型请求组装上下文并报告窗口占用。 */
    private final ContextAssembler assembler;

    /** 在请求边界按阈值或主动请求压缩已提交历史。 */
    private final ContextCompactor compactor;

    /** 由 Harness 直接执行的上下文工具，例如按 ID 回读完整工具结果。 */
    private final HarnessContextTools harnessTools;

    /** 一次推进一条路由到 Sandbox 的持久工具调用。 */
    private final SandboxToolExecutor sandboxTools;

    /** 以有限退避确认环境停止。 */
    private final EnvironmentStopper stopper;

    /** 同一个逻辑模型请求可累计的最大尝试次数。 */
    private final int modelRetryLimit;

    /** 提供验收历史、额度和报告提交。 */
    private final VerificationStore verifications;

    /** 按 Task 刷新和维护共享记忆。 */
    private final TaskMaintainer taskMaintainer;

    /** 由 Harness 直接执行的 Task 读写工具。 */
    private final TaskTools taskTools;

    /** 上下文重组时等待 Task 新版本的最长时间，零表示立即读取。 */
    private final Duration contextWait;

    /** 从已发布版本中选取当前执行者可见的 Task 内容。 */
    private final TaskMemoryView taskMemoryView;

    /** 本进程内每个 run 和角色的执行实例状态。 */
    private final Map<String, ActiveExecution> executions = new ConcurrentHashMap<>();

    /**
     * 创建按持久断点推进的执行循环。
     *
     * @param store 提供断点、受理和中止边界的执行存储
     * @param modelCalls 登记并发送模型尝试的入口
     * @param assembler 为新模型请求组装上下文
     * @param compactor 在请求边界按阈值或主动请求压缩已提交历史
     * @param harnessTools 由 Harness 直接执行的上下文工具
     * @param sandboxTools 执行及恢复单条 Sandbox 调用，与 Loop 共用执行存储及停止确认器
     * @param stopper 以有限退避确认环境停止
     * @param modelRetryLimit 同一个逻辑模型请求可累计的最大尝试次数
     * @param verifications 提供验收历史、额度和报告提交
     * @param taskMaintainer 按 Task 刷新和维护共享记忆
     * @param taskTools 由 Harness 直接执行的 Task 读写工具
     * @param contextWait 上下文重组时等待 Task 快照的最长时间，零表示立即读取
     * @throws IllegalArgumentException 模型尝试次数非正或 Task 等待时限为负
     */
    public StandardAgentLoop(ExecutionStore store, ModelCalls modelCalls,
            ContextAssembler assembler, ContextCompactor compactor, HarnessContextTools harnessTools,
            SandboxToolExecutor sandboxTools, EnvironmentStopper stopper, int modelRetryLimit,
            VerificationStore verifications,
            TaskMaintainer taskMaintainer, TaskTools taskTools, Duration contextWait) {
        this(store, modelCalls, assembler, compactor, harnessTools, sandboxTools, stopper, modelRetryLimit,
                verifications, taskMaintainer, taskTools, contextWait, TaskMemoryView.PUBLISHED);
    }

    /**
     * 用配置的记忆视图组装 Executor 输入并生成可见更新提醒。
     *
     * @param store 保存会话运行、模型及工具进度
     * @param modelCalls 发起已登记的模型调用
     * @param assembler 组装模型输入
     * @param compactor 生成并发布上下文摘要
     * @param harnessTools 执行进程内上下文工具
     * @param sandboxTools 推进需要 Sandbox 的工具
     * @param stopper 确认正在使用的 Sandbox 已停止
     * @param modelRetryLimit 单次逻辑请求的总尝试上限
     * @param verifications 读取和保存正式验收进度
     * @param taskMaintainer 后台维护真实 Task 状态
     * @param taskTools 执行 Task 的笔记和读取工具
     * @param contextWait 等待 Task 刷新的最长时间
     * @param taskMemoryView 选择 Executor 可见的 Task 内容
     * @throws IllegalArgumentException 尝试上限小于一或等待时间为负
     */
    public StandardAgentLoop(ExecutionStore store, ModelCalls modelCalls,
            ContextAssembler assembler, ContextCompactor compactor, HarnessContextTools harnessTools,
            SandboxToolExecutor sandboxTools, EnvironmentStopper stopper, int modelRetryLimit,
            VerificationStore verifications, TaskMaintainer taskMaintainer, TaskTools taskTools,
            Duration contextWait, TaskMemoryView taskMemoryView) {
        this.store = Objects.requireNonNull(store, "store");
        this.modelCalls = Objects.requireNonNull(modelCalls, "modelCalls");
        this.assembler = Objects.requireNonNull(assembler, "assembler");
        this.compactor = Objects.requireNonNull(compactor, "compactor");
        this.harnessTools = Objects.requireNonNull(harnessTools, "harnessTools");
        this.sandboxTools = Objects.requireNonNull(sandboxTools, "sandboxTools");
        this.stopper = Objects.requireNonNull(stopper, "stopper");
        if (modelRetryLimit < 1) {
            throw new IllegalArgumentException("模型尝试次数必须为正数");
        }
        this.modelRetryLimit = modelRetryLimit;
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.taskMaintainer = Objects.requireNonNull(taskMaintainer, "taskMaintainer");
        this.taskTools = Objects.requireNonNull(taskTools, "taskTools");
        this.contextWait = Objects.requireNonNull(contextWait, "contextWait");
        this.taskMemoryView = Objects.requireNonNull(taskMemoryView, "taskMemoryView");
        if (contextWait.isNegative()) {
            throw new IllegalArgumentException("Task 快照等待时间不能为负");
        }
    }

    /**
     * 从指定角色已提交的断点推进，直到产生最终答复、切换阶段、等待授权或中止。
     * 每次进入先确认其他执行实例遗留的环境停止，再按断点位置推进。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 本次推进停止的原因
     * @throws InterruptedException 当前线程在模型、工具或环境操作中被中断，恢复依据最新已提交断点
     * @throws IllegalStateException Run 状态与当前角色不符，或最新断点缺少刚提交的回复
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
        SandboxStopWaiting.clear(store, runId);
        String committedRequestId = null;
        while (true) {
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            ModelProgress current = latestModelProgress(execution).orElse(null);
            if (committedRequestId != null && (current == null
                    || !committedRequestId.equals(current.request().id()) || current.reply().isEmpty())) {
                throw new IllegalStateException("最新断点缺少刚提交的模型回复: " + committedRequestId);
            }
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
                        StopReason batch = advanceBatch(execution, reply, active);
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
            Optional<StopReason> stop = driveAttempts(execution, current, onUpdate);
            if (stop.isPresent()) {
                return stop.orElseThrow();
            }
            // 仅记录刚提交请求的身份，下轮由持久断点决定是否推进工具或结束。
            committedRequestId = current.request().id();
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
     * @return 批次结果齐备时为空值，等待授权、确认停止或中止时为对应停止原因
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private StopReason advanceBatch(Execution execution, StoredModelReply reply, ActiveExecution active)
            throws InterruptedException {
        String runId = execution.runId();
        while (true) {
            ToolProgress callProgress = firstUnsettledCall(reply.id());
            if (callProgress == null) {
                return null;
            }
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            StopReason outcome = processCall(execution, reply, callProgress, active);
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
     * 从当前角色目录分派批次中的一条调用。进程内工具和验收报告由 Loop 处理，
     * Sandbox 调用交由单次执行组件后按返回结果推进批次。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 调用所属的完整模型回复
     * @param callProgress 调用的持久执行进度
     * @param active 当前 run 的执行实例状态
     * @return 调用已结束且批次可继续时为空值，等待授权、确认停止或中止时为对应停止原因
     * @throws InterruptedException 工具或环境操作中线程被中断
     */
    private StopReason processCall(Execution execution, StoredModelReply reply, ToolProgress callProgress,
            ActiveExecution active) throws InterruptedException {
        String runId = execution.runId();
        ToolCall call = callProgress.call();
        ToolCallBlock block = reply.resolveToolCall(call);
        Optional<ToolCatalog.Entry> entry = execution.roleSettings().toolCatalog().find(block.name());
        if (entry.isEmpty()) {
            ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(),
                    "当前工具目录没有 `" + block.name() + "`");
            return null;
        }
        return switch (entry.orElseThrow().route()) {
            case SUBMIT_VERIFICATION_REPORT -> handleReportCall(execution, reply, call, block, active);
            case CONTEXT -> {
                // 幂等的 Harness 工具在同一调用下重新执行。
                store.recordInProcessToolAttempt(call.id());
                ToolResults.save(store, execution, block.name(), harnessTools.execute(call.id(), block, execution,
                        execution.roleSettings().contextLimits().toolResultExcerptChars()));
                yield null;
            }
            case TASK -> {
                // Task 工具的参数、绑定或重复写入问题以失败结果交回模型。
                store.recordInProcessToolAttempt(call.id());
                ToolResult result;
                try {
                    // 默认搜索绑定发起调用的请求，工具执行前的目录刷新不改变其可见版本。
                    OptionalLong visibleVersion = TaskToolNames.SEARCH_TASK_MEMORY.equals(block.name())
                            ? store.readTaskDirectoryVersion(reply.requestId())
                            : OptionalLong.empty();
                    result = taskTools.execute(call.id(), block, execution,
                            execution.roleSettings().contextLimits().toolResultExcerptChars(), visibleVersion);
                } catch (RuntimeException failure) {
                    result = new ToolResult(call.id(), ToolResult.Status.FAILURE,
                            "Task 工具执行失败: " + failure.getMessage(), ToolResult.Source.HARNESS, Optional.empty());
                }
                ToolResults.save(store, execution, block.name(), result);
                yield null;
            }
            case SANDBOX -> switch (sandboxTools.executeOrRecover(execution, reply, callProgress, active.sandbox)) {
                case SandboxToolExecutor.Decision.SETTLED -> null;
                case SandboxToolExecutor.Decision.WAITING_FOR_APPROVAL -> StopReason.WAITING_FOR_APPROVAL;
                case SandboxToolExecutor.WaitingForStop waiting -> handleStopWaiting(runId, waiting);
                case SandboxToolExecutor.Unknown unknown -> {
                    saveUnknownBatch(execution, reply, call, unknown.note());
                    yield null;
                }
                case SandboxToolExecutor.CreationFailed failure ->
                    handleCreationFailure(execution, active, call, failure);
            };
        };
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
            ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(),
                    "验收报告动作必须独占工具批次；请单独调用 " + VerificationTools.SUBMIT_VERIFICATION_REPORT + "。");
            return null;
        }
        String verificationId = execution.verificationId()
                .orElseThrow(() -> new IllegalStateException("Executor 不能提交验收报告"));
        VerificationReport report;
        try {
            report = VerificationTools.parseReport(block, verificationId);
        } catch (IllegalArgumentException invalid) {
            ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(),
                    "验收报告参数错误: " + invalid.getMessage());
            return null;
        }
        if (!stopEnvironments(runId, active, true)) {
            return StopReason.WAITING_FOR_SANDBOX_STOP;
        }
        SandboxStopWaiting.clear(store, runId);
        active.sandbox.clearDefaultEnvironment();
        executions.remove(executionKey(execution));
        store.recordInProcessToolAttempt(call.id());
        ToolResult result = new ToolResult(call.id(), ToolResult.Status.SUCCESS,
                "验收报告已提交: " + (report.passed() ? "通过" : "未通过") + "。", ToolResult.Source.HARNESS,
                Optional.empty());
        try {
            verifications.commitReport(report, result);
            return StopReason.PHASE_CHANGED;
        } catch (IllegalArgumentException | IllegalStateException failure) {
            ToolResults.saveFailureIfAbsent(store, execution, block.name(), call.id(),
                    "无法提交验收报告: " + failure.getMessage());
            return null;
        }
    }

    /**
     * 按角色处理已登记环境的创建故障。Verifier 确认全部旧环境停止后提交 Q80 失败报告，
     * Executor 沿用中止流程。优先处理已登记的用户中止意图。
     *
     * @param execution 当前角色执行描述
     * @param active 当前角色执行实例
     * @param call 需要该环境的原工具调用
     * @param failure 登记的环境与创建失败原因
     * @return 角色切换、中止或等待环境停止
     * @throws InterruptedException 确认环境停止时线程被中断
     */
    private StopReason handleCreationFailure(Execution execution, ActiveExecution active, ToolCall call,
            SandboxToolExecutor.CreationFailed failure) throws InterruptedException {
        String reason = failure.reason();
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
                            "Sandbox " + failure.registration().containerName()));
        } catch (IllegalStateException rejected) {
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            throw rejected;
        }
        executions.remove(executionKey(execution));
        return StopReason.PHASE_CHANGED;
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
            unstartedTail
                    .add(ToolResults.boundReadError(execution, reply.resolveToolCall(tailCall).name(), notExecuted));
        }
        ToolResult unknown = new ToolResult(call.id(), ToolResult.Status.OUTCOME_UNKNOWN, note,
                ToolResult.Source.HARNESS, Optional.empty());
        store.saveUnknownToolBatch(ToolResults.boundReadError(execution, reply.resolveToolCall(call).name(), unknown),
                unstartedTail);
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
        Optional<String> current = active.sandbox.defaultEnvironment()
                .map(environment -> environment.registration().id());
        for (Environment environment : store.listSandboxEnvironments(runId)) {
            if (!includeActive && current.filter(environment.registration().id()::equals).isPresent()) {
                continue;
            }
            EnvironmentStopper.Confirmation confirmation = stopper.stopConfirmed(environment.registration());
            if (!confirmation.confirmed()) {
                SandboxStopWaiting.record(store, runId, environment.registration().containerName(),
                        confirmation.detail());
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
        SandboxStopWaiting.clear(store, runId);
        active.sandbox.clearDefaultEnvironment();
        executions.keySet().removeIf(key -> key.startsWith(runId + "|"));
        return StopReason.FINAL_REPLY;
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
            ContextCompactor.Result compacted = compactor.compact(execution, modelRetryLimit);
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
        Optional<TaskSnapshot> selected = Optional.empty();
        try {
            refresh = taskMaintainer.refreshForContext(execution.sessionId(), contextWait);
            if (refresh.outcome() != WaitOutcome.INTERRUPTED) {
                selected = refresh.snapshot().flatMap(snapshot -> visibleTask(execution, snapshot));
            }
        } catch (RuntimeException failure) {
            long waitedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            LOGGER.log(Level.WARNING, "Task 记忆读取失败: " + execution.sessionId(), failure);
            String taskId = store.findSession(execution.sessionId()).orElseThrow().taskId();
            refresh = new ContextRefresh(taskId, waitedMs, WaitOutcome.FAILED, Optional.empty());
        }
        Optional<TaskContextSnapshot> used = Optional.empty();
        if (refresh.outcome() != WaitOutcome.INTERRUPTED) {
            if (selected.isPresent()) {
                active.replaceTaskMemory(TaskContextSnapshot.render(selected.orElseThrow(),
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
     * 按本执行者的视图选择一个已发布版本。
     *
     * @param execution 提供绑定同一 Task 的会话
     * @param snapshot 真实已发布快照
     * @return 视图允许使用的快照，无法取得时为空
     */
    private Optional<TaskSnapshot> visibleTask(Execution execution, TaskSnapshot snapshot) {
        return taskMemoryView.select(snapshot,
                version -> taskMaintainer.readForSessionVersion(execution.sessionId(), version));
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
            Optional<TaskSnapshot> latest = taskMaintainer.readForSession(execution.sessionId())
                    .flatMap(snapshot -> visibleTask(execution, snapshot))
                    .filter(taskMemoryView::permitsReminder);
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
     * @return 成功提交时为空，中止时为收尾流程实际返回的停止原因
     * @throws InterruptedException 发送模型请求时线程被中断
     */
    private Optional<StopReason> driveAttempts(Execution execution, ModelProgress current,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        ModelRequest request = current.request();
        Purpose purpose = execution.verificationId().isPresent() ? Purpose.VERIFIER : Purpose.EXECUTOR;
        int attemptNumber = current.attemptCount();
        while (true) {
            if (abortPending(runId)) {
                return Optional.of(completeAbort(runId));
            }
            if (attemptNumber >= modelRetryLimit) {
                return Optional.of(abortRun(execution,
                        "模型请求重试耗尽: " + request.id() + " 已尝试 " + attemptNumber + " 次"));
            }
            var completed = modelCalls.completeTurn(request, purpose,
                    (attempt, update) -> onUpdate.accept(
                            new ModelUpdate(runId, execution.verificationId(), request.id(), attempt, update)));
            attemptNumber = completed.attemptNumber();
            AttemptResult result = completed.result();
            if (result instanceof Success success) {
                store.saveModelReply(storedReply(execution, request, success), completed.attemptId(),
                        success.inputTokens());
                return Optional.empty();
            }
            Failure failure = (Failure) result;
            if (!failure.retryable()) {
                return Optional.of(abortRun(execution,
                        "模型请求失败: " + failure.kind() + ": " + failure.message()));
            }
            // 可重试错误沿用原输入再尝试，期间新到达的消息留给下一次新的模型请求
        }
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
                SandboxStopWaiting.record(store, runId, environment.registration().containerName(),
                        confirmation.detail());
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
        }
        store.commitAbortedRun(runId);
        executions.keySet().removeIf(key -> key.startsWith(runId + "|"));
        return StopReason.ABORTED;
    }

    /**
     * 保存单条调用的停止等待原因。保存失败时先补做调用专属环境的异常清理，
     * 再传出原存储异常。
     *
     * @param runId 等待停止确认的 run ID
     * @param waiting 需要保存的等待原因及保存失败时需清理的环境
     * @return 等待 Sandbox 停止确认
     * @throws InterruptedException 保存失败后再次确认停止时线程被中断
     */
    private StopReason handleStopWaiting(String runId, SandboxToolExecutor.WaitingForStop waiting)
            throws InterruptedException {
        try {
            SandboxStopWaiting.record(store, runId, waiting.containerName(), waiting.detail());
        } catch (RuntimeException failure) {
            // 停止等待原因的写入与调用专属环境原有的异常清理保持同一边界。
            if (waiting.cleanupOnFailure().isPresent()) {
                stopper.stopConfirmed(waiting.cleanupOnFailure().orElseThrow());
            }
            throw failure;
        }
        return StopReason.WAITING_FOR_SANDBOX_STOP;
    }

    /**
     * 保存当前 Run 和角色选定的 Task 视图以及 Sandbox 状态。
     */
    private static final class ActiveExecution {

        /** 本执行实例的 Sandbox 登记与当前默认环境。 */
        private final SandboxState sandbox;

        /** 本执行实例选定的 Task 快照，允许压缩后复用原消息。 */
        private Optional<TaskContextSnapshot> taskMemory = Optional.empty();

        /** 当前执行已选定或已提醒的最高 Task 内容版本。 */
        private long remindedContentVersion;

        /**
         * 建立当前 Run 和角色的进程内执行状态。
         *
         * @param executionId 当前角色的执行实例 ID
         */
        private ActiveExecution(String executionId) {
            this.sandbox = new SandboxState(executionId);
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
