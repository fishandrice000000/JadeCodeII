package com.jadecode.harness.fixture;

import com.jadecode.harness.model.ModelAttemptStore.Purpose;
import com.jadecode.harness.model.ModelAttemptStore.Start;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.storage.SqliteDatabase;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 为直接构造已提交会话历史的测试登记实际的来源尝试。 */
public final class ModelAttemptFixture {

    /** 测试通过静态方法构造记录。 */
    private ModelAttemptFixture() {
    }

    /**
     * 按已保存的会话 Turn 登记一次固定模型尝试。
     *
     * @param db 测试用数据库
     * @param turnId 已保存的 Executor 或 Verifier Turn
     * @return 已登记的尝试 ID
     */
    public static String start(SqliteDatabase db, String turnId) {
        ModelRequest request = db.executionStore().readTurnProgress(turnId).orElseThrow().request();
        String id = UUID.randomUUID().toString();
        Purpose purpose = request.verificationId().isPresent() ? Purpose.VERIFIER : Purpose.EXECUTOR;
        db.modelAttemptStore().start(new Start(id, turnId, purpose, request, 0, Optional.empty(), Instant.now()));
        return id;
    }

    /**
     * 为测试构造的助手回复登记尝试后提交。
     *
     * @param db 测试用数据库
     * @param reply 测试构造的完整回复
     * @param inputTokens 需要随回复保存的实测输入总量
     */
    public static void saveReply(SqliteDatabase db, StoredModelReply reply, Optional<Integer> inputTokens) {
        String attemptId = start(db, reply.requestId());
        db.executionStore().saveModelReply(reply, attemptId, inputTokens);
    }
}
