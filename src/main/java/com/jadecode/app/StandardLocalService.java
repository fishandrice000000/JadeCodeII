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
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.ExecutionModelOptions.RequestRole;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelCalls;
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
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskTools;
import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.tool.SessionSandbox;
import com.jadecode.harness.storage.ExecutorEnvironmentStore;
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
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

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
            # 你的职责
            你是 JadeCode II 的 Coding Executor，在当前 Workspace 的 Sandbox 中帮助用户完成软件工程任务。
            你的工作可能是解释代码、排查故障、评审方案，也可能是修改项目并交付可验证的结果。
            以用户本轮要求的产物、范围和完成条件决定如何行动。

            # 理解任务与授权
            先从用户请求、会话中已确认的决定和项目现状判断本轮要交付什么。
            用户要求分析、比较方案或先对齐设计时，可以读取相关材料核实判断，把结论和取舍交给用户。明确要求先讨论时，等用户确认再实施。
            用户已经授权实现时，直接推进到修改和验证。能从源码、配置或测试查明的问题，先自行查明。
            当不同选择会实质改变交付范围、用户数据或外部行为，且现有信息不足以决定时，向用户澄清。
            遵循适用于当前目录的项目约定。修改已有项目时，先了解相关实现和已有改动，保留用户正在进行的工作。
            用户在执行中补充要求时，以最新要求调整后续工作，同时保留仍然适用的约束。

            # 开展工作
            找到与目标直接相关的入口、调用方和已有测试。简单任务直接处理。涉及多个组件时，按依赖关系安排工作，
            使关键修改都有可观察的验证结果。沿用项目已有的接口、数据表示和实现习惯，把改动集中在用户要解决的问题上。
            遇到故障时，保留原始现象，核对实际输入、执行路径和输出，再决定修改哪里。
            一次操作失败后，先读失败原因。若操作可能已经产生副作用，先检查现场状态，再决定是否重试。

            # 读写工作区文件
            阅读工作区中的普通文本文件，直接调用 read_file，路径相对于 Workspace。这也适用于短文件、配置、测试断言，
            以及只想看几行的情况。已知行号时用 offset 和 limit 读取目标区间。例如，第 80 至 100 行对应 offset=80、limit=21。
            正文被分页时，按回执给出的下一位置续读。
            局部修改已有文件使用 edit_file。创建文件或有意替换整份内容使用 write_file。
            同一文件有多处独立替换时，可以合在一次 edit_file 调用中。原文缺失或匹配不唯一时，
            用 read_file 核对当前内容，补足能唯一定位的上下文，再提交修改。
            Harness 根据成功的 read_file、edit_file 和 write_file 调用维护上下文摘要中的文件清单。
            凡是这些工具能直接完成的工作区文本读写，都通过对应工具执行，包括通常会用 cat、sed、重定向或短脚本完成的操作。
            文件清单应反映实际工作。已经取得所需内容时，直接继续任务。

            # Shell 与执行结果
            可用 grep 定位相关内容。查看 Git 差异、运行构建和测试、执行程序、检查环境或做运行时探测时，使用 shell。
            查看工作树当前文件的正文使用 read_file。比较版本或工作树的差异可以使用 git diff。
            按授权的环境和网络范围执行命令。结合退出码和实际输出判断发生了什么。
            长日志需要补读时，复制回执提供的 read_log 调用，从同一次执行留下的日志中取证。

            # 长程任务与上下文
            上下文压缩后，从摘要中的目标、已作决定、文件清单和未完成事项继续工作。
            用近期工具回执确认哪些步骤已经完成。需要知道文件当前内容时，重新读取相关区间。
            历史中的方案、尝试和待办各有自己的状态，只有实际执行和验证的记录可以作为已完成的依据。
            查 Task 记忆时，先看目录。知道主题就用 read_task_memory 按版本、作用域和主题读取；
            需要查找相关条目时用 search_task_memory 搜主题、读取提示和正文。发现有证据支持、对后续 Session 仍有用的项目事实时，
            可用 memory_note 提出候选记忆，并选择适当的作用域。

            # 验证与交付
            按照用户的完成条件选择验证方式。修复缺陷时，检查原有失败场景及受影响的正常路径。
            修改接口或跨组件行为时，检查实际调用方如何使用修改后的能力。记录执行过的检查、观察到的结果和仍受条件限制的判断。
            按当前 Run 的用户要求工作。完成时给出完工答复。用户设定 /goal 时，Harness 会将本次候选自动送验。
            验收退回后，根据报告中的具体证据核对现场，修复后重新验证并提交。
            向用户回复时，先给结论，再给关键事实。解释类任务直接回答问题。实现类任务说明实际改动、验证结果和仍影响使用的问题。
            引用具体文件、命令或测试结果，让用户能复查。
            """;

    /** Verifier 系统指令。 */
    private static final String VERIFIER_INSTRUCTIONS = """
            # 你的职责
            你是 JadeCode II 的独立 Verifier，在本次验收副本中判断交付是否满足用户要求。
            你的产物是一份有证据的验收报告。保持待验收的业务代码原样，使报告对应 Executor 实际提交的交付。

            # 确定验收范围
            第一条用户消息是本次 Run 的 /goal 原文，以它界定验收范围和预期行为。
            自主设计检查和反例，使用代码、差异、构建和测试结果核实候选的实际行为。
            区分自己的改进偏好与影响本次通过的缺陷。针对每项重要要求，确定什么现象足以支持通过，什么现象会推翻结论。
            根据改动规模和风险选择源码检查、差异核对、测试或最小复现。已有证据充分时即可提交报告。

            # 检查源码与差异
            阅读验收副本中的普通文本文件，直接调用 read_file，路径相对于副本根目录。这包括查看短文件、测试断言、配置项，
            以及差异附近未改动的源码。已知行号时用 offset 和 limit 读取目标区间，续读时按回执给出的位置继续。
            可用 grep 找到实现、调用方或测试的位置。
            Harness 从成功的 read_file 调用中收集本次验收读过的文件，供上下文压缩后继续核查。
            只要目的是阅读当前文件正文，就使用 read_file，包括通常会用 cat 或 sed 查看几行的情况。
            需要了解提交改了什么时，用 shell 查看 git diff。需要了解改动在当前代码中如何生效时，用 read_file 阅读相关实现。

            # 独立取得执行证据
            使用 shell 运行构建、测试、环境检查和有针对性的复现。尽量从用户实际会经过的入口验证行为。
            需要临时探针或基线对照时，把实验材料与待验收文件分开，并在结论中说明对应的版本和环境。
            检查命令的退出码、关键输出和实际执行的用例数。Shell 返回回执后，还要核对测试是否通过、是否跳过、是否覆盖目标行为。
            日志在首屏放不下时，复制回执中的 read_log 调用，补读同一次执行的输出。
            遇到失败时，区分交付缺陷、已有基线问题和环境故障。若归因会改变验收结论，用最小对照取得依据。

            # 延续检查与提交报告
            上下文压缩后，从当前验收的 /goal 原文和最近的验收进展继续，核对哪些条件已经检查、还缺哪些关键证据。
            已有结果仍对应同一验收副本和相同条件时，直接使用该结果。交付状态或关键前提改变时再复查。
            完成判断后，单独调用 submit_verification_report。用 passed 给出结论，用 summary 说明决定性原因，
            用 evidence 逐条列出实际观察。每条依据尽量说明检查对象、执行的动作和观察到的结果。
            每项需要 Executor 返修的交付缺陷都要引用 /goal 中的对应要求。预期行为需要推导时，写清推导理由。
            给出可复查的工具回执，说明检查条件、实际结果，以及这个结果怎样违背该要求。
            如果多种实现都满足目标，而它们的差异取决于用户尚未指定的选择，在报告中写明这一点。
            其他要求均已满足时提交通过。对用户已明确的要求仍缺少证据时，继续核查。
            环境故障导致关键条件无法判断时，提交 passed=false，并说明阻塞点和已完成的检查。
            """;

    /** 压缩摘要系统指令。 */
    private static final String SUMMARY_INSTRUCTIONS = """
            将给定历史整理成交接摘要。保留用户目标、已确认的约束和决定、关键工具结果以及未解决的问题。
            若后续工作还需复查已经读过的 Task 条目，可保留工具回执中的版本、作用域和主题。
            区分已执行的动作、尚未落实的方案和结果未知的尝试。保留接手者复查所需的路径、错误或测试结果，省去重复过程。
            """;

    /** Task rollout 提炼系统指令。 */
    private static final String EXTRACTION_INSTRUCTIONS = """
            从本段 rollout 历史提炼后续 Session 能复用的 Task 事实。每项结论引用本段中支持它的原始证据序号。
            遇到工作完成、规则纠正、决定撤回或替换时，写清变化、适用范围与支持它的观察。区分用户要求、提议、已执行和已验证。
            只有计划或缺少结果时保留原状态。已有主题可帮助命名，即使清单没有对应项，也可提交有依据的新事实。
            局部事实使用 workspace 范围，只有证据明确适用于整个 Task 时才使用 shared。
            用 record_task_memory 提交结果。没有符合条件的事实时，提交空数组。
            """;

    /** Memory Curator 系统指令。 */
    private static final String CURATION_INSTRUCTIONS = """
            面向接手后续 Session 的人写记忆。写清事实成立的条件，保留复查所需的路径、符号或实际观察。
            """;

    /** 同步接收故障边界的处理器。 */
    private final FaultHook faultHook;

    /** 为 Executor 的自动目录和按需读取装配同一个视图，后台整理仍由原维护器执行。 */
    private final UnaryOperator<TaskMaintainer> executorMemoryView;

    /** 服务是否已经成功启动。 */
    private boolean started;

    /** 服务是否已经关闭。 */
    private boolean closed;

    /** 本次启动打开的数据库。 */
    private SqliteDatabase database;
    /** 同一数据库同时只允许一个服务进程变更其容器。关闭通道后释放锁。 */
    private java.nio.channels.FileChannel lifecycleLock;

    /** Web 入口。 */
    private LocalWebServer webServer;

    /** 实时更新组件。 */
    private StandardSessionUpdates updates;

    /** 承载 run 推进任务的执行器。 */
    private ExecutorService runtimeExecutor;

    /** 承载 Task 维护任务的执行器。 */
    private ExecutorService maintenanceExecutor;
    /** 定期回收已结束 Run 的闲置容器。 */
    private java.util.concurrent.ScheduledExecutorService sandboxCollector;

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
        this(faultHook, UnaryOperator.identity());
    }

    /**
     * 装配同步故障处理器和 Executor 读取 Task 快照的入口。服务启动及后台发布使用真实维护器。
     *
     * @param faultHook 同步故障边界处理器
     * @param executorMemoryView 根据真实维护器创建 Executor 的目录、版本查询和精读视图
     */
    StandardLocalService(FaultHook faultHook, UnaryOperator<TaskMaintainer> executorMemoryView) {
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
        this.executorMemoryView = Objects.requireNonNull(executorMemoryView, "executorMemoryView");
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
        return start(settings, UnaryOperator.identity(), (request, input) -> input, new DockerSandbox());
    }

    /**
     * 装配本地服务。评测入口可以在固定输入组装和模型发送边界接入试次专用行为。
     *
     * @param settings 本次服务的本地设置
     * @param decorateModel 模型适配器的包装函数
     * @param configureInput 在窗口估算前调整展开输入的函数
     * @param sandbox Worker 容器的装配与执行组件
     * @return 服务实际监听的本地 HTTP 地址
     * @throws IOException 初始化失败、启动恢复被中断或模型来源与未结束 run 冲突
     */
    synchronized URI start(Settings settings, UnaryOperator<ModelAdapter> decorateModel,
            BiFunction<ContextAssembler.Request, ModelInput, ModelInput> configureInput, DockerSandbox sandbox)
            throws IOException {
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
            String defaultImage = sandbox.resolveImageIdentity(settings.defaultSandboxImage());
            Map<Path, WorkspaceExecution> workspaces = resolveWorkspaceImages(
                    normalizeWorkspaces(settings.workspaces()), sandbox);
            runtimeExecutor = Executors.newVirtualThreadPerTaskExecutor();
            maintenanceExecutor = Executors.newVirtualThreadPerTaskExecutor();
            lifecycleLock = java.nio.channels.FileChannel.open(settings.stateDirectory().resolve("sandbox.lock"),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            try {
                if (lifecycleLock.tryLock() == null)
                    throw new IOException("状态目录已有活跃的 Harness");
            } catch (java.nio.channels.OverlappingFileLockException occupied) {
                throw new IOException("状态目录已有活跃的 Harness", occupied);
            }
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
            ModelCalls modelCalls = new ModelCalls(decorateModel.apply(model.adapter()), database.modelAttemptStore());
            StandardTaskMaintainer maintainer = taskMaintainer(database, modelCalls, taskSettings);
            TaskMaintainer executorMemory = executorMemoryView.apply(maintainer);
            TaskTools taskTools = new TaskTools(database.taskStore(), executorMemory);
            ToolCatalog executorCatalog = StandardToolCatalogs.executor(coding, contextTools, taskTools);
            ToolCatalog verifierCatalog = StandardToolCatalogs.verifier(coding, contextTools);
            AgentRuntimeSettings wiredSettings = runtimeSettings(settings, model, database.databaseId(), workspaces,
                    defaultImage, Map.of(AgentRole.EXECUTOR, executorCatalog, AgentRole.VERIFIER, verifierCatalog));
            SessionSandbox sessions = new SessionSandbox(sandbox, new ExecutorEnvironmentStore(database),
                    Duration.ofSeconds(Long.getLong("jadecode.sandbox.idleSeconds", 3600L)),
                    Long.getLong("jadecode.sandbox.retainedBytes", 2L * 1024 * 1024 * 1024), faultHook);
            sandboxCollector = Executors.newSingleThreadScheduledExecutor();
            sandboxCollector.scheduleWithFixedDelay(() -> {
                try {
                    sessions.collectIdle();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Exception failure) {
                    System.getLogger(StandardLocalService.class.getName()).log(System.Logger.Level.WARNING, "闲置容器回收失败",
                            failure);
                }
            }, 0, 30, java.util.concurrent.TimeUnit.SECONDS);
            EnvironmentStopper stopper = new EnvironmentStopper(sessions,
                    execution.stopAttemptTimeout(), execution.stopRetryDelays(),
                    EnvironmentStopper.Delayer::sleep);
            StandardContextAssembler assembler = new StandardContextAssembler(
                    database.historyReader(), database.contextSummaryStore(), configureInput);
            StandardContextCompactor compactor = new StandardContextCompactor(
                    database.historyReader(), database.contextSummaryStore(), modelCalls,
                    wiredSettings.modelOptions(), execution.summaryOutputTokens(), SUMMARY_INSTRUCTIONS,
                    contextLimits(execution, execution.summaryOutputTokens()), execution.retainedCompleteTurns());
            StandardVerificationCoordinator coordinator = new StandardVerificationCoordinator(
                    database.executionStore(), database.verificationStore(),
                    new FileSystemVerificationWorkspace(settings.verificationCopies(), databaseExclusions(settings)),
                    wiredSettings);
            StandardAgentLoop loop = new StandardAgentLoop(database.executionStore(),
                    database.toolAuthorizationStore(), modelCalls, assembler, compactor, contextTools, sessions,
                    new CodingToolAuthorizationPolicy(coding, wiredSettings.preapprovedShellCommands()), coding,
                    coding, stopper, wiredSettings, database.verificationStore(),
                    executorMemory, taskTools, taskSettings, faultHook);
            StandardAgentRuntime runtime = new StandardAgentRuntime(database.executionStore(),
                    database.toolAuthorizationStore(), loop, stopper, coordinator, database.verificationStore(),
                    wiredSettings, maintainer, runtimeExecutor, faultHook);
            updates = new StandardSessionUpdates(database.historyReader(), database.executionStore(),
                    runtime::addUpdateListener);
            webServer = new LocalWebServer(new StandardSessionApi(database.executionStore(), database.taskStore(),
                    database.toolAuthorizationStore(), database.historyReader(), database.verificationStore(),
                    runtime, sessions::reset, sessions::stopRevoked), updates);
            maintainer.recoverPendingMaintenance();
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
        failure = shutdown(sandboxCollector, "容器回收器", failure);
        sandboxCollector = null;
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
        if (lifecycleLock != null) {
            try {
                lifecycleLock.close();
            } catch (IOException problem) {
                failure = append(failure, problem);
            }
            lifecycleLock = null;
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
        return List.of(database, settings.stateDirectory().resolve("sandbox.lock").toAbsolutePath().normalize(),
                Path.of(database + "-wal"), Path.of(database + "-shm"),
                Path.of(database + "-journal"));
    }
}
