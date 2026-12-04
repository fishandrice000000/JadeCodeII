package com.jadecode.app.web.service;

import com.jadecode.app.web.SessionApi;
import com.jadecode.harness.runtime.AgentRuntime;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Approval;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.runtime.ToolAuthorizationStore;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.RunProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolCallDetails;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 使用已提交的 SQLite 记录和 Runtime 实现 HTTP 接入层调用的会话操作。
 * 创建 Session 前把 Workspace 解析为绝对真实路径，其余写入直接交给对应存储和 Runtime。
 * 查询只读取已提交视图，审批展示按持久 Tool Call ID 补齐工具名与参数。
 */
public final class StandardSessionApi implements SessionApi {

    /** 提供会话、run、消息和工具调用的持久读取。 */
    private final ExecutionStore store;

    /** 提供 Task、Session 归属、版本和变更记录。 */
    private final TaskStore tasks;

    /** 保存并读取授权模式和逐次授权。 */
    private final ToolAuthorizationStore authorizations;

    /** 读取 History 和游标快照。 */
    private final HistoryReader history;

    /** 读取独立验收报告。 */
    private final VerificationStore verifications;

    /** 受理消息、取消 run 和保存审批决定。 */
    private final AgentRuntime runtime;
    /** 已停容器的重置入口。 */
    private final SandboxReset reset;
    /** 撤销目录权限后的停机入口。 */
    private final StopDirectoryUse stopUse;

    /** {@inheritDoc} */
    @Override
    public List<ExternalWorkspaceStore.Grant> directoryGrants(String task) {
        findTask(task).orElseThrow();
        return authorizations.externalWorkspaces().grants(task);
    }

    /** {@inheritDoc} */
    @Override
    public void revokeDirectory(String task, String grant) throws java.io.IOException {
        for (var reg : authorizations.externalWorkspaces().revoke(task, grant))
            stopUse.stop(reg);
    }

    /**
     * 创建组合现有持久化与 Runtime 的会话操作。
     *
     * @param store 执行存储
     * @param tasks Task 存储
     * @param authorizations 授权存储
     * @param history 历史读取器
     * @param verifications 验收存储
     * @param stopUse 撤销目录授权时的停止入口
     * @param reset 已停环境的重置操作
     * @param runtime Agent Runtime
     */
    public StandardSessionApi(ExecutionStore store, TaskStore tasks, ToolAuthorizationStore authorizations,
            HistoryReader history, VerificationStore verifications, AgentRuntime runtime, SandboxReset reset,
            StopDirectoryUse stopUse) {
        this.stopUse = Objects.requireNonNull(stopUse);
        this.reset = Objects.requireNonNull(reset, "reset");
        this.store = Objects.requireNonNull(store, "store");
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.authorizations = Objects.requireNonNull(authorizations, "authorizations");
        this.history = Objects.requireNonNull(history, "history");
        this.verifications = Objects.requireNonNull(verifications, "verifications");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /** {@inheritDoc} */
    @Override
    public boolean resetSandbox(String sessionId) throws java.io.IOException {
        return reset.reset(sessionId);
    }

    /**
     * 创建使用指定 Workspace 并绑定 Task 的会话。
     * Workspace 必须是已存在、可读写的绝对目录；符号链接按目标真实路径保存。
     *
     * @param workspace 会话使用的有效 Workspace 目录
     * @param task 创建会话时选定的已有 Task 或新定义
     * @return 已提交的会话
     * @throws NoSuchElementException 所选已有 Task 不存在
     * @throws IllegalArgumentException Workspace 不是绝对路径、不存在、不是目录或不可读写
     */
    @Override
    public Session createSession(Path workspace, BindingTarget task) {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(task, "task");
        if (!workspace.isAbsolute()) {
            throw new IllegalArgumentException("Workspace 必须是绝对路径: " + workspace);
        }
        Path real;
        try {
            real = workspace.toRealPath();
        } catch (IOException failure) {
            throw new IllegalArgumentException("Workspace 无法解析为真实路径: " + workspace, failure);
        }
        if (!Files.isDirectory(real) || !Files.isReadable(real) || !Files.isWritable(real)) {
            throw new IllegalArgumentException("Workspace 必须是可读写的目录: " + real);
        }
        return tasks.createSession(real, task);
    }

    /**
     * 列出已有会话。
     *
     * @return 按会话 ID 升序排列的会话
     */
    @Override
    public List<Session> listSessions() {
        return store.listSessions();
    }

    /**
     * 按创建顺序列出当前 Task 摘要。
     *
     * @return Task 摘要列表
     */
    @Override
    public List<TaskSummary> listTasks() {
        return tasks.listSummaries();
    }

    /**
     * 查询打开会话所需的详情和当前模式。
     *
     * @param sessionId 会话 ID
     * @return 会话详情，找不到会话或模式时为空
     */
    @Override
    public Optional<SessionDetails> findSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return store.findSession(sessionId).flatMap(session -> authorizations.readSessionMode(sessionId)
                .map(mode -> new SessionDetails(session, mode)));
    }

    /**
     * 受理用户消息并把执行交给 Runtime。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端请求 ID
     * @param body 消息正文
     * @return 持久回执或请求 ID 冲突
     */
    @Override
    public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
        return runtime.submitMessage(sessionId, requestId, body);
    }

    /**
     * 查询 run 当前状态。
     *
     * @param runId run ID
     * @return 已提交 run，找不到时为空
     */
    @Override
    public Optional<Run> findRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        return store.findRun(runId).map(RunProgress::run);
    }

    /**
     * 读取会话 History。
     *
     * @param sessionId 会话 ID
     * @return 已提交 History，找不到会话时为空
     */
    @Override
    public Optional<SessionHistory> readHistory(String sessionId) {
        return history.readHistory(sessionId);
    }

    /**
     * 读取会话快照。
     *
     * @param sessionId 会话 ID
     * @return 一致快照，找不到会话时为空
     */
    @Override
    public Optional<HistorySnapshot> readSnapshot(String sessionId) {
        return history.readSnapshot(sessionId);
    }

    /**
     * 读取 run 的独立验收报告。
     *
     * @param runId run ID
     * @return 按提交顺序排列的报告
     * @throws NoSuchElementException run 不存在
     */
    @Override
    public List<Evidence<VerificationReport>> readVerificationReports(String runId) {
        Objects.requireNonNull(runId, "runId");
        if (store.findRun(runId).isEmpty()) {
            throw new NoSuchElementException("Run " + runId);
        }
        return verifications.readReports(runId);
    }

    /**
     * 登记 run 的中止意图。
     *
     * @param runId run ID
     * @param reason 中止原因
     * @return 已登记时返回首次有效原因，run 已终结时为空
     */
    @Override
    public Optional<String> requestAbort(String runId, String reason) {
        return runtime.requestAbort(runId, reason);
    }

    /**
     * 查询并补齐 run 当前的待审批项。
     *
     * @param runId run ID
     * @return 待审批投影，没有可处理请求时为空
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException 授权请求已提交但原调用无法还原
     */
    @Override
    public Optional<PendingApproval> findPendingApproval(String runId) {
        Objects.requireNonNull(runId, "runId");
        Optional<Approval> approval = authorizations.findPendingApproval(runId);
        if (approval.isEmpty()) {
            return Optional.empty();
        }
        Approval value = approval.orElseThrow();
        ToolCallDetails details = requireToolCall(value.toolCallId());
        return Optional.of(new PendingApproval(value.toolCallId(), value.runId(), details.verificationId(),
                details.toolName(), details.arguments(), value.networkTargets(),
                authorizations.externalWorkspaces().request(value.toolCallId()).orElse(null)));
    }

    /**
     * 保存审批决定并返回补齐后的展示信息。
     *
     * @param toolCallId 原 Tool Call ID
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 批准或拒绝
     * @return 已提交决定
     * @throws NoSuchElementException 原调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或所属 run 正在中止或已经终结
     */
    @Override
    public DecisionResult decideToolCall(String toolCallId, Decision decision, Choice directoryChoice) {
        Approval approval = runtime.decideToolCall(toolCallId, decision, directoryChoice);
        ToolCallDetails details = requireToolCall(approval.toolCallId());
        return new DecisionResult(approval.toolCallId(), approval.runId(), details.verificationId(),
                details.toolName(), approval.networkTargets(), approval.decision().orElse(decision));
    }

    /**
     * 发布 Task 共享目标和约束。
     *
     * @param taskId Task ID
     * @param definition 新定义
     * @return 已发布版本
     */
    @Override
    public TaskSnapshot updateTaskDefinition(String taskId, TaskDefinition definition) {
        return tasks.updateDefinition(taskId, definition);
    }

    /**
     * 读取 Task 最新快照。
     *
     * @param taskId Task ID
     * @return 最新快照，Task 不存在时为空
     */
    @Override
    public Optional<TaskSnapshot> findTask(String taskId) {
        return tasks.findLatest(taskId);
    }

    /**
     * 读取 Task 指定版本快照。
     *
     * @param taskId Task ID
     * @param version 版本号
     * @return 指定版本快照，Task 或版本不存在时为空
     * @throws IllegalArgumentException 版本号小于一
     */
    @Override
    public Optional<TaskSnapshot> findTaskVersion(String taskId, long version) {
        if (version < 1) {
            throw new IllegalArgumentException("Task 版本号必须大于零");
        }
        return tasks.findVersion(taskId, version);
    }

    /**
     * 读取 Task 变更记录。
     *
     * @param taskId Task ID
     * @return 已提交变更
     * @throws NoSuchElementException Task 不存在
     */
    @Override
    public List<VersionChange> readTaskChanges(String taskId) {
        return tasks.readChanges(taskId);
    }

    /**
     * 在 Session 空闲时切换 Shell 授权模式。
     *
     * @param sessionId 会话 ID
     * @param mode 目标模式
     * @return 已保存时为 true，Session 被占用时为 false
     */
    @Override
    public boolean setSessionMode(String sessionId, Mode mode) {
        return authorizations.setSessionMode(sessionId, mode);
    }

    /**
     * 读取原调用的展示信息，缺失时按内部状态异常处理。
     *
     * @param toolCallId 原 Tool Call ID
     * @return 原调用展示信息
     * @throws IllegalStateException 授权记录存在但原调用无法还原
     */
    private ToolCallDetails requireToolCall(String toolCallId) {
        return store.findToolCallDetails(toolCallId)
                .orElseThrow(() -> new IllegalStateException("授权请求缺少原调用: " + toolCallId));
    }
}
