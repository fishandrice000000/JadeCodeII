package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.HarnessService;
import com.jadecode.harness.context.ContextCompactor;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.task.TaskContextSnapshot;
import com.jadecode.harness.task.TaskMemoryView;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongFunction;

/** 将分支声明装配为可见性、压缩和出站调用组件，并记录实际决策。 */
final class ForkServicePolicies implements TaskMemoryView {

    /** 已核对的分支声明。 */
    private final ForkServicePlan plan;

    /** 派生前各 Task 的已发布版本。 */
    private final Map<String, Long> ceilings;

    /** 与本次运行的其他试次互不共用的出站命名空间。 */
    private final String namespace;

    /** 保证与历史所见作用域一致的实际工作目录。 */
    private final Path workspace;

    /** 本进程从已发布定义生成的无条目目录，查找按 Task 与版本共同定位。 */
    private final Map<DirectoryKey, TaskContextSnapshot> redactedDirectories = new ConcurrentHashMap<>();

    /** 已作出的记忆可见决策。 */
    private final ConcurrentLinkedQueue<ObjectNode> memoryEvents = new ConcurrentLinkedQueue<>();

    /** 实际调用压缩组件及其返回结果。 */
    private final ConcurrentLinkedQueue<ObjectNode> compactions = new ConcurrentLinkedQueue<>();

    /** 已交给适配器发送的请求身份，不记录凭据或请求正文。 */
    private final ConcurrentLinkedQueue<ObjectNode> outbound = new ConcurrentLinkedQueue<>();

    /**
     * 固定一个试次进程使用的干预和出站身份。
     *
     * @param plan 已验证的方案
     * @param ceilings 分叉时已冻结的版本上界
     * @param namespace 派生数据库身份，前缀使用新分配的身份
     * @param workspace 试次服务使用的规范绝对工作区
     */
    ForkServicePolicies(ForkServicePlan plan, Map<String, Long> ceilings, String namespace, Path workspace) {
        this.plan = plan;
        this.ceilings = Map.copyOf(ceilings);
        this.namespace = namespace;
        this.workspace = workspace;
    }

    /**
     * 将当前方案装配为实际使用的 Harness 组件。
     *
     * @return 记忆可见性、压缩构造和出站准备组件
     */
    HarnessService.Components components() {
        return new HarnessService.Components(this, (standard, retained) -> {
            ContextCompactor delegate = standard.apply(plan.compactor().equals("retain-none") ? 0 : retained);
            return (execution, maxAttempts) -> compact(delegate, execution, maxAttempts);
        }, this::prepare);
    }

    /** {@inheritDoc} */
    @Override
    public Optional<TaskSnapshot> select(TaskSnapshot published, LongFunction<Optional<TaskSnapshot>> readVersion) {
        long ceiling = ceiling(published.taskId());
        Optional<TaskSnapshot> selected;
        if (published.version() <= ceiling) {
            selected = Optional.of(published);
        } else {
            selected = ceiling == 0 ? Optional.empty() : readVersion.apply(ceiling);
        }
        ObjectNode receipt = memoryEvent("SELECT", published.taskId(), published.version());
        selected.ifPresent(snapshot -> receipt.put("selectedVersion", snapshot.version()));
        memoryEvents.add(receipt);
        if (!hidden()) {
            return selected;
        }
        return selected.map(snapshot -> {
            TaskSnapshot redacted = new TaskSnapshot(snapshot.taskId(), snapshot.version(),
                    snapshot.contentVersion(), snapshot.definition(), List.of(), snapshot.coveredHistory());
            redactedDirectories.computeIfAbsent(new DirectoryKey(snapshot.taskId(), snapshot.version()),
                    ignored -> TaskContextSnapshot.render(redacted, workspace));
            return redacted;
        });
    }

    /** {@inheritDoc} */
    @Override
    public boolean permitsReplay(TaskContextSnapshot previous) {
        boolean redacted = previous.equals(redactedDirectories.get(new DirectoryKey(previous.taskId(),
                previous.version())));
        boolean allowed = previous.version() <= ceiling(previous.taskId()) && (!hidden() || redacted);
        ObjectNode event = memoryEvent("REPLAY", previous.taskId(), previous.version()).put("allowed", allowed);
        if (allowed && hidden()) {
            event.put("redacted", true);
        }
        memoryEvents.add(event);
        return allowed;
    }

    /** {@inheritDoc} */
    @Override
    public boolean permitsRead(String tool, TaskSnapshot latest, long requestedVersion) {
        boolean allowed = !hidden() && requestedVersion <= ceiling(latest.taskId());
        memoryEvents.add(memoryEvent("READ", latest.taskId(), requestedVersion).put("tool", tool)
                .put("allowed", allowed));
        return allowed;
    }

    /** {@inheritDoc} */
    @Override
    public boolean permitsReminder(TaskSnapshot snapshot) {
        return !hidden() && plan.version().equals("LATEST");
    }

    /**
     * 返回 Task 在当前策略下可读取的最大版本。
     *
     * @param taskId 发布版本所属 Task
     * @return 固定模式下的冻结版本，Task 不在检查点时为零；最新模式使用无额外上限
     */
    private long ceiling(String taskId) {
        return plan.version().equals("FIXED") ? ceilings.getOrDefault(taskId, 0L) : Long.MAX_VALUE;
    }

    /**
     * 判断当前视图是否隐藏已发布条目。
     *
     * @return 隐藏时为真
     */
    private boolean hidden() {
        return plan.visibility().equals("HIDDEN");
    }

    /**
     * 构造不带记忆正文的视图决策记录。
     *
     * @param operation 决策类型
     * @param taskId 快照所属 Task
     * @param version 被考察的版本
     * @return 新的记录对象
     */
    private static ObjectNode memoryEvent(String operation, String taskId, long version) {
        return ForkServicePlan.JSON.createObjectNode().put("operation", operation).put("taskId", taskId)
                .put("version", version);
    }

    /**
     * 调用选定的压缩器，记录实际调用、终态和覆盖端点。
     *
     * @param delegate 实际产生及发布摘要的压缩组件
     * @param execution 本次压缩归属的角色执行
     * @param maxAttempts 允许的摘要请求尝试次数
     * @return 压缩器实际返回的结果
     * @throws InterruptedException 压缩中途被中断
     */
    private ContextCompactor.Result compact(ContextCompactor delegate, Execution execution, int maxAttempts)
            throws InterruptedException {
        ObjectNode call = ForkServicePlan.JSON.createObjectNode().put("runId", execution.runId())
                .put("sessionId", execution.sessionId());
        execution.verificationId().ifPresent(id -> call.put("verificationId", id));
        try {
            ContextCompactor.Result result = delegate.compact(execution, maxAttempts);
            call.put("status", result.status().name());
            result.summary().ifPresent(summary -> call.put("coveredThroughTurnId", summary.coveredThroughRequestId()));
            return result;
        } catch (InterruptedException interrupted) {
            call.put("status", "INTERRUPTED");
            throw interrupted;
        } catch (RuntimeException failure) {
            call.put("status", "FAILED");
            throw failure;
        } finally {
            compactions.add(call);
        }
    }

    /**
     * 为每种模型用途准备独立的出站身份，并在尝试已登记后记录适配器发送调用。
     * OpenCode Go 的身份进入供应商请求头，其他适配器沿用其无会话协议。
     *
     * @param adapter 使用试次模型来源的适配器
     * @param purpose 当前模型请求的用途
     * @param requestId 用于关联模型尝试审计的逻辑 ID
     * @param request 原始持久输入及请求身份
     * @return 不会改写持久输入的发送入口
     */
    private ModelAdapter.PreparedCall prepare(ModelAdapter adapter, Purpose purpose, String requestId,
            ModelRequest request) {
        ModelInput input = request.input();
        ModelInput.Options old = input.options();
        String scope = old.providerSessionId().orElseGet(() -> purpose == Purpose.ROLLOUT
                ? request.id()
                : request.runId());
        String identity = "jadecodeii-" + namespace + "-" + purpose.name().toLowerCase(Locale.ROOT) + "-"
                + UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8));
        boolean go = old.provider().equals("opencode-go");
        ModelRequest outgoing = request;
        if (go) {
            var options = new ModelInput.Options(old.provider(), old.model(), Optional.of(identity),
                    old.maxOutputTokens(), old.reasoningEffort());
            outgoing = new ModelRequest(request.id(), request.runId(), request.verificationId(), request.turnNumber(),
                    new ModelInput(options, input.systemInstructions(), input.messages(), input.tools()));
        }
        ModelAdapter.PreparedCall prepared = adapter.prepare(outgoing);
        return (attempt, updates) -> {
            ObjectNode call = ForkServicePlan.JSON.createObjectNode().put("requestId", requestId)
                    .put("runId", request.runId()).put("purpose", purpose.name()).put("attempt", attempt)
                    .put("outboundScope", identity).put("provider", old.provider());
            if (go) {
                call.put("providerSessionId", identity);
            }
            request.verificationId().ifPresent(id -> call.put("verificationId", id));
            outbound.add(call);
            return prepared.send(attempt, updates);
        };
    }

    /**
     * 封存配置决策和停止前已经观测到的实际组件调用。
     *
     * @param output 回执的目标文件
     * @throws IOException 无法写出回执
     */
    void write(Path output) throws IOException {
        ObjectNode receipt = ForkServicePlan.JSON.createObjectNode().put("id", plan.id())
                .put("outboundNamespace", namespace);
        ObjectNode memory = plan.taskMemory(ceilings);
        memory.set("events", ForkServicePlan.JSON.valueToTree(memoryEvents));
        receipt.set("taskMemory", memory);
        receipt.putObject("contextCompactor").put("component", plan.compactor())
                .set("calls", ForkServicePlan.JSON.valueToTree(compactions));
        receipt.set("outbound", ForkServicePlan.JSON.valueToTree(outbound));
        ForkServicePlan.write(output, receipt);
    }

    /**
     * 区分同一服务中不同 Task 发布版本的目录。
     *
     * @param taskId 所属 Task
     * @param version 发布版本
     */
    private record DirectoryKey(String taskId, long version) {
    }
}
