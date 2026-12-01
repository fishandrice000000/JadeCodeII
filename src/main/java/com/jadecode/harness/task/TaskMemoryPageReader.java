package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.OptionalLong;

/** 从 Executor 所属 Task 的固定版本读取目录外的正文或一页搜索结果。 */
public interface TaskMemoryPageReader {

    /**
     * 根据工具参数、可见目录和游标读取已发布内容。
     *
     * @param sessionId 当前 Executor 的 Session 标识
     * @param workspace 当前 Session 的 Workspace
     * @param tool 搜索或精读工具名
     * @param arguments 已校验字段类型的请求参数
     * @param visibleVersion 发起工具调用的请求中实际可见的目录版本
     * @param excerptChars 包含版本与续读提示的回执字符额度
     * @return 本页工具回执
     * @throws NoSuchElementException Session、Task 或版本不存在
     * @throws IllegalArgumentException 参数、定位、游标或额度无效
     */
    String readPage(String sessionId, Path workspace, String tool, ObjectNode arguments, OptionalLong visibleVersion,
            int excerptChars);
}
