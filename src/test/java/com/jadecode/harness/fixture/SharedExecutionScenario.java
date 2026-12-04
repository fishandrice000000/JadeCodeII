package com.jadecode.harness.fixture;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.storage.ExecutionStore.ToolProgress;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolAttempt;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 供各模块复用的执行故事。第一个会话正在写入和读取文件，第二个会话等待同一 Workspace。
 * 写入启动记录已经提交，最终结果缺失，此时用户追加了消息。
 *
 * @param active 已启动的会话、run 和首条消息
 * @param queued 等待 Workspace 的会话、run 和首条消息
 * @param appendedMessage 在模型请求发出后收到的补充
 * @param modelProgress 工具开始前已经提交的模型请求和回复
 * @param sandbox 执行写入时已登记的离线环境
 * @param toolProgress 中断时按原批次顺序读出的工具进度
 * @param reconciledWrite 核对出预期文件内容时应保存的结果
 * @param unknownBatch 无法确认写入结果时应整体保存的批次结果
 */
public record SharedExecutionScenario(SessionRun active, SessionRun queued, SessionMessage appendedMessage,
        ModelProgress modelProgress, Sandbox.Environment sandbox, List<ToolProgress> toolProgress,
        ToolResult reconciledWrite, List<ToolResult> unknownBatch) {

    /** 读取案例中的 JSON 对象。 */
    private static final JsonMapper JSON = new JsonMapper();

    /**
     * 固定这个案例的调用断点和预期终态。
     *
     * @param active 已启动的会话、run 和首条消息
     * @param queued 等待 Workspace 的会话、run 和首条消息
     * @param appendedMessage 在模型请求发出后收到的补充
     * @param modelProgress 工具开始前已经提交的模型请求和回复
     * @param sandbox 执行写入时已登记的离线环境
     * @param toolProgress 中断时按原批次顺序读出的工具进度
     * @param reconciledWrite 核对出预期文件内容时应保存的结果
     * @param unknownBatch 无法确认写入结果时应整体保存的批次结果
     */
    public SharedExecutionScenario {
        toolProgress = List.copyOf(toolProgress);
        unknownBatch = List.copyOf(unknownBatch);
    }

    /**
     * 生成共享的固定消息、模型批次和工具断点。调用方可提供各自验收所用的实际目录及镜像。
     *
     * @param workspace 两个会话争用的工作目录
     * @param imageIdentity 工具 Sandbox 使用的镜像标识
     * @return 同时包含中断状态与两个可能恢复结果的案例
     */
    public static SharedExecutionScenario create(Path workspace, String imageIdentity) {
        Session activeSession = new Session("session-a", workspace, "task-a");
        Session queuedSession = new Session("session-b", workspace, "task-b");
        Run activeRun = new Run("run-a", activeSession.id(), 1, 1, Run.Status.RUNNING,
                Optional.of(Run.Phase.WORK), Optional.empty());
        Run queuedRun = new Run("run-b", queuedSession.id(), 1, 2, Run.Status.QUEUED, Optional.empty(),
                Optional.of("等待 Workspace"));

        String modelRequestId = "model-request-a1";
        SessionMessage firstMessage = new SessionMessage("message-a1", activeSession.id(), activeRun.id(),
                1, SessionMessage.Source.USER, "创建 notes.txt，写入 hello，然后读取内容。",
                Optional.of("request-a1"), Optional.of(modelRequestId));
        SessionMessage appendedMessage = new SessionMessage("message-a2", activeSession.id(), activeRun.id(),
                2, SessionMessage.Source.USER, "读取后告诉我文件内容。", Optional.of("request-a2"), Optional.empty());
        SessionMessage queuedMessage = new SessionMessage("message-b1", queuedSession.id(), queuedRun.id(),
                1, SessionMessage.Source.USER, "接着查看 notes.txt。", Optional.of("request-b1"), Optional.empty());

        ModelInput.Options options = new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64,
                Optional.empty());
        ModelInput input = new ModelInput(options, "在当前 Workspace 内处理用户请求。",
                List.of(new Message(Message.Role.USER, List.of(new TextBlock(firstMessage.body())),
                        Optional.of(firstMessage.source()))),
                List.of(
                        new ModelInput.ToolDefinition("write_file", "创建一个文件", object("""
                                {"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"}},
                                "required":["path","content"]}
                                """)),
                        new ModelInput.ToolDefinition("read_file", "读取一个文件", object("""
                                {"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}
                                """))));
        ModelRequest request = new ModelRequest(modelRequestId, activeRun.id(), Optional.empty(), 1, input);
        String modelReplyId = "model-reply-a1";
        Message assistantReply = new Message(Message.Role.ASSISTANT,
                List.of(new ThinkingBlock(object("{\"type\":\"thinking\",\"thinking\":\"顺序执行写入与读取。\"}")),
                        new ToolCallBlock("provider-write", "write_file",
                                object("{\"path\":\"notes.txt\",\"content\":\"hello\\n\"}")),
                        new TextBlock("写入后读取确认。"),
                        new ToolCallBlock("provider-read", "read_file", object("{\"path\":\"notes.txt\"}"))),
                Optional.empty());
        ToolCall write = new ToolCall("tool-call-a1", modelReplyId, 1);
        ToolCall read = new ToolCall("tool-call-a2", modelReplyId, 3);
        StoredModelReply reply = new StoredModelReply(modelReplyId, request.id(), assistantReply, List.of(write, read));
        ModelProgress modelProgress = new ModelProgress(request, 1, Optional.of(reply));

        Sandbox.Registration registration = new Sandbox.Registration("sandbox-a1", activeRun.id(), "execution-a1",
                "jadecodeii-sandbox-a1", imageIdentity, Optional.empty());
        Sandbox.Environment sandbox = new Sandbox.Environment(registration, workspace, List.of(), List.of(),
                Optional.empty());
        ToolAttempt writeStart = new ToolAttempt(write.id(), Optional.of(registration.id()), 1,
                Instant.parse("2026-01-01T00:00:00Z"));
        List<ToolProgress> toolProgress = List.of(new ToolProgress(write, List.of(writeStart), Optional.empty()),
                new ToolProgress(read, List.of(), Optional.empty()));

        ToolResult reconciledWrite = new ToolResult(write.id(), ToolResult.Status.SUCCESS, "已确认文件写入。",
                ToolResult.Source.RECONCILIATION, Optional.of("notes.txt 的字节与预期的 hello\\n 一致"));
        ToolResult unknownWrite = new ToolResult(write.id(), ToolResult.Status.OUTCOME_UNKNOWN,
                "旧 Sandbox 已停止。写入可能已经发生，请先核对 notes.txt。", ToolResult.Source.HARNESS,
                Optional.empty());
        ToolResult skippedRead = new ToolResult(read.id(), ToolResult.Status.NOT_EXECUTED,
                "批次因前一条调用的结果未知而结束。", ToolResult.Source.HARNESS, Optional.empty());

        return new SharedExecutionScenario(new SessionRun(activeSession, activeRun, firstMessage),
                new SessionRun(queuedSession, queuedRun, queuedMessage), appendedMessage, modelProgress, sandbox,
                toolProgress, reconciledWrite, List.of(unknownWrite, skippedRead));
    }

    /**
     * 解析案例中写出的常量 JSON 对象。
     *
     * @param json 案例中的完整 JSON 对象文本
     * @return 可用于构造模型内容或工具定义的对象节点
     * @throws IllegalArgumentException 文本缺少有效的 JSON 对象
     */
    private static ObjectNode object(String json) {
        try {
            return JSON.readValue(json, ObjectNode.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid fixture JSON object", invalid);
        }
    }

    /**
     * 组合一个会话的受理记录，便于复用竞争双方的身份及顺序。
     *
     * @param session 消息所属会话
     * @param run 受理首条消息时创建的 run
     * @param firstMessage 创建 run 的首条消息
     */
    public record SessionRun(Session session, Run run, SessionMessage firstMessage) {
    }
}
