package com.jadecode.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.fixture.ContextExecutionFixture;
import com.jadecode.harness.fixture.ContextExecutionFixture.StartedRun;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.storage.SqliteDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 脚本匹配失败收尾时，Sandbox 停止未确认必须保留进行中状态和 Workspace 资格；
 * 确认停止后才提交中止终态并释放资格。
 */
class ScriptedFailureStopWaitTest {

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 漏配失败触发中止，但旧环境停止失败时 run 保持进行中；确认停止后再中止。
     *
     * @throws Exception 执行或环境操作失败
     */
    @Test
    void scriptFailureKeepsQualificationUntilStopConfirmed() throws Exception {
        ContextAssembler.Limits limits = new ContextAssembler.Limits(100_000, 80_000, 4_000);
        try (ContextExecutionFixture fixture = new ContextExecutionFixture(folder, limits, 2,
                SqliteDatabase::contextSummaryStore, new FailureAfterFirstToolAdapter())) {
            StartedRun started = fixture.startRun("先写文件，再触发脚本漏配。", 8);
            fixture.sandbox().failStops(50);

            AgentLoop.StopReason waiting = fixture.advance(started.execution());
            assertEquals(AgentLoop.StopReason.WAITING_FOR_SANDBOX_STOP, waiting);
            assertEquals(Run.Status.RUNNING, fixture.store().findRun(started.run().id()).orElseThrow().run().status());
            assertTrue(fixture.store().findRun(started.run().id()).orElseThrow().run().reason().orElseThrow()
                    .contains("等待 Sandbox 停止确认"));
            assertEquals(Optional.of(started.run().id()),
                    fixture.store().readExecutionOccupancy(started.run().id()).orElseThrow().workspaceHolderRunId());

            fixture.sandbox().failStops(0);
            AgentLoop.StopReason aborted = fixture.advance(started.execution());
            assertEquals(AgentLoop.StopReason.ABORTED, aborted);
            assertEquals(Run.Status.ABORTED, fixture.store().findRun(started.run().id()).orElseThrow().run().status());
            assertTrue(fixture.store().readExecutionOccupancy(started.run().id()).isEmpty()
                    || fixture.store().readExecutionOccupancy(started.run().id()).orElseThrow()
                            .workspaceHolderRunId().isEmpty());
        }
    }

    /** 第一次回复写文件，后续请求返回不可重试的脚本漏配错误。 */
    private static final class FailureAfterFirstToolAdapter implements ModelAdapter {

        /**
         * 为第一次 Executor 请求返回写文件调用，其余请求返回不可重试失败。
         *
         * @param request 模型请求
         * @param attemptNumber 尝试序号
         * @param onUpdate 片段回调
         * @return 成功回复或失败
         */
        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate) {
            if ("mr-run-1-t1".equals(request.id())) {
                ToolCallBlock write = new ToolCallBlock("provider-write", "write_file",
                        JsonNodeFactory.instance.objectNode().put("path", "first.txt").put("content", "ok\n"));
                return new Success(new Message(Message.Role.ASSISTANT, List.of(write), Optional.empty()),
                        TokenUsage.UNKNOWN, Optional.empty());
            }
            return new Failure(FailureKind.INVALID_RESPONSE, false,
                    "模型脚本缺少请求: request=" + request.id() + ", turn=" + request.turnNumber()
                            + ", attempt=" + attemptNumber,
                    Optional.empty());
        }
    }
}
