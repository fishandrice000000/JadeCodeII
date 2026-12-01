package com.jadecode.harness.model;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import java.util.List;

/**
 * 按字符数估算模型输入的 token 占用。
 * 每段计入输入的文本按字符数除以四向上取整，各段结果相加。
 * 估算只用于比较窗口阈值，不要求与供应商的实际分词一致。
 */
public final class ModelInputTokenEstimator {

    /** 每段文本折算 token 时使用的字符数。 */
    private static final int CHARS_PER_TOKEN = 4;

    /** 工具类隐藏构造器，只提供静态估算。 */
    private ModelInputTokenEstimator() {
    }

    /**
     * 估算整份模型输入的 token 占用，包含系统指令、全部消息和工具定义。
     *
     * @param input 待估算的完整模型输入
     * @return 按字符折算的输入 token 数
     */
    public static int estimateInput(ModelInput input) {
        int total = estimateText(input.systemInstructions());
        total += estimateMessages(input.messages());
        for (ModelInput.ToolDefinition tool : input.tools()) {
            total += estimateText(tool.name() + tool.description() + tool.inputSchema());
        }
        return total;
    }

    /**
     * 估算一组消息的 token 占用，用于按新增内容计算增量。
     *
     * @param messages 待估算的消息，按发送顺序排列
     * @return 这些消息按字符折算的 token 数
     */
    public static int estimateMessages(List<Message> messages) {
        int total = 0;
        for (Message message : messages) {
            total += estimateMessage(message);
        }
        return total;
    }

    /**
     * 估算一条消息的 token 占用，逐块计入正文、思考载荷、工具参数和工具结果正文。
     *
     * @param message 待估算的消息
     * @return 该消息按字符折算的 token 数
     */
    private static int estimateMessage(Message message) {
        int total = 0;
        for (ContentBlock block : message.content()) {
            total += estimateText(blockText(block));
        }
        return total;
    }

    /**
     * 按字符数除以四向上取整估算一段文本。
     *
     * @param text 计入输入的一段文本
     * @return 折算后的 token 数，空文本为零
     */
    public static int estimateText(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        return (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    /**
     * 按相同估算规则计算一段文本在指定 token 预算下可用的 UTF-16 单元数。
     *
     * @param tokens 估算 token 上限
     * @return 文本可用的最大 UTF-16 长度
     */
    public static long textCapacity(int tokens) {
        return (long) tokens * CHARS_PER_TOKEN;
    }

    /**
     * 读取一个内容块实际提供给模型的文本。
     *
     * @param block 消息中的内容块
     * @return 正文、思考载荷 JSON、调用名与参数 JSON 或结果正文
     */
    private static String blockText(ContentBlock block) {
        if (block instanceof TextBlock text) {
            return text.text();
        }
        if (block instanceof ThinkingBlock thinking) {
            return thinking.payload().toString();
        }
        if (block instanceof ToolCallBlock call) {
            return call.providerCallId() + call.name() + call.arguments();
        }
        ToolResultContent result = (ToolResultContent) block;
        return result.providerCallId() + result.content();
    }
}
