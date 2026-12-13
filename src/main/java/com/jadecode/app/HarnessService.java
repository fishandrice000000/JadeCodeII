package com.jadecode.app;

import com.jadecode.app.web.http.LocalWebServer;
import com.jadecode.app.web.service.StandardSessionApi;
import com.jadecode.app.web.service.StandardSessionUpdates;
import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.coding.tool.StandardToolCatalogs;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.context.StandardContextCompactor;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelCalls.RequestPreparation;
import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.runtime.AgentRuntimeSettings.RoleSettings;
import com.jadecode.harness.runtime.EnvironmentStopper;
import com.jadecode.harness.runtime.SandboxToolExecutor;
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
import com.jadecode.harness.task.TaskMemoryView;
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
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

/**
 * 装配并持有本地 Harness 的运行时、存储和接入生命周期。
 * 使用同一状态目录中的 SQLite、真实 Docker Sandbox 和按次 Worker 创建 Agent Runtime，
 * 在开放 HTTP 前绑定模型来源并完成启动恢复。关闭时先停止接入，再中断并等待后台执行，
 * 最后关闭数据库；未结束的 run 保留持久断点供下一次启动恢复。
 */
public final class HarnessService implements LocalService {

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

    /** 调用入口选用的模型准备、记忆视图与压缩组件。 */
    private final Components components;

    /** 服务是否已经成功启动。 */
    private boolean started;

    /** 服务是否已经关闭。 */
    private boolean closed;

    /** 本次启动打开的数据库。 */
    private SqliteDatabase database;
    /** 同一数据库同时只允许一个服务进程变更其容器。关闭通道后释放锁。 */
    private FileChannel lifecycleLock;

    /** Web 入口。 */
    private LocalWebServer webServer;

    /** 实时更新组件。 */
    private StandardSessionUpdates updates;

    /** 承载 run 推进任务的执行器。 */
    private ExecutorService runtimeExecutor;

    /** 承载 Task 维护任务的执行器。 */
    private ExecutorService maintenanceExecutor;

    /** 在数据库关闭前执行真实的 Task 维护。 */
    private StandardTaskMaintainer maintainer;

    /** 定期回收已结束 Run 的闲置容器。 */
    private java.util.concurrent.ScheduledExecutorService sandboxCollector;

    /**
     * 创建服务装配；组件在开始恢复前全部就绪。
     *
     * @param faultHook 故障边界处理器，正式服务使用 {@link FaultHook#NONE}
     * @param components 服务启动使用的模型准备、Task 可见性和压缩组件
     */
    public HarnessService(FaultHook faultHook, Components components) {
        this.faultHook = Objects.requireNonNull(faultHook, "faultHook");
        this.components = Objects.requireNonNull(components, "components");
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
        return start(settings, new DockerSandbox());
    }

    /**
     * 使用指定 Docker 组件装配本地服务。安排 Task 补扫和 Run 恢复后再启动 HTTP。
     *
     * @param settings 本次服务的本地设置
     * @param sandbox 解析镜像身份并创建和执行 Worker 容器的 Docker 组件
     * @return 服务实际监听的本地 HTTP 地址
     * @throws IOException 初始化失败、启动恢复被中断或模型来源与未结束 run 冲突
     * @throws IllegalArgumentException 模型设置、Workspace 路径或工具配置无效
     * @throws IllegalStateException 此服务实例已经启动或已经关闭
     */
    public synchronized URI start(Settings settings, DockerSandbox sandbox) throws IOException {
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
            ServiceModel model = ServiceModel.create(settings.modelSource());
            String defaultImage = sandbox.resolveImageIdentity(settings.defaultSandboxImage());
            Map<Path, WorkspaceExecution> workspaces = resolveWorkspaceImages(
                    normalizeWorkspaces(settings.workspaces()), sandbox);
            runtimeExecutor = Executors.newVirtualThreadPerTaskExecutor();
            maintenanceExecutor = Executors.newVirtualThreadPerTaskExecutor();
            openState(settings, model);
            StandardCodingTools coding = new StandardCodingTools(execution.maxShellTimeoutSeconds());
            HarnessContextTools contextTools = new HarnessContextTools(database.historyReader());
            ModelBudgets budgets = ModelBudgets.forSettings(settings);
            TaskMaintenanceSettings taskSettings = taskSettings(model, execution, settings.taskMaintenance(), budgets);
            ModelCalls modelCalls = new ModelCalls(model.adapter(), database.modelAttemptStore(),
                    components.requestPreparation());
            maintainer = taskMaintainer(database, modelCalls, taskSettings);
            TaskTools taskTools = new TaskTools(database.taskStore(), maintainer, components.taskMemory());
            ToolCatalog executorCatalog = StandardToolCatalogs.executor(coding, contextTools, taskTools);
            ToolCatalog verifierCatalog = StandardToolCatalogs.verifier(coding, contextTools);
            AgentRuntimeSettings wiredSettings = runtimeSettings(settings, model, database.databaseId(), workspaces,
                    defaultImage, budgets, executorCatalog, verifierCatalog);
            SessionSandbox sessions = new SessionSandbox(sandbox, new ExecutorEnvironmentStore(database),
                    Duration.ofSeconds(Long.getLong("jadecode.sandbox.idleSeconds", 3600L)),
                    Long.getLong("jadecode.sandbox.retainedBytes", 2L * 1024 * 1024 * 1024), faultHook);
            scheduleSandboxCollection(sessions);
            EnvironmentStopper stopper = new EnvironmentStopper(sessions,
                    execution.stopAttemptTimeout(), execution.stopRetryDelays(),
                    EnvironmentStopper.Delayer::sleep);
            StandardContextAssembler assembler = new StandardContextAssembler(
                    database.historyReader(), database.contextSummaryStore(), components.taskMemory());
            ModelBudgets.RequestBudget compaction = budgets.compaction();
            int summaryWindow = compaction.inputWindowTokens();
            // 摘要请求只用输入窗口和片段字符额度，不对摘要输入再触发压缩。
            ContextAssembler.Limits summaryLimits = new ContextAssembler.Limits(summaryWindow, summaryWindow,
                    execution.toolResultExcerptChars());
            IntFunction<ContextCompactor> compactorFactory = retained -> new StandardContextCompactor(
                    database.historyReader(), database.contextSummaryStore(), modelCalls,
                    compaction.maxOutputTokens(), SUMMARY_INSTRUCTIONS,
                    summaryLimits, retained);
            ContextCompactor compactor = components.contextCompactor().create(compactorFactory,
                    execution.retainedCompleteTurns());
            StandardVerificationCoordinator coordinator = new StandardVerificationCoordinator(
                    database.executionStore(), database.verificationStore(),
                    new FileSystemVerificationWorkspace(settings.verificationCopies(), databaseExclusions(settings)),
                    execution.verifierReplyLimit());
            var executionStore = database.executionStore();
            SandboxToolExecutor sandboxTools = new SandboxToolExecutor(executionStore,
                    database.toolAuthorizationStore(), sessions,
                    new CodingToolAuthorizationPolicy(coding, wiredSettings.preapprovedShellCommands()), coding,
                    coding, stopper, wiredSettings::workspaceExecution, wiredSettings.toolTimeout(), faultHook);
            StandardAgentLoop loop = new StandardAgentLoop(executionStore, modelCalls, assembler, compactor,
                    contextTools, sandboxTools, stopper, wiredSettings.modelRetryLimit(), database.verificationStore(),
                    maintainer, taskTools, taskSettings.contextWait(), components.taskMemory());
            StandardAgentRuntime runtime = new StandardAgentRuntime(database.executionStore(),
                    database.toolAuthorizationStore(), loop, stopper, coordinator, database.verificationStore(),
                    wiredSettings, maintainer, runtimeExecutor, faultHook);
            updates = new StandardSessionUpdates(database.historyReader(), database.executionStore(),
                    runtime::addUpdateListener);
            webServer = new LocalWebServer(new StandardSessionApi(database.executionStore(), database.taskStore(),
                    database.toolAuthorizationStore(), database.historyReader(), database.verificationStore(),
                    runtime, sessions::reset, sessions::stopRevoked), updates);
            // 先调度待办记忆维护，再恢复 Run；完成恢复安排后才开放 HTTP。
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
     * 取得状态目录锁后打开 SQLite，并为可恢复执行绑定当前模型来源。
     * 锁通道和数据库由服务持有，启动失败时沿用服务的关闭流程。
     *
     * @param settings 提供状态目录与数据库路径
     * @param model 当前选定的模型来源
     * @throws IOException 状态目录已经被占用、锁文件无法打开，或未结束执行已绑定其他模型来源
     */
    private void openState(Settings settings, ServiceModel model) throws IOException {
        lifecycleLock = FileChannel.open(settings.stateDirectory().resolve("sandbox.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lifecycleLock.tryLock() == null) {
                throw new IOException("状态目录已有活跃的 Harness");
            }
        } catch (OverlappingFileLockException occupied) {
            throw new IOException("状态目录已有活跃的 Harness", occupied);
        }
        database = SqliteDatabase.open(settings.databaseFile(), faultHook);
        try {
            database.bindModelSource(model.sourceId());
        } catch (IllegalStateException conflict) {
            throw new IOException("模型来源与未结束的 run 冲突", conflict);
        }
    }

    /**
     * 启动服务持有的容器回收执行器，首次立即调度，随后在每次检查结束 30 秒后再次调度。
     *
     * @param sessions 管理 Session 容器生命周期的 Sandbox
     */
    private void scheduleSandboxCollection(SessionSandbox sessions) {
        sandboxCollector = Executors.newSingleThreadScheduledExecutor();
        sandboxCollector.scheduleWithFixedDelay(() -> {
            try {
                sessions.collectIdle();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                System.getLogger(HarnessService.class.getName()).log(System.Logger.Level.WARNING,
                        "闲置容器回收失败", failure);
            }
        }, 0, 30, TimeUnit.SECONDS);
    }

    /**
     * 停止接入、容器回收及 Run 推进，并等待已派发的任务退出。Task 维护与 SQLite 暂时保留。
     *
     * @param timeout 总等待时间
     * @throws IOException 接入、容器回收或 Run 线程未在时限内退出
     * @throws InterruptedException 等待后台线程时被中断
     * @throws IllegalStateException 服务没有进入运行状态
     */
    public synchronized void stopWork(Duration timeout) throws IOException, InterruptedException {
        if (!started || closed) {
            throw new IllegalStateException("服务未运行");
        }
        long start = System.nanoTime();
        if (!webServer.stopAndAwait(remaining(timeout, start))) {
            throw new IOException("HTTP 请求未退出");
        }
        var executions = database.executionStore();
        if (!executions.listQueuedRuns().isEmpty() || !executions.listRecoverableRuns().isEmpty()) {
            throw new IOException("还有已经受理但未终结的 Run");
        }
        updates.close();
        sandboxCollector.shutdownNow();
        if (!sandboxCollector.awaitTermination(remaining(timeout, start).toNanos(), TimeUnit.NANOSECONDS)) {
            throw new IOException("容器回收器未退出");
        }
        runtimeExecutor.shutdown();
        if (!runtimeExecutor.awaitTermination(remaining(timeout, start).toNanos(), TimeUnit.NANOSECONDS)) {
            throw new IOException("Run 执行器未退出");
        }
    }

    /**
     * 请求指定 Task 追赶执行记录，或者等待已经派发的维护轮退出。
     *
     * @param taskIds 需要主动追赶的 Task，空列表只等待已有轮次
     * @param timeout 派发和等待的总时限
     * @return 已登记的维护轮及其合并后续轮全部退出时为真
     * @throws InterruptedException 等待维护轮退出时被中断
     * @throws IllegalStateException 服务没有进入运行状态
     */
    public synchronized boolean settleMaintenance(List<String> taskIds, Duration timeout) throws InterruptedException {
        if (!started || closed) {
            throw new IllegalStateException("服务未运行");
        }
        long start = System.nanoTime();
        taskIds.forEach(maintainer::maintain);
        return maintainer.awaitIdle(remaining(timeout, start));
    }

    /**
     * 将多次等待的总时限折算为当前剩余时间。
     *
     * @param timeout 原始等待时间
     * @param started 最初记录的单调时钟时刻
     * @return 非负的剩余等待时间
     */
    private static Duration remaining(Duration timeout, long started) {
        return Duration.ofNanos(Math.max(0, timeout.toNanos() - (System.nanoTime() - started)));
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
     * 组装 Runtime 配置，为 Executor 和 Verifier 分别组合角色指令、上下文限制、模型选项和工具目录。
     *
     * @param settings 服务设置
     * @param model 已创建的模型来源
     * @param databaseId 数据库持久身份
     * @param workspaces 已解析镜像的 Workspace 配置
     * @param defaultImage 已解析的默认镜像 ID
     * @param budgets 已展开的模型预算
     * @param executorCatalog Executor 的工具目录
     * @param verifierCatalog Verifier 的工具目录
     * @return 正式 Runtime 设置
     */
    private static AgentRuntimeSettings runtimeSettings(Settings settings, ServiceModel model, String databaseId,
            Map<Path, WorkspaceExecution> workspaces, String defaultImage, ModelBudgets budgets,
            ToolCatalog executorCatalog, ToolCatalog verifierCatalog) {
        ExecutionSettings execution = settings.execution();
        RoleSettings executor = new RoleSettings(EXECUTOR_INSTRUCTIONS, budgets.executor().contextLimits(),
                new ExecutionModelOptions(model.options(budgets.executor().maxOutputTokens()), databaseId),
                executorCatalog);
        RoleSettings verifier = new RoleSettings(VERIFIER_INSTRUCTIONS, budgets.verifier().contextLimits(),
                new ExecutionModelOptions(model.options(budgets.verifier().maxOutputTokens()), databaseId),
                verifierCatalog);
        return new AgentRuntimeSettings(execution.executorReplyLimit(), execution.modelAttempts(), executor, verifier,
                defaultImage, workspaces, execution.toolTimeout());
    }

    /**
     * 为 Task 维护器展开提炼和整理的独立模型选项，并保留执行配置的单请求尝试上限。
     *
     * @param model 提供模型路由及思考档位的服务来源
     * @param execution 执行数值配置
     * @param maintenance Task 等待时间、材料和回执限制
     * @param budgets 已展开的五类模型预算，采用 Task 提炼及整理的结果
     * @return Task 维护配置
     */
    private static TaskMaintenanceSettings taskSettings(ServiceModel model, ExecutionSettings execution,
            TaskMaintenanceConfig maintenance, ModelBudgets budgets) {
        ModelBudgets.RequestBudget rollout = budgets.rollout();
        ModelBudgets.RequestBudget curator = budgets.curator();
        ExtractionSettings extraction = new ExtractionSettings(execution.modelAttempts(),
                rollout.inputWindowTokens(), maintenance.extractionToolResultExcerptChars(),
                maintenance.extractionExistingTopicBudgetTokens(), maintenance.extractionMaxSummaryItems(),
                EXTRACTION_INSTRUCTIONS, model.options(rollout.maxOutputTokens()));
        CurationSettings curation = new CurationSettings(maintenance.curationTurnLimit(), execution.modelAttempts(),
                curator.inputWindowTokens(), maintenance.curationToolCallLimit(), maintenance.curationReadChars(),
                maintenance.curationMaxEdits(), CURATION_INSTRUCTIONS, model.options(curator.maxOutputTokens()));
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

    /**
     * 选定同一套 Harness 使用的请求准备、记忆读取范围和上下文压缩组件。
     *
     * @param taskMemory Executor 的 Task 可见内容
     * @param contextCompactor 生成当前服务使用的压缩组件
     * @param requestPreparation 供应商适配器调用的准备方式
     */
    public record Components(TaskMemoryView taskMemory, CompactorFactory contextCompactor,
            RequestPreparation requestPreparation) {

        /** 正式服务使用已发布记忆、配置的压缩保留量和原始出站输入。 */
        public static final Components STANDARD = new Components(TaskMemoryView.PUBLISHED,
                IntFunction::apply, RequestPreparation.DIRECT);
    }

    /** 从使用同一持久化边界的标准压缩构造过程选定实例。 */
    @FunctionalInterface
    public interface CompactorFactory {

        /**
         * 选择标准构造过程的保留量，并可包装实际使用的压缩组件。
         *
         * @param standard 构造使用指定完整 Turn 保留量的组件
         * @param retainedCompleteTurns 服务配置要求保留的完整 Turn 数
         * @return 实际交给执行循环的组件
         */
        ContextCompactor create(IntFunction<ContextCompactor> standard, int retainedCompleteTurns);
    }
}
