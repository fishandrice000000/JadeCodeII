package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.Message;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * 用固定模型回复核对 Memory Curator 的读取呈现边界和提交时机。
 */
class StandardMemoryCuratorTest {

    /**
     * 同一回复中的 read_material 与 submit 不会立即生效；
     * 材料正文必须随下一次模型请求呈现后，提交才能标记已审阅。
     *
     * @throws Exception 整理过程被中断
     */
    @Test
    void sameReplyReadAndSubmitWaitsForNextModelRequest() throws Exception {
        CurationAdapter adapter = new CurationAdapter(List.of(
                reply(readCall("read-1", "note:note-1"), submitCall("submit-1", "note:note-1")),
                reply(submitCall("submit-2", "note:note-1"))));
        StandardMemoryCurator curator = new StandardMemoryCurator(adapter, settings());
        Optional<CurationSubmission> submission = curator.curate(context());
        assertTrue(submission.isPresent());
        assertEquals(List.of("note:note-1"), submission.orElseThrow().reviewedMaterials());
        assertEquals(2, adapter.inputs().size());
        assertFalse(textOf(adapter.inputs().get(0)).contains("唯一材料正文标记-XYZ"));
        assertTrue(textOf(adapter.inputs().get(1)).contains("唯一材料正文标记-XYZ"));
    }

    /**
     * 两次请求失败只消耗单请求尝试额度，Curator 仍可在第二个完整 turn 提交。
     *
     * @throws Exception 整理过程被中断
     */
    @Test
    void retriesWithinTurnWithoutSpendingTurnSlots() throws Exception {
        List<ModelRequest> requests = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        ModelAdapter adapter = (request, attempt, updates) -> {
            requests.add(request);
            attempts.add(attempt);
            if (request.turnNumber() == 2) {
                return reply(submitCall("submit-1", "note:note-1"));
            }
            if (attempt < 3) {
                return new Failure(FailureKind.REQUEST_FAILED, true, "临时失败");
            }
            return reply(readCall("read-1", "note:note-1"));
        };
        CurationSettings settings = new CurationSettings(2, 3, 100_000, 0, 0, 0, "整理 Task 记忆。",
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512));
        StandardMemoryCurator curator = new StandardMemoryCurator(adapter, settings);
        CurationSubmission submission = curator.curate(context()).orElseThrow();

        assertEquals(List.of("note:note-1"), submission.reviewedMaterials());
        assertEquals(List.of(1, 2, 3, 1), attempts);
        assertEquals(List.of(1L, 1L, 1L, 2L), requests.stream().map(ModelRequest::turnNumber).toList());
        assertEquals(requests.get(0), requests.get(1));
        assertEquals(requests.get(0), requests.get(2));
    }

    /**
     * 构造本轮冻结输入。
     *
     * @return Curator 输入
     */
    private static CurationContext context() {
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("测试目标", List.of()),
                List.of(), List.of());
        MemoryNote note = new MemoryNote("note-1", "session-1",
                new MemoryItem("笔记", Scope.shared(), "唯一材料正文标记-XYZ", List.of(1L)));
        return new CurationContext(base, List.of(), List.of(note));
    }

    /**
     * 返回整理配置。
     *
     * @return 配置
     */
    private static CurationSettings settings() {
        return new CurationSettings(12, 3, 100_000, 0, 0, 0, "整理 Task 记忆。",
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512));
    }

    /**
     * 构造只含工具调用的助手回复。
     *
     * @param calls 工具调用
     * @return 成功回复
     */
    private static Success reply(ToolCallBlock... calls) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(calls), Optional.empty()),
                Optional.empty(), Optional.empty());
    }

    /**
     * 构造读取材料调用。
     *
     * @param providerId 供应商调用 ID
     * @param materialId 材料标识
     * @return 工具调用块
     */
    private static ToolCallBlock readCall(String providerId, String materialId) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("materialId", materialId);
        return new ToolCallBlock(providerId, TaskCuratorTools.READ_MATERIAL, arguments);
    }

    /**
     * 构造提交调用。
     *
     * @param providerId 供应商调用 ID
     * @param materialId 已审阅材料标识
     * @return 工具调用块
     */
    private static ToolCallBlock submitCall(String providerId, String materialId) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("baselineVersion", 1);
        arguments.putArray("reviewedMaterials").add(materialId);
        arguments.putArray("changes");
        return new ToolCallBlock(providerId, TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments);
    }

    /**
     * 拼接模型输入中的指令、消息和工具结果正文。
     *
     * @param input 模型输入
     * @return 拼接文本
     */
    private static String textOf(ModelInput input) {
        StringBuilder text = new StringBuilder(input.systemInstructions());
        for (Message message : input.messages()) {
            for (ContentBlock block : message.content()) {
                if (block instanceof TextBlock content) {
                    text.append(content.text());
                } else if (block instanceof ToolResultContent content) {
                    text.append(content.content());
                } else if (block instanceof ToolCallBlock call) {
                    text.append(call.arguments());
                }
            }
        }
        return text.toString();
    }

    /** 按调用顺序返回固定回复并记录输入的适配器。 */
    private static final class CurationAdapter implements ModelAdapter {

        /** 按调用顺序返回的回复。 */
        private final List<Success> replies;

        /** 已收到的模型输入。 */
        private final List<ModelInput> inputs = new ArrayList<>();

        /** 下一次返回的回复下标。 */
        private int index;

        /**
         * 创建固定回复适配器。
         *
         * @param replies 按调用顺序返回的回复
         */
        private CurationAdapter(List<Success> replies) {
            this.replies = List.copyOf(replies);
        }

        /**
         * 记录输入并返回下一个回复。
         *
         * @param request 模型请求
         * @param attemptNumber 尝试序号
         * @param onUpdate 片段回调
         * @return 固定回复
         */
        @Override
        public AttemptResult complete(ModelRequest request, int attemptNumber,
                Consumer<StreamUpdate> onUpdate) {
            inputs.add(request.input());
            Success reply = replies.get(Math.min(index, replies.size() - 1));
            index++;
            return reply;
        }

        /**
         * 返回已收到的模型输入。
         *
         * @return 模型输入
         */
        private List<ModelInput> inputs() {
            return List.copyOf(inputs);
        }
    }
}
