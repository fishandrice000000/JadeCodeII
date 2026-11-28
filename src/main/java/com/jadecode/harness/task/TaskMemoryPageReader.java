package com.jadecode.harness.task;

import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 为 read_task_memory 分页读取 Session 所绑定 Task 的已发布版本。
 * 首次读取确定版本，续读游标固定 Task、版本、条目及条目内位置。
 * 同一快照中的定义、共享与各 Workspace 的记忆、覆盖范围都可读完。
 */
public interface TaskMemoryPageReader {

    /**
     * 生成模型可直接使用的一页回执。调用方把返回的整页作为本次工具结果提交。
     * 分页按条目计量；单个条目或定义、覆盖范围较长时按字符续读，游标指向首个未返回的位置。
     *
     * @param sessionId 当前 Executor 的 Session 标识，由 Harness 确认绑定关系
     * @param workspace 当前 Session 的 Workspace，用于稳定组织分组
     * @param version 指定的正整数版本号；首读省略时读取最新已发布版本，续读省略时采用游标中的版本
     * @param cursor 上次回执给出的游标，首次读取为空
     * @param excerptChars 包含版本信息和续读提示的整页正数字符额度，按 UTF-16 计量
     * @return 本页正文、实际版本和到达末尾前的续读游标
     * @throws NoSuchElementException Session、绑定的 Task 或选定版本不存在
     * @throws IllegalArgumentException 版本号或游标无效、游标与绑定或显式版本冲突，或额度无法容纳可推进的一页
     */
    String readPage(String sessionId, Path workspace, OptionalLong version, Optional<String> cursor, int excerptChars);
}
