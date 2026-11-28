package com.jadecode.harness.context;

import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ShellLogText;
import java.util.Optional;

/** 生成进入模型输入的已提交工具回执和缺失结果说明。 */
final class ContextTexts {

    /** 处理有退出码的 Shell 回执，保留 SQLite 中完整的原日志。 */
    private static final ShellLogPreview SHELL_LOG = new ShellLogText();

    /** 工具类隐藏构造器，只提供静态文本生成。 */
    private ContextTexts() {
    }

    /**
     * 呈现工具状态及回执正文。分页工具的成功正文已经按额度生成，直接使用原页。
     * Shell 的原始日志独立生成首屏，其余过大的结果只呈现可用前缀。
     *
     * @param name 原调用的工具名
     * @param result 已提交的工具结果
     * @param excerptChars 正文额度
     * @return 模型可见回执
     */
    static String toolResultForModel(String name, ToolResult result, int excerptChars) {
        StringBuilder text = new StringBuilder();
        text.append("状态: ").append(result.status()).append("（来源: ").append(result.source()).append("）\n");
        result.evidence().ifPresent(evidence -> text.append("核对依据: ").append(evidence).append('\n'));
        String output = result.output();
        if ("shell".equals(name) && result.exitCode().isPresent()) {
            try {
                return text.append(SHELL_LOG.forModel(result.toolCallId(), result.exitCode().getAsInt(), output,
                        excerptChars)).toString();
            } catch (IllegalArgumentException smallBudget) {
                output = "退出码 " + result.exitCode().getAsInt() + "。回执字符额度不足以显示日志引用。";
            }
        }
        if (result.status() == ToolResult.Status.SUCCESS && switch (name) {
            case "read_file", "read_log", "read_task_memory", "grep" -> true;
            default -> false;
        }) {
            return text.append(output).toString();
        }
        if (output.length() > excerptChars) {
            String notice = "\n…（回执片段已截断）";
            int end = Math.max(0, excerptChars - notice.length());
            if (Character.isLowSurrogate(output.charAt(end))) {
                end = Math.max(0, end - 1);
            }
            text.append(output, 0, end).append(notice, 0, Math.min(notice.length(), excerptChars));
        } else {
            text.append(output);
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
        return "状态: 未确定（该调用尚未提交 Tool Result）。持久调用标识: " + call.id();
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
