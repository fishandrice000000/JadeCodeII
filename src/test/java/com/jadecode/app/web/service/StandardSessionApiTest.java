package com.jadecode.app.web.service;

import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.web.SessionApi.DecisionResult;
import com.jadecode.app.web.SessionApi.PendingApproval;
import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentRuntime;
import com.jadecode.harness.runtime.ToolAuthorizationStore;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.HistoryReader;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.SqliteDatabase;
import com.jadecode.harness.storage.StateConflictException;
import com.jadecode.harness.task.TaskStore;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.verifier.VerificationStore;
import com.jadecode.harness.verifier.VerificationStore.ReportCommit;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用真实临时 SQLite 和可控 Runtime 验证 HTTP 接入层组合的会话操作。
 * 覆盖 Workspace 归一化、Task 查询、消息受理、审批投影和验收报告存在性。
 */
class StandardSessionApiTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 验证 Workspace 真实路径、Session 创建、Task 摘要和详情读取。
     *
     * @throws Exception 创建临时目录或符号链接失败
     */
    @Test
    void createsCanonicalSessionAndReadsTaskViews() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Path link = folder.resolve("workspace-link");
        try {
            Files.createSymbolicLink(link, workspace);
        } catch (UnsupportedOperationException unsupported) {
            link = workspace;
        }
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            StandardSessionApi api = api(database, new StubVerificationStore(List.of()));
            Session created = api.createSession(link, new NewTask(new TaskDefinition("接入支付", List.of())));
            assertEquals(workspace.toRealPath(), created.workspace());
            assertEquals(List.of(created.taskId()), api.listTasks().stream().map(summary -> summary.taskId()).toList());
            assertTrue(api.findSession(created.id()).orElseThrow().mode() == Mode.NORMAL);

            TaskSnapshot latest = api.findTask(created.taskId()).orElseThrow();
            assertEquals("接入支付", latest.definition().goal());
            assertEquals(1, api.findTaskVersion(created.taskId(), 1).orElseThrow().version());
            assertEquals(1, api.readTaskChanges(created.taskId()).size());

            TaskSnapshot updated = api.updateTaskDefinition(created.taskId(),
                    new TaskDefinition("接入支付", List.of("不修改支付网关协议")));
            assertEquals(2, updated.version());
            assertEquals(2, api.findTask(created.taskId()).orElseThrow().version());
        }
    }

    /**
     * 验证相对路径、缺失路径和忙碌 Session 的模式切换。
     *
     * @throws Exception 创建临时目录失败
     */
    @Test
    void rejectsInvalidWorkspaceAndBusyModeSwitch() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            ExecutionStore store = database.executionStore();
            StandardSessionApi api = api(database, new StubVerificationStore(List.of()));
            assertThrows(IllegalArgumentException.class, () -> api.createSession(Path.of("relative"),
                    new NewTask(new TaskDefinition("目标", List.of()))));
            assertThrows(IllegalArgumentException.class, () -> api.createSession(folder.resolve("missing"),
                    new NewTask(new TaskDefinition("目标", List.of()))));

            Session session = api.createSession(workspace, new NewTask(new TaskDefinition("目标", List.of())));
            assertTrue(api.setSessionMode(session.id(), Mode.YOLO));
            MessageReceipt receipt = (MessageReceipt) api.submitMessage(session.id(), "request-1", "开始");
            assertTrue(store.findRun(receipt.runId()).isPresent());
            assertTrue(!api.setSessionMode(session.id(), Mode.NORMAL));
        }
    }

    /**
     * 验证消息受理、run 查询、History 快照和验收报告存在性。
     *
     * @throws Exception 创建临时目录失败
     */
    @Test
    void readsMessagesRunsHistoryAndReports() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            List<Evidence<VerificationReport>> reports = List.of(new Evidence<>(5,
                    new VerificationReport("verification-1", true, "通过", List.of("ok"))));
            StandardSessionApi api = api(database, new StubVerificationStore(reports));
            Session session = api.createSession(workspace, new NewTask(new TaskDefinition("目标", List.of())));
            MessageAcceptance acceptance = api.submitMessage(session.id(), "request-1", "修复测试");
            MessageReceipt receipt = assertInstanceOf(MessageReceipt.class, acceptance);
            assertEquals(Optional.of(Run.Status.QUEUED), api.findRun(receipt.runId()).map(Run::status));

            SessionHistory history = api.readHistory(session.id()).orElseThrow();
            assertEquals(1, history.messages().size());
            assertEquals(receipt.messageId(), history.messages().get(0).value().id());
            assertEquals(0, history.turns().size());

            var snapshot = api.readSnapshot(session.id()).orElseThrow();
            assertEquals(session.id(), snapshot.cursor().sessionId());
            assertTrue(snapshot.cursor().commitPosition() >= 1);
            assertEquals(1, api.readVerificationReports(receipt.runId()).size());
            assertThrows(NoSuchElementException.class, () -> api.readVerificationReports("run-missing"));
        }
    }

    /**
     * 验证待审批投影包含原命令，决定保存后返回相同工具信息。
     *
     * @throws Exception 创建临时目录或写入断点失败
     */
    @Test
    void projectsPendingApprovalAndSavesDecision() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("store.db"))) {
            StandardSessionApi api = api(database, new StubVerificationStore(List.of()));
            SharedExecutionScenario scenario = SharedExecutionScenario.create(workspace, "image");
            Session session = api.createSession(workspace, new NewTask(new TaskDefinition("目标", List.of())));
            MessageReceipt receipt = (MessageReceipt) api.submitMessage(session.id(), "request-1", "运行测试");
            ExecutionStore store = database.executionStore();
            assertEquals(ExecutionStore.StartResult.STARTED, store.tryStartRun(receipt.runId()));

            ModelRequest request = new ModelRequest("mr-1", receipt.runId(), Optional.empty(), 1,
                    scenario.modelProgress().request().input());
            store.saveExecutorTurn(request, List.of(receipt.messageId()), Optional.empty(), Optional.empty());
            ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("command", "make test");
            Message message = new Message(Message.Role.ASSISTANT,
                    List.of(new ContentBlock.ToolCallBlock("provider-1", "shell", arguments)), Optional.empty());
            ModelAttemptFixture.saveReply(database, new StoredModelReply("reply-1", "mr-1", message,
                    List.of(new ToolCall("call-1", "reply-1", 0))), Optional.empty());
            ToolAuthorizationStore authorizations = database.toolAuthorizationStore();
            authorizations.requestApproval("call-1", List.of());

            PendingApproval pending = api.findPendingApproval(receipt.runId()).orElseThrow();
            assertEquals("shell", pending.toolName());
            assertEquals("make test", pending.arguments().get("command").asText());

            DecisionResult approved = api.decideToolCall("call-1", Decision.APPROVED, Choice.DIRECTORY_ONCE);
            assertEquals(Decision.APPROVED, approved.decision());
            assertEquals("shell", approved.toolName());
            assertThrows(StateConflictException.class,
                    () -> api.decideToolCall("call-1", Decision.DENIED, Choice.DIRECTORY_ONCE));
        }
    }

    /**
     * 创建使用真实存储和可控 Runtime 的会话操作。
     *
     * @param database 临时数据库
     * @param verifications 验收报告替身
     * @return 会话操作
     */
    private static StandardSessionApi api(SqliteDatabase database, VerificationStore verifications) {
        ExecutionStore store = database.executionStore();
        ToolAuthorizationStore authorizations = database.toolAuthorizationStore();
        TaskStore tasks = database.taskStore();
        HistoryReader history = database.historyReader();
        return new StandardSessionApi(store, tasks, authorizations, history, verifications,
                new StubRuntime(store, authorizations), sessionId -> true, reg -> {
                });
    }

    /** 将消息受理、取消和审批决定交给真实存储的 Runtime 替身。 */
    private static final class StubRuntime implements AgentRuntime {

        /** 真实执行存储。 */
        private final ExecutionStore store;

        /** 真实授权存储。 */
        private final ToolAuthorizationStore authorizations;

        /**
         * 创建 Runtime 替身。
         *
         * @param store 执行存储
         * @param authorizations 授权存储
         */
        StubRuntime(ExecutionStore store, ToolAuthorizationStore authorizations) {
            this.store = store;
            this.authorizations = authorizations;
        }

        @Override
        public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
            return store.acceptUserMessage(sessionId, requestId, body, 8);
        }

        @Override
        public Optional<String> requestAbort(String runId, String reason) {
            return store.recordAbortIntent(runId, reason);
        }

        @Override
        public ToolAuthorizationStore.Approval decideToolCall(String toolCallId, Decision decision,
                Choice directoryChoice) {
            return authorizations.saveDecision(toolCallId, decision, directoryChoice);
        }

        @Override
        public void recoverAfterRestart() {
        }
    }

    /** 只提供固定报告列表的验收存储替身。 */
    private static final class StubVerificationStore implements VerificationStore {

        /** 固定报告列表。 */
        private final List<Evidence<VerificationReport>> reports;

        /**
         * 创建固定报告替身。
         *
         * @param reports 要返回的报告
         */
        StubVerificationStore(List<Evidence<VerificationReport>> reports) {
            this.reports = List.copyOf(reports);
        }

        @Override
        public Optional<VerificationRun> beginPreparation(VerificationRun candidate) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean acceptPrepared(String verificationId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean failCandidate(String runId, String replyId, String goalMessageId, String goal, String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void invalidatePreparation(String verificationId, String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<VerificationRun> findByReply(String replyId) {
            return Optional.empty();
        }

        @Override
        public Optional<VerificationRun> findActive(String runId) {
            return Optional.empty();
        }

        /** 不启动验收，供 API 用例使用。
         * @param verificationId 正式验收 ID
         */
        @Override
        public void markVerifierRunStarted(String verificationId) {
        }

        @Override
        public Optional<VerificationRun> findLatest(String runId) {
            return Optional.empty();
        }

        @Override
        public List<VerificationRun> listActive() {
            return List.of();
        }

        @Override
        public List<VerificationRun> listPendingCleanup() {
            return List.of();
        }

        @Override
        public void markActiveCleanupPending(String runId) {
        }

        @Override
        public void markCopyCleaned(String verificationId) {
        }

        @Override
        public List<ModelTurn> readHistory(String verificationId) {
            return List.of();
        }

        @Override
        public Optional<com.jadecode.harness.storage.ExecutionStore.ModelProgress> readLatestVerifierTurn(
                String verificationId) {
            return Optional.empty();
        }

        @Override
        public int countCommittedReplies(String verificationId) {
            return 0;
        }

        /**
         * 拒绝写入环境故障，此替身为 HTTP 查询提供预置报告。
         *
         * @param verificationId 验收 ID
         * @param summary 故障原因
         * @param evidence 故障证据
         * @return 报告提交结果
         */
        @Override
        public ReportCommit commitEnvironmentFailure(String verificationId, String summary, List<String> evidence) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ReportCommit commitReport(VerificationReport report, com.jadecode.harness.tool.ToolResult reportResult) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Evidence<VerificationReport>> readReports(String runId) {
            return reports;
        }
    }
}
