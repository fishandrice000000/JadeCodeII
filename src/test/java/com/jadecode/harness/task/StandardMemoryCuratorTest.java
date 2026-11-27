package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jadecode.harness.model.ModelCalls;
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
import com.jadecode.harness.model.TokenUsage;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.MemoryNote;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import com.jadecode.harness.fixture.TaskSessions;
import com.jadecode.harness.storage.SqliteDatabase;

/**
 * 用固定模型回复核对 Memory Curator 的读取呈现边界和提交时机。
 */
class StandardMemoryCuratorTest {

    /** 每个用例独立保存整理进度的临时目录。 */
    @TempDir
    Path folder;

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
        Optional<CurationSubmission> submission = curate(adapter, settings());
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
                return new Failure(FailureKind.REQUEST_FAILED, true, "临时失败", Optional.empty());
            }
            return reply(readCall("read-1", "note:note-1"));
        };
        CurationSettings settings = new CurationSettings(2, 3, 100_000, 0, 0, 0, "整理 Task 记忆。",
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()));
        CurationSubmission submission = curate(adapter, settings).orElseThrow();

        assertEquals(List.of("note:note-1"), submission.reviewedMaterials());
        assertEquals(List.of(1, 2, 3, 1), attempts);
        assertEquals(List.of(1L, 1L, 1L, 2L), requests.stream().map(ModelRequest::turnNumber).toList());
        assertEquals(requests.get(0), requests.get(1));
        assertEquals(requests.get(0), requests.get(2));
    }

    /**
     * 重新打开数据库，使用原请求和累计尝试数继续整理，并复用之前已提交的材料回执。
     *
     * @throws Exception 搭建持久执行上下文或模型调用失败
     */
    @Test
    void resumesFixedTurnWithPersistedMaterialProgress() throws Exception {
        Path file = folder.resolve("curator-recovery.db");
        var interruptedRequest = new AtomicReference<ModelRequest>();
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            TaskSessions.create(database, folder.resolve("workspace"));
            ModelAdapter model = (request, attempt, updates) -> {
                if (request.turnNumber() == 1) {
                    return reply(readCall("read-1", "note:note-1"));
                }
                interruptedRequest.set(request);
                throw new InterruptedException("模拟服务停止");
            };
            var curator = new StandardMemoryCurator(new ModelCalls(model, database.modelAttemptStore()), settings(),
                    database.curatorRunStore());
            assertThrows(InterruptedException.class, () -> curator.curate(context()));
        }
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            var changedSettings = new CurationSettings(1, 1, 100_000, 0, 0, 0,
                    "重启后使用另一配置", settings().modelOptions());
            ModelAdapter model = (request, attempt, updates) -> {
                assertEquals(interruptedRequest.get(), request);
                assertEquals(2, attempt);
                return reply(submitCall("submit-1", "note:note-1"));
            };
            var curator = new StandardMemoryCurator(new ModelCalls(model, database.modelAttemptStore()),
                    changedSettings, database.curatorRunStore());
            assertEquals(List.of("note:note-1"), curator.curate(context()).orElseThrow().reviewedMaterials());
            assertEquals(List.of("task-1"), database.taskStore().tasksWithUnfinishedCuration());
            var replay = database.curatorRunStore().readReplayAfter(interruptedRequest.get().runId(), 0);
            assertEquals(1, replay.stream().filter(entry -> entry.recordKind().equals("submission")).count());
            long lastPosition = replay.getLast().commitPosition();
            assertEquals(1, replay.stream().filter(entry -> entry.commitPosition() == lastPosition)
                    .map(entry -> entry.createdAt()).distinct().count());
        }
    }

    /**
     * 用真实持久化存储运行测试模型。
     *
     * @param adapter 脚本化模型
     * @param settings 整理设置
     * @return 已接受的提交
     * @throws InterruptedException 模型调用被中断
     */
    private Optional<CurationSubmission> curate(ModelAdapter adapter, CurationSettings settings)
            throws InterruptedException {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("curator.db"))) {
            TaskSessions.create(database, folder.resolve("workspace"));
            return new StandardMemoryCurator(new ModelCalls(adapter, database.modelAttemptStore()), settings,
                    database.curatorRunStore()).curate(context());
        }
    }

    /**
     * 材料必须从头读齐，最后一页随下一次模型请求呈现后才能提交审阅。
     */
    @Test
    void materialReviewRequiresAllFragmentsAndAnotherModelRequest() {
        CurationContext context = longContext();
        CurationSettings budgets = new CurationSettings(12, 3, 100_000, 0, 96, 2, "整理 Task 记忆。",
                settings().modelOptions());
        assertTrue(TaskCurationPrompts.systemInstructions(budgets).contains("最多包含 2 条记忆改动"));
        TaskCuratorTools tools = new TaskCuratorTools(context, budgets);
        ToolCallBlock read = readCall("read-1", "note:note-1");
        ToolCallBlock submit = submitCall("submit-1", "note:note-1");
        ToolCallBlock skip = new ToolCallBlock("skip", read.name(), read.arguments().deepCopy().put("charOffset", 50));
        assertEquals(ToolResult.Status.FAILURE, tools.execute(skip).status());

        String full = new TaskCuratorTools(context, settings()).execute(read).output();
        assertEquals(full, readAllPages(tools, read, budgets.readChars(), () -> {
            tools.promotePendingReads();
            assertEquals(ToolResult.Status.FAILURE, tools.execute(submit).status());
        }));
        assertEquals(ToolResult.Status.FAILURE, tools.execute(submit).status());
        tools.promotePendingReads();
        assertEquals(ToolResult.Status.SUCCESS, tools.execute(submit).status());
    }

    /**
     * 基线和材料列表的长页头及长条目都能续读，回执连同续读提示一起受字符上限约束。
     */
    @Test
    void baselineAndMaterialListCanReadPastAnOversizedPage() {
        CurationContext context = longContext();
        CurationSettings budgets = new CurationSettings(12, 3, 100_000, 0, 50, 0, "整理 Task 记忆。",
                settings().modelOptions());
        TaskCuratorTools tools = new TaskCuratorTools(context, budgets);
        TaskCuratorTools unlimited = new TaskCuratorTools(context, settings());
        for (String name : List.of(TaskCuratorTools.READ_TASK, TaskCuratorTools.LIST_MATERIALS)) {
            ToolCallBlock call = new ToolCallBlock("read", name, JsonNodeFactory.instance.objectNode());
            assertEquals(unlimited.execute(call).output(), readAllPages(tools, call, budgets.readChars(), () -> {
            }));
        }
    }

    /**
     * 构造含长页头、单条超长正文和补充平面字符的冻结材料。
     *
     * @return Curator 输入
     */
    private static CurationContext longContext() {
        MemoryItem item = new MemoryItem("候选主题".repeat(25), Scope.shared(),
                "长正文😀继续读取".repeat(27), List.of(1L));
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1,
                new TaskDefinition("较长的任务定义".repeat(20), List.of()), List.of(item), List.of());
        return new CurationContext(base, List.of(), List.of(new MemoryNote("note-1", "session-1", item)));
    }

    /**
     * 用回执中的位置逐页重建完整正文。
     *
     * @param tools 本轮工具
     * @param first 第一次读取调用
     * @param maxChars 回执字符上限
     * @param onPartial 每个未完页读完后检查的行为
     * @return 按页拼接的正文
     */
    private static String readAllPages(TaskCuratorTools tools, ToolCallBlock first, int maxChars, Runnable onPartial) {
        Pattern footer = Pattern.compile("\n下一页: offset=(\\d+)(?:, charOffset=(\\d+))?\n$");
        ObjectNode arguments = first.arguments().deepCopy();
        StringBuilder body = new StringBuilder();
        for (int count = 0; count < 100; count++) {
            ToolResult result = tools.execute(new ToolCallBlock(first.providerCallId(), first.name(), arguments));
            assertEquals(ToolResult.Status.SUCCESS, result.status(), result.output());
            assertTrue(result.output().length() <= maxChars);
            Matcher matcher = footer.matcher(result.output());
            if (!matcher.find()) {
                return body.append(result.output()).toString();
            }
            assertTrue(matcher.start() > 0);
            assertFalse(Character.isHighSurrogate(result.output().charAt(matcher.start() - 1)));
            body.append(result.output(), 0, matcher.start());
            int offset = Integer.parseInt(matcher.group(1));
            int charOffset = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
            assertTrue(offset > arguments.path("offset").asInt()
                    || offset == arguments.path("offset").asInt() && charOffset > arguments.path("charOffset").asInt());
            arguments.put("offset", offset).put("charOffset", charOffset);
            onPartial.run();
        }
        throw new AssertionError("续读没有到达末尾");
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
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 512, Optional.empty()));
    }

    /**
     * 构造只含工具调用的助手回复。
     *
     * @param calls 工具调用
     * @return 成功回复
     */
    private static Success reply(ToolCallBlock... calls) {
        return new Success(new Message(Message.Role.ASSISTANT, List.of(calls), Optional.empty()),
                TokenUsage.UNKNOWN, Optional.empty());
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
