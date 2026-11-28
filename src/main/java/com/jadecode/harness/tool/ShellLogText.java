package com.jadecode.harness.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ShellLogPreview;
import java.util.Arrays;
import java.util.List;

/** 使用同一份 Shell 正文的行号生成模型首屏与日志分页。 */
public final class ShellLogText implements ShellLogPreview {

    /** 创建使用持久 Shell 正文生成预览的格式化器。 */
    public ShellLogText() {
    }

    /**
     * 保留短日志的完整内容。长日志预留读取指令后，从末尾选取连续的整行及首行尾部。
     *
     * @param logId Shell 调用持久标识
     * @param exitCode 命令退出码
     * @param output 完整日志
     * @param excerptChars 模型可见正文的字符额度
     * @return 附有退出码的日志首屏
     * @throws IllegalArgumentException 额度不足以容纳退出码和引用
     */
    @Override
    public String forModel(String logId, int exitCode, String output, int excerptChars) {
        String exit = "退出码 " + exitCode + "\n";
        if (exit.length() + output.length() <= excerptChars) {
            return exit + output;
        }
        List<String> lines = Arrays.asList(output.split("\n", -1));
        if (output.endsWith("\n")) {
            lines = lines.subList(0, lines.size() - 1);
        }
        String reference = "读取日志开头：" + continuation(logId, 1, 0, LineReadWindow.DEFAULT_LIMIT).stripLeading();
        if (exit.length() + reference.length() > excerptChars) {
            throw new IllegalArgumentException("字符额度不足以显示日志引用");
        }
        String total = "共 " + lines.size() + " 行。";
        if (exit.length() + total.length() + reference.length() + 1 > excerptChars) {
            return exit + reference;
        }
        int first = lines.size();
        int width = 0;
        String partial = "";
        for (int index = lines.size() - 1; index >= 0; index--) {
            String line = lines.get(index);
            int nextWidth = width + line.length() + 1;
            String header = tailHeader(total, index + 1, lines.size(), false);
            if (exit.length() + header.length() + nextWidth + reference.length() <= excerptChars) {
                first = index;
                width = nextWidth;
                continue;
            }
            // 保留已选的尾部整行，用剩余额度补上前一行的实际输出尾部。
            String partialHeader = tailHeader(total, index + 1, lines.size(), true);
            int room = excerptChars - exit.length() - partialHeader.length() - reference.length() - width - 1;
            if (room > 0) {
                int from = Math.max(0, line.length() - room);
                if (splitsCharacter(line, from)) {
                    from++;
                }
                if (from < line.length()) {
                    partial = line.substring(from) + "\n";
                }
            }
            break;
        }
        if (first == lines.size() && partial.isEmpty()) {
            return exit + total + "\n" + reference;
        }
        boolean hasPartial = !partial.isEmpty();
        String tail = first == lines.size() ? "" : String.join("\n", lines.subList(first, lines.size())) + "\n";
        return exit + tailHeader(total, hasPartial ? first : first + 1, lines.size(), hasPartial)
                + partial + tail + reference;
    }

    /**
     * 读取原日志的一页。保留原始换行，包含实际范围和精确的下一位置。
     *
     * @param logId Shell 调用持久标识
     * @param output 完整日志
     * @param window 读取起点和行数
     * @param budget 回执字符额度
     * @return 本次日志页
     * @throws IllegalArgumentException 位置无效或字符额度无法支持续读
     */
    public static String readPage(String logId, String output, LineReadWindow window, int budget) {
        if (output.isEmpty() && window.offset() == 1 && window.charOffset() == 0 && budget >= 5) {
            return "日志为空。";
        }
        // 按 LF 定位，保留 CRLF 和末尾换行作为原日志正文的一部分。
        int start = 0;
        for (int line = 1; line < window.offset() && start >= 0; line++) {
            int newline = output.indexOf('\n', start);
            start = newline < 0 ? -1 : newline + 1;
        }
        if (start < 0 || start >= output.length()) {
            throw new IllegalArgumentException("offset 超出日志行数");
        }
        StringBuilder body = new StringBuilder();
        int line = window.offset();
        int column = window.charOffset();
        for (int count = 0; count < window.limit(); count++, line++) {
            int newline = output.indexOf('\n', start);
            int end = newline < 0 ? output.length() : newline + 1;
            if (column >= end - start || splitsCharacter(output, start + column)) {
                throw new IllegalArgumentException("charOffset 未指向该行中的字符边界");
            }
            String header = pageHeader(window, line);
            boolean last = end == output.length();
            String next = last ? "" : continuation(logId, line + 1, 0, window.limit());
            int remaining = end - start - column;
            if (header.length() + body.length() + remaining + next.length() > budget) {
                if (!body.isEmpty()) {
                    return pageHeader(window, line - 1) + body + continuation(logId, line, 0, window.limit());
                }
                int width = Math.min(remaining - 1,
                        budget - header.length() - continuation(logId, line, column, window.limit()).length());
                for (; width > 0; width--) {
                    int cut = start + column + width;
                    String tail = continuation(logId, line, column + width, window.limit());
                    if (!splitsCharacter(output, cut) && header.length() + width + tail.length() <= budget) {
                        return header + output.substring(start + column, cut) + tail;
                    }
                }
                throw new IllegalArgumentException("字符额度不足以返回可续读的日志");
            }
            body.append(output, start + column, end);
            if (last || count == window.limit() - 1) {
                return header + body + next;
            }
            start = end;
            column = 0;
        }
        throw new IllegalArgumentException("读取行数必须为正数");
    }

    /**
     * 生成一页日志的实际范围说明。
     *
     * @param window 原调用的读取区间
     * @param last 实际返回的最后一行
     * @return 范围标题
     */
    private static String pageHeader(LineReadWindow window, int last) {
        return "行号范围：" + window.offset() + "–" + last + "，起始行内偏移 " + window.charOffset() + "。\n";
    }

    /**
     * 生成首屏尾部范围说明。
     *
     * @param total 包含总行数的说明
     * @param first 实际首行
     * @param last 实际末行
     * @param partial 首行是否只显示尾部
     * @return 范围标题
     */
    private static String tailHeader(String total, int first, int last, boolean partial) {
        return total + "当前显示第 " + first + "–" + last + " 行" + (partial ? "，首行仅显示尾部。\n" : "。\n");
    }

    /**
     * 构造模型能复制的日志读取参数。
     *
     * @param logId 日志标识
     * @param line 下一行，超长行分片时沿用当前行
     * @param column 下一行内位置
     * @param limit 原请求的行数
     * @return 续读提示
     */
    private static String continuation(String logId, int line, int column, int limit) {
        return (column == 0 ? "\n" : "\n该行未读完。") + "read_log(" + JsonNodeFactory.instance.objectNode()
                .put("logId", logId)
                .put("offset", line).put("limit", limit).put("charOffset", column) + ")";
    }

    /**
     * 判断偏移是否落在 Unicode 代理对中间。
     *
     * @param text 完整日志
     * @param offset UTF-16 偏移
     * @return 偏移在代理对中间时为真
     */
    private static boolean splitsCharacter(String text, int offset) {
        return offset > 0 && offset < text.length() && Character.isHighSurrogate(text.charAt(offset - 1))
                && Character.isLowSurrogate(text.charAt(offset));
    }
}
