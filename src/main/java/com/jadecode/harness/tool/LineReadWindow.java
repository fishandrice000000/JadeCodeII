package com.jadecode.harness.tool;

/**
 * 描述 read_file 与 read_log 一次读取的行号范围和起始行内位置。
 * 调用方按缺省值补齐参数。实现按正文、范围和续读提示的合计字符数安排本页；
 * 续读位置指向实际交付片段之后的第一个字符。超长行可跨页，字符边界须保留完整 Unicode 码点。
 * 调用方将这一页的回执正文原样保存到工具结果，并据此组装模型输入。
 *
 * @param offset 从一开始的起始行号，缺省为一
 * @param limit 本页最多读取的行数，缺省为一百，起始行的剩余部分按一行计
 * @param charOffset 从零开始的起始行内 UTF-16 偏移，缺省为零，续读时取上次回执给出的位置
 */
public record LineReadWindow(int offset, int limit, int charOffset) {

    /** 模型省略 limit 时单次读取的行数。 */
    public static final int DEFAULT_LIMIT = 100;

    /**
     * 固定一次读取的数值范围。具体行长和字符边界由持有正文的读取方校验。
     *
     * @param offset 起始行号
     * @param limit 行数上限
     * @param charOffset 起始行内的字符偏移
     * @throws IllegalArgumentException 行号或行数小于一，或字符偏移小于零
     */
    public LineReadWindow {
        if (offset < 1 || limit < 1 || charOffset < 0) {
            throw new IllegalArgumentException("offset 和 limit 必须为正整数，charOffset 不能为负数");
        }
    }
}
