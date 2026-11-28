package com.jadecode.harness.context;

/** 为模型组装一次已结束命令的首屏，原命令的完整日志由 SQLite 工具结果保存。 */
@FunctionalInterface
public interface ShellLogPreview {

    /**
     * 生成 Shell 的模型可见回执。短输出完整呈现，长输出在字符额度内保留退出码、输出尾部、
     * 实际行号和可复制的 read_log 调用。非零退出码按原值呈现；Worker 未取得命令回执时由执行路径报告失败。
     *
     * @param logId 已保存完整 Shell 日志的 Tool Call 持久标识
     * @param exitCode Worker 报告的命令退出码，来自结构化字段
     * @param output 已完成命令的完整输出，分页行号与 read_log 使用同一正文
     * @param excerptChars 首屏包含日志引用和提示在内的正数字符额度
     * @return 进入本次模型输入的 Shell 回执正文
     * @throws IllegalArgumentException 额度无法容纳退出码和必要的日志引用
     */
    String forModel(String logId, int exitCode, String output, int excerptChars);
}
