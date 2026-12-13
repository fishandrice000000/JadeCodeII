package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.util.Optional;
import java.util.function.LongFunction;

/** 决定 Executor 可使用的已发布 Task 内容，维护器仍读取并发布真实状态。 */
public interface TaskMemoryView {

    /** 显示正常发布的所有 Task 内容。 */
    TaskMemoryView PUBLISHED = new TaskMemoryView() {
    };

    /**
     * 选择本次加载、提醒检查或工具查询所见的最新快照。
     *
     * @param published Task 此刻最新已发布的真实快照
     * @param readVersion 按版本读取同一 Task 已发布内容的入口
     * @return 本次 Executor 可见的快照，无法取得时为空
     */
    default Optional<TaskSnapshot> select(TaskSnapshot published, LongFunction<Optional<TaskSnapshot>> readVersion) {
        return Optional.of(published);
    }

    /**
     * 判断当前可见范围是否包含一份历史模型输入中保存的目录原文。
     *
     * @param previous 历史输入中标记的原始自动目录
     * @return 可以原样重放时为真
     */
    default boolean permitsReplay(TaskContextSnapshot previous) {
        return true;
    }

    /**
     * 判断能否提供指定已发布版本的记忆工具回执。
     *
     * @param tool 读取或搜索的工具名
     * @param latest 当前视图选择的版本上界
     * @param requestedVersion 实际请求的版本号
     * @return 本次允许访问所请求版本时为真
     */
    default boolean permitsRead(String tool, TaskSnapshot latest, long requestedVersion) {
        return true;
    }

    /**
     * 判断可见内容更新时是否可以生成 Harness 提醒。
     *
     * @param snapshot 视图选中的已发布内容
     * @return 允许报告可见内容更新时为真
     */
    default boolean permitsReminder(TaskSnapshot snapshot) {
        return true;
    }
}
