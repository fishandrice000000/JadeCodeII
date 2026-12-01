package com.jadecode.harness.task;

import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.session.SessionMessage.Source;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Executor 自动装入的 Task 目录，消息正文列出共享和当前 Workspace 的主题与读取提示。
 *
 * @param taskId 会话固定绑定的 Task ID
 * @param version 已发布的快照版本
 * @param contentVersion 快照对应的内容版本
 * @param message 实际进入模型输入的 Harness 文本消息
 */
public record TaskContextSnapshot(String taskId, long version, long contentVersion, Message message) {

    /**
     * 保存已选的版本和模型可见消息。
     *
     * @param taskId 会话固定绑定的 Task ID
     * @param version 已发布的快照版本
     * @param contentVersion 快照对应的内容版本
     * @param message 组装或重放时使用的 Harness 文本消息
     * @throws IllegalArgumentException 版本不合法，或消息不是单块 Harness 文本
     */
    public TaskContextSnapshot {
        Objects.requireNonNull(taskId, "taskId");
        if (taskId.isBlank() || contentVersion < 1 || contentVersion > version) {
            throw new IllegalArgumentException("Task 快照身份或版本不合法");
        }
        requireSnapshotMessage(message);
    }

    /**
     * 以当前 Workspace 的作用域渲染新选定的已发布快照。
     *
     * @param snapshot 刷新返回的已发布版本
     * @param workspace 当前 Session 的 Workspace
     * @return 含版本和模型可见消息的自动快照
     */
    public static TaskContextSnapshot render(TaskSnapshot snapshot, Path workspace) {
        Message message = new Message(Message.Role.USER,
                List.of(new TextBlock(TaskMemoryText.forContext(snapshot, workspace))), Optional.of(Source.HARNESS));
        return new TaskContextSnapshot(snapshot.taskId(), snapshot.version(), snapshot.contentVersion(), message);
    }

    /**
     * 校验定位到的输入消息可以作为完整自动快照保存或重放。
     *
     * @param message 组装或读取的模型消息
     * @throws IllegalArgumentException 消息的角色、来源或内容块形状不符合自动快照要求
     */
    public static void requireSnapshotMessage(Message message) {
        if (message.role() != Message.Role.USER || !message.source().equals(Optional.of(Source.HARNESS))
                || message.content().size() != 1 || !(message.content().getFirst() instanceof TextBlock)) {
            throw new IllegalArgumentException("Task 快照必须是单块 Harness 文本消息");
        }
    }

    /**
     * 描述本次 Executor Turn 实际可见的目录及其来源。
     *
     * @param taskId 被注入的 Task ID
     * @param version 被注入的发布版本
     * @param messageIndex 自动快照在输入消息列表中从零开始的下标
     * @param firstUse 目录在本轮新增时为真，复用摘要后的历史位置时为假
     */
    public record Injection(String taskId, long version, int messageIndex, boolean firstUse) {

        /**
         * 保存随 Turn 提交的 Task 版本及输入消息位置。
         *
         * @param taskId 被注入的 Task ID
         * @param version 被注入的发布版本
         * @param messageIndex 自动快照在输入消息列表中从零开始的下标
         * @param firstUse 本轮是否首次放入这份目录
         * @throws IllegalArgumentException Task 身份、版本或下标不合法
         */
        public Injection {
            Objects.requireNonNull(taskId, "taskId");
            if (taskId.isBlank() || version < 1 || messageIndex < 0) {
                throw new IllegalArgumentException("Task 注入身份、版本或消息下标不合法");
            }
        }
    }
}
