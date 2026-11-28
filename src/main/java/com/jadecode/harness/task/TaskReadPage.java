package com.jadecode.harness.task;

import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * 保存 Task 工具本次读到的文本及其后第一个未返回的位置。
 *
 * @param text 包含续读提示的工具回执
 * @param next 下一次读取位置，到达末尾时指向条目总数
 */
record TaskReadPage(String text, Cursor next) {

    /**
     * 标识可续读的条目及条目内字符位置。
     *
     * @param offset 从零起算的条目下标
     * @param charOffset 条目内的 UTF-16 位置，零表示从条目开头读取
     */
    record Cursor(int offset, int charOffset) {
    }

    /**
     * 使用 Curator 的参数提示格式读取一页条目。
     *
     * @param start 本次开始位置
     * @param limit 本页最多读取的条目数
     * @param count 可读条目总数
     * @param maxChars 回执字符上限，零表示无额外上限
     * @param render 按下标生成稳定的条目文本
     * @return 本页正文及结束位置
     */
    static TaskReadPage read(Cursor start, int limit, int count, int maxChars, IntFunction<String> render) {
        return read(start, limit, count, maxChars, render, cursor -> continuation(cursor, count));
    }

    /**
     * 依次读取条目。当前条目无法整段放下且本页还没有正文时，返回可续读的正文片段。
     *
     * @param start 本次开始位置
     * @param limit 本页最多读取的条目数
     * @param count 可读条目总数
     * @param maxChars 回执字符上限，零表示无额外上限
     * @param render 按下标生成稳定的条目文本
     * @param footer 按下一页位置生成续读说明，位于末尾时返回空串
     * @return 有正文的分页结果，或到达末尾的空页
     * @throws IllegalArgumentException 字符位置无效，或上限无法容纳正文和续读提示
     */
    static TaskReadPage read(Cursor start, int limit, int count, int maxChars, IntFunction<String> render,
            Function<Cursor, String> footer) {
        int capacity = maxChars == 0 ? Integer.MAX_VALUE : maxChars;
        StringBuilder body = new StringBuilder();
        int offset = start.offset();
        int charOffset = start.charOffset();
        if (offset >= count) {
            String empty = "（无）\n";
            if (charOffset != 0) {
                throw new IllegalArgumentException("charOffset 必须指向可读条目");
            }
            if (empty.length() > capacity) {
                throw new IllegalArgumentException("字符额度无法容纳空页提示");
            }
            return new TaskReadPage(empty, new Cursor(count, 0));
        }
        int end = offset + Math.min(limit, count - offset);
        while (offset < end) {
            String item = render.apply(offset);
            if (charOffset >= item.length() || splitsCodePoint(item, charOffset)) {
                throw new IllegalArgumentException("charOffset 超出条目范围或位于字符中间");
            }
            Cursor afterItem = new Cursor(offset + 1, 0);
            int available = capacity - body.length() - footer.apply(afterItem).length();
            if (item.length() - charOffset <= available) {
                body.append(item, charOffset, item.length());
                offset++;
                charOffset = 0;
                continue;
            }
            if (body.isEmpty()) {
                int firstCharEnd = charOffset + Character.charCount(item.codePointAt(charOffset));
                int availableForFragment = capacity - footer.apply(new Cursor(offset, firstCharEnd)).length();
                int fragmentLength = Math.min(item.length() - charOffset - 1, availableForFragment);
                Cursor proposed = new Cursor(offset, charOffset + Math.max(0, fragmentLength));
                // 续读位置的位数随正文推进变化，按候选位置的实际长度预留页尾
                int remaining = capacity - footer.apply(proposed).length();
                int nextCharOffset = charOffset + Math.max(0, Math.min(fragmentLength, remaining));
                if (splitsCodePoint(item, nextCharOffset)) {
                    nextCharOffset--;
                }
                if (nextCharOffset <= charOffset) {
                    throw new IllegalArgumentException("字符额度无法同时容纳正文和续读位置");
                }
                body.append(item, charOffset, nextCharOffset);
                charOffset = nextCharOffset;
            }
            break;
        }
        Cursor next = new Cursor(offset, charOffset);
        return new TaskReadPage(body.append(footer.apply(next)).toString(), next);
    }

    /**
     * 生成模型可以直接用于下一次工具调用的参数。
     *
     * @param cursor 下一次读取位置
     * @param count 可读条目总数
     * @return 续读提示，到达末尾时为空
     */
    private static String continuation(Cursor cursor, int count) {
        if (cursor.offset() >= count) {
            return "";
        }
        if (cursor.charOffset() == 0) {
            return "\n下一页: offset=" + cursor.offset() + "\n";
        }
        return "\n下一页: offset=" + cursor.offset() + ", charOffset=" + cursor.charOffset() + "\n";
    }

    /**
     * 判断字符偏移是否将一个补充平面字符的代理对分开。
     *
     * @param text 当前位置所属的条目
     * @param offset 从零起算的 UTF-16 偏移
     * @return 偏移位于两个代理字符中间时为真
     */
    private static boolean splitsCodePoint(String text, int offset) {
        return offset > 0 && offset < text.length() && Character.isHighSurrogate(text.charAt(offset - 1))
                && Character.isLowSurrogate(text.charAt(offset));
    }
}
