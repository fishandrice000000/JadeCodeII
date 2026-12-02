package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.verifier.FileSystemVerificationWorkspace;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;

/** 为库存接手对照启动正式服务，在 Verifier 第一次请求前封存每份候选。 */
public final class InventoryHandoffService {
    /** 评测入口只通过静态方法调用。 */
    private InventoryHandoffService() {
    }

    /**
     * 从独立试次配置选择 Executor 的记忆读取方式。两组共用相同的后台整理、沙箱和候选采集路径。
     *
     * @param settings 已展开的模型、状态库和 Workspace 设置
     * @param config 记录组别和候选归档绝对路径的私有文件
     * @throws IOException 无法读取试次配置或启动服务
     * @throws InterruptedException 服务主线程等待时收到中断
     */
    public static void run(LocalService.Settings settings, Path config) throws IOException, InterruptedException {
        var options = JsonMapper.builder().build().readTree(config.toFile());
        UnaryOperator<TaskMaintainer> view = switch (options.required("memory").asText()) {
            case "published" -> UnaryOperator.identity();
            case "empty" -> EmptyView::new;
            default -> throw new IllegalArgumentException("未知的库存接手组别");
        };
        var copies = new FileSystemVerificationWorkspace(Path.of(options.required("candidates").asText()), List.of());
        Set<String> captured = ConcurrentHashMap.newKeySet();
        var service = new StandardLocalService(FaultHook.NONE, view);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }));
        var sandbox = new DockerSandbox("docker", Optional.of(settings.verificationCopies()),
                Map.of("PYTHONDONTWRITEBYTECODE", "1"));
        var address = service.start(settings, UnaryOperator.identity(), (request, input) -> {
            request.verification().ifPresent(run -> {
                if (!captured.contains(run.id())) {
                    capture(copies, run);
                    captured.add(run.id());
                }
            });
            return input;
        }, sandbox);
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 从已固化的验收副本复制文件，并按受理时的完整内容摘要核对，再允许模型开始验收。
     *
     * @param copies 只属于本次试验的副本存储
     * @param run 当前验收的原候选、回复和内容摘要
     */
    private static void capture(FileSystemVerificationWorkspace copies, VerificationRun run) {
        try {
            if (!copies.prepare(run.copy().directory(), copies.location(run.executorFinalReplyId()),
                    run.contentDigest())) {
                throw new IllegalStateException("库存验收候选摘要不符 " + run.id());
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("库存验收候选采集中断", interrupted);
        }
    }

    /**
     * 转发整理、等待及版本选择，只从返回给 Executor 的快照中移除记忆条目。
     *
     * @param original 保留正常读写和异步发布行为的维护器
     */
    private record EmptyView(TaskMaintainer original) implements TaskMaintainer {
        /**
         * 保留身份、目标、约束、版本和历史覆盖范围，生成没有主题的快照。
         *
         * @param snapshot 实际发布的版本
         * @return Executor 在本组可读取的同版本快照
         */
        private static TaskSnapshot empty(TaskSnapshot snapshot) {
            return new TaskSnapshot(snapshot.taskId(), snapshot.version(), snapshot.contentVersion(),
                    snapshot.definition(), List.of(), snapshot.coveredHistory());
        }

        /**
         * 运行同一轮后台整理，返回空主题视图。
         * @param taskId 需要整理的 Task
         * @return 整理结束后的快照
         */
        @Override
        public CompletionStage<TaskSnapshot> maintain(String taskId) {
            return original.maintain(taskId).thenApply(EmptyView::empty);
        }

        /**
         * 使用正常等待时限并保留实际结束原因，在目录组装前投影最新版本。
         * @param sessionId 当前 Session
         * @param maxWait 本次允许等待的时间
         * @return 真实等待回执和空主题视图
         */
        @Override
        public ContextRefresh refreshForContext(String sessionId, Duration maxWait) {
            var refresh = original.refreshForContext(sessionId, maxWait);
            return new ContextRefresh(refresh.taskId(), refresh.waitedMs(), refresh.outcome(),
                    refresh.snapshot().map(EmptyView::empty));
        }

        /**
         * 为默认搜索、精读和更新通知投影当前已发布版本。
         * @param sessionId 发起查询的 Session
         * @return 最新版本的空主题视图
         */
        @Override
        public Optional<TaskSnapshot> readForSession(String sessionId) {
            return original.readForSession(sessionId).map(EmptyView::empty);
        }

        /**
         * 为指定版本的搜索和精读投影历史版本。
         * @param sessionId 发起查询的 Session
         * @param version 要读取的版本号
         * @return 已存在版本的空主题视图
         */
        @Override
        public Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version) {
            return original.readForSessionVersion(sessionId, version).map(EmptyView::empty);
        }
    }
}
