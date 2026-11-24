package com.jadecode.harness.task;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelInputTokenEstimator;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 使用固定模型脚本或真实模型执行一轮有界 Memory Curator。
 * 每轮只读取冻结的 Task 基线和材料，工具在 Harness 进程内执行；
 * 成功提交后返回显式改动，未提交、额度耗尽或协议错误时返回空值。
 */
public final class StandardMemoryCurator implements MemoryCurator {

    /** 记录整理失败和额度耗尽。 */
    private static final Logger LOGGER = Logger.getLogger(StandardMemoryCurator.class.getName());

    /** 发送整理请求的模型适配器。 */
    private final ModelAdapter adapter;

    /** 整理调用上限与指令。 */
    private final TaskMaintenanceSettings.CurationSettings settings;

    /**
     * 创建 Memory Curator。
     *
     * @param adapter 发送整理请求的模型适配器
     * @param settings 整理配置
     */
    public StandardMemoryCurator(ModelAdapter adapter, TaskMaintenanceSettings.CurationSettings settings) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * 对本轮冻结材料执行有界整理。
     *
     * @param context 冻结的基线、摘要和笔记
     * @return 已通过工具校验的提交，未提交或额度耗尽时为空
     * @throws InterruptedException 模型调用被中断
     */
    @Override
    public Optional<CurationSubmission> curate(CurationContext context) throws InterruptedException {
        Objects.requireNonNull(context, "context");
        TaskCuratorTools tools = new TaskCuratorTools(context, settings);
        List<ModelInput.ToolDefinition> definitions = tools.definitions();
        List<Message> messages = new ArrayList<>();
        messages.add(new Message(Message.Role.USER,
                List.of(new TextBlock(TaskCurationPrompts.briefing(context))),
                Optional.of(SessionMessage.Source.HARNESS)));
        String roundId = UUID.randomUUID().toString();
        String taskId = context.base().taskId();
        ModelInput.Options options = new ModelInput.Options(settings.modelOptions().provider(),
                settings.modelOptions().model(), Optional.of("task-curation-" + taskId + "-" + roundId),
                settings.modelOptions().maxOutputTokens());
        int toolCalls = 0;
        for (int turn = 1; turn <= settings.turnLimit(); turn++) {
            // 只有已经随上一次模型请求送入正文的材料，才能在本轮提交中作为已审阅依据
            tools.promotePendingReads();
            ModelInput input = new ModelInput(options, TaskCurationPrompts.systemInstructions(settings),
                    List.copyOf(messages), definitions);
            int estimatedTokens = ModelInputTokenEstimator.estimateInput(input);
            if (estimatedTokens > settings.inputWindowTokens()) {
                LOGGER.warning("Memory Curator 输入超过窗口: task=" + taskId + " turn=" + turn
                        + " input=" + estimatedTokens + " limit=" + settings.inputWindowTokens());
                return Optional.empty();
            }
            // 请求身份按 Task 与 turn 稳定，脚本不需要知道每轮随机生成的会话标识
            ModelRequest request = new ModelRequest("curation-" + taskId + "-t" + turn,
                    "task-" + taskId, Optional.empty(), turn, input);
            Optional<Success> outcome = driveAttempt(request);
            if (outcome.isEmpty()) {
                return Optional.empty();
            }
            Success success = outcome.orElseThrow();
            if (success.truncated()) {
                LOGGER.warning("Memory Curator 输出被截断: task=" + taskId + " turn=" + turn);
                return Optional.empty();
            }
            messages.add(new Message(Message.Role.ASSISTANT, success.reply().content(), Optional.empty()));
            List<ToolCallBlock> callsInReply = success.reply().content().stream()
                    .filter(ToolCallBlock.class::isInstance)
                    .map(ToolCallBlock.class::cast)
                    .toList();
            if (callsInReply.isEmpty()) {
                LOGGER.warning("Memory Curator 未调用工具: task=" + taskId + " turn=" + turn);
                return Optional.empty();
            }
            for (ToolCallBlock block : callsInReply) {
                if (settings.toolCallLimit() > 0 && toolCalls >= settings.toolCallLimit()) {
                    LOGGER.warning("Memory Curator 工具调用额度耗尽: task=" + taskId);
                    return Optional.empty();
                }
                ToolResult result = tools.execute(block);
                toolCalls++;
                if (TaskCuratorTools.SUBMIT_TASK_MEMORY.equals(block.name())
                        && result.status() == ToolResult.Status.SUCCESS) {
                    return tools.submission();
                }
                String output = result.status() == ToolResult.Status.FAILURE ? "失败: " + result.output()
                        : result.output();
                messages.add(new Message(Message.Role.USER,
                        List.of(new ToolResultContent(block.providerCallId(), output)), Optional.empty()));
            }
        }
        LOGGER.warning("Memory Curator turn 额度耗尽: task=" + taskId + " limit=" + settings.turnLimit());
        return Optional.empty();
    }

    /**
     * 发送一次逻辑整理请求。重试沿用同一请求和输入，直到成功、遇到不可重试失败或耗尽尝试额度。
     *
     * @param request 本次 turn 的固定模型请求
     * @return 成功回复，失败或额度耗尽时为空
     * @throws InterruptedException 模型调用被中断
     */
    private Optional<Success> driveAttempt(ModelRequest request) throws InterruptedException {
        for (int attempt = 1; attempt <= settings.attemptLimit(); attempt++) {
            AttemptResult result = adapter.complete(request, attempt, update -> {
            });
            if (result instanceof Success success) {
                return Optional.of(success);
            }
            Failure failure = (Failure) result;
            if (!failure.retryable() || attempt == settings.attemptLimit()) {
                LOGGER.warning("Memory Curator 模型调用失败: request=" + request.id()
                        + " attempt=" + attempt + " reason=" + failure.message());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
