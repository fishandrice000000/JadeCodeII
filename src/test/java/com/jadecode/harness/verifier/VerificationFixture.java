package com.jadecode.harness.verifier;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.model.ModelCalls;
import com.jadecode.harness.FaultHook;
import com.jadecode.harness.fixture.TaskTestSupport;
import com.jadecode.harness.fixture.TaskSessions;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.coding.tool.CodingToolAuthorizationPolicy;
import com.jadecode.coding.tool.StandardCodingTools;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.context.HarnessContextTools;
import com.jadecode.harness.context.StandardContextAssembler;
import com.jadecode.harness.context.StandardContextCompactor;
import com.jadecode.harness.fixture.RecordingSandbox;
import com.jadecode.harness.fixture.TestCatalogs;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.ScriptedModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.runtime.AgentRole;
import com.jadecode.harness.runtime.AgentRuntimeSettings;
import com.jadecode.harness.runtime.EnvironmentStopper;
import com.jadecode.harness.runtime.StandardAgentLoop;
import com.jadecode.harness.runtime.StandardAgentRuntime;
import com.jadecode.harness.runtime.WorkspaceExecution;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.DeliveryJudgement;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.SqliteExecutionStore;
import com.jadecode.harness.storage.SqliteHistoryReader;
import com.jadecode.harness.storage.SqliteVerificationStore;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 装配真实临时 SQLite、真实 Workspace 副本、固定模型脚本和可控 Sandbox 的验收设施。
 * SQLite 文件与副本根位于 Workspace 之外，副本复制时排除数据库及附属文件。
 */
final class VerificationFixture implements AutoCloseable {

    /** 构造工具参数使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 测试根目录。 */
    private final Path folder;

    /** 测试使用的真实 SQLite 文件。 */
    private final Path databaseFile;

    /** Executor 使用的原 Workspace。 */
    private final Path workspace;

    /** 验收副本根。 */
    private final Path copyRoot;

    /** 关闭时释放的执行器。 */
    private final ExecutorService pool;

    /** 真实 SQLite 数据库。 */
    private final SqliteDatabase database;

    /** 执行存储。 */
    private final SqliteExecutionStore store;

    /** 验收存储。 */
    private final SqliteVerificationStore verifications;

    /** 历史读取器。 */
    private final SqliteHistoryReader history;

    /** 可控 Sandbox。 */
    private final RecordingSandbox sandbox;

    /** 停止确认器。 */
    private final EnvironmentStopper stopper;

    /** 运行设置。 */
    private final AgentRuntimeSettings settings;

    /** 固定模型适配器。 */
    private final ScriptedModelAdapter adapter;

    /** 文件系统副本工作区。 */
    private final FileSystemVerificationWorkspace copyWorkspace;

    /** 交付与验收协调器。 */
    private final StandardVerificationCoordinator coordinator;

    /** 执行循环。 */
    private final StandardAgentLoop loop;

    /** Runtime。 */
    private final StandardAgentRuntime runtime;

    /**
     * 打开测试设施。
     *
     * @param folder 测试临时根目录
     * @param script 按请求 ID 键控的固定模型回复
     */
    VerificationFixture(Path folder, Map<String, List<AttemptResult>> script) {
        this(folder, script, List.of());
    }

    /**
     * 打开测试设施，并为原 Workspace 配置预授权 Shell 完整命令。
     *
     * @param folder 测试临时根目录
     * @param script 按请求 ID 键控的固定模型回复
     * @param preapprovedCommands 原 Workspace 预授权的完整 Shell 命令
     */
    VerificationFixture(Path folder, Map<String, List<AttemptResult>> script, List<String> preapprovedCommands) {
        this.folder = folder;
        this.databaseFile = folder.resolve("store.db");
        this.workspace = folder.resolve("workspace");
        this.copyRoot = folder.resolve("verifications");
        this.pool = Executors.newSingleThreadExecutor();
        try {
            Files.createDirectories(workspace);
            Files.createDirectories(workspace.resolve("cache"));
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建测试 Workspace", failure);
        }
        this.database = SqliteDatabase.open(databaseFile);
        this.store = database.executionStore();
        this.verifications = database.verificationStore();
        this.history = database.historyReader();
        this.sandbox = new RecordingSandbox();
        this.stopper = new EnvironmentStopper(sandbox, Duration.ofSeconds(2), List.of(Duration.ofMillis(1)),
                wait -> {
                });
        StandardCodingTools coding = new StandardCodingTools(3600);
        HarnessContextTools harness = new HarnessContextTools(history);
        List<ModelInput.ToolDefinition> verifierTools = new ArrayList<>(coding.definitions());
        verifierTools.addAll(harness.definitions());
        List<ModelInput.ToolDefinition> executorTools = new ArrayList<>(coding.definitions());
        executorTools.addAll(harness.definitions());
        ContextAssembler.Limits limits = new ContextAssembler.Limits(200000, 160000, 4000);
        ToolCatalog executorCatalog = TestCatalogs.executor(executorTools);
        Map<AgentRole, ToolCatalog> catalogs = Map.of(AgentRole.EXECUTOR, executorCatalog, AgentRole.VERIFIER,
                TestCatalogs.verifier(verifierTools));
        this.settings = new AgentRuntimeSettings(20, 2,
                new ExecutionModelOptions(
                        new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()),
                        "test-database", ExecutionModelOptions.uniformOutputLimits(512)),
                "在当前 Workspace 内处理用户请求。交付时调用 submit_verification。", limits, limits,
                100_000, "test-image",
                Map.of(workspace,
                        new WorkspaceExecution("test-image",
                                List.of(new Sandbox.CacheMount(workspace.resolve("cache"), "/cache")),
                                preapprovedCommands)),
                Duration.ofSeconds(30), 10, 0.5, "你是独立 Verifier，只检查副本中的代码、Diff、构建与测试证据。", catalogs);
        this.adapter = new ScriptedModelAdapter(script, text("已完成。"));
        StandardContextAssembler assembler = new StandardContextAssembler(history, database.contextSummaryStore());
        StandardContextCompactor compactor = new StandardContextCompactor(history, database.contextSummaryStore(),
                new ModelCalls(adapter, database.modelAttemptStore()), settings.modelOptions(), 128, "压缩上下文", limits,
                2);
        this.copyWorkspace = new FileSystemVerificationWorkspace(copyRoot,
                List.of(databaseFile, Path.of(databaseFile + "-wal"), Path.of(databaseFile + "-shm"),
                        Path.of(databaseFile + "-journal")));
        this.coordinator = new StandardVerificationCoordinator(store, verifications, history, copyWorkspace, settings);
        this.loop = new StandardAgentLoop(store, database.toolAuthorizationStore(),
                new ModelCalls(adapter, database.modelAttemptStore()), assembler, compactor,
                harness, sandbox, new CodingToolAuthorizationPolicy(coding, settings.preapprovedShellCommands()),
                coding, coding, stopper,
                settings, history, verifications, coordinator, TaskTestSupport.maintainer(),
                TaskTestSupport.tools(database),
                TaskTestSupport.DEFAULT_SETTINGS, FaultHook.NONE);
        this.runtime = new StandardAgentRuntime(store, database.toolAuthorizationStore(), loop, stopper, coordinator,
                verifications, settings, TaskTestSupport.maintainer(), pool, FaultHook.NONE);
    }

    Session createSession() {
        return TaskSessions.create(database, workspace);
    }

    String submit(Session session, String requestId, String body) {
        MessageAcceptance acceptance = runtime.submitMessage(session.id(), requestId, body);
        return ((MessageReceipt) acceptance).runId();
    }

    void awaitStatus(String runId, Run.Status status) {
        await(() -> store.findRun(runId).map(progress -> progress.run().status() == status).orElse(false));
    }

    void awaitVerification(String runId) {
        await(() -> store.findRun(runId).map(progress -> progress.run().phase().orElse(null) == Run.Phase.VERIFICATION)
                .orElse(false));
    }

    Session session(String sessionId) {
        return store.findSession(sessionId).orElseThrow();
    }

    Run run(String runId) {
        return store.findRun(runId).orElseThrow().run();
    }

    SqliteDatabase database() {
        return database;
    }

    SqliteExecutionStore store() {
        return store;
    }

    SqliteVerificationStore verifications() {
        return verifications;
    }

    SqliteHistoryReader history() {
        return history;
    }

    RecordingSandbox sandbox() {
        return sandbox;
    }

    AgentRuntimeSettings settings() {
        return settings;
    }

    StandardVerificationCoordinator coordinator() {
        return coordinator;
    }

    StandardAgentRuntime runtime() {
        return runtime;
    }

    FileSystemVerificationWorkspace copyWorkspace() {
        return copyWorkspace;
    }

    Path workspace() {
        return workspace;
    }

    Path copyRoot() {
        return copyRoot;
    }

    Path databaseFile() {
        return databaseFile;
    }

    /**
     * 直接写入一个带提交动作的 Executor 轮次，供受理与恢复测试构造断点。
     *
     * @param runId 目标 run ID
     * @param messageIds 本次纳入的用户消息 ID
     * @param turn 请求序号
     * @param submissionCallId 提交动作 ID
     * @param goal 交付目标
     * @return 提交动作的模型回复 ID
     */
    String seedExecutorSubmission(String runId, List<String> messageIds, long turn, String submissionCallId,
            String goal) {
        return seedExecutorSubmission(runId, messageIds, turn, submissionCallId, goal, true);
    }

    /**
     * 直接写入一个带提交动作的咨询 Executor 轮次，交付判定为不要求交付。
     *
     * @param runId 目标 run ID
     * @param messageIds 本次纳入的用户消息 ID
     * @param turn 请求序号
     * @param submissionCallId 提交动作 ID
     * @param goal 交付目标
     * @return 提交动作的模型回复 ID
     */
    String seedConsultationSubmission(String runId, List<String> messageIds, long turn, String submissionCallId,
            String goal) {
        return seedExecutorSubmission(runId, messageIds, turn, submissionCallId, goal, false);
    }

    /**
     * 直接写入一个带提交动作的 Executor 轮次，并按指定判定保存请求。
     *
     * @param runId 目标 run ID
     * @param messageIds 本次纳入的用户消息 ID
     * @param turn 请求序号
     * @param submissionCallId 提交动作 ID
     * @param goal 交付目标
     * @param required 本批消息是否要求交付
     * @return 提交动作的模型回复 ID
     */
    private String seedExecutorSubmission(String runId, List<String> messageIds, long turn,
            String submissionCallId, String goal, boolean required) {
        String requestId = "mr-" + runId + "-t" + turn;
        ModelInput input = new ModelInput(settings.modelOptions().base(), "固定输入", List.of(), List.of());
        store.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn, input),
                messageIds, Optional.of(new DeliveryJudgement(required, "测试交付要求", 1)), Optional.empty());
        Message message = new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("provider-submit", VerificationTools.SUBMIT_VERIFICATION,
                        deliveryArguments(goal))),
                Optional.empty());
        String replyId = "reply-" + runId + "-t" + turn;
        StoredModelReply reply = new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall(submissionCallId, replyId, 0)));
        ModelAttemptFixture.saveReply(database, reply, Optional.empty());
        return replyId;
    }

    /**
     * 直接写入一个带指定工具调用的 Executor 轮次，供错误动作恢复测试构造断点。
     *
     * @param runId 目标 run ID
     * @param messageIds 本次纳入的用户消息 ID
     * @param turn 请求序号
     * @param callId 工具调用 ID
     * @param toolName 工具名
     * @param arguments 工具参数
     * @return 回复 ID
     */
    String seedExecutorTool(String runId, List<String> messageIds, long turn, String callId, String toolName,
            ObjectNode arguments) {
        String requestId = "mr-" + runId + "-t" + turn;
        ModelInput input = new ModelInput(settings.modelOptions().base(), "固定输入", List.of(), List.of());
        store.saveExecutorTurn(new ModelRequest(requestId, runId, Optional.empty(), turn, input),
                messageIds, Optional.empty(), Optional.empty());
        Message message = new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("provider-" + callId, toolName, arguments)), Optional.empty());
        String replyId = "reply-" + runId + "-t" + turn;
        ModelAttemptFixture.saveReply(database, new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall(callId, replyId, 0))), Optional.empty());
        return replyId;
    }

    /**
     * 直接写入一个带报告动作的 Verifier 轮次。
     *
     * @param runId 原 run ID
     * @param verificationId 验收 ID
     * @param turn 请求序号
     * @param reportCallId 报告动作 ID
     * @param passed 是否通过
     * @return 报告动作的回复 ID
     */
    String seedVerifierReport(String runId, String verificationId, long turn, String reportCallId, boolean passed) {
        return seedVerifierTool(runId, verificationId, turn, reportCallId,
                VerificationTools.SUBMIT_VERIFICATION_REPORT, reportArguments(passed));
    }

    /**
     * 直接写入一个带指定工具调用的 Verifier 轮次。
     *
     * @param runId 原 run ID
     * @param verificationId 验收 ID
     * @param turn 请求序号
     * @param callId 工具调用 ID
     * @param toolName 工具名
     * @param arguments 工具参数
     * @return 调用所属的回复 ID
     */
    String seedVerifierTool(String runId, String verificationId, long turn, String callId, String toolName,
            ObjectNode arguments) {
        String requestId = "vr-" + verificationId + "-t" + turn;
        ModelInput input = new ModelInput(settings.modelOptions().base(), "固定输入", List.of(), List.of());
        store.saveVerifierTurn(new ModelRequest(requestId, runId, Optional.of(verificationId), turn, input));

        Message message = new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("provider-" + callId, toolName, arguments)), Optional.empty());
        String replyId = "vreply-" + verificationId + "-t" + turn;
        StoredModelReply reply = new StoredModelReply(replyId, requestId, message,
                List.of(new ToolCall(callId, replyId, 0)));
        ModelAttemptFixture.saveReply(database, reply, Optional.empty());
        return replyId;
    }

    /**
     * 直接写入一个 Verifier 文本轮次，供压缩测试构造完整批次。
     *
     * @param runId 原 run ID
     * @param verificationId 验收 ID
     * @param turn 请求序号
     * @param text 助手正文
     */
    void seedVerifierText(String runId, String verificationId, long turn, String text) {
        String requestId = "vr-" + verificationId + "-t" + turn;
        ModelInput input = new ModelInput(settings.modelOptions().base(), "固定输入", List.of(), List.of());
        store.saveVerifierTurn(new ModelRequest(requestId, runId, Optional.of(verificationId), turn, input));

        ModelAttemptFixture.saveReply(database,
                new StoredModelReply("vreply-" + verificationId + "-t" + turn, requestId,
                        new Message(Message.Role.ASSISTANT, List.of(new TextBlock(text)), Optional.empty()), List.of()),
                Optional.empty());
    }

    /**
     * 登记 Verifier 使用的默认环境。
     *
     * @param runId 原 run ID
     * @param verification 验收记录
     * @return 已登记的 Sandbox 环境
     */
    Sandbox.Environment registerVerifierSandbox(String runId, VerificationRun verification) {
        Sandbox.Registration registration = new Sandbox.Registration("sb-" + verification.id(), runId,
                "exec-verifier", "jadecodeii-" + verification.id(), "test-image", Optional.empty());
        Sandbox.Environment environment = new Sandbox.Environment(registration, verification.copy().directory(),
                List.of(), List.of());
        store.saveSandboxRegistration(environment);
        return environment;
    }

    /**
     * 保存一次 Verifier 工具启动记录。
     *
     * @param callId 工具调用 ID
     * @param sandboxId Sandbox 登记 ID
     * @param attempt 尝试序号
     */
    void recordVerifierStart(String callId, String sandboxId, int attempt) {
        store.recordToolAttempt(new ToolAttempt(callId, Optional.of(sandboxId), attempt, Instant.now()));
    }

    void awaitMissing(Path path) {
        await(() -> !Files.exists(path));
    }

    @Override
    public void close() {
        pool.shutdownNow();
        try {
            pool.awaitTermination(20, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        stopper.close();
        database.close();
    }

    static Success toolReply(String toolName, ObjectNode arguments) {
        return new Success(new Message(Message.Role.ASSISTANT,
                List.of(new ToolCallBlock("provider-" + toolName, toolName, arguments)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    static Success decision(boolean required) {
        ObjectNode arguments = NODES.objectNode();
        arguments.put("requiresDelivery", required);
        arguments.put("reason", "测试判定");
        return toolReply(StandardDeliveryRequirementJudge.DECISION_TOOL, arguments);
    }

    /**
     * 构造同时包含判定工具调用和文本的回复，供验证纯文本不参与判定。
     *
     * @param arguments 判定工具参数
     * @param text 附带的文本正文
     * @return 同时含工具调用块和文本块的助手回复
     */
    static Success decisionWithText(ObjectNode arguments, String text) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(
                new ToolCallBlock("provider-decision", StandardDeliveryRequirementJudge.DECISION_TOOL, arguments),
                new TextBlock(text)), Optional.empty()), TokenUsage.UNKNOWN, Optional.empty());
    }

    static Success calls(ToolCallBlock... blocks) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(blocks), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    static Success text(String value) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(new TextBlock(value)), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
    }

    static Success submission(String goal) {
        return toolReply(VerificationTools.SUBMIT_VERIFICATION, deliveryArguments(goal));
    }

    static Success report(boolean passed) {
        return toolReply(VerificationTools.SUBMIT_VERIFICATION_REPORT, reportArguments(passed));
    }

    static ObjectNode deliveryArguments(String goal) {
        ObjectNode arguments = NODES.objectNode();
        arguments.put("goal", goal);
        arguments.putArray("acceptanceCriteria").add("实现目标且测试通过");
        return arguments;
    }

    static ObjectNode reportArguments(boolean passed) {
        ObjectNode arguments = NODES.objectNode();
        arguments.put("passed", passed);
        arguments.put("summary", passed ? "验收通过" : "验收未通过");
        arguments.putArray("evidence").add("单元测试通过");
        return arguments;
    }

    static ObjectNode pathArguments(String path) {
        ObjectNode arguments = NODES.objectNode();
        arguments.put("path", path);
        return arguments;
    }

    static ObjectNode shellArguments(String command) {
        ObjectNode arguments = NODES.objectNode();
        arguments.put("command", command);
        return arguments;
    }

    static ObjectNode writeArguments(String path, String content) {
        ObjectNode arguments = pathArguments(path);
        arguments.put("content", content);
        return arguments;
    }

    Path write(String relative, String content) {
        try {
            Path target = workspace.resolve(relative);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            return target;
        } catch (IOException failure) {
            throw new IllegalStateException("无法写入测试文件", failure);
        }
    }

    void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待条件超时");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断", interrupted);
            }
        }
    }
}
