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
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

    /** 表示供应商截断输出、不能作为完整提交的结束原因。 */
    private static final Set<String> TRUNCATED_STOP_REASONS = Set.of("max_tokens",
            "model_context_window_exceeded");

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
        int calls = 0;
        int toolCalls = 0;
        int turn = 1;
        while (calls < settings.modelCallLimit()) {
            // 只有已经随上一次模型请求送入正文的材料，才能在本轮提交中作为已审阅依据
            tools.promotePendingReads();
            ModelInput input = new ModelInput(options, TaskCurationPrompts.systemInstructions(settings),
                    List.copyOf(messages), definitions);
            // 请求身份按 Task 与 turn 稳定，脚本不需要知道每轮随机生成的会话标识
            ModelRequest request = new ModelRequest("curation-" + taskId + "-t" + turn,
                    "task-" + taskId, Optional.empty(), turn, input);
            SuccessWithCalls outcome = driveAttempt(request, calls);
            if (outcome == null) {
                return Optional.empty();
            }
            calls = outcome.attempts();
            Success success = outcome.reply();
            if (success.stopReason().filter(TRUNCATED_STOP_REASONS::contains).isPresent()) {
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
            turn++;
        }
        LOGGER.warning("Memory Curator 模型调用额度耗尽: task=" + taskId + " limit=" + settings.modelCallLimit());
        return Optional.empty();
    }

    /**
     * 发送一次逻辑整理请求，按配置在可重试失败时累计调用次数。
     *
     * @param request 逻辑请求
     * @param calls 已发起的调用次数
     * @return 成功回复和累计调用次数，失败或额度耗尽时为空
     * @throws InterruptedException 模型调用被中断
     */
    private SuccessWithCalls driveAttempt(ModelRequest request, int calls) throws InterruptedException {
        int attempt = 1;
        while (calls < settings.modelCallLimit()) {
            AttemptResult result = adapter.complete(request, attempt, update -> {
            });
            calls++;
            if (result instanceof Success success) {
                return new SuccessWithCalls(success, calls);
            }
            Failure failure = (Failure) result;
            if (!failure.retryable()) {
                LOGGER.warning("Memory Curator 模型调用失败: " + failure.message());
                return null;
            }
            attempt++;
        }
        return null;
    }

    /**
     * 保存成功回复及已发起的调用次数。
     *
     * @param reply 成功回复
     * @param attempts 已发起的调用次数
     */
    private record SuccessWithCalls(Success reply, int attempts) {
    }
}
