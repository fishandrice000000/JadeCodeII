package com.jadecode.harness.runtime;

import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** 在同一份持久执行规则下推进 Executor 或某次独立验收的 Verifier。 */
public interface AgentLoop {

    /**
     * 从指定角色已提交的断点推进，直到产生最终答复、切换阶段、等待授权或中止。
     *
     * <p>新模型请求先提交输入快照及消息关联，每次尝试先登记再发送。重试复用快照和请求位置，
     * 尝试数跨重启累计。可重试错误在配置上限内重试，耗尽尝试仍缺少完整回复时记录原因并中止。
     * 完整回复与整批 Tool Calls 原子提交后计入该角色的额度。
     * 工具按原顺序处理授权、启动和结果，前一项的最终结果提交后才启动下一项。
     * 达到回复额度后继续收尾已提交的普通工具批次，需要再次推理时中止。</p>
     *
     * <p>恢复时优先处理中止意图。已有最终结果直接复用，等待授权的调用读取原决定。
     * 有启动记录且缺少最终结果时，确认旧环境已停止后按策略重试或核对。
     * 证据不足且无法安全重试时，原子提交结果未知和同批尾部的未执行结果。
     * 原镜像缺失时记录所需镜像并中止 run。</p>
     *
     * <p>模型适配器传出的展示片段携带原请求 ID 和已登记的尝试序号，交给 Runtime 转发。
     * Runtime 的展示接收端在调用期间接收片段，执行进度仍以持久化提交为依据。</p>
     *
     * @param execution 本次推进使用的会话、角色历史、工作目录和回复额度
     * @param onUpdate 接收当前执行角色的实时模型片段，由 Runtime 提供
     * @return 本次推进停止的原因，供 Runtime 安排后续动作
     * @throws InterruptedException 当前线程在模型、工具或环境操作中被中断，恢复依据最新已提交断点
     */
    StopReason run(Execution execution, Consumer<ModelUpdate> onUpdate) throws InterruptedException;

    /**
     * 指明一段循环使用的持久历史和工作环境。Executor 使用原 Session History，Verifier 使用对应验收的独立 History。
     *
     * @param sessionId 原 Session ID
     * @param runId 原 run ID
     * @param verificationId 正式验收 ID，Executor 时为空
     * @param workingDirectory Executor 使用 Workspace，Verifier 使用已登记的验收副本
     * @param replyLimit 当前角色的完整回复额度，恢复时沿用已保存的值
     * @param workspace 原 Session 的 Workspace，用于按项目查找预授权命令和重映射副本缓存
     */
    record Execution(String sessionId, String runId, Optional<String> verificationId, Path workingDirectory,
            int replyLimit, Path workspace) {

        /**
         * 创建沿用工作目录作为原 Workspace 的执行描述，供 Executor 路径使用。
         *
         * @param sessionId 原 Session ID
         * @param runId 原 run ID
         * @param verificationId 正式验收 ID，Executor 时为空
         * @param workingDirectory Executor 使用 Workspace，Verifier 使用验收副本
         * @param replyLimit 当前角色的完整回复额度
         */
        public Execution(String sessionId, String runId, Optional<String> verificationId, Path workingDirectory,
                int replyLimit) {
            this(sessionId, runId, verificationId, workingDirectory, replyLimit, workingDirectory);
        }

        /**
         * 保存一段循环使用的角色和历史位置。
         *
         * @param sessionId 原 Session ID
         * @param runId 原 run ID
         * @param verificationId 正式验收 ID，Executor 时为空
         * @param workingDirectory Executor 使用 Workspace，Verifier 使用已登记的验收副本
         * @param replyLimit 当前角色的完整回复额度，恢复时沿用已保存的值
         * @param workspace 原 Session 的 Workspace
         * @throws IllegalArgumentException 回复额度小于一
         */
        public Execution {
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(workingDirectory, "workingDirectory");
            Objects.requireNonNull(workspace, "workspace");
            if (replyLimit < 1) {
                throw new IllegalArgumentException("Reply limit must be positive");
            }
        }
    }

    /**
     * 将一次模型尝试的实时展示片段关联到原 run 和请求。
     *
     * @param runId 本次模型请求所属的原 run ID
     * @param verificationId Verifier 的正式验收 ID，Executor 使用空值
     * @param modelRequestId 已持久化的逻辑模型请求 ID
     * @param attemptNumber 当前请求已登记的尝试序号，从一开始
     * @param update 适配器交付的展示片段
     */
    record ModelUpdate(String runId, Optional<String> verificationId, String modelRequestId, int attemptNumber,
            StreamUpdate update) {
    }

    /** 表示角色循环将控制权交回 Runtime 的原因。 */
    enum StopReason {
        /** 最终答复已提交，Runtime 按当前角色和交付条件处理答复。 */
        FINAL_REPLY,
        /** 授权请求已经保存，等待用户决定期间保留进行中状态及执行资格。 */
        WAITING_FOR_APPROVAL,
        /** 新阶段已经持久提交，Runtime 切换到对应角色。 */
        PHASE_CHANGED,
        /** 尚待确认旧环境停止，当前 run 继续持有资格。 */
        WAITING_FOR_SANDBOX_STOP,
        /** 中止终态已提交。 */
        ABORTED
    }
}
