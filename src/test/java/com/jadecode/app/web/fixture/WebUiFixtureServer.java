package com.jadecode.app.web.fixture;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.web.SessionApi;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.app.web.http.LocalWebServer;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.storage.RunTimelineEvents;
import com.jadecode.harness.storage.StateConflictException;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 启动 SPEC 08 浏览器验收使用的固定数据服务。
 * 服务使用真实的 LocalWebServer、HTTP JSON 和 SSE，但会话状态与提交日志保存在内存中，
 * 便于稳定展示排队、进行中、等待审批、中止、完成和验收报告。
 */
public final class WebUiFixtureServer {

    /** 默认 Web 端口。 */
    private static final int DEFAULT_PORT = 34567;

    /** 默认测试控制端口。 */
    private static final int DEFAULT_CONTROL_PORT = 34568;

    /** 工具类隐藏构造器。 */
    private WebUiFixtureServer() {
    }

    /**
     * 启动固定 Web 服务和测试控制服务，等待进程终止。
     *
     * @param args 可选的 Web 端口和控制端口
     * @throws Exception 启动或等待失败
     */
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        int controlPort = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_CONTROL_PORT;
        FixtureUpdates updates = new FixtureUpdates();
        FixtureApi api = new FixtureApi(updates);
        updates.configure(api::hasSession, api::simulateGap);
        LocalWebServer web = new LocalWebServer(api, updates);
        HttpServer control = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), controlPort), 0);
        control.createContext("/close-sse", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            updates.closeAllConnections();
            respond(exchange, 204);
        });
        control.createContext("/ping", exchange -> respond(exchange, 204));
        control.createContext("/gate-snapshot", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.gateSnapshot("session-1");
            respond(exchange, 204);
        });
        control.createContext("/release-snapshot", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.releaseSnapshot();
            respond(exchange, 204);
        });
        control.createContext("/defer-message-commit", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.deferNextMessageCommit();
            respond(exchange, 204);
        });
        control.createContext("/gate-mode", exchange -> {
            String sessionId = controlSession(exchange);
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST") || sessionId == null) {
                respond(exchange, 400);
                return;
            }
            api.gateMode(sessionId);
            respond(exchange, 204);
        });
        control.createContext("/hold-mode", exchange -> {
            String sessionId = controlSession(exchange);
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST") || sessionId == null) {
                respond(exchange, 400);
                return;
            }
            api.holdModeBeforeApply(sessionId);
            respond(exchange, 204);
        });
        control.createContext("/release-mode", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.releaseMode();
            respond(exchange, 204);
        });
        control.createContext("/conflict-next-mode", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.forceNextModeConflict();
            respond(exchange, 204);
        });
        control.createContext("/gate-details", exchange -> {
            String sessionId = controlSession(exchange);
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST") || sessionId == null) {
                respond(exchange, 400);
                return;
            }
            api.gateDetails(sessionId);
            respond(exchange, 204);
        });
        control.createContext("/release-details", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.releaseDetails();
            respond(exchange, 204);
        });
        control.createContext("/gate-message-response", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.gateNextMessageResponse();
            respond(exchange, 204);
        });
        control.createContext("/release-message-response", exchange -> {
            if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
                respond(exchange, 405);
                return;
            }
            api.releaseMessageResponse();
            respond(exchange, 204);
        });
        control.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        URI uri = web.start(port);
        control.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            control.stop(0);
            web.close();
            updates.close();
        }));
        System.out.println("READY " + uri);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 读取控制请求中的 Session 查询参数。
     *
     * @param exchange 当前控制交换
     * @return Session ID，没有该参数时为空
     */
    private static String controlSession(HttpExchange exchange) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (String part : query.split("&")) {
            int separator = part.indexOf('=');
            String key = separator >= 0 ? part.substring(0, separator) : part;
            if ("session".equals(key)) {
                return separator >= 0 ? part.substring(separator + 1) : "";
            }
        }
        return null;
    }

    /**
     * 写出简单控制响应。
     *
     * @param exchange 当前交换
     * @param status 状态码
     * @throws IOException 写出失败
     */
    private static void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    /** 固定数据服务和动作处理器。 */
    private static final class FixtureApi implements SessionApi {
        /** {@inheritDoc} */
        @Override
        public synchronized List<ExternalWorkspaceStore.Grant> directoryGrants(String task) {
            return grants.getOrDefault(task, List.of());
        }

        /** {@inheritDoc} */
        @Override
        public synchronized void revokeDirectory(String task, String grant) {
            grants.put(task, directoryGrants(task).stream().filter(value -> !value.id().equals(grant)).toList());
        }

        /** 浏览器夹具按 Task 保存演示授权。 */
        private final Map<String, List<ExternalWorkspaceStore.Grant>> grants = new HashMap<>();

        /** 提交日志和 SSE 连接。 */
        private final FixtureUpdates updates;

        /** 按创建顺序保存的 Session。 */
        private final Map<String, Session> sessions = new LinkedHashMap<>();

        /** 每个 Session 的授权模式。 */
        private final Map<String, Mode> modes = new HashMap<>();

        /** 每个 Session 的 run。 */
        private final Map<String, List<Run>> runs = new HashMap<>();

        /** 每个 Session 的消息。 */
        private final Map<String, List<Evidence<SessionMessage>>> messages = new HashMap<>();

        /** 每个 Session 的模型 turn。 */
        private final Map<String, List<ModelTurn>> turns = new HashMap<>();

        /** 每个 Session 当前的待审批项。 */
        private final Map<String, PendingApproval> pending = new HashMap<>();

        /** 每个 run 的已提交报告。 */
        private final Map<String, List<Evidence<VerificationReport>>> reports = new HashMap<>();

        /** 最新 Task 快照。 */
        private final Map<String, TaskSnapshot> latestTasks = new LinkedHashMap<>();

        /** 所有 Task 版本。 */
        private final Map<String, Map<Long, TaskSnapshot>> taskVersions = new HashMap<>();

        /** Task 变更记录。 */
        private final Map<String, List<VersionChange>> taskChanges = new HashMap<>();

        /** 每个 Session 的下一个 run 序号。 */
        private final Map<String, Long> nextRunNumber = new HashMap<>();

        /** 每个 Session 的下一个消息序号。 */
        private final Map<String, Long> nextMessageNumber = new HashMap<>();

        /** 全局下一个证据序号。 */
        private long nextEvidence = 100;

        /** 下一个新建 Task 的序号。 */
        private long nextTask = 3;

        /** 控制快照阻塞的锁。 */
        private final Object snapshotGateLock = new Object();

        /** 下一次要阻塞的快照 Session。 */
        private String gatedSnapshotSession;

        /** 阻塞快照响应的闩锁。 */
        private CountDownLatch snapshotGate;

        /** 是否推迟下一次消息提交。 */
        private boolean deferNextMessageCommit;

        /** 控制模式响应阻塞的锁。 */
        private final Object modeGateLock = new Object();

        /** 下一次要阻塞模式响应的 Session。 */
        private String gatedModeSession;

        /** 阻塞模式响应的闩锁。 */
        private CountDownLatch modeGate;

        /** 控制模式写入前阻塞的锁。 */
        private final Object modeApplyGateLock = new Object();

        /** 下一次要在写入前阻塞的 Session。 */
        private String gatedModeApplySession;

        /** 写入前阻塞模式切换的闩锁。 */
        private CountDownLatch modeApplyGate;

        /** 是否让下一次模式切换返回冲突。 */
        private boolean forceModeConflict;

        /** 控制详情响应阻塞的锁。 */
        private final Object detailsGateLock = new Object();

        /** 下一次要阻塞详情响应的 Session。 */
        private String gatedDetailsSession;

        /** 阻塞详情响应的闩锁。 */
        private CountDownLatch detailsGate;

        /** 控制消息响应阻塞的锁。 */
        private final Object messageGateLock = new Object();

        /** 是否阻塞下一次消息回执。 */
        private boolean gateNextMessageResponse;

        /** 阻塞消息回执的闩锁。 */
        private CountDownLatch messageGate;

        /**
         * 构造固定的三个 Session、Task、审批和报告。
         *
         * @param updates 提交日志和 SSE 连接
         */
        FixtureApi(FixtureUpdates updates) {
            this.updates = updates;
            seedTasks();
            Session active = new Session("session-1", Path.of("/work/checkout"), "task-1");
            Session idle = new Session("session-2", Path.of("/work/login"), "task-2");
            Session queued = new Session("session-3", Path.of("/work/queued"), "task-2");
            sessions.put(active.id(), active);
            sessions.put(idle.id(), idle);
            sessions.put(queued.id(), queued);
            modes.put(active.id(), Mode.NORMAL);
            modes.put(idle.id(), Mode.NORMAL);
            modes.put(queued.id(), Mode.NORMAL);

            Run completed = new Run("run-1", active.id(), 1, 1, Run.Status.COMPLETED,
                    Optional.of(Run.Phase.WORK), Optional.empty());
            Run aborted = new Run("run-2", active.id(), 2, 2, Run.Status.ABORTED,
                    Optional.of(Run.Phase.WORK), Optional.of("用户取消"));
            Run running = new Run("run-3", active.id(), 3, 3, Run.Status.RUNNING,
                    Optional.of(Run.Phase.WORK), Optional.of("等待授权决定"));
            Run queuedRun = new Run("run-4", queued.id(), 1, 4, Run.Status.QUEUED,
                    Optional.empty(), Optional.of("等待 Workspace"));
            runs.put(active.id(), new ArrayList<>(List.of(completed, aborted, running)));
            runs.put(idle.id(), new ArrayList<>());
            runs.put(queued.id(), new ArrayList<>(List.of(queuedRun)));

            nextEvidence = 1;
            messages.put(active.id(), new ArrayList<>(List.of(
                    evidence(new SessionMessage("message-1", active.id(), completed.id(), 1,
                            SessionMessage.Source.USER, "完成支付回调测试", Optional.of("request-1"),
                            Optional.of("mr-1"))),
                    evidence(new SessionMessage("message-2", active.id(), aborted.id(), 2,
                            SessionMessage.Source.USER, "再补一个测试", Optional.of("request-2"), Optional.empty())),
                    evidence(new SessionMessage("message-3", active.id(), running.id(), 3,
                            SessionMessage.Source.USER, "运行 make test", Optional.of("request-3"),
                            Optional.of("mr-2"))))));
            messages.put(idle.id(), new ArrayList<>());
            messages.put(queued.id(), new ArrayList<>(List.of(
                    evidence(new SessionMessage("message-4", queued.id(), queuedRun.id(), 1,
                            SessionMessage.Source.USER, "等待执行", Optional.of("request-4"), Optional.empty())))));

            ObjectNode shell = JsonNodeFactory.instance.objectNode().put("command", "make test");
            shell.putArray("networkTargets");
            Message replyMessage = new Message(Message.Role.ASSISTANT,
                    List.of(new ContentBlock.TextBlock("准备运行测试"),
                            new ContentBlock.ToolCallBlock("provider-shell", "shell", shell)),
                    Optional.empty());
            StoredModelReply reply = new StoredModelReply("reply-2", "mr-2", replyMessage,
                    List.of(new ToolCall("call-1", "reply-2", 1)));
            turns.put(active.id(), new ArrayList<>(List.of(
                    new ModelTurn(completed.id(), Optional.empty(), "mr-1", 1,
                            Optional.of(new Evidence<>(5, new StoredModelReply("reply-1", "mr-1",
                                    new Message(Message.Role.ASSISTANT,
                                            List.of(new ContentBlock.TextBlock("支付回调测试已完成")),
                                            Optional.empty()),
                                    List.of()))),
                            List.of()),
                    new ModelTurn(running.id(), Optional.empty(), "mr-2", 1, Optional.of(new Evidence<>(6, reply)),
                            List.of()))));
            turns.put(idle.id(), new ArrayList<>());
            turns.put(queued.id(), new ArrayList<>());

            pending.put(active.id(), new PendingApproval("call-1", running.id(), Optional.empty(), "shell", shell,
                    List.of(),
                    new ExternalWorkspaceStore.Request("/repos/platform/contracts", "/repos/platform", null)));
            reports.put(completed.id(), List.of(new Evidence<>(7,
                    new VerificationReport("verification-1", true, "支付回调测试通过",
                            List.of("npm test 退出码 0")))));
            reports.put(aborted.id(), List.of());
            reports.put(running.id(), List.of(new Evidence<>(8,
                    new VerificationReport("verification-2", false, "测试失败",
                            List.of("make test 退出码 1")))));

            nextRunNumber.put(active.id(), 4L);
            nextRunNumber.put(idle.id(), 0L);
            nextRunNumber.put(queued.id(), 2L);
            nextMessageNumber.put(active.id(), 4L);
            nextMessageNumber.put(idle.id(), 0L);
            nextMessageNumber.put(queued.id(), 2L);
            nextEvidence = 9;
        }

        /**
         * 初始化两个 Task、版本和变更记录。
         */
        private void seedTasks() {
            TaskDefinition taskOneV1 = new TaskDefinition("接入支付", List.of());
            TaskDefinition taskOneV2 = new TaskDefinition("接入支付", List.of("不修改支付网关协议"));
            TaskSnapshot oneV1 = new TaskSnapshot("task-1", 1, 1, taskOneV1, List.of(), List.of());
            TaskSnapshot oneV2 = new TaskSnapshot("task-1", 2, 2, taskOneV2,
                    List.of(new MemoryItem("接口约定", Scope.shared(), "核对公共接口时读",
                            "回调地址统一使用 /payments/callback", List.of(1L, 2L))),
                    List.of(new HistoryRange("session-1", 0, 4)));
            latestTasks.put("task-1", oneV2);
            taskVersions.put("task-1", new LinkedHashMap<>(Map.of(1L, oneV1, 2L, oneV2)));
            taskChanges.put("task-1", new ArrayList<>(List.of(
                    new VersionChange(1, "创建 Task", List.of(), List.of(), List.of(), List.of(), true, true),
                    new VersionChange(2, "用户更新共享目标与约束",
                            List.of(new HistoryRange("session-1", 0, 4)), List.of("rollout-1"), List.of(),
                            List.of(MemoryEdit.update("接口约定", Scope.shared(), "核对公共接口时读",
                                    "回调地址统一使用 /payments/callback", List.of(1L, 2L),
                                    List.of("rollout:rollout-1"))),
                            true, true))));

            TaskSnapshot twoV1 = new TaskSnapshot("task-2", 1, 1,
                    new TaskDefinition("修复登录", List.of("保留现有接口")), List.of(), List.of());
            latestTasks.put("task-2", twoV1);
            taskVersions.put("task-2", new LinkedHashMap<>(Map.of(1L, twoV1)));
            taskChanges.put("task-2", new ArrayList<>(List.of(
                    new VersionChange(1, "创建 Task", List.of(), List.of(), List.of(), List.of(), true, true))));
        }

        /**
         * 生成带证据序号的消息。
         *
         * @param message 消息
         * @return 证据包装
         */
        private Evidence<SessionMessage> evidence(SessionMessage message) {
            return new Evidence<>(nextEvidence++, message);
        }

        /**
         * 判断 Session 是否存在。
         *
         * @param sessionId Session ID
         * @return 存在时为 true
         */
        synchronized boolean hasSession(String sessionId) {
            return sessions.containsKey(sessionId);
        }

        /**
         * 在快照与订阅之间模拟一次已提交消息。
         *
         * @param sessionId Session ID
         */
        synchronized void simulateGap(String sessionId) {
            List<Run> sessionRuns = runs.get(sessionId);
            if (sessionRuns == null || sessionRuns.isEmpty()) {
                return;
            }
            Run last = sessionRuns.getLast();
            SessionMessage gap = new SessionMessage("message-gap-" + nextEvidence, sessionId, last.id(),
                    nextMessageNumber.merge(sessionId, 1L, Long::sum), SessionMessage.Source.USER,
                    "快照之后补发的提交", Optional.of("request-gap"), Optional.empty());
            Evidence<SessionMessage> evidence = evidence(gap);
            messages.get(sessionId).add(evidence);
            updates.publish(sessionId, new SessionHistory(List.of(), List.of(evidence), List.of()));
        }

        /**
         * 阻塞指定 Session 的下一次快照响应。
         *
         * @param sessionId 要阻塞的 Session ID
         */
        void gateSnapshot(String sessionId) {
            synchronized (snapshotGateLock) {
                gatedSnapshotSession = sessionId;
                snapshotGate = new CountDownLatch(1);
            }
        }

        /**
         * 放行当前被阻塞的快照响应。
         */
        void releaseSnapshot() {
            CountDownLatch gate;
            synchronized (snapshotGateLock) {
                gate = snapshotGate;
            }
            if (gate != null) {
                gate.countDown();
            }
        }

        /**
         * 让下一次消息提交先返回回执，再异步发布 run 和消息。
         */
        synchronized void deferNextMessageCommit() {
            deferNextMessageCommit = true;
        }

        /**
         * 阻塞指定 Session 的下一次模式切换成功响应。
         *
         * @param sessionId 要阻塞的 Session ID
         */
        void gateMode(String sessionId) {
            synchronized (modeGateLock) {
                gatedModeSession = sessionId;
                modeGate = new CountDownLatch(1);
            }
        }

        /**
         * 在写入前阻塞指定 Session 的下一次模式切换请求。
         *
         * @param sessionId 要阻塞的 Session ID
         */
        void holdModeBeforeApply(String sessionId) {
            synchronized (modeApplyGateLock) {
                gatedModeApplySession = sessionId;
                modeApplyGate = new CountDownLatch(1);
            }
        }

        /**
         * 放行当前被阻塞的模式切换响应和写入前请求。
         */
        void releaseMode() {
            CountDownLatch gate;
            synchronized (modeGateLock) {
                gate = modeGate;
            }
            if (gate != null) {
                gate.countDown();
            }
            CountDownLatch applyGate;
            synchronized (modeApplyGateLock) {
                applyGate = modeApplyGate;
            }
            if (applyGate != null) {
                applyGate.countDown();
            }
        }

        /**
         * 让下一次模式切换返回冲突。
         */
        synchronized void forceNextModeConflict() {
            forceModeConflict = true;
        }

        /**
         * 阻塞指定 Session 的下一次详情响应。
         *
         * @param sessionId 要阻塞的 Session ID
         */
        void gateDetails(String sessionId) {
            synchronized (detailsGateLock) {
                gatedDetailsSession = sessionId;
                detailsGate = new CountDownLatch(1);
            }
        }

        /**
         * 放行当前被阻塞的详情响应。
         */
        void releaseDetails() {
            CountDownLatch gate;
            synchronized (detailsGateLock) {
                gate = detailsGate;
            }
            if (gate != null) {
                gate.countDown();
            }
        }

        /**
         * 阻塞下一次消息提交的成功回执。
         */
        synchronized void gateNextMessageResponse() {
            gateNextMessageResponse = true;
            messageGate = new CountDownLatch(1);
        }

        /**
         * 放行当前被阻塞的消息回执。
         */
        void releaseMessageResponse() {
            CountDownLatch gate;
            synchronized (messageGateLock) {
                gate = messageGate;
            }
            if (gate != null) {
                gate.countDown();
            }
        }

        @Override
        public synchronized Session createSession(Path workspace, BindingTarget target) {
            String taskId;
            if (target instanceof ExistingTask existing) {
                if (!latestTasks.containsKey(existing.taskId())) {
                    throw new NoSuchElementException("Task " + existing.taskId());
                }
                taskId = existing.taskId();
            } else if (target instanceof NewTask created) {
                taskId = "task-" + nextTask++;
                TaskSnapshot snapshot = new TaskSnapshot(taskId, 1, 1, created.definition(), List.of(), List.of());
                latestTasks.put(taskId, snapshot);
                taskVersions.put(taskId, new LinkedHashMap<>(Map.of(1L, snapshot)));
                taskChanges.put(taskId, new ArrayList<>(List.of(
                        new VersionChange(1, "创建 Task", List.of(), List.of(), List.of(), List.of(), true, true))));
            } else {
                throw new IllegalArgumentException("未知 Task 来源");
            }
            String sessionId = "session-" + (sessions.size() + 1);
            Session session = new Session(sessionId, workspace, taskId);
            sessions.put(sessionId, session);
            modes.put(sessionId, Mode.NORMAL);
            runs.put(sessionId, new ArrayList<>());
            messages.put(sessionId, new ArrayList<>());
            turns.put(sessionId, new ArrayList<>());
            nextRunNumber.put(sessionId, 1L);
            nextMessageNumber.put(sessionId, 1L);
            return session;
        }

        @Override
        public synchronized List<Session> listSessions() {
            return new ArrayList<>(sessions.values());
        }

        @Override
        public synchronized List<TaskSummary> listTasks() {
            List<TaskSummary> summaries = new ArrayList<>();
            for (TaskSnapshot snapshot : latestTasks.values()) {
                summaries.add(new TaskSummary(snapshot.taskId(), snapshot.definition().goal(), snapshot.version()));
            }
            return summaries;
        }

        @Override
        public Optional<SessionDetails> findSession(String sessionId) {
            CountDownLatch gate;
            synchronized (detailsGateLock) {
                gate = sessionId.equals(gatedDetailsSession) ? detailsGate : null;
            }
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                synchronized (detailsGateLock) {
                    if (detailsGate == gate) {
                        detailsGate = null;
                        gatedDetailsSession = null;
                    }
                }
            }
            synchronized (this) {
                Session session = sessions.get(sessionId);
                return session == null ? Optional.empty()
                        : Optional.of(new SessionDetails(session, modes.getOrDefault(sessionId, Mode.NORMAL)));
            }
        }

        @Override
        public MessageAcceptance submitMessage(String sessionId, String requestId, String body) {
            CountDownLatch gate;
            MessageReceipt receipt;
            synchronized (this) {
                receipt = submitMessageLocked(sessionId, requestId, body);
                synchronized (messageGateLock) {
                    gate = gateNextMessageResponse ? messageGate : null;
                    gateNextMessageResponse = false;
                }
            }
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                synchronized (messageGateLock) {
                    if (messageGate == gate) {
                        messageGate = null;
                    }
                }
            }
            return receipt;
        }

        /**
         * 在 API 锁内保存消息和 run，并启动脚本回复。
         *
         * @param sessionId 接收消息的 Session ID
         * @param requestId 客户端请求 ID
         * @param body 消息正文
         * @return 已受理回执
         */
        private MessageReceipt submitMessageLocked(String sessionId, String requestId, String body) {
            if (!sessions.containsKey(sessionId)) {
                throw new NoSuchElementException("Session " + sessionId);
            }
            Optional<Run> unfinished = runs.get(sessionId).stream()
                    .filter(run -> run.status() == Run.Status.QUEUED || run.status() == Run.Status.RUNNING)
                    .findFirst();
            if (unfinished.isPresent()) {
                SessionMessage message = new SessionMessage("message-" + nextEvidence, sessionId,
                        unfinished.orElseThrow().id(), nextMessageNumber.merge(sessionId, 1L, Long::sum),
                        SessionMessage.Source.USER, body, Optional.of(requestId), Optional.empty());
                Evidence<SessionMessage> evidence = evidence(message);
                messages.get(sessionId).add(evidence);
                updates.publish(sessionId, new SessionHistory(List.of(), List.of(evidence), List.of()));
                return new MessageReceipt(message.id(), unfinished.orElseThrow().id());
            }
            long runNumber = nextRunNumber.merge(sessionId, 1L, Long::sum);
            String runId = "run-" + sessionId + "-" + runNumber;
            String request = "mr-" + runId + "-t1";
            Run run = new Run(runId, sessionId, runNumber, nextEvidence, Run.Status.RUNNING,
                    Optional.of(Run.Phase.WORK), Optional.empty());
            runs.get(sessionId).add(run);
            SessionMessage message = new SessionMessage("message-" + nextEvidence, sessionId, runId,
                    nextMessageNumber.merge(sessionId, 1L, Long::sum), SessionMessage.Source.USER, body,
                    Optional.of(requestId), Optional.of(request));
            Evidence<SessionMessage> evidence = evidence(message);
            messages.get(sessionId).add(evidence);
            SessionHistory changes = new SessionHistory(List.of(run), List.of(evidence), List.of());
            boolean deferred = deferNextMessageCommit;
            deferNextMessageCommit = false;
            Runnable publish = () -> {
                updates.publish(sessionId, changes);
                Thread thread = new Thread(() -> scriptedReply(sessionId, runId, request), "fixture-reply");
                thread.setDaemon(true);
                thread.start();
            };
            if (deferred) {
                Thread thread = new Thread(() -> {
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    publish.run();
                }, "fixture-deferred-commit");
                thread.setDaemon(true);
                thread.start();
            } else {
                publish.run();
            }
            return new MessageReceipt(message.id(), runId);
        }

        /**
         * 依次发送两次尝试的预览，然后提交完整回复并结束 run。
         *
         * @param sessionId Session ID
         * @param runId run ID
         * @param requestId 模型请求 ID
         */
        private void scriptedReply(String sessionId, String runId, String requestId) {
            try {
                Thread.sleep(120);
                updates.preview(sessionId, new ModelUpdate(runId, Optional.empty(), requestId, 1,
                        new ModelAdapter.TextDelta("第一次尝试：准备执行。")));
                Thread.sleep(180);
                updates.preview(sessionId, new ModelUpdate(runId, Optional.empty(), requestId, 2,
                        new ModelAdapter.TextDelta("第二次尝试：正在执行。")));
                Thread.sleep(300);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (this) {
                Run current = runs.get(sessionId).stream().filter(run -> run.id().equals(runId))
                        .findFirst().orElse(null);
                if (current == null) {
                    return;
                }
                ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("path", "README.md");
                String callId = "call-" + runId;
                String replyId = "reply-" + runId;
                StoredModelReply reply = new StoredModelReply(replyId, requestId,
                        new Message(Message.Role.ASSISTANT,
                                List.of(new ContentBlock.TextBlock("第二次尝试完成。"),
                                        new ContentBlock.ToolCallBlock("provider-read", "read_file", arguments)),
                                Optional.empty()),
                        List.of(new ToolCall(callId, replyId, 1)));
                Evidence<StoredModelReply> replyEvidence = new Evidence<>(nextEvidence++, reply);
                ModelTurn turn = new ModelTurn(runId, Optional.empty(), requestId, 1, Optional.of(replyEvidence),
                        List.of());
                turns.get(sessionId).add(turn);
                Run completed = new Run(current.id(), current.sessionId(), current.number(), current.acceptedOrder(),
                        Run.Status.COMPLETED, current.phase(), Optional.empty());
                replaceRun(sessionId, completed);
                updates.publish(sessionId, new SessionHistory(List.of(completed), List.of(), List.of(turn)));
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                ToolResult result = new ToolResult(callId, ToolResult.Status.SUCCESS, "README.md 内容",
                        ToolResult.Source.WORKER, Optional.empty());
                Evidence<ToolResult> resultEvidence = new Evidence<>(nextEvidence++, result);
                List<ModelTurn> sessionTurns = turns.get(sessionId);
                for (int index = 0; index < sessionTurns.size(); index++) {
                    ModelTurn stored = sessionTurns.get(index);
                    if (stored.requestId().equals(requestId)) {
                        sessionTurns.set(index,
                                new ModelTurn(stored.runId(), stored.verificationId(), stored.requestId(),
                                        stored.turnNumber(), stored.reply(), List.of(resultEvidence)));
                        break;
                    }
                }
                updates.publish(sessionId, new SessionHistory(List.of(), List.of(),
                        List.of(new ModelTurn(runId, Optional.empty(), requestId, 1, Optional.empty(),
                                List.of(resultEvidence)))));
            }
        }

        @Override
        public synchronized Optional<Run> findRun(String runId) {
            for (List<Run> sessionRuns : runs.values()) {
                for (Run run : sessionRuns) {
                    if (run.id().equals(runId)) {
                        return Optional.of(run);
                    }
                }
            }
            return Optional.empty();
        }

        @Override
        public synchronized Optional<SessionHistory> readHistory(String sessionId) {
            return sessions.containsKey(sessionId) ? Optional.of(history(sessionId)) : Optional.empty();
        }

        @Override
        public Optional<HistorySnapshot> readSnapshot(String sessionId) {
            CountDownLatch gate;
            synchronized (snapshotGateLock) {
                gate = sessionId.equals(gatedSnapshotSession) ? snapshotGate : null;
            }
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                synchronized (snapshotGateLock) {
                    if (snapshotGate == gate) {
                        snapshotGate = null;
                        gatedSnapshotSession = null;
                    }
                }
            }
            synchronized (this) {
                if (!sessions.containsKey(sessionId)) {
                    return Optional.empty();
                }
                List<Run> sessionRuns = runs.get(sessionId);
                Optional<Run> latest = sessionRuns.isEmpty()
                        ? Optional.empty()
                        : Optional.of(sessionRuns.getLast());
                SessionHistory history = history(sessionId);
                return Optional.of(new HistorySnapshot(
                        new RunTimelineEvents(history.runs(), history.messages(), history.turns(),
                                List.of(), List.of(), List.of()),
                        latest, new ReplayCursor(sessionId, updates.cursor(sessionId))));
            }
        }

        /**
         * 组装一个 Session 的 History。
         *
         * @param sessionId Session ID
         * @return History
         */
        private SessionHistory history(String sessionId) {
            return new SessionHistory(List.copyOf(runs.getOrDefault(sessionId, List.of())),
                    List.copyOf(messages.getOrDefault(sessionId, List.of())),
                    List.copyOf(turns.getOrDefault(sessionId, List.of())));
        }

        @Override
        public synchronized List<Evidence<VerificationReport>> readVerificationReports(String runId) {
            if (findRun(runId).isEmpty()) {
                throw new NoSuchElementException("run " + runId);
            }
            return List.copyOf(reports.getOrDefault(runId, List.of()));
        }

        @Override
        public synchronized Optional<String> requestAbort(String runId, String reason) {
            for (Map.Entry<String, List<Run>> entry : runs.entrySet()) {
                List<Run> sessionRuns = entry.getValue();
                for (int index = 0; index < sessionRuns.size(); index++) {
                    Run run = sessionRuns.get(index);
                    if (!run.id().equals(runId)) {
                        continue;
                    }
                    if (run.status() == Run.Status.COMPLETED || run.status() == Run.Status.ABORTED) {
                        return Optional.empty();
                    }
                    Run aborted = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                            Run.Status.ABORTED, run.phase(), Optional.of(reason));
                    sessionRuns.set(index, aborted);
                    pending.remove(entry.getKey());
                    updates.publish(entry.getKey(), new SessionHistory(List.of(aborted), List.of(), List.of()));
                    return Optional.of(reason);
                }
            }
            throw new NoSuchElementException("run " + runId);
        }

        @Override
        public synchronized Optional<PendingApproval> findPendingApproval(String runId) {
            Run run = findRun(runId).orElseThrow(() -> new NoSuchElementException("run " + runId));
            if (run.status() != Run.Status.RUNNING) {
                return Optional.empty();
            }
            return Optional.ofNullable(pending.get(run.sessionId()));
        }

        @Override
        public synchronized DecisionResult decideToolCall(String toolCallId, Decision decision,
                Choice directoryChoice) {
            for (Map.Entry<String, PendingApproval> entry : pending.entrySet()) {
                PendingApproval approval = entry.getValue();
                if (!approval.toolCallId().equals(toolCallId)) {
                    continue;
                }
                Run run = findRun(approval.runId()).orElseThrow();
                if (run.status() != Run.Status.RUNNING) {
                    throw new StateConflictException("run 已经终结");
                }
                if (decision == Decision.APPROVED && directoryChoice == Choice.WORKTREE_TASK) {
                    grants.put(sessions.get(entry.getKey()).taskId(), List.of(
                            new ExternalWorkspaceStore.Grant(toolCallId, approval.directory().worktree(), "fixture")));
                }
                pending.remove(entry.getKey());
                Run updated = new Run(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                        Run.Status.RUNNING, run.phase(), Optional.empty());
                replaceRun(run.sessionId(), updated);
                updates.publish(run.sessionId(), new SessionHistory(List.of(updated), List.of(), List.of()));
                return new DecisionResult(toolCallId, approval.runId(), approval.verificationId(),
                        approval.toolName(), approval.networkTargets(), decision);
            }
            throw new NoSuchElementException("tool call " + toolCallId);
        }

        @Override
        public synchronized TaskSnapshot updateTaskDefinition(String taskId, TaskDefinition definition) {
            TaskSnapshot latest = latestTasks.get(taskId);
            if (latest == null) {
                throw new NoSuchElementException("Task " + taskId);
            }
            if (latest.definition().equals(definition)) {
                return latest;
            }
            long version = latest.version() + 1;
            TaskSnapshot updated = new TaskSnapshot(taskId, version, version, definition, latest.memory(),
                    latest.coveredHistory());
            latestTasks.put(taskId, updated);
            taskVersions.get(taskId).put(version, updated);
            taskChanges.get(taskId).add(new VersionChange(version, "用户更新共享目标与约束",
                    List.of(), List.of(), List.of(), List.of(), true, true));
            return updated;
        }

        @Override
        public synchronized Optional<TaskSnapshot> findTask(String taskId) {
            return Optional.ofNullable(latestTasks.get(taskId));
        }

        @Override
        public synchronized Optional<TaskSnapshot> findTaskVersion(String taskId, long version) {
            return Optional.ofNullable(taskVersions.getOrDefault(taskId, Map.of()).get(version));
        }

        @Override
        public synchronized List<VersionChange> readTaskChanges(String taskId) {
            if (!latestTasks.containsKey(taskId)) {
                throw new NoSuchElementException("Task " + taskId);
            }
            return List.copyOf(taskChanges.getOrDefault(taskId, List.of()));
        }

        @Override
        public boolean resetSandbox(String sessionId) {
            return true;
        }

        @Override
        public boolean setSessionMode(String sessionId, Mode mode) {
            CountDownLatch applyGate;
            synchronized (modeApplyGateLock) {
                applyGate = sessionId.equals(gatedModeApplySession) ? modeApplyGate : null;
            }
            if (applyGate != null) {
                try {
                    applyGate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                synchronized (modeApplyGateLock) {
                    if (modeApplyGate == applyGate) {
                        modeApplyGate = null;
                        gatedModeApplySession = null;
                    }
                }
            }
            CountDownLatch gate;
            synchronized (this) {
                if (!sessions.containsKey(sessionId)) {
                    throw new NoSuchElementException("Session " + sessionId);
                }
                if (forceModeConflict) {
                    forceModeConflict = false;
                    return false;
                }
                boolean busy = runs.getOrDefault(sessionId, List.of()).stream()
                        .anyMatch(run -> run.status() == Run.Status.QUEUED || run.status() == Run.Status.RUNNING);
                if (busy) {
                    return false;
                }
                modes.put(sessionId, mode);
                synchronized (modeGateLock) {
                    gate = sessionId.equals(gatedModeSession) ? modeGate : null;
                }
            }
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                synchronized (modeGateLock) {
                    if (modeGate == gate) {
                        modeGate = null;
                        gatedModeSession = null;
                    }
                }
            }
            return true;
        }

        /**
         * 替换列表中的 run。
         *
         * @param sessionId Session ID
         * @param replacement 新状态
         */
        private void replaceRun(String sessionId, Run replacement) {
            List<Run> sessionRuns = runs.get(sessionId);
            for (int index = 0; index < sessionRuns.size(); index++) {
                if (sessionRuns.get(index).id().equals(replacement.id())) {
                    sessionRuns.set(index, replacement);
                    return;
                }
            }
        }
    }

    /** 内存提交日志和 SSE 订阅。 */
    private static final class FixtureUpdates implements SessionUpdates, AutoCloseable {

        /** Session 存在性判断。 */
        private java.util.function.Predicate<String> sessionExists = sessionId -> false;

        /** 快照后补发模拟器。 */
        private Consumer<String> gapSimulator = sessionId -> {
        };

        /** 每个 Session 的当前提交位置。 */
        private final Map<String, Long> cursors = new HashMap<>();

        /** 每个 Session 的提交日志。 */
        private final Map<String, List<CommittedUpdate>> logs = new HashMap<>();

        /** 每个 Session 的活跃连接。 */
        private final Map<String, Set<Connection>> connections = new HashMap<>();

        /** 需要模拟快照与订阅之间提交的 Session。 */
        private final Set<String> gapSessions = new LinkedHashSet<>();

        /**
         * 配置存在性判断和补发模拟器。
         *
         * @param sessionExists Session 存在性判断
         * @param gapSimulator 快照后提交模拟器
         */
        synchronized void configure(java.util.function.Predicate<String> sessionExists, Consumer<String> gapSimulator) {
            this.sessionExists = sessionExists;
            this.gapSimulator = gapSimulator;
            gapSessions.add("session-1");
        }

        /**
         * 读取 Session 当前提交位置。
         *
         * @param sessionId Session ID
         * @return 当前提交位置
         */
        synchronized long cursor(String sessionId) {
            return cursors.getOrDefault(sessionId, 0L);
        }

        /**
         * 发布一次提交并唤醒当前连接。
         *
         * @param sessionId Session ID
         * @param changes 提交变更
         */
        synchronized void publish(String sessionId, SessionHistory changes) {
            long cursor = cursors.merge(sessionId, 1L, Long::sum);
            CommittedUpdate update = new CommittedUpdate(new ReplayCursor(sessionId, cursor),
                    new RunTimelineEvents(changes.runs(), changes.messages(), changes.turns(),
                            List.of(), List.of(), List.of()));
            logs.computeIfAbsent(sessionId, key -> new ArrayList<>()).add(update);
            for (Connection connection : connections.getOrDefault(sessionId, Set.of())) {
                connection.offer(new Committed(update));
            }
        }

        /**
         * 发布一条模型片段。
         *
         * @param sessionId Session ID
         * @param update 模型片段
         */
        synchronized void preview(String sessionId, ModelUpdate update) {
            for (Connection connection : connections.getOrDefault(sessionId, Set.of())) {
                connection.offer(new Preview(update));
            }
        }

        /**
         * 结束所有 SSE 连接，触发页面重新读取快照。
         */
        synchronized void closeAllConnections() {
            for (Set<Connection> sessionConnections : connections.values()) {
                for (Connection connection : new ArrayList<>(sessionConnections)) {
                    connection.complete();
                }
            }
            connections.clear();
        }

        @Override
        public Flow.Publisher<Event> updatesAfter(ReplayCursor after) {
            if (!sessionExists.test(after.sessionId())) {
                throw new NoSuchElementException("Session " + after.sessionId());
            }
            if (after.commitPosition() < 0 || after.commitPosition() > cursor(after.sessionId())) {
                throw new IllegalArgumentException("游标超出范围");
            }
            if (gapSessions.remove(after.sessionId())) {
                gapSimulator.accept(after.sessionId());
            }
            List<CommittedUpdate> initial;
            synchronized (this) {
                initial = logs.getOrDefault(after.sessionId(), List.of()).stream()
                        .filter(update -> update.cursor().commitPosition() > after.commitPosition())
                        .toList();
            }
            return subscriber -> {
                Connection connection = new Connection(subscriber, after.sessionId(), initial);
                connections.computeIfAbsent(after.sessionId(), key -> new CopyOnWriteArraySet<>()).add(connection);
                subscriber.onSubscribe(connection);
            };
        }

        @Override
        public synchronized void close() {
            closeAllConnections();
        }

        /** 单个 SSE 连接。 */
        private final class Connection implements Flow.Subscription {

            /** 下游订阅方。 */
            private final Flow.Subscriber<? super Event> subscriber;

            /** Session ID。 */
            private final String sessionId;

            /** 待发送事件。 */
            private final Deque<Event> queue = new ArrayDeque<>();

            /** 请求数量。 */
            private final AtomicLong demand = new AtomicLong();

            /** 发送唤醒计数。 */
            private final AtomicInteger wip = new AtomicInteger();

            /** 是否已经结束。 */
            private volatile boolean cancelled;

            /**
             * 创建连接并加入首次补发。
             *
             * @param subscriber 下游订阅方
             * @param sessionId Session ID
             * @param initial 首次补发
             */
            Connection(Flow.Subscriber<? super Event> subscriber, String sessionId, List<CommittedUpdate> initial) {
                this.subscriber = subscriber;
                this.sessionId = sessionId;
                for (CommittedUpdate update : initial) {
                    queue.addLast(new Committed(update));
                }
            }

            @Override
            public void request(long count) {
                if (count <= 0) {
                    complete();
                    return;
                }
                demand.getAndUpdate(current -> current > Long.MAX_VALUE - count ? Long.MAX_VALUE : current + count);
                drain();
            }

            @Override
            public void cancel() {
                synchronized (this) {
                    cancelled = true;
                    queue.clear();
                    removeConnection();
                }
            }

            /**
             * 加入一个新事件。
             *
             * @param event 事件
             */
            void offer(Event event) {
                synchronized (this) {
                    if (cancelled) {
                        return;
                    }
                    queue.addLast(event);
                }
                drain();
            }

            /**
             * 正常结束连接。
             */
            void complete() {
                synchronized (this) {
                    if (cancelled) {
                        return;
                    }
                    cancelled = true;
                    queue.clear();
                    removeConnection();
                }
                subscriber.onComplete();
            }

            /**
             * 从当前 Session 的连接集合中移除本连接。
             */
            private void removeConnection() {
                Set<Connection> sessionConnections = connections.get(sessionId);
                if (sessionConnections != null) {
                    sessionConnections.remove(this);
                }
            }

            /**
             * 按请求数量发送事件。
             */
            private void drain() {
                if (wip.getAndIncrement() != 0) {
                    return;
                }
                int missed = 1;
                for (;;) {
                    long requested = demand.getAndSet(0);
                    long emitted = 0;
                    while (emitted < requested) {
                        Event event;
                        synchronized (this) {
                            if (cancelled) {
                                return;
                            }
                            event = queue.pollFirst();
                        }
                        if (event == null) {
                            break;
                        }
                        subscriber.onNext(event);
                        emitted++;
                    }
                    if (emitted < requested) {
                        demand.addAndGet(requested - emitted);
                    }
                    missed = wip.addAndGet(-missed);
                    if (missed == 0) {
                        return;
                    }
                }
            }
        }
    }
}
