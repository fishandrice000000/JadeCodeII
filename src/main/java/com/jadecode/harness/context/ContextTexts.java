package com.jadecode.harness.context;

import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.Optional;

/**
 * 生成进入模型输入的历史说明文本。
 * 工具结果正文超过片段上限时只带有限片段和持久 Tool Call ID，
 * 完整结果仍保存在 History 中供按需读取。缺失结果保持待确定状态。
 */
final class ContextTexts {

    /** 工具结果片段截断后的提示前缀。 */
    private static final String TRUNCATED_PREFIX = "\n…（片段已截断，完整结果共 ";

    /** 工具结果片段截断后的提示后缀。 */
    private static final String TRUNCATED_SUFFIX = " 字符，可按 Tool Call ID 分次读取: ";

    /** 工具类隐藏构造器，只提供静态文本生成。 */
    private ContextTexts() {
    }

    /**
     * 生成一条已提交工具结果在模型输入中的正文。
     * 正文短于片段上限时原样保留；超过上限时截断并给出持久调用 ID，
     * 供模型通过 {@code read_tool_result} 读取其余部分。
     *
     * @param result 已提交的完整工具结果
     * @param excerptChars 单条结果进入输入的字符上限，须为正数
     * @return 含状态、来源、核对依据和可选引用的正文
     */
    static String toolResultForModel(ToolResult result, int excerptChars) {
        StringBuilder text = new StringBuilder();
        text.append("状态: ").append(result.status()).append("（来源: ").append(result.source()).append("）\n");
        result.evidence().ifPresent(evidence -> text.append("核对依据: ").append(evidence).append('\n'));
        String output = result.output();
        if (output.length() <= excerptChars) {
            text.append(output);
        } else {
            text.append(output, 0, excerptChars);
            text.append(TRUNCATED_PREFIX).append(output.length()).append(TRUNCATED_SUFFIX)
                    .append(result.toolCallId()).append("）");
        }
        return text.toString();
    }

    /**
     * 生成一条尚无最终结果的调用在模型输入中的说明。重启或中止时缺失的结果保持未确定。
     *
     * @param call 缺少最终结果的调用引用
     * @return 说明结果待确定及可查询位置的正文
     */
    static String missingToolResult(ToolCall call) {
        return "状态: 未确定（该调用尚未提交 Tool Result）。完整结果可按 Tool Call ID 查询: " + call.id();
    }

    /**
     * 生成一次没有完整回复的模型请求在输入中的说明。
     * 所属 run 已中止时带上持久化的中止原因，使后续请求仍能看到当时已纳入的用户要求。
     *
     * @param turn 缺少回复的模型 turn
     * @param abortedRunReason 所属 run 已中止时的原因，未中止时为空
     * @return 说明请求未完成及中止事实的 Harness 文本
     */
    static String unfinishedTurnNote(ModelTurn turn, Optional<String> abortedRunReason) {
        String note = "模型请求 " + turn.requestId() + " 未提交完整回复。";
        return abortedRunReason.map(reason -> note + " 所属 run 已中止：" + reason + "。").orElse(note);
    }

    /**
     * 生成一次残缺工具批次的 Harness 说明，保留所属 run 的持久中止原因。
     *
     * @param abortedRunReason 所属 run 已中止时的原因，未中止时为空
     * @return 说明中止事实与缺失结果状态的文本，未中止时为空字符串
     */
    static String abortedBatchNote(Optional<String> abortedRunReason) {
        return abortedRunReason
                .map(reason -> "所属 run 已中止：" + reason + "。缺失的工具结果保持未知。")
                .orElse("");
    }

    /**
     * 判断一个模型 turn 是否已经形成完整的工具批次边界。
     * 完整边界要求完整回复已提交，且回复中的每条调用都有最终结果。
     *
     * @param turn 待检查的模型 turn
     * @return 该 turn 可以作为压缩覆盖端点时为 true
     */
    static boolean isCompleteBatch(ModelTurn turn) {
        if (turn.reply().isEmpty()) {
            return false;
        }
        return turn.results().size() == turn.reply().orElseThrow().value().toolCalls().size();
    }
}
