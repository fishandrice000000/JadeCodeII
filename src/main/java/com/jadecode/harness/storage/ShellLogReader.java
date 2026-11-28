package com.jadecode.harness.storage;

import com.jadecode.harness.tool.LineReadWindow;
import java.util.Optional;

/**
 * 为 read_log 按行读取 SQLite 中一次 Shell 执行的已提交输出。
 * logId 取自原 Shell 回执，指向同一份持久输出。查询同时核对原调用的工具名和历史归属。
 * Executor 可读本 Session 的 Executor History，Verifier 可读本次正式验收的 Verifier History。
 */
public interface ShellLogReader {

    /**
     * 从原调用的日志生成一页。回执包含实际范围，尚有后文时附带填好 logId 和下一位置的调用。
     * 本次 read_log 调用只持久化返回的页。已结束的临时 Sandbox 和验收副本不参与此查询。
     *
     * @param sessionId 当前 Session 的持久标识，由 Harness 提供
     * @param verificationId 当前正式验收的持久标识，Executor 为空，由 Harness 提供
     * @param logId Shell 回执给出的原调用持久标识
     * @param window 本次读取的位置与行数
     * @param excerptChars 这一页含范围和续读说明的正数字符额度，按 UTF-16 计量
     * @return 可直接保存并呈现的正文；日志缺失、调用类型不符或超出当前历史范围时均为空
     * @throws IllegalArgumentException 读取位置无效，或额度不足以容纳所需提示和可推进的正文
     */
    Optional<String> readPage(String sessionId, Optional<String> verificationId, String logId,
            LineReadWindow window, int excerptChars);
}
