package com.jadecode.harness.task;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelCalls.Completed;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInputTokenEstimator;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.task.CuratorRunStore.Checkpoint;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;

/** 在冻结材料和配置上执行可续跑的 Memory Curator。 */
public final class StandardMemoryCurator implements MemoryCurator {

    /** 记录整理失败和额度耗尽。 */
    private static final Logger LOGGER = Logger.getLogger(StandardMemoryCurator.class.getName());

    /** 登记并发送整理请求的入口。 */
    private final ModelCalls modelCalls;

    /** 创建新整理轮时使用的调用额度与指令。 */
    private final CurationSettings settings;

    /** 保存整理轮、Turn 和材料阅读断点。 */
    private final CuratorRunStore runs;

    /**
     * 创建 Memory Curator。
     *
     * @param modelCalls 登记并发送整理请求的入口
     * @param settings 新整理轮配置
     * @param runs 持久化断点和回放记录
     */
    public StandardMemoryCurator(ModelCalls modelCalls, CurationSettings settings, CuratorRunStore runs) {
        this.modelCalls = Objects.requireNonNull(modelCalls, "modelCalls");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.runs = Objects.requireNonNull(runs, "runs");
    }

    /**
     * 执行或续跑一轮整理。已接受的提交直接交给 Task Maintainer 继续发布。
     *
     * @param context 冻结的基线、摘要和笔记
     * @return 已通过工具校验的提交，未提交或额度耗尽时为空
     * @throws InterruptedException 模型调用被中断，已提交断点保留给恢复流程
     */
    @Override
    public Optional<CurationSubmission> curate(CurationContext context) throws InterruptedException {
        Objects.requireNonNull(context, "context");
        Checkpoint checkpoint = runs.open(context, settings);
        if (checkpoint.submission().isPresent()) {
            return checkpoint.submission();
        }
        CurationSettings budget = checkpoint.settings();
        String runId = checkpoint.runId();
        TaskCuratorTools tools = new TaskCuratorTools(context, budget);
        tools.restore(checkpoint.draft(), checkpoint.readProgress());
        Optional<ModelProgress> lastTurn = checkpoint.lastTurn();
        List<Message> messages = new ArrayList<>(lastTurn
                .map(progress -> progress.request().input().messages())
                .orElseGet(() -> List.of(new Message(Message.Role.USER,
                        List.of(new TextBlock(TaskCurationPrompts.briefing(context))),
                        Optional.of(SessionMessage.Source.HARNESS)))));
        String taskId = context.base().taskId();
        ModelInput.Options options = new ModelInput.Options(budget.modelOptions().provider(),
                budget.modelOptions().model(),
                Optional.of("task-curation-" + taskId + "-" + runId), budget.modelOptions().maxOutputTokens(),
                budget.modelOptions().reasoningEffort());
        int toolCalls = checkpoint.toolCalls();
        long nextTurn = lastTurn.map(progress -> progress.request().turnNumber()).orElse(1L);
        for (long turn = nextTurn; turn <= budget.turnLimit(); turn++) {
            Optional<ModelProgress> saved = lastTurn;
            lastTurn = Optional.empty();
            ModelRequest request;
            if (saved.isPresent()) {
                request = saved.orElseThrow().request();
            } else {
                tools.promotePendingReads();
                ModelInput input = new ModelInput(options, TaskCurationPrompts.systemInstructions(budget),
                        List.copyOf(messages), tools.definitions());
                int estimatedTokens = ModelInputTokenEstimator.estimateInput(input);
                if (estimatedTokens > budget.inputWindowTokens()) {
                    return abort(runId, "Memory Curator 输入超过窗口: " + estimatedTokens + " / "
                            + budget.inputWindowTokens());
                }
                request = new ModelRequest("curation-" + taskId + "/" + runId + "-t" + turn,
                        runId, Optional.empty(), turn, input);
                runs.saveCuratorTurn(request, tools.readProgress());
            }
            Optional<StoredModelReply> completed = saved.flatMap(ModelProgress::reply);
            if (completed.isEmpty()) {
                Optional<Completed> outcome = driveAttempt(request, budget.attemptLimit(),
                        saved.map(ModelProgress::attemptCount).orElse(0));
                if (outcome.isEmpty()) {
                    return abort(runId, "Memory Curator 模型尝试结束，未取得完整回复: " + request.id());
                }
                Completed attempt = outcome.orElseThrow();
                Success success = (Success) attempt.result();
                if (success.truncated()) {
                    return abort(runId, "Memory Curator 输出被截断: " + request.id());
                }
                StoredModelReply reply = buildReply(request, success.reply());
                runs.saveModelReply(runId, reply, attempt.attemptId(), success.inputTokens());
                completed = Optional.of(reply);
            }
            StoredModelReply reply = completed.orElseThrow();
            messages.add(reply.message());
            if (reply.toolCalls().isEmpty()) {
                return abort(runId, "Memory Curator 未调用工具: " + request.id());
            }
            for (ToolCall call : reply.toolCalls()) {
                ToolCallBlock block = reply.resolveToolCall(call);
                ToolResult result = checkpoint.lastResults().get(call.id());
                if (result == null) {
                    if (budget.toolCallLimit() > 0 && toolCalls >= budget.toolCallLimit()) {
                        return abort(runId, "Memory Curator 工具调用额度耗尽");
                    }
                    runs.recordToolAttempt(runId, call.id());
                    long previousRevision = tools.draft().revision();
                    ToolResult executed = tools.execute(block);
                    result = new ToolResult(call.id(), executed.status(), executed.output(), executed.source(),
                            executed.evidence());
                    Optional<CurationSubmission> submission = tools.submission();
                    Optional<TaskMemoryDraft> edited = tools.draft().revision() == previousRevision
                            ? Optional.empty()
                            : Optional.of(tools.draft());
                    runs.saveToolResult(runId, result, tools.readProgress(), edited, submission);
                    toolCalls++;
                    if (submission.isPresent()) {
                        return submission;
                    }
                }
                String output = result.status() == ToolResult.Status.FAILURE ? "失败: " + result.output()
                        : result.output();
                messages.add(new Message(Message.Role.USER,
                        List.of(new ToolResultContent(block.providerCallId(), output)), Optional.empty()));
            }
        }
        return abort(runId, "Memory Curator turn 额度耗尽: " + budget.turnLimit());
    }

    /**
     * 保存整理停止的原因。
     *
     * @param runId 整理轮 ID
     * @param reason 停止原因
     * @return 表示未提交的空结果
     */
    private Optional<CurationSubmission> abort(String runId, String reason) {
        runs.abortCuratorRun(runId, reason);
        LOGGER.warning(reason + " run=" + runId);
        return Optional.empty();
    }

    /**
     * 为完整回复和每个工具块分配可跨恢复使用的持久身份。
     *
     * @param request 产生该回复的请求
     * @param message 模型返回的消息
     * @return 已固定工具块引用的完整回复
     */
    private static StoredModelReply buildReply(ModelRequest request, Message message) {
        String replyId = request.id() + "-reply";
        List<ToolCall> calls = new ArrayList<>();
        for (int index = 0; index < message.content().size(); index++) {
            if (message.content().get(index) instanceof ToolCallBlock) {
                calls.add(new ToolCall(request.id() + "-b" + index, replyId, index));
            }
        }
        return new StoredModelReply(replyId, request.id(), message, calls);
    }

    /**
     * 复用固定输入发送请求，按已登记次数继续有限重试。
     *
     * @param request 本次 Turn 的固定请求
     * @param limit 单个请求的尝试上限
     * @param registered 恢复前已经登记的尝试次数
     * @return 带来源尝试的成功回复，失败或超出额度时为空
     * @throws InterruptedException 模型调用被中断
     */
    private Optional<Completed> driveAttempt(ModelRequest request, int limit, int registered)
            throws InterruptedException {
        int attempts = registered;
        while (attempts < limit) {
            Completed completed = modelCalls.completeTurn(request, Purpose.CURATOR, (attempt, update) -> {
            });
            attempts = completed.attemptNumber();
            if (completed.result() instanceof Success) {
                return Optional.of(completed);
            }
            Failure failure = (Failure) completed.result();
            if (!failure.retryable() || attempts == limit) {
                LOGGER.warning("Memory Curator 模型调用失败: request=" + request.id()
                        + " attempt=" + attempts + " reason=" + failure.message());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
