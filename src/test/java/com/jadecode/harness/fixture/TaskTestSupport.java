package com.jadecode.harness.fixture;

import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskMaintenanceSettings;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskMaintenanceSettings.ExtractionSettings;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskTools;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** 为不验证 Task 维护的测试提供空维护器与默认配置。 */
public final class TaskTestSupport {

    /** 测试默认提炼配置。 */
    public static final ExtractionSettings EXTRACTION = new ExtractionSettings(2, 60000, 4000, 200, 20,
            "提炼 Task 记忆。",
            new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()));

    /** 测试默认整理配置。 */
    public static final CurationSettings CURATION = new CurationSettings(12, 3, 100_000, 0, 0, 0,
            "整理 Task 记忆。",
            new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()));

    /** 测试默认维护配置。 */
    public static final TaskMaintenanceSettings DEFAULT_SETTINGS = new TaskMaintenanceSettings(Duration.ZERO,
            EXTRACTION, CURATION);

    /** 不读取 Task 的维护器。 */
    private static final TaskMaintainer NOOP = new NoopMaintainer();

    /** 工具类隐藏构造器。 */
    private TaskTestSupport() {
    }

    /**
     * 返回不读取 Task 的维护器。
     *
     * @return 空维护器
     */
    public static TaskMaintainer maintainer() {
        return NOOP;
    }

    /**
     * 创建不读取 Task 的工具集。
     *
     * @param database 测试数据库
     * @return Task 工具集
     */
    public static TaskTools tools(SqliteDatabase database) {
        return new TaskTools(database.taskStore(), NOOP);
    }

    /** 不读取 Task 的维护器实现。 */
    private static final class NoopMaintainer implements TaskMaintainer {

        /**
         * 返回空上下文。
         *
         * @param sessionId Session ID
         * @param maxWait 最长等待时间
         * @return 测试使用的立即刷新结果
         */
        @Override
        public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
            return new ContextRefresh("task-1", 0, WaitOutcome.SKIPPED, Optional.empty());
        }

        /**
         * 返回空上下文。
         *
         * @param sessionId Session ID
         * @return 空值
         */
        @Override
        public Optional<TaskSnapshot> readForSession(String sessionId) {
            return Optional.empty();
        }

        /**
         * 返回空历史版本。
         *
         * @param sessionId Session ID
         * @param version 版本号
         * @return 空值
         */
        @Override
        public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
            return Optional.empty();
        }

        /**
         * 立即返回一个占位版本。
         *
         * @param taskId Task ID
         * @return 已完成结果
         */
        @Override
        public CompletionStage<TaskSnapshot> maintain(String taskId) {
            return CompletableFuture.completedFuture(new TaskSnapshot(taskId, 1, 1,
                    new TaskDefinition("测试任务", List.of()), List.of(), List.of()));
        }
    }
}
