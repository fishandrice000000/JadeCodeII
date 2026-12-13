package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/** 在 Session 绑定的 Task 内按请求的可见版本查找条目。 */
final class TaskMemoryPageReader {

    /** 读取当前 Session 绑定的已发布 Task 版本。 */
    private final TaskMaintainer maintainer;

    /** 执行者可查询的已发布内容。 */
    private final TaskMemoryView view;

    /**
     * 创建已发布 Task 条目读取器。
     *
     * @param maintainer 已发布版本的查询入口
     * @param view 选择当前可用于工具的版本范围
     */
    TaskMemoryPageReader(TaskMaintainer maintainer, TaskMemoryView view) {
        this.maintainer = maintainer;
        this.view = Objects.requireNonNull(view, "view");
    }

    /**
     * 按显式版本读取条目，缺省搜索版本取自发起调用的请求目录。
     *
     * @param sessionId 当前执行的 Session
     * @param workspace 当前 Session 的 Workspace
     * @param tool 调用的工具
     * @param arguments 本次工具参数
     * @param visibleVersion 当前请求中可见的 Task 目录版本
     * @param excerptChars 工具回执字符额度
     * @return 指定版本中匹配的目录或选定条目的正文和证据
     * @throws NoSuchElementException Task 绑定或指定版本不存在
     * @throws IllegalArgumentException 定位、参数或游标无效，或额度不足
     */
    String readPage(String sessionId, Path workspace, String tool, ObjectNode arguments,
            OptionalLong visibleVersion, int excerptChars) {
        TaskSnapshot latest = maintainer.readForSession(sessionId)
                .flatMap(published -> view.select(published,
                        version -> maintainer.readForSessionVersion(sessionId, version)))
                .orElseThrow(() -> new NoSuchElementException("当前 Session 没有已发布 Task"));
        Optional<Path> owner = Optional.of(workspace);
        long version = arguments.path("version").asLong(visibleVersion.orElse(0));
        if (version < 1) {
            throw new IllegalArgumentException("无可见的 Task 目录，请显式指定 version");
        }
        if (!view.permitsRead(tool, latest, version)) {
            throw new IllegalArgumentException("当前 Task 记忆视图不提供该版本");
        }
        TaskSnapshot snapshot = version == latest.version() ? latest
                : maintainer.readForSessionVersion(sessionId, version)
                        .orElseThrow(() -> new NoSuchElementException("Task 版本不存在: " + version));
        return TaskMemoryLookup.read(tool, arguments, snapshot, snapshot.memory(), owner, excerptChars);
    }
}
