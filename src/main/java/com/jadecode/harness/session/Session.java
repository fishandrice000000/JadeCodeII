package com.jadecode.harness.session;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * 保存会话的身份、工作目录和共享记忆归属。
 *
 * @param id 会话的持久 ID
 * @param workspace 会话使用的 Workspace 目录
 * @param taskId 首次绑定后固定的 Task ID，独立会话使用空值
 */
public record Session(String id, Path workspace, Optional<String> taskId) {

    /**
     * 创建包含会话身份和执行范围的记录。
     *
     * @param id 会话的持久 ID
     * @param workspace 会话使用的 Workspace 目录
     * @param taskId 已绑定的 Task ID，独立会话使用空值
     */
    public Session {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(taskId, "taskId");
    }
}
