package com.jadecode.harness.session;

import java.nio.file.Path;
import java.util.Objects;

/**
 * 保存会话的身份、工作目录和固定 Task 归属。
 *
 * @param id 会话的持久 ID
 * @param workspace 会话使用的 Workspace 目录
 * @param taskId 创建会话时选定并在剩余生命周期内固定的 Task ID
 */
public record Session(String id, Path workspace, String taskId) {

    /**
     * 创建包含会话身份和执行范围的记录。
     *
     * @param id 会话的持久 ID
     * @param workspace 会话使用的 Workspace 目录
     * @param taskId 会话固定的 Task ID
     * @throws IllegalArgumentException Task ID 为空白
     */
    public Session {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(taskId, "taskId");
        if (taskId.isBlank()) {
            throw new IllegalArgumentException("Task ID cannot be blank");
        }
    }
}
