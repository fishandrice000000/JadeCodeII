package com.jadecode.harness.fixture;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.ContextSummaryStore;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.context.StandardContextCompactor;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.runtime.AgentLoop.StopReason;
import com.jadecode.harness.runtime.AgentRole;
import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.runtime.EnvironmentStopper;
import com.jadecode.harness.runtime.StandardAgentLoop;
import com.jadecode.harness.runtime.ToolAuthorizationPolicy;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.StartResult;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteHistoryReader;
import com.jadecode.harness.task.TaskMaintainer;
import com.jadecode.harness.task.TaskMaintenanceSettings;
import com.jadecode.harness.task.TaskTools;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * 用真实 SQLite、固定模型脚本和可控 Sandbox 驱动上下文组装的测试设施。
 * 设施按真实执行路径推进 run，因此测试断言的是保存到输入快照中的实际组装结果。
 * 摘要存储由调用方提供，模块验收可以先用独立替身，接入持久化后再换成 SQLite 实现。
 * {@link #reopen(ModelAdapter)} 在同一个数据库文件上重建执行实例，用于核对重启后的上下文重建。
 */
public final class ContextExecutionFixture implements AutoCloseable {

    /** 压缩摘要模型的固定请求参数。 */
    public static final ModelInput.Options SUMMARY_OPTIONS = new ModelInput.Options("scripted", "scripted-model",
            Optional.empty(), 64, Optional.empty());

    /** 压缩摘要使用的固定系统指令。 */
    public static final String SUMMARY_INSTRUCTIONS = "压缩下列会话历史。";

    /** 摘要请求使用的独立输出 token 上限。 */
    public static final int SUMMARY_OUTPUT_TOKENS = 256;

    /** 测试设施允许的 Shell 显式时限上限（秒）。 */
    public static final int MAX_SHELL_TIMEOUT_SECONDS = 600;

    /** 记录一次已启动 run 及其推进描述。 */
    public record StartedRun(Session session, Run run, Execution execution) {
    }

    /** 测试使用的数据库文件位置。 */
    private final Path databaseFile;

    /** 测试使用的 Workspace 目录。 */
    private final Path workspace;

    /** 上下文组装的窗口与片段限制，可由测试在中途替换后重建执行实例。 */
    private ContextAssembler.Limits limits;

    /** 压缩保留的完整 turn 数。 */
    private final int retainedCompleteTurns;

    /** 按数据库句柄创建摘要存储的工厂。 */
    private final Function<SqliteDatabase, ContextSummaryStore> summaryStores;

    /** 当前测试实例使用的模型适配器。 */
    private ModelAdapter adapter;

    /** 当前打开的数据库。 */
    private SqliteDatabase database;

    /** 当前使用的执行存储。 */
    private SqliteExecutionStore store;

    /** 当前使用的历史读取器。 */
    private SqliteHistoryReader history;

    /** 当前使用的摘要存储。 */
    private ContextSummaryStore summaries;

    /** 当前使用的可控 Sandbox。 */
    private RecordingSandbox sandbox;

    /** 当前使用的停止确认器。 */
    private EnvironmentStopper stopper;

    /** 当前使用的 Task 维护器。 */
    private TaskMaintainer taskMaintainer = TaskTestSupport.maintainer();

    /** 当前使用的 Task 配置。 */
    private TaskMaintenanceSettings taskSettings = TaskTestSupport.DEFAULT_SETTINGS;

    /** 当前使用的 Task 工具。 */
    private TaskTools taskTools;

    /** 由真实组装器组装的上下文。 */
    private StandardContextAssembler assembler;

    /** 在请求边界压缩已提交历史的压缩器。 */
    private StandardContextCompactor compactor;

    /** Harness 侧上下文工具。 */
    private HarnessContextTools harnessTools;

    /** 待验证的执行循环。 */
    private StandardAgentLoop loop;

    /** 执行循环使用的本地设置。 */
    private AgentRuntimeSettings settings;

    /** 当前会话，可在同一设施内继续受理消息。 */
    private Session session;

    /** 客户端请求 ID 的递增序号。 */
    private int clientRequests;

    /**
     * 打开测试设施。
     *
     * @param folder 测试专用的临时目录，数据库与 Workspace 位于其下
     * @param limits 上下文组装的窗口与片段限制
     * @param retainedCompleteTurns 压缩保留的完整 turn 数
     * @param summaryStores 按数据库句柄创建摘要存储的工厂
     * @param adapter 固定模型脚本适配器
     */
    public ContextExecutionFixture(Path folder, ContextAssembler.Limits limits, int retainedCompleteTurns,
            Function<SqliteDatabase, ContextSummaryStore> summaryStores, ModelAdapter adapter) {
        this.databaseFile = folder.resolve("store.db");
        this.workspace = folder.resolve("workspace");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.retainedCompleteTurns = retainedCompleteTurns;
        this.summaryStores = Objects.requireNonNull(summaryStores, "summaryStores");
        open(adapter);
    }

    /**
     * 在当前数据库上重建执行实例，模拟服务重启后的恢复。数据库文件内容保持不变。
     *
     * @param newAdapter 重启后使用的模型脚本适配器
     */
    public void reopen(ModelAdapter newAdapter) {
        Objects.requireNonNull(newAdapter, "newAdapter");
        stopper.close();
        database.close();
        String sessionId = session == null ? null : session.id();
        open(newAdapter);
        if (sessionId != null) {
            session = store.findSession(sessionId)
                    .orElseThrow(() -> new NoSuchElementException("Session " + sessionId));
        }
    }

    /**
     * 打开数据库并装配执行循环。
     *
     * @param scriptedAdapter 本次执行使用的模型适配器
     */
    private void open(ModelAdapter scriptedAdapter) {
        adapter = Objects.requireNonNull(scriptedAdapter, "scriptedAdapter");
        database = SqliteDatabase.open(databaseFile);
        store = database.executionStore();
        history = database.historyReader();
        summaries = summaryStores.apply(database);
        sandbox = new RecordingSandbox();
        stopper = new EnvironmentStopper(sandbox, Duration.ofSeconds(5), List.of(Duration.ofMillis(1)), wait -> {
        });
        buildRuntime();
    }

    /**
     * 按当前限制与适配器装配组装器、压缩器、工具、设置和执行循环。
     */
    private void buildRuntime() {
        assembler = new StandardContextAssembler(history, summaries);
        compactor = new StandardContextCompactor(history, summaries,
                new ModelCalls(adapter, database.modelAttemptStore()),
                new ExecutionModelOptions(SUMMARY_OPTIONS, "test-database",
                        ExecutionModelOptions.uniformOutputLimits(SUMMARY_OPTIONS.maxOutputTokens())),
                SUMMARY_OUTPUT_TOKENS,
                SUMMARY_INSTRUCTIONS, limits, retainedCompleteTurns);
        harnessTools = new HarnessContextTools(history);
        taskTools = new TaskTools(database.taskStore(), taskMaintainer);
        StandardCodingTools codingTools = new StandardCodingTools(MAX_SHELL_TIMEOUT_SECONDS);
        List<ModelInput.ToolDefinition> tools = new ArrayList<>(codingTools.definitions());
        tools.addAll(harnessTools.definitions());
        tools.addAll(taskTools.definitions());
        settings = new AgentRuntimeSettings(8, 2, new ExecutionModelOptions(SUMMARY_OPTIONS, "test-database",
                ExecutionModelOptions.uniformOutputLimits(SUMMARY_OPTIONS.maxOutputTokens())),
                "在当前 Workspace 内处理用户请求。",
                limits, limits,
                100_000, "test-image", Map.of(), Duration.ofSeconds(30), 10, 0.5,
                "独立 Verifier。", Map.of(AgentRole.EXECUTOR, TestCatalogs.executor(List.copyOf(tools)),
                        AgentRole.VERIFIER, TestCatalogs.verifier(List.copyOf(tools))));
        loop = new StandardAgentLoop(store, database.toolAuthorizationStore(),
                new ModelCalls(new DeliveryDecisionAdapter(adapter), database.modelAttemptStore()),
                assembler, compactor,
                harnessTools, sandbox, (block, mode, workspace) -> new ToolAuthorizationPolicy.Execute(),
                codingTools, codingTools, stopper, settings, database.historyReader(),
                database.verificationStore(), new NoVerificationCoordinator(), taskMaintainer, taskTools,
                taskSettings, FaultHook.NONE);
    }

    /**
     * 更换模型适配器并在当前数据库上重建执行循环。
     *
     * @param newAdapter 新的模型适配器
     */
    public void useAdapter(ModelAdapter newAdapter) {
        this.adapter = Objects.requireNonNull(newAdapter, "newAdapter");
        buildRuntime();
    }

    /**
     * 更换 Task 维护器和配置并重建执行循环。
     *
     * @param maintainer Task 维护器
     * @param settings Task 等待与提炼配置
     */
    public void configureTask(TaskMaintainer maintainer, TaskMaintenanceSettings settings) {
        this.taskMaintainer = Objects.requireNonNull(maintainer, "maintainer");
        this.taskSettings = Objects.requireNonNull(settings, "settings");
        buildRuntime();
    }

    /**
     * 替换上下文限制并重建执行实例，用于按探针估算配置窗口后继续推进同一 run。
     *
     * @param newLimits 新的窗口与片段限制
     */
    public void applyLimits(ContextAssembler.Limits newLimits) {
        this.limits = Objects.requireNonNull(newLimits, "newLimits");
        buildRuntime();
    }

    /**
     * 用指定的限制组装一次请求，供测试在保存快照前观察估算占用。
     *
     * @param execution 本次使用的执行描述
     * @param pending 本次可纳入的待处理消息
     * @param probeLimits 本次组装使用的限制
     * @return 组装结果与窗口状态
     */
    public ContextAssembler.Assembly estimate(Execution execution,
            List<com.jadecode.harness.session.SessionMessage> pending,
            ContextAssembler.Limits probeLimits) {
        return assembler.assemble(new ContextAssembler.Request(execution, settings.modelOptions().base(),
                settings.executorSystemInstructions(),
                settings.toolCatalog(AgentRole.EXECUTOR).definitions(), pending, Optional.empty(), probeLimits,
                Optional.empty()));
    }

    /**
     * 在设施内的会话中受理一条用户消息并启动后续 run。
     * 首个调用创建会话；会话仍有进行中的 run 时，该消息按追加消息处理，不产生新 run。
     *
     * @param body 用户消息正文
     * @param replyLimit Executor 回复额度
     * @return 本次启动的 run 及推进描述
     * @throws IllegalStateException 新 run 未能取得执行资格
     */
    public StartedRun startRun(String body, int replyLimit) {
        if (session == null) {
            session = TaskSessions.create(database, workspace);
        }
        MessageReceipt receipt = receipt(store.acceptUserMessage(session.id(), nextRequestId(), body, replyLimit));
        if (store.tryStartRun(receipt.runId()) != StartResult.STARTED) {
            throw new IllegalStateException("Run 未能启动: " + receipt.runId());
        }
        Run run = store.findRun(receipt.runId()).orElseThrow().run();
        return new StartedRun(session, run, execution(run.id(), replyLimit));
    }

    /**
     * 向当前会话中仍在进行或排队的 run 追加一条用户消息。
     *
     * @param body 用户消息正文
     * @return 消息 ID
     */
    public String appendUserMessage(String body) {
        requireSession();
        return receipt(store.acceptUserMessage(session.id(), nextRequestId(), body, 8)).messageId();
    }

    /**
     * 追加一条 Harness 生成的输入消息。
     *
     * @param runId 接收消息的 run ID
     * @param body 输入正文
     * @return 消息 ID
     */
    public String appendHarnessMessage(String runId, String body) {
        return store.appendHarnessMessage(runId, body).orElseThrow().id();
    }

    /**
     * 构造指定 run 的推进描述。
     *
     * @param runId run ID
     * @param replyLimit 本次推进使用的回复额度
     * @return 执行循环使用的描述
     */
    public Execution execution(String runId, int replyLimit) {
        requireSession();
        return new Execution(session.id(), runId, Optional.empty(), workspace, replyLimit, workspace,
                settings.toolCatalog(AgentRole.EXECUTOR));
    }

    /**
     * 推进指定 run 直到循环交出控制权。
     *
     * @param execution 本次推进使用的执行描述
     * @return 循环停止的原因
     * @throws InterruptedException 模型、工具或环境操作被中断
     */
    public StopReason advance(Execution execution) throws InterruptedException {
        return loop.run(execution, update -> {
        });
    }

    /**
     * 为一个仍在进行的 run 提交中止意图与中止终态。该 run 不得存在需要停止的已登记环境。
     *
     * @param runId 待中止的 run ID
     * @param reason 中止原因
     */
    public void abort(String runId, String reason) {
        store.recordAbortIntent(runId, reason);
        store.commitAbortedRun(runId);
    }

    /**
     * 按完成条件结束一个已经给出最终答复的 run。
     *
     * @param runId 待完成的 run ID
     */
    public void complete(String runId) {
        store.tryCompleteRun(runId);
    }

    /**
     * 读取下一个客户端请求 ID。
     *
     * @return 本设施内唯一的请求 ID
     */
    private String nextRequestId() {
        clientRequests += 1;
        return "request-" + clientRequests;
    }

    /**
     * 确认会话已创建。
     *
     * @throws IllegalStateException 尚未创建会话
     */
    private void requireSession() {
        if (session == null) {
            throw new IllegalStateException("尚未创建会话");
        }
    }

    /**
     * 提取受理回执，冲突或异常结果直接失败。
     *
     * @param acceptance 受理结果
     * @return 稳定回执
     */
    private static MessageReceipt receipt(MessageAcceptance acceptance) {
        if (acceptance instanceof MessageReceipt receipt) {
            return receipt;
        }
        throw new IllegalStateException("消息受理冲突");
    }

    /**
     * 读取当前会话。
     *
     * @return 已创建的会话
     */
    public Session session() {
        return requireSessionValue();
    }

    /**
     * 读取当前会话，未创建时抛出异常。
     *
     * @return 已创建的会话
     */
    private Session requireSessionValue() {
        requireSession();
        return session;
    }

    /**
     * 读取数据库句柄。
     *
     * @return 当前打开的数据库
     */
    public SqliteDatabase database() {
        return database;
    }

    /**
     * 返回供独立 SQL 验收读取的测试数据库路径。
     *
     * @return 当前 SQLite 文件
     */
    public Path databaseFile() {
        return databaseFile;
    }

    /**
     * 读取执行存储。
     *
     * @return 当前使用的执行存储
     */
    public SqliteExecutionStore store() {
        return store;
    }

    /**
     * 读取历史读取器。
     *
     * @return 当前使用的历史读取器
     */
    public SqliteHistoryReader history() {
        return history;
    }

    /**
     * 读取摘要存储。
     *
     * @return 当前使用的摘要存储
     */
    public ContextSummaryStore summaries() {
        return summaries;
    }

    /**
     * 读取可控 Sandbox。
     *
     * @return 当前使用的 Sandbox 替身
     */
    public RecordingSandbox sandbox() {
        return sandbox;
    }

    /**
     * 读取上下文组装器。
     *
     * @return 当前使用的组装器
     */
    public StandardContextAssembler assembler() {
        return assembler;
    }

    /**
     * 读取上下文压缩器。
     *
     * @return 当前使用的压缩器
     */
    public StandardContextCompactor compactor() {
        return compactor;
    }

    /**
     * 读取 Harness 侧上下文工具。
     *
     * @return 当前使用的工具集
     */
    public HarnessContextTools harnessTools() {
        return harnessTools;
    }

    /**
     * 读取执行循环使用的设置。
     *
     * @return 当前设置
     */
    public AgentRuntimeSettings settings() {
        return settings;
    }

    /**
     * 读取 Workspace 目录。
     *
     * @return 测试使用的工作目录
     */
    public Path workspace() {
        return workspace;
    }

    /**
     * 读取模型适配器。
     *
     * @return 当前使用的适配器
     */
    public ModelAdapter adapter() {
        return adapter;
    }

    /**
     * 读取压缩保留的完整 turn 数。
     *
     * @return 本设施配置的保留数
     */
    public int retainedCompleteTurns() {
        return retainedCompleteTurns;
    }

    /**
     * 关闭停止确认器与数据库。
     */
    @Override
    public void close() {
        stopper.close();
        database.close();
    }

    /**
     * 读取本次测试使用的窗口限制。
     *
     * @return 上下文组装限制
     */
    public ContextAssembler.Limits limits() {
        return limits;
    }
}
