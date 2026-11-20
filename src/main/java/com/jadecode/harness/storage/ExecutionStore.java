package com.jadecode.harness.storage;

import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 提供消息受理及模型和工具执行的持久化操作。
 * 每次写入成功返回时，其约定的记录已整体提交。
 */
public interface ExecutionStore {

    /**
     * 原子保存用户消息与大轮次归属。空闲时创建大轮次，有未结束的大轮次时向该轮追加。
     * 同一会话以原请求 ID 和正文重试时返回原回执。原请求 ID 对应另一正文时返回冲突。
     *
     * @param sessionId 接收消息的会话 ID
     * @param requestId 客户端分配的消息请求 ID
     * @param body 用户提交的正文
     * @return 已受理的回执或请求 ID 冲突
     */
    MessageAcceptance acceptUserMessage(String sessionId, String requestId, String body);

    /**
     * 在首次发送前一并保存固定输入和按会话顺序纳入的消息关联。
     * 消息保留受理时的大轮次归属，重试继续使用已保存的输入和关联。
     *
     * @param request 带有输入快照及稳定位置的模型请求
     * @param includedMessageIds 本次纳入的待处理会话消息 ID
     */
    void saveModelRequest(ModelRequest request, List<String> includedMessageIds);

    /**
     * 在向模型发起一次尝试前递增该逻辑请求的持久尝试次数。
     *
     * @param requestId 已保存的模型请求 ID
     * @return 新的累计尝试次数
     */
    int recordModelAttempt(String requestId);

    /**
     * 读取同一逻辑模型请求的固定输入、尝试次数以及已提交的完整回复。
     *
     * @param requestId 模型请求 ID
     * @return 已提交的请求进度，请求不存在时返回空值
     */
    Optional<ModelProgress> readModelProgress(String requestId);

    /**
     * 原子保存完整回复及有序 Tool Call 批次。
     * 每个模型请求最多保存一条完整回复，回复提交后计入所属执行角色的额度。
     *
     * @param reply 完整回复及已经分配持久 ID 的整批调用
     */
    void saveModelReply(StoredModelReply reply);

    /**
     * 保存实例归属、唯一容器名及镜像，提交成功后可创建 Sandbox。
     *
     * @param registration Sandbox 的持久登记
     */
    void registerSandbox(Sandbox.Registration registration);

    /**
     * 在发起工具执行前保存该次启动记录。
     * 串行批次的下一条调用在前一条的最终结果提交后才启动。
     *
     * @param attempt 关联原调用和 Sandbox 的启动记录
     */
    void recordToolStart(ToolAttempt attempt);

    /**
     * 保存单次调用的最终结果。每条 Tool Call 最多有一条最终结果。
     * 结果未知时由 {@link #saveUnknownToolBatch} 同时处理该批剩余调用。
     *
     * @param result 对应原 Tool Call 的最终结果
     */
    void saveToolResult(ToolResult result);

    /**
     * 确认旧执行停止后，在一个事务中保存结果未知的结论及同批尚未启动的所有未执行结果。
     * 原批次中已完成的调用结果继续保留。
     *
     * @param unknown 对应原调用的 {@code OUTCOME_UNKNOWN} 结果
     * @param unstartedTail 同批尚未启动的调用的 {@code NOT_EXECUTED} 结果，按批次顺序排列
     */
    void saveUnknownToolBatch(ToolResult unknown, List<ToolResult> unstartedTail);

    /**
     * 按原回复中的调用顺序读取整批 Tool Call 的持久执行进度。
     *
     * @param replyId 已提交的完整模型回复 ID
     * @return 按批次顺序排列的调用、启动记录及最终结果
     */
    List<ToolProgress> readToolProgress(String replyId);

    /** 表示受理用户消息得到的持久回执或冲突。 */
    sealed interface MessageAcceptance permits MessageReceipt, RequestConflict {
    }

    /**
     * 标识用户消息首次受理时获得的稳定回执。
     *
     * @param messageId 已受理的会话消息 ID
     * @param turnId 受理消息时关联的大轮次 ID
     */
    record MessageReceipt(String messageId, String turnId) implements MessageAcceptance {

        /**
         * 保存消息的持久身份和原始大轮次归属。
         *
         * @param messageId 已受理的会话消息 ID
         * @param turnId 受理消息时关联的大轮次 ID
         */
        public MessageReceipt {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(turnId, "turnId");
        }
    }

    /** 表示同一会话已用该客户端请求 ID 受理另一份正文。 */
    record RequestConflict() implements MessageAcceptance {
    }

    /**
     * 保存恢复模型执行时读取的固定请求和持久进度。
     *
     * @param request 含首次发送前所保存输入的模型请求
     * @param attemptCount 已登记的尝试次数
     * @param reply 已提交的完整回复，尚未提交时为空
     */
    record ModelProgress(ModelRequest request, int attemptCount, Optional<StoredModelReply> reply) {

        /**
         * 创建包含模型请求提交状态的读取结果。
         *
         * @param request 含首次发送前所保存输入的模型请求
         * @param attemptCount 已登记的尝试次数
         * @param reply 已提交的完整回复，尚未提交时为空
         * @throws IllegalArgumentException 尝试次数小于零
         */
        public ModelProgress {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(reply, "reply");
            if (attemptCount < 0) {
                throw new IllegalArgumentException("Attempt count cannot be negative");
            }
        }
    }

    /**
     * 保存一条调用的断点。存在启动记录且缺少最终结果时，该调用可能已经执行。
     *
     * @param call 已提交的 Tool Call
     * @param attempts 该调用已经登记的启动记录，按尝试序号排列
     * @param result 已提交的最终结果，尚未提交时为空
     */
    record ToolProgress(ToolCall call, List<ToolAttempt> attempts, Optional<ToolResult> result) {

        /**
         * 创建包含工具启动记录和结束状态的读取结果。
         *
         * @param call 已提交的 Tool Call
         * @param attempts 该调用已经登记的启动记录，按尝试序号排列
         * @param result 已提交的最终结果，尚未提交时为空
         */
        public ToolProgress {
            Objects.requireNonNull(call, "call");
            attempts = List.copyOf(attempts);
            Objects.requireNonNull(result, "result");
        }
    }
}
