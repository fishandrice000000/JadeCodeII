package com.jadecode.app;

import com.jadecode.app.web.http.LocalWebServer;
import com.jadecode.app.web.service.StandardSessionApi;
import com.jadecode.app.web.service.StandardSessionUpdates;
import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.coding.tool.StandardToolCatalogs;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.context.StandardContextCompactor;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.ExecutionModelOptions.RequestRole;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentRole;
import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.runtime.EnvironmentStopper;
import com.jadecode.harness.runtime.StandardAgentLoop;
import com.jadecode.harness.runtime.StandardAgentRuntime;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.task.StandardMemoryCurator;
import com.jadecode.harness.task.StandardTaskMaintainer;
import com.jadecode.harness.task.StandardTaskMemoryExtractor;
import com.jadecode.harness.task.TaskMaintenanceSettings;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskMaintenanceSettings.ExtractionSettings;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.tool.Sandbox.CacheMount;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.verifier.FileSystemVerificationWorkspace;
import com.jadecode.harness.verifier.StandardVerificationCoordinator;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 首版本地服务的正式装配。
 * 使用同一状态目录中的 SQLite、真实 Docker Sandbox 和按次 Worker 创建 Agent Runtime，
 * 在开放 HTTP 前绑定模型来源并完成启动恢复。关闭时先停止接入，再中断并等待后台执行，
 * 最后关闭数据库；未结束的 run 保留持久断点供下一次启动恢复。
 */
public final class StandardLocalService implements LocalService {

    /** 关闭时等待后台任务退出的上限。 */
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(60);

    /** Executor 系统指令。 */
    private static final String EXECUTOR_INSTRUCTIONS = """
            你是 JadeCode II 的 Coding Executor，在当前 Workspace 的 Sandbox 中完成用户请求。

            读写工作区文本文件时，直接调用文件工具，路径相对于 Workspace。用 read_file 阅读文件。
            即使只看一个短文件或几行代码，也用 read_file。已知行号时用 offset 和 limit 跳到目标区间，
            需要续读时按回执给出的位置继续。局部修改用 edit_file，创建或整文件重写用 write_file。
            edit_file 匹配失败时，用 read_file 核对当前原文，再提交能唯一定位的替换。
            摘要从这些成功调用中收集读写过的文件路径。用 shell 执行 cat、sed 或脚本代做文件读写会遗漏路径。

            可用 grep 定位内容。用 shell 查看 Git 差异、运行构建和测试或执行探针。
            根据命令退出码和输出判断结果，补读同一次命令的输出时复制回执中的 read_log 调用。
            需要交付时，核对用户要求并单独调用 submit_verification，给出交付目标和可独立检查的验收条件。
            """;

    /** Verifier 系统指令。 */
    private static final String VERIFIER_INSTRUCTIONS = """
            你是 JadeCode II 的独立 Verifier。在本次验收副本中，依据冻结的用户要求和验收条件核对交付，保持业务文件原样。

            阅读验收副本中的文本文件时，直接调用 read_file，路径相对于副本根目录。查看短文件、差异附近的源码
            或测试断言也用 read_file。已知行号时用 offset 和 limit 定位。需要续读时按回执给出的位置继续。
            摘要从成功的 read_file 调用中收集已读路径。用 shell 执行 cat、sed 或脚本代读会遗漏路径。

            可用 grep 定位内容。用 shell 查看 Git 差异、运行构建和测试或执行复现命令。根据退出码和实际输出
            判断结果，补读同一次命令的输出时复制回执中的 read_log 调用。完成检查后单独调用
            submit_verification_report，给出是否通过，并说明哪些实际观察支持该结论。
            """;

    /** 压缩摘要系统指令。 */
    private static final String SUMMARY_INSTRUCTIONS = """
            压缩给定的会话历史。保留用户目标、已确认约束、已完成工作、关键工具结果和未解决问题，
            删除重复过程。不要编造未出现的事实。
            """;

    /** Task rollout 提炼系统指令。 */
    private static final String EXTRACTION_INSTRUCTIONS = """
            从给定的 rollout 历史区间提炼可跨 Session 复用的 Task 事实。
            只记录有原始证据支撑的结论；局部事实默认使用 workspace 适用范围。
            必须调用 record_task_memory 返回结构化结果。
            """;

    /** Memory Curator 系统指令。 */
    private static final String CURATION_INSTRUCTIONS = """
            整理当前 Task 的记忆。先读取基线、材料索引和需要审阅的材料，再提交显式的增删改。
            不要修改用户设定的共享目标和约束；没有可记录内容时提交空改动并列出已审阅材料。
            """;

    /** 同步接收故障边界的处理器。 */
    private final FaultHook faultHook;

    /** 服务是否已经成功启动。 */
    private boolean started;

    /** 服务是否已经关闭。 */
    private boolean closed;

    /** 本次启动打开的数据库。 */
    private SqliteDatabase database;

    /** Web 入口。 */
    private LocalWebServer webServer;

    /** 实时更新组件。 */
    private StandardSessionUpdates updates;

    /** 承载 run 推进任务的执行器。 */
    private ExecutorService runtimeExecutor;

    /** 承载 Task 维护任务的执行器。 */
    private ExecutorService maintenanceExecutor;

    /**
     * 创建使用空故障处理器的正式服务。
     */
    public StandardLocalService() {
        this(FaultHook.NONE);
    }

    /**
     * 创建正式服务，并允许验收子进程注入同步故障处理器。
     *
     * @param faultHook 故障边界处理器，正式服务使用 {@link FaultHook#NONE}
     */
    public StandardLocalService(FaultHook faultHook) {
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
    }

    /**
     * 装配真实 SQLite、模型调用审计、Docker、Runtime、Verifier、Task Maintainer 和 HTTP。
     * 模型来源在恢复前绑定到数据库；恢复完成后才开放 HTTP。
     *
     * @param settings 本次服务的本地设置
     * @return 服务实际监听的本地 HTTP 地址
     * @throws IOException 初始化失败、启动恢复被中断或模型来源与未结束 run 冲突
     * @throws IllegalArgumentException 模型设置、Workspace 路径或工具配置无效
     * @throws IllegalStateException 此服务实例已经启动或已经关闭
     */
    @Override
    public synchronized URI start(Settings settings) throws IOException {
        Objects.requireNonNull(settings, "settings");
        if (closed) {
            throw new IllegalStateException("服务实例已经关闭");
        }
        if (started) {
            throw new IllegalStateException("服务实例已经启动");
        }
        try {
            Files.createDirectories(settings.stateDirectory());
            Files.createDirectories(settings.verificationCopies());
            ExecutionSettings execution = settings.execution();
            ServiceModel model = ServiceModel.create(settings.modelSource(),
                    execution.maxOutputTokens().get(RequestRole.EXECUTOR));
            DockerSandbox sandbox = new DockerSandbox();
            String defaultImage = sandbox.resolveImageIdentity(settings.defaultSandboxImage());
            Map<Path, WorkspaceExecution> workspaces = resolveWorkspaceImages(
                    normalizeWorkspaces(settings.workspaces()), sandbox);
            runtimeExecutor = Executors.newVirtualThreadPerTaskExecutor();
            maintenanceExecutor = Executors.newVirtualThreadPerTaskExecutor();
            database = SqliteDatabase.open(settings.databaseFile(), faultHook);
            try {
                database.bindModelSource(model.sourceId());
            } catch (IllegalStateException conflict) {
                throw new IOException("模型来源与未结束的 run 冲突", conflict);
            }
            StandardCodingTools coding = new StandardCodingTools(execution.maxShellTimeoutSeconds());
            HarnessContextTools contextTools = new HarnessContextTools(database.historyReader());
            TaskMaintenanceSettings taskSettings = taskSettings(model.baseOptions(), execution,
                    settings.taskMaintenance());
            ModelCalls modelCalls = new ModelCalls(model.adapter(), database.modelAttemptStore());
            StandardTaskMaintainer maintainer = taskMaintainer(database, modelCalls, taskSettings);
            TaskTools taskTools = new TaskTools(database.taskStore(), maintainer);
            ToolCatalog executorCatalog = StandardToolCatalogs.executor(coding, contextTools, taskTools);
            ToolCatalog verifierCatalog = StandardToolCatalogs.verifier(coding, contextTools);
            AgentRuntimeSettings wiredSettings = runtimeSettings(settings, model, database.databaseId(), workspaces,
                    defaultImage, Map.of(AgentRole.EXECUTOR, executorCatalog, AgentRole.VERIFIER, verifierCatalog));
            EnvironmentStopper stopper = new EnvironmentStopper(sandbox,
                    execution.stopAttemptTimeout(), execution.stopRetryDelays(),
                    EnvironmentStopper.Delayer::sleep);
            StandardContextAssembler assembler = new StandardContextAssembler(
                    database.historyReader(), database.contextSummaryStore());
            StandardContextCompactor compactor = new StandardContextCompactor(
                    database.historyReader(), database.contextSummaryStore(), modelCalls,
                    wiredSettings.modelOptions(), execution.summaryOutputTokens(), SUMMARY_INSTRUCTIONS,
                    contextLimits(execution, execution.summaryOutputTokens()), execution.retainedCompleteTurns());
            StandardVerificationCoordinator coordinator = new StandardVerificationCoordinator(
                    database.executionStore(), database.verificationStore(), database.historyReader(),
                    new FileSystemVerificationWorkspace(settings.verificationCopies(), databaseExclusions(settings)),
                    wiredSettings);
            StandardAgentLoop loop = new StandardAgentLoop(database.executionStore(),
                    database.toolAuthorizationStore(), modelCalls, assembler, compactor, contextTools, sandbox,
                    new CodingToolAuthorizationPolicy(coding, wiredSettings.preapprovedShellCommands()), coding,
                    coding, stopper, wiredSettings, database.historyReader(), database.verificationStore(),
                    coordinator, maintainer, taskTools, taskSettings, faultHook);
            StandardAgentRuntime runtime = new StandardAgentRuntime(database.executionStore(),
                    database.toolAuthorizationStore(), loop, stopper, coordinator, database.verificationStore(),
                    wiredSettings, maintainer, runtimeExecutor, faultHook);
            updates = new StandardSessionUpdates(database.historyReader(), database.executionStore(),
                    runtime::addUpdateListener);
            webServer = new LocalWebServer(new StandardSessionApi(database.executionStore(), database.taskStore(),
                    database.toolAuthorizationStore(), database.historyReader(), database.verificationStore(),
                    runtime), updates);
            maintainer.recoverCuratorRuns();
            runtime.recoverAfterRestart();
            URI address = webServer.start(settings.port());
            started = true;
            return address;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cleanup();
            throw new IOException("服务启动恢复被中断", interrupted);
        } catch (IOException | RuntimeException failure) {
            cleanup();
            throw failure;
        }
    }

    /**
     * 停止 HTTP/SSE、中断并等待后台执行，最后关闭数据库。
     * 已提交的 run 断点保留在数据库中，供同一状态目录的下一次启动恢复。
     *
     * @throws IOException 等待后台任务退出超时或关闭资源失败
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        IOException failure = cleanup();
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * 按相反顺序释放本次启动创建的组件。启动失败和正式关闭共用该流程。
     *
     * @return 关闭过程中的聚合异常，全部成功时为空
     */
    private IOException cleanup() {
        IOException failure = null;
        if (webServer != null) {
            try {
                webServer.close();
            } catch (RuntimeException closeFailure) {
                failure = append(failure, new IOException("关闭 HTTP 入口失败", closeFailure));
            }
            webServer = null;
        }
        if (updates != null) {
            try {
                updates.close();
            } catch (RuntimeException closeFailure) {
                failure = append(failure, new IOException("关闭会话更新失败", closeFailure));
            }
            updates = null;
        }
        failure = shutdown(runtimeExecutor, "run 执行器", failure);
        failure = shutdown(maintenanceExecutor, "Task 维护执行器", failure);
        runtimeExecutor = null;
        maintenanceExecutor = null;
        if (database != null) {
            try {
                database.close();
            } catch (RuntimeException closeFailure) {
                failure = append(failure, new IOException("关闭 SQLite 失败", closeFailure));
            }
            database = null;
        }
        started = false;
        return failure;
    }

    /**
     * 关闭执行器并等待其任务退出。
     *
     * @param executor 待关闭的执行器
     * @param label 错误说明中的执行器名称
     * @param failure 已有聚合异常
     * @return 聚合异常
     */
    private static IOException shutdown(ExecutorService executor, String label, IOException failure) {
        IOException result = failure;
        if (executor == null) {
            return result;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                result = append(result, new IOException(label + "在关闭时限内未退出"));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            result = append(result, new IOException("等待" + label + "退出时被中断", interrupted));
        }
        return result;
    }

    /**
     * 合并两个异常，保留首个异常。
     *
     * @param first 已有异常
     * @param next 新异常
     * @return 合并后的异常
     */
    private static IOException append(IOException first, IOException next) {
        if (first == null) {
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    /**
     * 将配置中的 Workspace 和缓存挂载解析为实际路径。
     *
     * @param configured 按路径登记的执行配置
     * @return 使用真实 Workspace 路径的配置
     * @throws IOException Workspace 不存在或无法解析
     */
    private static Map<Path, WorkspaceExecution> normalizeWorkspaces(Map<Path, WorkspaceExecution> configured)
            throws IOException {
        Map<Path, WorkspaceExecution> normalized = new LinkedHashMap<>();
        for (Map.Entry<Path, WorkspaceExecution> entry : configured.entrySet()) {
            Path workspace = entry.getKey().toRealPath();
            WorkspaceExecution project = entry.getValue();
            List<CacheMount> mounts = new ArrayList<>();
            for (CacheMount mount : project.cacheMounts()) {
                Path source = mount.source().isAbsolute()
                        ? mount.source()
                        : workspace.resolve(mount.source());
                Path real = Files.exists(source) ? source.toRealPath() : source.toAbsolutePath().normalize();
                mounts.add(new CacheMount(real, mount.destination()));
            }
            WorkspaceExecution normalizedProject = new WorkspaceExecution(project.image(), mounts,
                    project.preapprovedShellCommands());
            if (normalized.put(workspace, normalizedProject) != null) {
                throw new IOException("Workspace 配置解析后重复: " + workspace);
            }
        }
        return Map.copyOf(normalized);
    }

    /**
     * 把每个 Workspace 的项目镜像解析为不可变镜像 ID。相同镜像只查询一次。
     *
     * @param configured 已解析实际路径的 Workspace 配置
     * @param sandbox 提供镜像查询的 Docker Sandbox
     * @return 使用不可变镜像 ID 的 Workspace 配置
     * @throws IOException 镜像不存在或无法查询
     * @throws InterruptedException 查询期间线程被中断
     */
    private static Map<Path, WorkspaceExecution> resolveWorkspaceImages(Map<Path, WorkspaceExecution> configured,
            DockerSandbox sandbox) throws IOException, InterruptedException {
        Map<String, String> resolved = new LinkedHashMap<>();
        Map<Path, WorkspaceExecution> result = new LinkedHashMap<>();
        for (Map.Entry<Path, WorkspaceExecution> entry : configured.entrySet()) {
            WorkspaceExecution project = entry.getValue();
            String image = resolved.get(project.image());
            if (image == null) {
                image = sandbox.resolveImageIdentity(project.image());
                resolved.put(project.image(), image);
            }
            result.put(entry.getKey(), new WorkspaceExecution(image, project.cacheMounts(),
                    project.preapprovedShellCommands()));
        }
        return Map.copyOf(result);
    }

    /**
     * 构造 Runtime 数值和执行配置。
     *
     * @param settings 服务设置
     * @param model 已创建的模型来源
     * @param databaseId 数据库持久身份
     * @param workspaces 已解析镜像的 Workspace 配置
     * @param defaultImage 已解析的默认镜像 ID
     * @param catalogs 角色工具目录
     * @return 正式 Runtime 设置
     * @throws IllegalArgumentException 输出上限超出模型能力或无法为输入保留空间
     */
    private static AgentRuntimeSettings runtimeSettings(Settings settings, ServiceModel model, String databaseId,
            Map<Path, WorkspaceExecution> workspaces, String defaultImage,
            Map<AgentRole, ToolCatalog> catalogs) {
        ExecutionSettings execution = settings.execution();
        return new AgentRuntimeSettings(execution.executorReplyLimit(), execution.modelAttempts(),
                new ExecutionModelOptions(model.baseOptions(), databaseId, execution.maxOutputTokens()),
                EXECUTOR_INSTRUCTIONS,
                contextLimits(execution, execution.maxOutputTokens().get(RequestRole.EXECUTOR)),
                contextLimits(execution, execution.maxOutputTokens().get(RequestRole.VERIFIER)),
                inputWindow(execution, execution.inputWindowTokens(),
                        execution.maxOutputTokens().get(RequestRole.DELIVERY)),
                defaultImage, workspaces, execution.toolTimeout(),
                execution.verifierReplyLimit(), VERIFIER_INSTRUCTIONS,
                catalogs);
    }

    /**
     * 根据请求输出上限和模型额度计算有效输入窗口与压缩门限。
     *
     * @param execution 服务的输入窗口、压缩门限和工具结果片段设置
     * @param outputTokens 本类模型请求的输出上限
     * @return 当前请求类别的上下文组装限制
     * @throws IllegalArgumentException 输出上限超出模型能力或无法为输入保留空间
     */
    static ContextAssembler.Limits contextLimits(ExecutionSettings execution, int outputTokens) {
        int window = inputWindow(execution, execution.inputWindowTokens(), outputTokens);
        int threshold = execution.compactionThresholdTokens()
                .orElseGet(() -> ServiceModel.TOKEN_LIMITS.compactionThreshold(execution.compactionThresholdPercent()));
        return new ContextAssembler.Limits(window, Math.min(window, threshold), execution.toolResultExcerptChars());
    }

    /**
     * 使用服务配置的预留比例为一类请求计算有效输入上限。
     *
     * @param execution 服务配置的输出预留与估算余量比例
     * @param configuredInputTokens 当前请求类别配置的输入上限
     * @param outputTokens 当前请求类别配置的输出上限
     * @return 当前请求类别可用的输入 token 数
     * @throws IllegalArgumentException 输出超出模型上限或模型窗口不足以容纳输入
     */
    static int inputWindow(ExecutionSettings execution, int configuredInputTokens, int outputTokens) {
        return ServiceModel.TOKEN_LIMITS.inputWindow(configuredInputTokens, outputTokens,
                execution.outputReservePercent(), execution.estimationMarginPercent());
    }

    /**
     * 为执行循环和 Task 维护器构造共用设置。提炼和整理的窗口缺省时继承执行窗口，两类请求均按各自
     * 的输出预算计算有效输入上限，并使用执行配置的单请求尝试次数。
     *
     * @param base 服务模型基础配置
     * @param execution 执行数值配置
     * @param maintenance Task 等待和模型预算
     * @return Task 维护配置
     * @throws IllegalArgumentException 输出上限超出模型能力或无法为输入保留空间
     */
    private static TaskMaintenanceSettings taskSettings(ModelInput.Options base, ExecutionSettings execution,
            TaskMaintenanceConfig maintenance) {
        ModelInput.Options extractionOptions = new ModelInput.Options(base.provider(), base.model(),
                Optional.empty(), maintenance.extractionOutputTokens(), base.reasoningEffort());
        ModelInput.Options curationOptions = new ModelInput.Options(base.provider(), base.model(),
                Optional.empty(), maintenance.curationOutputTokens(), base.reasoningEffort());
        int extractionWindow = inputWindow(execution,
                maintenance.extractionInputWindowTokens().orElse(execution.inputWindowTokens()),
                maintenance.extractionOutputTokens());
        int curationWindow = inputWindow(execution,
                maintenance.curationInputWindowTokens().orElse(execution.inputWindowTokens()),
                maintenance.curationOutputTokens());
        ExtractionSettings extraction = new ExtractionSettings(execution.modelAttempts(),
                extractionWindow, maintenance.extractionToolResultExcerptChars(),
                maintenance.extractionExistingTopicBudgetTokens(), maintenance.extractionMaxSummaryItems(),
                EXTRACTION_INSTRUCTIONS, extractionOptions);
        CurationSettings curation = new CurationSettings(maintenance.curationTurnLimit(), execution.modelAttempts(),
                curationWindow, maintenance.curationToolCallLimit(), maintenance.curationReadChars(),
                maintenance.curationMaxEdits(), CURATION_INSTRUCTIONS, curationOptions);
        return new TaskMaintenanceSettings(Duration.ofSeconds(maintenance.contextWaitSeconds()), extraction, curation);
    }

    /**
     * 创建 Task 维护器。
     *
     * @param database 数据库
     * @param modelCalls 登记并发送后台模型调用的入口
     * @param settings Task 配置
     * @return Task 维护器
     */
    private StandardTaskMaintainer taskMaintainer(SqliteDatabase database, ModelCalls modelCalls,
            TaskMaintenanceSettings settings) {
        return new StandardTaskMaintainer(database.taskStore(), database.executionStore(),
                database.historyReader(), database.verificationStore(),
                new StandardTaskMemoryExtractor(modelCalls, settings.extraction()),
                new StandardMemoryCurator(modelCalls, settings.curation(), database.curatorRunStore()),
                settings, maintenanceExecutor);
    }

    /**
     * 生成验收副本复制时排除的数据库文件。
     *
     * @param settings 服务设置
     * @return 需要排除的绝对路径
     */
    private static List<Path> databaseExclusions(Settings settings) {
        Path database = settings.databaseFile().toAbsolutePath().normalize();
        return List.of(database, Path.of(database + "-wal"), Path.of(database + "-shm"),
                Path.of(database + "-journal"));
    }
}
