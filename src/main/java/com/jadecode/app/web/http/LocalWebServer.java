package com.jadecode.app.web.http;

import com.jadecode.app.web.SessionApi;
import com.jadecode.app.web.SessionUpdates;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExecutionStore.MessageReceipt;
import com.jadecode.harness.storage.ExecutionStore.RequestConflict;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.StateConflictException;
import com.jadecode.harness.storage.StorageException;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.ExistingTask;
import com.jadecode.harness.task.TaskStore.NewTask;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * 提供本地回环地址上的 HTTP 入口，把请求路由到 {@link SessionApi} 和静态 Web 资源。
 * 服务只绑定 127.0.0.1，先校验 Host 和写请求来源，再执行对应操作。
 * SSE 订阅由后续会话更新组件接入；本类负责路由、JSON 编解码、状态码和资源生命周期。
 */
public final class LocalWebServer implements AutoCloseable {

    /** 记录未预期请求异常的日志。 */
    private static final System.Logger LOGGER = System.getLogger(LocalWebServer.class.getName());

    /** 需要执行写请求校验的方法集合。 */
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    /** 提供会话查询、控制和 Task 操作的业务入口。 */
    private final SessionApi api;

    /** 提供会话实时更新的订阅入口。 */
    private final SessionUpdates updates;

    /** 提供固定静态资源响应。 */
    private final StaticResources resources = new StaticResources();

    /** 承载请求处理的虚拟线程执行器。 */
    private ExecutorService executor;

    /** 实际运行的 HTTP 服务，尚未启动时为空。 */
    private HttpServer server;

    /** 当前实际监听端口，尚未启动时为零。 */
    private int port;

    /** 当前端口的访问校验。 */
    private HttpSecurity security;

    /**
     * 创建本地 Web 服务。
     *
     * @param api 会话查询、控制和 Task 操作入口
     * @param updates 会话实时更新入口
     */
    public LocalWebServer(SessionApi api, SessionUpdates updates) {
        this.api = Objects.requireNonNull(api, "api");
        this.updates = Objects.requireNonNull(updates, "updates");
    }

    /**
     * 启动 HTTP 监听并返回实际访问地址。
     *
     * @param requestedPort 监听端口，零表示由系统分配
     * @return 本次服务实际监听的 HTTP 地址
     * @throws IOException 绑定端口或启动监听失败
     * @throws IllegalArgumentException 端口超出允许范围
     * @throws IllegalStateException 此服务实例已经启动或已经关闭
     */
    public synchronized URI start(int requestedPort) throws IOException {
        if (server != null) {
            throw new IllegalStateException("本地 Web 服务已经启动");
        }
        if (requestedPort < 0 || requestedPort > 65535) {
            throw new IllegalArgumentException("端口必须位于 0 到 65535 之间");
        }
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), 0);
        ExecutorService createdExecutor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            created.setExecutor(createdExecutor);
            created.createContext("/", this::handle);
            created.start();
        } catch (RuntimeException failure) {
            created.stop(0);
            createdExecutor.shutdownNow();
            throw failure;
        }
        server = created;
        executor = createdExecutor;
        port = created.getAddress().getPort();
        security = new HttpSecurity(port);
        return URI.create("http://127.0.0.1:" + port);
    }

    /**
     * 返回当前实际监听端口。
     *
     * @return 实际端口，尚未启动时为零
     */
    public synchronized int port() {
        return port;
    }

    /**
     * 停止 HTTP 服务和请求执行器。
     * 已提交的业务记录和运行中的 run 由其他组件持有，本方法只结束监听和连接。
     */
    @Override
    public synchronized void close() {
        try {
            if (!stopAndAwait(Duration.ofSeconds(5))) {
                LOGGER.log(System.Logger.Level.WARNING, "HTTP 请求执行器未在关闭时限内退出");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            executor = null;
            security = null;
            port = 0;
        }
    }

    /**
     * 关闭 HTTP 监听并等待请求处理器退出，供调用方确认接入已静止。
     *
     * @param timeout 请求处理器允许的退出时限
     * @return 所有请求处理线程已退出时为真
     * @throws InterruptedException 等待 HTTP 请求退出的线程被中断
     */
    public synchronized boolean stopAndAwait(Duration timeout) throws InterruptedException {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            if (!executor.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                return false;
            }
            executor = null;
        }
        security = null;
        port = 0;
        return true;
    }

    /**
     * 处理一个 HTTP 交换，并把业务异常转换为契约中的状态码和错误体。
     *
     * @param exchange 当前 HTTP 交换
     */
    private void handle(HttpExchange exchange) {
        try {
            security.validateHost(exchange);
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if (WRITE_METHODS.contains(method)) {
                security.validateWrite(exchange, security.hasBody(exchange));
            }
            route(exchange, method);
        } catch (ApiException failure) {
            writeError(exchange, failure);
        } catch (NoSuchElementException failure) {
            writeError(exchange, ApiException.notFound("请求的目标不存在"));
        } catch (StateConflictException failure) {
            writeError(exchange, new ApiException(409, "decision_conflict", failure.getMessage()));
        } catch (StorageException failure) {
            LOGGER.log(System.Logger.Level.ERROR, "HTTP 请求遇到数据库故障", failure);
            writeError(exchange, ApiException.storageFailure("数据库暂时不可用"));
        } catch (IllegalArgumentException failure) {
            writeError(exchange, ApiException.invalidInput("请求参数无效"));
        } catch (IllegalStateException failure) {
            LOGGER.log(System.Logger.Level.ERROR, "HTTP 请求遇到内部状态异常", failure);
            writeError(exchange, ApiException.internalError("服务内部状态异常"));
        } catch (IOException failure) {
            if (exchange.getResponseCode() == -1) {
                LOGGER.log(System.Logger.Level.ERROR, "HTTP 响应写出失败", failure);
                writeError(exchange, ApiException.internalError("服务内部错误"));
            } else {
                LOGGER.log(System.Logger.Level.DEBUG, "HTTP 连接在写出响应时断开");
            }
        } catch (Exception failure) {
            LOGGER.log(System.Logger.Level.ERROR, "HTTP 请求处理失败", failure);
            writeError(exchange, ApiException.internalError("服务内部错误"));
        } finally {
            exchange.close();
        }
    }

    /**
     * 按路径和方法分派请求。
     *
     * @param exchange 当前 HTTP 交换
     * @param method 大写请求方法
     * @throws IOException 写出静态资源或 SSE 响应失败
     */
    private void route(HttpExchange exchange, String method) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (resources.handles(path)) {
            resources.serve(exchange, path);
            return;
        }
        List<String> parts = pathParts(path);
        if (parts.isEmpty()) {
            throw ApiException.notFound("请求路径不存在");
        }
        switch (parts.get(0)) {
            case "sessions" -> routeSessions(exchange, method, parts);
            case "runs" -> routeRuns(exchange, method, parts);
            case "tasks" -> routeTasks(exchange, method, parts);
            case "tool-calls" -> routeToolCalls(exchange, method, parts);
            default -> throw ApiException.notFound("请求路径不存在");
        }
    }

    /**
     * 分派 Session 相关路径。
     *
     * @param exchange 当前 HTTP 交换
     * @param method 大写请求方法
     * @param parts 路径段
     * @throws IOException 写出响应失败
     */
    private void routeSessions(HttpExchange exchange, String method, List<String> parts) throws IOException {
        if (parts.size() == 1) {
            if (method.equals("GET")) {
                List<WebDtos.SessionView> sessions = new ArrayList<>();
                for (Session session : api.listSessions()) {
                    sessions.add(WebViews.session(session));
                }
                writeJson(exchange, 200, sessions);
                return;
            }
            if (method.equals("POST")) {
                createSession(exchange);
                return;
            }
            throw ApiException.methodNotAllowed("Session 集合只支持 GET 和 POST");
        }
        String sessionId = parts.get(1);
        if (parts.size() == 2) {
            requireMethod(method, "GET", "Session 详情只支持 GET");
            WebDtos.SessionDetailsView details = api.findSession(sessionId)
                    .map(WebViews::sessionDetails)
                    .orElseThrow(() -> ApiException.notFound("Session 不存在"));
            writeJson(exchange, 200, details);
            return;
        }
        if (parts.size() != 3) {
            throw ApiException.notFound("请求路径不存在");
        }
        switch (parts.get(2)) {
            case "history" -> {
                requireMethod(method, "GET", "History 只支持 GET");
                var snapshot = api.readSnapshot(sessionId)
                        .orElseThrow(() -> ApiException.notFound("Session 不存在"));
                writeJson(exchange, 200, WebViews.history(snapshot.timelineEvents()));
            }
            case "snapshot" -> {
                requireMethod(method, "GET", "快照只支持 GET");
                writeJson(exchange, 200, WebViews.snapshot(api.readSnapshot(sessionId)
                        .orElseThrow(() -> ApiException.notFound("Session 不存在"))));
            }
            case "messages" -> {
                requireMethod(method, "POST", "消息提交只支持 POST");
                submitMessage(exchange, sessionId);
            }
            case "sandbox" -> {
                requireMethod(method, "DELETE", "重置容器只支持 DELETE");
                if (!api.resetSandbox(sessionId))
                    throw ApiException.sessionBusy("Session 仍持有执行资格");
                exchange.sendResponseHeaders(204, -1);
            }
            case "mode" -> {
                requireMethod(method, "PUT", "模式切换只支持 PUT");
                setMode(exchange, sessionId);
            }
            case "updates" -> {
                requireMethod(method, "GET", "实时订阅只支持 GET");
                handleUpdates(exchange, sessionId);
            }
            default -> throw ApiException.notFound("请求路径不存在");
        }
    }

    /**
     * 分派 run 相关路径。
     *
     * @param exchange 当前 HTTP 交换
     * @param method 大写请求方法
     * @param parts 路径段
     * @throws IOException 写出响应失败
     */
    private void routeRuns(HttpExchange exchange, String method, List<String> parts) throws IOException {
        if (parts.size() < 2) {
            throw ApiException.notFound("请求路径不存在");
        }
        String runId = parts.get(1);
        if (parts.size() == 2) {
            requireMethod(method, "GET", "run 查询只支持 GET");
            writeJson(exchange, 200, WebViews.run(api.findRun(runId)
                    .orElseThrow(() -> ApiException.notFound("run 不存在"))));
            return;
        }
        if (parts.size() == 3 && parts.get(2).equals("abort")) {
            requireMethod(method, "POST", "中止只支持 POST");
            abort(exchange, runId);
            return;
        }
        if (parts.size() == 4 && parts.get(2).equals("approvals") && parts.get(3).equals("pending")) {
            requireMethod(method, "GET", "待审批查询只支持 GET");
            pendingApproval(exchange, runId);
            return;
        }
        if (parts.size() == 3 && parts.get(2).equals("verification-reports")) {
            requireMethod(method, "GET", "验收报告查询只支持 GET");
            writeJson(exchange, 200, WebViews.reports(api.readVerificationReports(runId)));
            return;
        }
        throw ApiException.notFound("请求路径不存在");
    }

    /**
     * 分派 Task 相关路径。
     *
     * @param exchange 当前 HTTP 交换
     * @param method 大写请求方法
     * @param parts 路径段
     * @throws IOException 写出响应失败
     */
    private void routeTasks(HttpExchange exchange, String method, List<String> parts) throws IOException {
        if (parts.size() == 1) {
            requireMethod(method, "GET", "Task 列表只支持 GET");
            List<WebDtos.TaskSummaryView> summaries = new ArrayList<>();
            for (var summary : api.listTasks()) {
                summaries.add(WebViews.taskSummary(summary));
            }
            writeJson(exchange, 200, summaries);
            return;
        }
        String taskId = parts.get(1);
        if (parts.size() == 2) {
            if (method.equals("GET")) {
                writeJson(exchange, 200, WebViews.taskSnapshot(api.findTask(taskId)
                        .orElseThrow(() -> ApiException.notFound("Task 不存在"))));
                return;
            }
            if (method.equals("PUT")) {
                updateTask(exchange, taskId);
                return;
            }
            throw ApiException.methodNotAllowed("Task 详情只支持 GET 和 PUT");
        }
        if (parts.get(2).equals("directory-grants") && parts.size() == 3) {
            requireMethod(method, "GET", "目录授权列表只支持 GET");
            writeJson(exchange, 200, api.directoryGrants(taskId));
            return;
        }
        if (parts.get(2).equals("directory-grants") && parts.size() == 4) {
            requireMethod(method, "DELETE", "撤销目录授权只支持 DELETE");
            api.revokeDirectory(taskId, parts.get(3));
            exchange.sendResponseHeaders(204, -1);
            return;
        }
        if (parts.size() == 3 && parts.get(2).equals("changes")) {
            requireMethod(method, "GET", "Task 变更记录只支持 GET");
            writeJson(exchange, 200, WebViews.changes(api.readTaskChanges(taskId)));
            return;
        }
        if (parts.size() == 4 && parts.get(2).equals("versions")) {
            requireMethod(method, "GET", "Task 历史版本只支持 GET");
            long version;
            try {
                version = Long.parseLong(parts.get(3));
            } catch (NumberFormatException invalid) {
                throw ApiException.invalidInput("Task 版本号无效");
            }
            if (version < 1) {
                throw ApiException.invalidInput("Task 版本号必须大于零");
            }
            writeJson(exchange, 200, WebViews.taskSnapshot(api.findTaskVersion(taskId, version)
                    .orElseThrow(() -> ApiException.notFound("Task 版本不存在"))));
            return;
        }
        throw ApiException.notFound("请求路径不存在");
    }

    /**
     * 分派 Tool Call 审批路径。
     *
     * @param exchange 当前 HTTP 交换
     * @param method 大写请求方法
     * @param parts 路径段
     * @throws IOException 写出响应失败
     */
    private void routeToolCalls(HttpExchange exchange, String method, List<String> parts) throws IOException {
        if (parts.size() != 3 || !parts.get(2).equals("decision")) {
            throw ApiException.notFound("请求路径不存在");
        }
        requireMethod(method, "POST", "审批决定只支持 POST");
        decide(exchange, parts.get(1));
    }

    /**
     * 创建 Session。
     *
     * @param exchange 当前 HTTP 交换
     * @throws IOException 写出响应失败
     */
    private void createSession(HttpExchange exchange) throws IOException {
        WebDtos.CreateSessionRequest request = security.readJson(exchange, WebDtos.CreateSessionRequest.class);
        String workspaceText = requireText(request.workspace(), "Workspace 不能为空");
        Path workspace;
        try {
            workspace = Path.of(workspaceText);
        } catch (InvalidPathException invalid) {
            throw ApiException.invalidWorkspace("Workspace 路径无效");
        }
        if (!workspace.isAbsolute()) {
            throw ApiException.invalidWorkspace("Workspace 必须是绝对路径");
        }
        boolean hasExisting = request.existingTaskId() != null && !request.existingTaskId().isBlank();
        boolean hasNew = request.newTask() != null;
        if (hasExisting == hasNew) {
            throw ApiException.invalidInput("必须且只能提供已有 Task ID 或新 Task 定义");
        }
        BindingTarget target = hasExisting
                ? new ExistingTask(request.existingTaskId())
                : new NewTask(taskDefinition(request.newTask()));
        Session created = api.createSession(workspace, target);
        exchange.getResponseHeaders().set("Location", "/sessions/" + created.id());
        writeJson(exchange, 201, WebViews.session(created));
    }

    /**
     * 提交用户消息。
     *
     * @param exchange 当前 HTTP 交换
     * @param sessionId 接收消息的 Session ID
     * @throws IOException 写出响应失败
     */
    private void submitMessage(HttpExchange exchange, String sessionId) throws IOException {
        WebDtos.SubmitMessageRequest request = security.readJson(exchange, WebDtos.SubmitMessageRequest.class);
        String requestId = requireText(request.requestId(), "requestId 不能为空");
        String body = requireNonBlankText(request.body(), "消息正文不能为空");
        MessageAcceptance acceptance = api.submitMessage(sessionId, requestId, body);
        if (acceptance instanceof MessageReceipt receipt) {
            writeJson(exchange, 202,
                    new WebDtos.MessageAcceptedView(receipt.messageId(), receipt.runId()));
            return;
        }
        if (acceptance instanceof RequestConflict) {
            throw ApiException.requestConflict("同一请求 ID 已受理另一份正文");
        }
        throw ApiException.internalError("未知的消息受理结果");
    }

    /**
     * 切换 Session 模式。
     *
     * @param exchange 当前 HTTP 交换
     * @param sessionId 要切换的 Session ID
     * @throws IOException 写出响应失败
     */
    private void setMode(HttpExchange exchange, String sessionId) throws IOException {
        WebDtos.SetModeRequest request = security.readJson(exchange, WebDtos.SetModeRequest.class);
        Mode mode = parseMode(request.mode());
        if (!api.setSessionMode(sessionId, mode)) {
            throw ApiException.sessionBusy("Session 仍有排队或进行中的 run");
        }
        writeJson(exchange, 200, new WebDtos.ModeView(mode.name()));
    }

    /**
     * 登记 run 中止意图。
     *
     * @param exchange 当前 HTTP 交换
     * @param runId 要中止的 run ID
     * @throws IOException 写出响应失败
     */
    private void abort(HttpExchange exchange, String runId) throws IOException {
        WebDtos.AbortRequest request = security.readOptionalJson(exchange, WebDtos.AbortRequest.class);
        String reason = request == null || request.reason() == null || request.reason().isBlank()
                ? "用户取消"
                : request.reason().strip();
        Optional<String> effective = api.requestAbort(runId, reason);
        if (effective.isEmpty()) {
            throw ApiException.runTerminal("run 已经完成或中止");
        }
        writeJson(exchange, 202, new WebDtos.AbortAcceptedView(runId, effective.orElseThrow()));
    }

    /**
     * 查询待审批项，没有时返回 204。
     *
     * @param exchange 当前 HTTP 交换
     * @param runId run ID
     * @throws IOException 写出响应失败
     */
    private void pendingApproval(HttpExchange exchange, String runId) throws IOException {
        var approval = api.findPendingApproval(runId);
        if (approval.isEmpty()) {
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(204, -1);
            return;
        }
        writeJson(exchange, 200, WebViews.pendingApproval(approval.orElseThrow()));
    }

    /**
     * 保存审批决定。
     *
     * @param exchange 当前 HTTP 交换
     * @param toolCallId 原 Tool Call ID
     * @throws IOException 写出响应失败
     */
    private void decide(HttpExchange exchange, String toolCallId) throws IOException {
        WebDtos.DecisionRequest request = security.readJson(exchange, WebDtos.DecisionRequest.class);
        Choice directoryChoice = request.directoryChoice() == null ? Choice.DIRECTORY_ONCE : request.directoryChoice();
        Decision decision = parseDecision(request.decision());
        writeJson(exchange, 200, WebViews.decision(api.decideToolCall(toolCallId, decision, directoryChoice)));
    }

    /**
     * 编辑 Task 共享目标和约束。
     *
     * @param exchange 当前 HTTP 交换
     * @param taskId Task ID
     * @throws IOException 写出响应失败
     */
    private void updateTask(HttpExchange exchange, String taskId) throws IOException {
        WebDtos.TaskDefinitionRequest request = security.readJson(exchange, WebDtos.TaskDefinitionRequest.class);
        TaskDefinition definition = new TaskDefinition(requireText(request.goal(), "Task 目标不能为空"),
                constraints(request.constraints()));
        writeJson(exchange, 200, WebViews.taskSnapshot(api.updateTaskDefinition(taskId, definition)));
    }

    /**
     * 建立 SSE 订阅。先校验游标并取得发布者，成功后才写响应头。
     *
     * @param exchange 当前 HTTP 交换
     * @param sessionId Session ID
     * @throws IOException 写出响应失败
     */
    private void handleUpdates(HttpExchange exchange, String sessionId) throws IOException {
        long after = readCursor(exchange);
        Flow.Publisher<SessionUpdates.Event> publisher;
        try {
            publisher = updates.updatesAfter(new ReplayCursor(sessionId, after));
        } catch (NoSuchElementException missing) {
            throw ApiException.notFound("Session 不存在");
        } catch (IllegalArgumentException invalid) {
            throw ApiException.invalidCursor("回放游标无效");
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, 0);
        OutputStream output = exchange.getResponseBody();
        CompletableFuture<Void> done = new CompletableFuture<>();
        SseSubscriber subscriber = new SseSubscriber(output, done);
        try {
            publisher.subscribe(subscriber);
            done.get();
        } catch (InterruptedException interrupted) {
            subscriber.cancel();
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            LOGGER.log(System.Logger.Level.DEBUG, "SSE 订阅异常结束", failure.getCause());
        } finally {
            subscriber.cancel();
            try {
                output.close();
            } catch (IOException ignored) {
                LOGGER.log(System.Logger.Level.DEBUG, "关闭 SSE 响应失败");
            }
        }
    }

    /**
     * 从 Last-Event-ID 或 after 查询参数读取排他游标。
     *
     * @param exchange 当前 HTTP 交换
     * @return 非负提交位置
     * @throws ApiException 游标缺失或无效
     */
    private static long readCursor(HttpExchange exchange) {
        String lastEventId = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        String value = lastEventId == null || lastEventId.isBlank()
                ? queryParameter(exchange.getRequestURI().getRawQuery(), "after")
                : lastEventId.strip();
        if (value == null || value.isBlank()) {
            throw ApiException.invalidCursor("订阅必须提供 after 或 Last-Event-ID");
        }
        try {
            long position = Long.parseLong(value);
            if (position < 0) {
                throw ApiException.invalidCursor("回放游标必须是非负整数");
            }
            return position;
        } catch (NumberFormatException invalid) {
            throw ApiException.invalidCursor("回放游标必须是非负整数");
        }
    }

    /**
     * 从原始查询字符串读取单个参数。
     *
     * @param query 原始查询字符串，可能为空
     * @param name 参数名
     * @return 解码后的值，没有该参数时为空
     */
    private static String queryParameter(String query, String name) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String part : query.split("&")) {
            int separator = part.indexOf('=');
            String key = separator >= 0 ? part.substring(0, separator) : part;
            if (!URLDecoder.decode(key, StandardCharsets.UTF_8).equals(name)) {
                continue;
            }
            String raw = separator >= 0 ? part.substring(separator + 1) : "";
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        }
        return null;
    }

    /**
     * 把会话更新写成 SSE 事件。已提交更新携带提交位置作为事件 ID，预览不带 ID。
     */
    private static final class SseSubscriber implements Flow.Subscriber<SessionUpdates.Event> {

        /** SSE 响应正文。 */
        private final OutputStream output;

        /** 订阅结束信号。 */
        private final CompletableFuture<Void> done;

        /** 上游订阅句柄。 */
        private Flow.Subscription subscription;

        /** 是否已经结束写入。 */
        private boolean closed;

        /**
         * 创建 SSE 订阅。
         *
         * @param output SSE 响应正文
         * @param done 订阅结束信号
         */
        SseSubscriber(OutputStream output, CompletableFuture<Void> done) {
            this.output = output;
            this.done = done;
        }

        /**
         * 保存上游订阅并请求全部事件。
         *
         * @param subscription 上游订阅
         */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            synchronized (this) {
                if (closed) {
                    subscription.cancel();
                    return;
                }
                this.subscription = subscription;
            }
            subscription.request(Long.MAX_VALUE);
        }

        /**
         * 写出一条 SSE 事件。
         *
         * @param event 已提交更新或模型预览
         */
        @Override
        public void onNext(SessionUpdates.Event event) {
            synchronized (this) {
                if (closed) {
                    return;
                }
                try {
                    if (event instanceof SessionUpdates.Committed committed) {
                        long position = committed.update().cursor().commitPosition();
                        write("id: " + position + "\nevent: committed\ndata: "
                                + JsonCodec.write(WebViews.committed(committed.update())) + "\n\n");
                    } else if (event instanceof SessionUpdates.Preview preview) {
                        write("event: preview\ndata: " + JsonCodec.write(WebViews.preview(preview.update()))
                                + "\n\n");
                    } else {
                        throw new IllegalStateException("未知会话更新类型: " + event.getClass().getName());
                    }
                } catch (IOException failure) {
                    finish();
                    if (subscription != null) {
                        subscription.cancel();
                    }
                } catch (RuntimeException failure) {
                    onError(failure);
                }
            }
        }

        /**
         * 写出错误事件并结束连接。
         *
         * @param failure 上游错误
         */
        @Override
        public void onError(Throwable failure) {
            synchronized (this) {
                if (closed) {
                    return;
                }
                String code = failure instanceof NoSuchElementException ? "not_found"
                        : failure instanceof IllegalArgumentException ? "invalid_cursor"
                                : failure instanceof StorageException ? "storage_failure" : "internal_error";
                String message = "实时更新已中断，请重新加载快照";
                try {
                    write("event: error\ndata: "
                            + JsonCodec.write(new WebDtos.ErrorResponse(new WebDtos.ErrorBody(code, message)))
                            + "\n\n");
                } catch (IOException ignored) {
                    LOGGER.log(System.Logger.Level.DEBUG, "写出 SSE 错误事件失败");
                }
                finish();
            }
        }

        /**
         * 上游正常结束，关闭响应。
         */
        @Override
        public void onComplete() {
            synchronized (this) {
                finish();
            }
        }

        /**
         * 取消上游订阅并结束当前响应。
         */
        void cancel() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                finish();
                if (subscription != null) {
                    subscription.cancel();
                }
            }
        }

        /**
         * 写出文本并刷新。
         *
         * @param text SSE 文本
         * @throws IOException 写出失败
         */
        private void write(String text) throws IOException {
            output.write(text.getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        /**
         * 标记结束并释放等待方。
         */
        private void finish() {
            if (closed) {
                return;
            }
            closed = true;
            done.complete(null);
        }
    }

    /**
     * 从新 Task 请求构造定义。
     *
     * @param request 新 Task 请求
     * @return 已校验的 Task 定义
     */
    private static TaskDefinition taskDefinition(WebDtos.NewTaskRequest request) {
        return new TaskDefinition(requireText(request.goal(), "Task 目标不能为空"),
                constraints(request.constraints()));
    }

    /**
     * 规范化约束列表。
     *
     * @param constraints 请求中的约束，可能为空
     * @return 保持原顺序的非空约束列表
     */
    private static List<String> constraints(List<String> constraints) {
        if (constraints == null) {
            return List.of();
        }
        for (String constraint : constraints) {
            if (constraint == null || constraint.isBlank()) {
                throw ApiException.invalidInput("约束不能包含空白项");
            }
        }
        return constraints;
    }

    /**
     * 解析会话模式。
     *
     * @param value 请求中的模式文本
     * @return 已识别模式
     */
    private static Mode parseMode(String value) {
        String text = requireText(value, "模式不能为空");
        try {
            return Mode.valueOf(text);
        } catch (IllegalArgumentException invalid) {
            throw ApiException.invalidInput("模式必须是 NORMAL 或 YOLO");
        }
    }

    /**
     * 解析审批决定。
     *
     * @param value 请求中的决定文本
     * @return 已识别决定
     */
    private static Decision parseDecision(String value) {
        String text = requireText(value, "审批决定不能为空");
        try {
            return Decision.valueOf(text);
        } catch (IllegalArgumentException invalid) {
            throw ApiException.invalidInput("审批决定必须是 APPROVED 或 DENIED");
        }
    }

    /**
     * 要求请求方法匹配。
     *
     * @param actual 实际方法
     * @param expected 期望方法
     * @param message 不匹配时的说明
     */
    private static void requireMethod(String actual, String expected, String message) {
        if (!actual.equals(expected)) {
            throw ApiException.methodNotAllowed(message);
        }
    }

    /**
     * 校验必填文本。
     *
     * @param value 原值
     * @param message 缺失时的说明
     * @return 去除首尾空白后的文本
     */
    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw ApiException.invalidInput(message);
        }
        return value.strip();
    }

    /**
     * 校验必填文本并保留原始空白和换行。
     *
     * @param value 原值
     * @param message 缺失时的说明
     * @return 未经裁剪的原始文本
     */
    private static String requireNonBlankText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw ApiException.invalidInput(message);
        }
        return value;
    }

    /**
     * 拆分请求路径段。
     *
     * @param path 请求路径
     * @return 不含空段的路径段
     */
    private static List<String> pathParts(String path) {
        return Arrays.stream(path.split("/")).filter(part -> !part.isEmpty()).toList();
    }

    /**
     * 写出 JSON 响应。
     *
     * @param exchange 当前 HTTP 交换
     * @param status HTTP 状态码
     * @param body 响应对象
     * @throws IOException 写出响应失败
     */
    private void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JsonCodec.write(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    /**
     * 写出统一错误响应。响应已经开始时保持原响应不变。
     *
     * @param exchange 当前 HTTP 交换
     * @param failure 要映射的 API 异常
     */
    private void writeError(HttpExchange exchange, ApiException failure) {
        try {
            if (exchange.getResponseCode() != -1) {
                return;
            }
            writeJson(exchange, failure.status(), new WebDtos.ErrorResponse(
                    new WebDtos.ErrorBody(failure.code(), failure.getMessage())));
        } catch (IOException | RuntimeException ignored) {
            LOGGER.log(System.Logger.Level.DEBUG, "写回错误响应失败");
        }
    }
}
