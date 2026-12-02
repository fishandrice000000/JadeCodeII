package com.jadecode.harness.tool;

/** 定义有界工具回执及其他工具正文的截断方式。 */
public final class ToolResultOutput {

    /** 工具类只提供静态方法。 */
    private ToolResultOutput() {
    }

    /**
     * 判断工具的正文是否在提交时固定，模型输入用该正文原样呈现。
     *
     * @param name 原调用的工具名
     * @return 工具属于有界读取结果时为真
     */
    public static boolean isBoundedRead(String name) {
        return switch (name) {
            case "read_file", "read_log", "read_task_memory", "search_task_memory", "grep" -> true;
            default -> false;
        };
    }

    /**
     * 在指定 UTF-16 字符额度内保留正文前缀和截断说明，切点避开 Unicode 代理对。
     * 正文可以完整放入时返回原文。
     *
     * @param output 工具结果正文
     * @param maxChars 正文字符额度
     * @return 不超过该额度的正文
     */
    public static String excerpt(String output, int maxChars) {
        if (output.length() <= maxChars) {
            return output;
        }
        String notice = "\n…（回执片段已截断）";
        int end = Math.max(0, maxChars - notice.length());
        if (end > 0 && Character.isLowSurrogate(output.charAt(end))) {
            end--;
        }
        return output.substring(0, end) + notice.substring(0, Math.min(notice.length(), maxChars));
    }
}
