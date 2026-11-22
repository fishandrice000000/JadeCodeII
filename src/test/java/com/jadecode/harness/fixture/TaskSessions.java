package com.jadecode.harness.fixture;

import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import java.nio.file.Path;
import java.util.List;

/** 为不直接验证 Task 的测试创建带默认 Task 的 Session。 */
public final class TaskSessions {

    /** 测试默认 Task 定义。 */
    public static final TaskDefinition DEFAULT_DEFINITION = new TaskDefinition("测试任务", List.of());

    /** 工具类隐藏构造器。 */
    private TaskSessions() {
    }

    /**
     * 创建一个绑定新 Task 的 Session。
     *
     * @param database 测试数据库
     * @param workspace Workspace 目录
     * @return 已提交的 Session
     */
    public static Session create(SqliteDatabase database, Path workspace) {
        return create(database, workspace, DEFAULT_DEFINITION);
    }

    /**
     * 创建一个绑定指定新 Task 定义的 Session。
     *
     * @param database 测试数据库
     * @param workspace Workspace 目录
     * @param definition 新 Task 定义
     * @return 已提交的 Session
     */
    public static Session create(SqliteDatabase database, Path workspace, TaskDefinition definition) {
        TaskStore store = database.taskStore();
        return store.createSession(workspace, new NewTask(definition));
    }

    /**
     * 创建一个复用已有 Task 的 Session。
     *
     * @param database 测试数据库
     * @param workspace Workspace 目录
     * @param taskId 已有 Task ID
     * @return 已提交的 Session
     */
    public static Session createBound(SqliteDatabase database, Path workspace, String taskId) {
        return database.taskStore().createSession(workspace, new ExistingTask(taskId));
    }
}
