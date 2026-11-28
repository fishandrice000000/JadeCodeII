package com.jadecode.harness.tool;

import java.util.Optional;

/**
 * 在 edit_file 写盘前保存同一持久调用的文件摘要，用于恢复期间核对最终效果。
 * 摘要来自实际读取的原始字节和全部替换后的预计字节，模型只需提供路径与替换内容。
 */
public interface FileEditIntentStore {

    /**
     * 持久化已通过全部匹配检查的编辑计划。以 Tool Call ID 唯一定位，
     * 计划相同时允许重复提交，计划不同时保留先前记录并报告冲突。
     * 调用成功返回后，执行方才可以在同一原始版本上提交文件变更。
     *
     * @param toolCallId 编辑调用的持久标识
     * @param intent 同一目标在本次编辑前后的字节摘要
     * @throws IllegalStateException 持久化失败，或该调用已登记不同的编辑计划
     */
    void save(String toolCallId, Intent intent);

    /**
     * 读取原调用的编辑计划。恢复方确认旧执行已停止后，读取实际文件并核对目标摘要。
     * 缺少计划或目标状态无法核实时，按副作用未知处理，避免再次应用替换。
     *
     * @param toolCallId 编辑调用的持久标识
     * @return 已提交的计划，尚未登记时为空
     */
    Optional<Intent> find(String toolCallId);

    /**
     * 保存本次编辑作用的文件及其字节摘要。执行目录沿用原调用的工作目录。
     *
     * @param path 工作目录内的相对路径
     * @param originalSha256 完成匹配时原文件字节的 SHA-256 十六进制摘要
     * @param resultSha256 预计完整写回字节的 SHA-256 十六进制摘要
     */
    record Intent(String path, String originalSha256, String resultSha256) {
    }
}
