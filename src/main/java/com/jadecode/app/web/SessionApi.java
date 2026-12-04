package com.jadecode.app.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Decision;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.storage.ExecutionStore.MessageAcceptance;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskStore.BindingTarget;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 供本地 HTTP 接入层调用的会话操作。写入操作返回时，相应的受理、控制或设置记录已经提交。
 * 查询返回已提交的数据，服务端可以在浏览器断开后独立推进 run。
 */
public interface SessionApi {

    /**
     * 创建使用指定 Workspace 并绑定 Task 的会话。用户必须选择已有 Task 或提交新 Task 的定义。
     * 需要创建 Task 时，在同一事务中保存初始版本和会话归属。
     *
     * @param workspace 会话使用的有效 Workspace 目录
     * @param task 创建会话时选定的已有 Task 或新定义
     * @return 已提交的会话，包含服务分配的 ID
     * @throws NoSuchElementException 所选已有 Task 不存在
     * @throws IllegalArgumentException 工作目录无效
     */
    Session createSession(Path workspace, BindingTarget task);

    /**
     * 列出已有会话供用户打开，按会话 ID 升序排列。
     *
     * @return 已提交的 Session 列表，没有会话时返回空列表
     */
    List<Session> listSessions();

    /**
     * 按创建顺序列出当前 Task 摘要，供创建 Session 时选择已有 Task。
     *
     * @return 当前 Task 的摘要，没有 Task 时返回空列表
     */
    List<TaskSummary> listTasks();

    /**
     * 查询打开既有会话时需要的 Workspace、Task 绑定和当前授权模式。
     *
     * @param sessionId 要打开的会话 ID
     * @return 已保存的会话及模式，找不到会话时为空
     */
    Optional<SessionDetails> findSession(String sessionId);

    /**
     * 持久化消息归属后安排异步推进。空闲会话创建 run，已有排队或进行中 run 时追加到原 run。
     * 同一会话中相同请求 ID 和正文重试时返回首次受理回执，正文变化时返回冲突。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端为此消息分配的请求 ID
     * @param body 用户消息正文，用于受理和重复提交比较
     * @return 含原消息 ID 和 run ID 的持久回执，或请求 ID 冲突
     * @throws NoSuchElementException 会话不存在
     */
    MessageAcceptance submitMessage(String sessionId, String requestId, String body);

    /**
     * 查询当前已提交的 run 阶段、状态和适用的排队、等待或中止原因。
     *
     * @param runId 原 run ID
     * @return 运行状态，找不到 run 时为空
     */
    Optional<Run> findRun(String runId);

    /**
     * 按持久顺序读取会话的消息、模型回复和工具批次。
     * 原 run 中未处理的追加消息保留原归属，后续纳入时可按实际关联的模型请求显示。
     *
     * @param sessionId 需要回看的会话 ID
     * @return 已提交的会话历史，找不到会话时为空
     */
    Optional<SessionHistory> readHistory(String sessionId);

    /**
     * 在同一提交位置读取 History、最近接受的 run 状态和实时订阅所需的游标。
     *
     * @param sessionId 需要载入或重新连接的会话 ID
     * @return 一致快照，找不到会话时为空
     */
    Optional<HistorySnapshot> readSnapshot(String sessionId);

    /**
     * 按提交顺序读取原 run 的独立验收报告。
     *
     * @param runId 提交验收的原 run ID
     * @return 已提交的报告及其原始证据序号，尚无报告时返回空列表
     * @throws NoSuchElementException run 不存在
     */
    List<Evidence<VerificationReport>> readVerificationReports(String runId);

    /**
     * 提交用户触发的中止意图，随后由 Runtime 停止执行并提交终态。
     * 重复请求沿用初次持久化的原因。
     *
     * @param runId 用户选择取消的 run ID
     * @param reason 需要持久保存的取消原因
     * @return 已登记意图时返回首次有效原因，run 已终结时为空
     * @throws NoSuchElementException run 不存在
     */
    Optional<String> requestAbort(String runId, String reason);

    /**
     * 查询 run 当前等待用户处理的持久授权请求，供重新打开页面或状态变化时加载。
     * 返回投影包含原调用的工具名、完整参数、联网目标及可选的验收身份，页面据此展示待审批范围。
     *
     * @param runId 正在推进的原 run ID
     * @return 原 Tool Call ID、工具名、参数和授权目标，当前无待处理请求时为空
     * @throws NoSuchElementException run 不存在
     * @throws IllegalStateException 授权请求已提交但无法还原原调用
     */
    Optional<PendingApproval> findPendingApproval(String runId);

    /**
     * 持久化用户对原调用的授权决定。批准或拒绝后由 Runtime 安排该调用的后续处理。
     * 重复提交相同决定返回原记录。
     *
     * @param toolCallId 已登记授权请求的原 Tool Call ID
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 用户对原申请范围作出的批准或拒绝
     * @return 已保存的授权决定及原调用的展示信息
     * @throws NoSuchElementException 原调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或所属 run 正在中止或已经终结
     */
    DecisionResult decideToolCall(String toolCallId, Decision decision, Choice directoryChoice);

    /**
     * 发布用户明确设定的 Task 共享目标和约束。
     * 用户编辑立即生效，已发布的语义记忆和覆盖范围沿用原有内容。
     *
     * @param taskId 用户要编辑的 Task ID
     * @param definition 新的共享目标和约束
     * @return 已发布的 Task 版本
     * @throws NoSuchElementException Task 不存在
     */
    TaskSnapshot updateTaskDefinition(String taskId, TaskDefinition definition);

    /**
     * 读取 Task 最新已发布的完整快照。
     *
     * @param taskId 要读取的 Task ID
     * @return 最新版本的定义、记忆和覆盖范围，Task 不存在时为空
     */
    Optional<TaskSnapshot> findTask(String taskId);

    /**
     * 按版本号读取 Task 发布时冻结的完整快照。
     *
     * @param taskId 要读取的 Task ID
     * @param version 要读取的版本号
     * @return 指定版本的快照，Task 或版本不存在时为空
     * @throws IllegalArgumentException 版本号小于一
     */
    Optional<TaskSnapshot> findTaskVersion(String taskId, long version);

    /**
     * 按版本顺序读取 Task 的变更记录。
     *
     * @param taskId 要读取的 Task ID
     * @return 已提交的各版本变更
     * @throws NoSuchElementException Task 不存在
     */
    List<VersionChange> readTaskChanges(String taskId);

    /**
     * 在会话空闲时切换 Shell 授权模式。下一次受理新 run 时使用提交后的模式。
     * YOLO 只自动放行 Sandbox 内的离线 Shell，联网调用继续使用单次授权。
     *
     * @param sessionId 用户当前操作的会话 ID
     * @param mode 用户选择的模式
     * @return 已保存时为 true，会话仍有排队或进行中 run 时为 false
     * @throws NoSuchElementException 会话不存在
     */
    boolean setSessionMode(String sessionId, Mode mode);

    /** 重置已闲置的 Executor 环境。
     * @param sessionId 会话标识
     * @return 已重置时为真，会话忙时为假
     * @throws java.io.IOException 容器清理未完成
     */
    boolean resetSandbox(String sessionId) throws java.io.IOException;

    /** 查询 Task 中可复用的只读目录授权。
     * @param task Task ID
     * @return 有效授权列表
     */
    List<ExternalWorkspaceStore.Grant> directoryGrants(String task);

    /** 撤销 Task 授权并等待使用它的环境停机。
     * @param task Task ID
     * @param grant 授权 ID
     * @throws java.io.IOException 停机未完成
     */
    void revokeDirectory(String task, String grant) throws java.io.IOException;

    /** 通知 Docker 管理器结束被撤销授权的在途调用。 */
    @FunctionalInterface
    interface StopDirectoryUse {
        /** 确认一代容器停止。
         * @param reg 待停止的登记
         * @throws java.io.IOException 停止未确认
         */
        void stop(com.jadecode.harness.tool.Sandbox.Registration reg) throws java.io.IOException;
    }

    /** 提供会话开发环境的重置操作。 */
    @FunctionalInterface
    interface SandboxReset {
        /** 在会话空闲时释放停放的容器。
         * @param sessionId 会话标识
         * @return 已重置或本无容器时为真
         * @throws java.io.IOException 容器操作未确认
         */
        boolean reset(String sessionId) throws java.io.IOException;
    }

    /**
     * 保存打开会话所需的信息和当前 Shell 授权设置。
     *
     * @param session 持久会话、Workspace 与 Task 归属
     * @param mode 已保存的会话授权模式
     */
    record SessionDetails(Session session, Mode mode) {
    }

    /**
     * 保存待审批原调用的展示投影。
     *
     * @param toolCallId 原 Tool Call 的持久 ID
     * @param runId 原调用所属的 run ID
     * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
     * @param toolName 模型选择的工具名
     * @param arguments 原调用块的完整参数对象
     * @param directory 外部目录审批范围，普通调用为空
     * @param networkTargets 本次授权申请覆盖的联网目标，离线调用为空列表
     */
    record PendingApproval(String toolCallId, String runId, Optional<String> verificationId, String toolName,
            ObjectNode arguments, List<String> networkTargets, ExternalWorkspaceStore.Request directory) {

        /**
         * 保存待审批投影并固定参数副本。
         *
         * @param toolCallId 原 Tool Call 的持久 ID
         * @param runId 原调用所属的 run ID
         * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
         * @param toolName 模型选择的工具名
         * @param arguments 原调用块的完整参数对象
         * @param directory 外部目录审批范围，普通调用为空
         * @param networkTargets 本次授权申请覆盖的联网目标，离线调用为空列表
         * @throws IllegalArgumentException 工具名为空白或联网目标含空白项
         */
        public PendingApproval {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(toolName, "toolName");
            arguments = Objects.requireNonNull(arguments, "arguments").deepCopy();
            networkTargets = List.copyOf(networkTargets);
            if (toolName.isBlank()) {
                throw new IllegalArgumentException("Tool name cannot be blank");
            }
            for (String target : networkTargets) {
                if (target == null || target.isBlank()) {
                    throw new IllegalArgumentException("Network targets cannot contain blank entries");
                }
            }
        }

        /**
         * 返回参数对象的独立副本。
         *
         * @return 原调用块的完整参数对象
         */
        @Override
        public ObjectNode arguments() {
            return arguments.deepCopy();
        }
    }

    /**
     * 保存已经提交的审批决定及原调用展示信息。
     *
     * @param toolCallId 原 Tool Call 的持久 ID
     * @param runId 原调用所属的 run ID
     * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
     * @param toolName 模型选择的工具名
     * @param networkTargets 本次授权决定覆盖的联网目标，离线调用为空列表
     * @param decision 已保存的批准或拒绝决定
     */
    record DecisionResult(String toolCallId, String runId, Optional<String> verificationId, String toolName,
            List<String> networkTargets, Decision decision) {

        /**
         * 保存审批决定并校验展示字段。
         *
         * @param toolCallId 原 Tool Call 的持久 ID
         * @param runId 原调用所属的 run ID
         * @param verificationId Verifier 调用所属的正式验收 ID，Executor 调用为空
         * @param toolName 模型选择的工具名
         * @param networkTargets 本次授权决定覆盖的联网目标，离线调用为空列表
         * @param decision 已保存的批准或拒绝决定
         * @throws IllegalArgumentException 工具名为空白或联网目标含空白项
         */
        public DecisionResult {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(decision, "decision");
            networkTargets = List.copyOf(networkTargets);
            if (toolName.isBlank()) {
                throw new IllegalArgumentException("Tool name cannot be blank");
            }
            for (String target : networkTargets) {
                if (target == null || target.isBlank()) {
                    throw new IllegalArgumentException("Network targets cannot contain blank entries");
                }
            }
        }
    }
}
