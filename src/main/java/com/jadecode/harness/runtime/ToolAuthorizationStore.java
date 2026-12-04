package com.jadecode.harness.runtime;

import com.jadecode.harness.storage.ExternalWorkspaceStore.Choice;
import com.jadecode.harness.storage.ExternalWorkspaceStore;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 保存 Session 的 Shell 授权模式和绑定原 Tool Call 的逐次授权。
 * 普通模式按项目明确预授权的范围放行 Shell，其余按次申请。YOLO 仅自动放行 Sandbox 内的离线 Shell。
 * 联网访问总是根据绑定该 Tool Call 及访问目标的授权记录核验。
 */
public interface ToolAuthorizationStore {
    /** 取得同一数据库中的目录授权记录。
     * @return 当前服务的目录授权存储
     */
    ExternalWorkspaceStore externalWorkspaces();

    /**
     * 查询 Session 当前的 Shell 授权模式。新会话的初始模式为普通模式。
     *
     * @param sessionId Session ID
     * @return 已提交的模式，Session 不存在时为空
     */
    Optional<Mode> readSessionMode(String sessionId);

    /**
     * 在同一事务内检查 Session 空闲并保存用户选择的模式。排队或进行中的 run 均占用 Session。
     * 模式修改与新 run 受理协调，先提交的模式供新 run 采用。
     *
     * @param sessionId Session ID
     * @param mode 用户明确选择的模式
     * @return 模式已保存时为 true，Session 被占用时为 false
     * @throws java.util.NoSuchElementException 指定的 Session 不存在
     */
    boolean setSessionMode(String sessionId, Mode mode);

    /**
     * 读取受理首条消息时随 run 持久化的授权模式，供排队启动和恢复使用。
     *
     * @param runId run ID
     * @return 原受理模式，run 不存在时为空
     */
    Optional<Mode> readRunMode(String runId);

    /**
     * 在工具执行前登记针对原 Tool Call 的授权请求，并保存该 run 等待授权的原因。
     * 同一调用和授权范围重复登记时返回原记录，包括已提交的决定。
     *
     * @param toolCallId 需要授权的已持久化 Tool Call ID
     * @param networkTargets 申请访问的目标，离线调用使用空列表
     * @return 已提交的逐次授权请求
     * @throws java.util.NoSuchElementException 指定的工具调用不存在
     * @throws IllegalStateException 授权范围与原记录冲突，或 run 已中止、正在中止或调用已启动或结束
     */
    Approval requestApproval(String toolCallId, List<String> networkTargets);

    /**
     * 读取原调用的授权请求和已提交决定，供等待与进程重启后续接使用。
     *
     * @param toolCallId 原 Tool Call ID
     * @return 逐次授权记录，尚未登记时为空
     */
    Optional<Approval> findApproval(String toolCallId);

    /**
     * 查询原 run 当前可由用户决定的授权请求。使用同一已提交视图核对 run 状态、中止意图和授权决定。
     * 原 run 中 Executor 或当前 Verifier 等待的原调用都可通过此入口查到。
     *
     * @param runId 原 run ID
     * @return 当前等待决定的已提交记录，没有可处理的请求时为空
     * @throws java.util.NoSuchElementException run 不存在
     */
    Optional<Approval> findPendingApproval(String runId);

    /**
     * 保存用户对原申请范围的决定，并清除相应的等待原因。重复提交相同决定返回原记录。
     * 决定提交后，Runtime 才能按批准的范围发起原调用，或为拒绝执行保存结果。
     *
     * @param toolCallId 已登记授权请求的原 Tool Call ID
     * @param directoryChoice 用户选择的只读目录范围和期限
     * @param decision 用户的批准或拒绝
     * @return 已提交的授权记录及决定
     * @throws java.util.NoSuchElementException 指定调用没有授权请求
     * @throws IllegalStateException 已有不同决定，或所属 run 正在中止或已经终结
     */
    Approval saveDecision(String toolCallId, Decision decision, Choice directoryChoice);

    /** Session 选择的 run Shell 授权模式。 */
    enum Mode {
        /** 使用项目预授权范围与逐次授权。 */
        NORMAL,
        /** 自动批准已隔离环境中的离线 Shell。 */
        YOLO
    }

    /** 用户对已登记范围作出的决定。 */
    enum Decision {
        /** 允许执行原 Tool Call，并沿用请求中的目标范围。 */
        APPROVED,
        /** 拒绝执行原 Tool Call。 */
        DENIED
    }

    /**
     * 表示按 Tool Call 持久化的授权信息。
     *
     * @param toolCallId 原调用的持久 ID
     * @param runId 原调用所属的 run ID，供调度方在决定后按 run 续接推进
     * @param networkTargets 此次授权对应的联网目标，离线请求使用空列表
     * @param decision 已保存的用户决定，等待用户处理时为空
     */
    record Approval(String toolCallId, String runId, List<String> networkTargets, Optional<Decision> decision) {

        /**
         * 保存按 Tool Call 持久化的授权信息。
         *
         * @param toolCallId 原调用的持久 ID
         * @param runId 原调用所属的 run ID，供调度方在决定后按 run 续接推进
         * @param networkTargets 此次授权对应的联网目标，离线请求使用空列表
         * @param decision 已保存的用户决定，等待用户处理时为空
         */
        public Approval {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(networkTargets, "networkTargets");
            Objects.requireNonNull(decision, "decision");
            networkTargets = List.copyOf(networkTargets);
        }
    }
}
