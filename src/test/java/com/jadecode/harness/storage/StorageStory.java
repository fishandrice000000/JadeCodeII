package com.jadecode.harness.storage;

import com.jadecode.harness.fixture.ModelAttemptFixture;
import com.jadecode.harness.fixture.SharedExecutionScenario;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.verifier.VerificationStore.VerificationRun;
import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * 为 SQLite 存储验收测试复用共享执行案例中的固定模型批次。
 * 会话与 run 的身份由存储分配，因此按测试指定的持久身份重映射请求与调用引用。
 */
final class StorageStory {

    /** 工具类隐藏构造器。 */
    private StorageStory() {
    }

    /**
     * 按指定的持久身份重建共享案例的模型请求。
     *
     * @param requestId 测试指定的模型请求 ID
     * @param runId 存储生成的 run ID
     * @param scenario 共享执行案例
     * @return 带原固定输入的新模型请求
     */
    static ModelRequest request(String requestId, String runId, SharedExecutionScenario scenario) {
        ModelRequest fixture = scenario.modelProgress().request();
        return new ModelRequest(requestId, runId, fixture.verificationId(), fixture.turnNumber(), fixture.input());
    }

    /**
     * 按指定的持久身份重建共享案例的完整回复。
     *
     * @param replyId 测试指定的模型回复 ID
     * @param requestId 该回复对应的模型请求 ID
     * @param scenario 共享执行案例
     * @return 保留原内容块顺序与调用身份的新完整回复
     */
    static StoredModelReply reply(String replyId, String requestId, SharedExecutionScenario scenario) {
        StoredModelReply fixture = scenario.modelProgress().reply().orElseThrow();
        List<ToolCall> calls = fixture.toolCalls().stream()
                .map(call -> new ToolCall(call.id(), replyId, call.blockIndex())).toList();
        return new StoredModelReply(replyId, requestId, fixture.message(), calls);
    }

    /**
     * 保存 Executor 完工回复并用该请求实际看到的用户目标登记验收。
     *
     * @param database 测试数据库
     * @param runId 发起验收的 Run ID
     * @param requestId 已保存且等待回复的 Executor 请求 ID
     * @param workspace 保存副本的测试目录
     */
    static void acceptVerification(SqliteDatabase database, String runId, String requestId, Path workspace) {
        var store = database.executionStore();
        var goal = store.readExecutorTurnGoal(requestId).orElseThrow();
        String replyId = requestId + "-final";
        Message message = new Message(Message.Role.ASSISTANT,
                List.of(new com.jadecode.harness.model.ContentBlock.TextBlock("已完工")), Optional.empty());
        ModelAttemptFixture.saveReply(database, new StoredModelReply(replyId, requestId, message, List.of()),
                Optional.empty());
        var verification = new VerificationRun("verification-1", runId, replyId, goal.messageId(), goal.body(),
                "0".repeat(64), new Copy("copy", workspace), 8);
        database.verificationStore().beginPreparation(verification);
        database.verificationStore().acceptPrepared(verification.id());
    }

    /**
     * 构造一个离线 Sandbox 环境登记。
     *
     * @param sandboxId 测试指定的 Sandbox 登记 ID
     * @param runId 存储生成的 run ID
     * @param workspace 测试使用的宿主机工作目录
     * @return 可直接登记的离线环境定义
     */
    static Sandbox.Environment environment(String sandboxId, String runId, Path workspace) {
        Sandbox.Registration registration = new Sandbox.Registration(sandboxId, runId, "execution-" + sandboxId,
                "jadecodeii-" + sandboxId, "test-image", Optional.empty());
        return new Sandbox.Environment(registration, workspace, List.of(), List.of(), Optional.empty());
    }
}
