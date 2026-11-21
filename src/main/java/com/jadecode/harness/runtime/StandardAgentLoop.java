package com.jadecode.harness.runtime;

import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextAssembler.Assembly;
import com.jadecode.harness.context.ContextAssembler.WindowStatus;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCall;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 在持久执行规则下推进 Executor 或某次独立验收的 Verifier。
 * 每次推进从已提交断点定位：先处理已登记的中止意图，再按最近模型请求的位置组装新请求、
 * 沿用原输入重试或续接工具批次。完整回复与整批调用引用原子提交，提交后才计入额度。
 * 重试复用首次发送前保存的输入快照，尝试次数经存储跨重启累计，可重试错误在上限内重发，
 * 耗尽或不可重试时记录原因并完成中止流程。回复额度用尽后仅在需要新模型请求时中止。
 * 本进程内的每个 run 使用一个执行实例身份，重启恢复时由 Runtime 先确认旧环境停止。
 */
public final class StandardAgentLoop implements AgentLoop {

    /** 提供断点、受理和中止边界的执行存储。 */
    private final ExecutionStore store;

    /** 发送固定输入并交付完整回复或错误的模型适配器。 */
    private final ModelAdapter adapter;

    /** 为新模型请求组装上下文并报告窗口占用。 */
    private final ContextAssembler assembler;

    /** 执行 Sandbox，中止流程先确认其环境停止。 */
    private final Sandbox sandbox;

    /** 循环使用的本地设置。 */
    private final AgentRuntimeSettings settings;

    /** 本进程内每个 run 的执行实例状态，按 run ID 定位。 */
    private final Map<String, ActiveExecution> executions = new ConcurrentHashMap<>();

    /**
     * 创建按持久断点推进的执行循环。
     *
     * @param store 提供断点、受理和中止边界的执行存储
     * @param adapter 发送固定输入并交付完整回复或错误的模型适配器
     * @param assembler 为新模型请求组装上下文
     * @param sandbox 执行与停止工具环境
     * @param settings 循环使用的本地设置
     */
    public StandardAgentLoop(ExecutionStore store, ModelAdapter adapter, ContextAssembler assembler,
            Sandbox sandbox, AgentRuntimeSettings settings) {
        this.store = Objects.requireNonNull(store, "store");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.assembler = Objects.requireNonNull(assembler, "assembler");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 从指定角色已提交的断点推进，直到产生最终答复、切换阶段、等待授权或中止。
     * 新模型请求先提交输入快照及消息关联，每次尝试先登记再发送，重试复用原快照，
     * 完整回复与整批 Tool Calls 原子提交后计入额度，需要新请求时先检查额度。
     * 恢复时优先完成已登记的中止流程。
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
        executions.computeIfAbsent(runId, ignored -> new ActiveExecution("exec-" + UUID.randomUUID()));
        while (true) {
            if (abortPending(runId)) {
                return completeAbort(runId);
            }
            ModelProgress current = store.readLatestExecutorModelProgress(runId).orElse(null);
            boolean needNewRequest;
            if (current == null || current.reply().isPresent()) {
                if (current != null) {
                    StoredModelReply reply = current.reply().orElseThrow();
                    if (reply.toolCalls().isEmpty()) {
                        return StopReason.FINAL_REPLY;
                    }
                    StopReason batch = advanceBatch(execution, reply, onUpdate);
                    if (batch != null) {
                        return batch;
                    }
                    // 批次结果齐备，回到模型请求边界
                }
                needNewRequest = true;
            } else {
                // 已到等待模型回复的位置，沿用原输入重试该请求
                needNewRequest = false;
            }
            if (needNewRequest) {
                if (store.countCommittedExecutorReplies(runId) >= execution.replyLimit()) {
                    return abortRun(runId, "回复额度已用尽");
                }
                if (!prepareNewRequest(execution)) {
                    return StopReason.ABORTED;
                }
            }
            current = store.readLatestExecutorModelProgress(runId).orElseThrow();
            Optional<ModelProgress> completed = driveAttempts(execution, current, onUpdate);
            if (completed.isEmpty()) {
                return StopReason.ABORTED;
            }
            // 循环回到回复处理：最终答复或工具批次
        }
    }

    /**
     * 组装并保存下一个模型请求的输入快照和消息关联。
     * 组装结果超过模型窗口时记录原因并完成中止，其余窗口状态按当前内容继续提交。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @return 请求已保存时为 true，因窗口超限中止时为 false
     * @throws InterruptedException 中止流程停止环境时线程被中断
     */
    private boolean prepareNewRequest(Execution execution) throws InterruptedException {
        String runId = execution.runId();
        long nextTurn = store.readLatestExecutorModelProgress(runId).map(progress -> progress.request().turnNumber())
                .orElse(0L) + 1;
        List<SessionMessage> pending = store.readPendingExecutorMessages(runId);
        Assembly assembly = assembler.assemble(new ContextAssembler.Request(execution, settings.modelOptions(),
                settings.executorSystemInstructions(), settings.tools(), pending, Optional.empty(),
                settings.contextLimits()));
        if (assembly.windowStatus() == WindowStatus.OVER_LIMIT) {
            abortRun(runId, "上下文超过模型窗口限制");
            return false;
        }
        String requestId = requestId(runId, nextTurn);
        store.saveExecutorModelRequest(
                new ModelRequest(requestId, runId, execution.verificationId(), nextTurn, assembly.input()),
                assembly.includedMessageIds());
        return true;
    }

    /**
     * 沿用原输入驱动一次逻辑请求，直到提交完整回复或中止。
     * 每次发送前登记持久尝试序号，累计尝试达到上限仍缺少完整回复时记录原因并完成中止。
     * 适配器交付的展示片段按请求与尝试身份转发给调用方。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param current 等待完整回复的模型请求进度
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 已提交完整回复的请求进度，因重试耗尽或请求失败中止时为空
     * @throws InterruptedException 发送模型请求时线程被中断
     */
    private Optional<ModelProgress> driveAttempts(Execution execution, ModelProgress current,
            Consumer<ModelUpdate> onUpdate) throws InterruptedException {
        String runId = execution.runId();
        ModelRequest request = current.request();
        int attemptNumber = current.attemptCount();
        while (true) {
            if (abortPending(runId)) {
                completeAbort(runId);
                return Optional.empty();
            }
            if (attemptNumber >= settings.modelRetryLimit()) {
                abortRun(runId, "模型请求重试耗尽: " + request.id() + " 已尝试 " + attemptNumber + " 次");
                return Optional.empty();
            }
            attemptNumber = store.recordModelAttempt(request.id());
            final int attempt = attemptNumber;
            AttemptResult result = adapter.complete(request, attempt,
                    update -> onUpdate.accept(
                            new ModelUpdate(runId, execution.verificationId(), request.id(), attempt, update)));
            if (result instanceof Success success) {
                store.saveModelReply(storedReply(runId, request, success));
                return store.readModelProgress(request.id());
            }
            Failure failure = (Failure) result;
            if (!failure.retryable()) {
                abortRun(runId, "模型请求失败: " + failure.kind() + ": " + failure.message());
                return Optional.empty();
            }
            // 可重试错误沿用原输入再尝试，期间新到达的消息留给下一次新的模型请求
        }
    }

    /**
     * 处理已提交回复中的工具批次。本提交只识别批次结果是否齐备：
     * 齐备时返回空值表示回到模型请求边界，尚有调用未结束时由工具批次推进交付。
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param reply 已提交的完整模型回复
     * @param onUpdate 接收当前执行角色的实时模型片段
     * @return 批次结果齐备时为空值，等待授权、确认停止或中止时为对应停止原因
     */
    private StopReason advanceBatch(Execution execution, StoredModelReply reply, Consumer<ModelUpdate> onUpdate) {
        List<ToolProgress> progress = store.readToolProgress(reply.id());
        if (progress.stream().allMatch(item -> item.result().isPresent())) {
            return null;
        }
        throw new UnsupportedOperationException("工具批次推进随工具批次提交交付");
    }

    /**
     * 为适配器交付的完整回复分配持久回复 ID 和每条调用块的引用 ID。
     *
     * @param runId 回复归属的 run ID
     * @param request 回复对应的模型请求
     * @param success 适配器交付的完整回复
     * @return 含全部有序内容块和调用引用的完整回复
     */
    private static StoredModelReply storedReply(String runId, ModelRequest request, Success success) {
        long turn = request.turnNumber();
        String replyId = "reply-" + runId + "-t" + turn;
        List<ToolCall> calls = new ArrayList<>();
        List<ContentBlock> blocks = success.reply().content();
        for (int index = 0; index < blocks.size(); index++) {
            if (blocks.get(index) instanceof ToolCallBlock) {
                calls.add(new ToolCall(toolCallId(runId, turn, index), replyId, index));
            }
        }
        return new StoredModelReply(replyId, request.id(), success.reply(), calls);
    }

    /**
     * 生成一个逻辑模型请求的持久 ID。
     *
     * @param runId 请求归属的 run ID
     * @param turn 请求在 run 内的序号
     * @return 确定的请求持久 ID
     */
    private static String requestId(String runId, long turn) {
        return "mr-" + runId + "-t" + turn;
    }

    /**
     * 生成一条工具调用的持久 ID。
     *
     * @param runId 调用归属的 run ID
     * @param turn 调用所属回复的请求序号
     * @param blockIndex 调用块在回复中的内容块下标
     * @return 确定的调用持久 ID
     */
    private static String toolCallId(String runId, long turn, int blockIndex) {
        return "call-" + runId + "-t" + turn + "-b" + blockIndex;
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
     * @param runId 需要中止的 run ID
     * @param reason 需要持久保存的中止原因
     * @return 中止终态已提交
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason abortRun(String runId, String reason) throws InterruptedException {
        store.recordAbortIntent(runId, reason);
        return completeAbort(runId);
    }

    /**
     * 完成已登记的中止流程：先确认该 run 的已登记环境停止并清理，再提交中止终态。
     * 环境停止无法确认时保留进行中状态和执行资格，返回等待停止确认。
     *
     * @param runId 正在中止的 run ID
     * @return 中止终态已提交时为 {@link StopReason#ABORTED}，等待环境停止时为
     *         {@link StopReason#WAITING_FOR_SANDBOX_STOP}
     * @throws InterruptedException 停止环境时线程被中断
     */
    private StopReason completeAbort(String runId) throws InterruptedException {
        for (Sandbox.Environment environment : store.listSandboxEnvironments(runId)) {
            try {
                sandbox.stop(environment.registration());
                sandbox.remove(environment.registration());
            } catch (IOException unconfirmed) {
                return StopReason.WAITING_FOR_SANDBOX_STOP;
            }
        }
        store.commitAbortedRun(runId);
        executions.remove(runId);
        return StopReason.ABORTED;
    }

    /**
     * 保存本进程内一个 run 的执行实例身份，供 Sandbox 登记跨调用复用。
     *
     * @param executionId 当前进程内该 run 的执行实例 ID
     */
    private record ActiveExecution(String executionId) {
    }
}
