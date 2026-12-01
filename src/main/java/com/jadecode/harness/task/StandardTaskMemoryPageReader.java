package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;

/** 在 Session 绑定的 Task 内解析固定版本并读取一页。 */
final class StandardTaskMemoryPageReader implements TaskMemoryPageReader {

    /** 读取当前 Session 绑定的已发布 Task 版本。 */
    private final TaskMaintainer maintainer;

    /**
     * 创建分页读取器。
     *
     * @param maintainer 已发布版本的查询入口
     */
    StandardTaskMemoryPageReader(TaskMaintainer maintainer) {
        this.maintainer = maintainer;
    }

    /**
     * 搜索默认使用当前输入的目录版本，完整分页默认使用最新发布版本。游标优先固定首次选定的版本。
     *
     * @param sessionId 当前执行的 Session
     * @param workspace 当前 Session 的 Workspace
     * @param tool 调用的工具
     * @param arguments 本次工具参数
     * @param visibleVersion 当前请求中可见的 Task 目录版本
     * @param excerptChars 工具回执字符额度
     * @return 固定范围和版本的一页
     * @throws NoSuchElementException Task 绑定或指定版本不存在
     * @throws IllegalArgumentException 定位、参数或游标无效，或额度不足
     */
    @Override
    public String readPage(String sessionId, Path workspace, String tool, ObjectNode arguments,
            OptionalLong visibleVersion, int excerptChars) {
        TaskSnapshot latest = maintainer.readForSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("当前 Session 没有已发布 Task"));
        Optional<Path> owner = Optional.of(workspace);
        long defaultVersion = TaskToolNames.TASK_MEMORY_SEARCH.equals(tool) ? visibleVersion.orElse(0)
                : latest.version();
        TaskMemoryLookup lookup = TaskMemoryLookup.parse(tool, latest, owner, arguments, defaultVersion);
        TaskSnapshot snapshot = lookup.version() == latest.version() ? latest
                : maintainer.readForSessionVersion(sessionId, lookup.version())
                        .orElseThrow(() -> new NoSuchElementException("Task 版本不存在: " + lookup.version()));
        return lookup.page(snapshot, owner, excerptChars);
    }
}
