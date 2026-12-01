package com.jadecode.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.jadecode.harness.model.ModelCalls;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import com.jadecode.harness.task.TaskStore.MemoryFact;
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
     * 整份候选按 Unicode 码点计算，跨作用域的增改删均计入最终总量；
     * 字段缺失与超额回执均允许本轮立即修订并重新提交。
     */
    @Test
    void correctsRejectedReadHintAndCombinedBodyBudget() {
        Scope workspace = Scope.of(folder);
        MemoryItem retained = new MemoryItem("长期规则", Scope.shared(), "修改事务时读", "😀".repeat(99_997), List.of(1L));
        MemoryItem obsolete = new MemoryItem("旧待办", workspace, "继续原阶段时读", "旧", List.of(2L));
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("计划", List.of()),
                List.of(retained, obsolete), List.of());
        TaskCuratorTools tools = new TaskCuratorTools(new CurationContext(base, List.of(), List.of()), settings());
        ObjectNode arguments = JsonNodeFactory.instance.objectNode().put("baselineVersion", 1);
        arguments.putArray("reviewedMaterials");
        ArrayNode changes = arguments.putArray("changes");
        ObjectNode update = changes.addObject().put("kind", "update").put("topic", retained.topic())
                .put("scope", "shared").put("text", retained.text() + "新");
        update.putArray("evidenceSequences").add(1);
        ObjectNode remove = changes.addObject().put("kind", "remove").put("topic", obsolete.topic())
                .put("scope", "workspace").put("workspace", folder.toString()).put("reason", "待办已关闭");
        remove.putArray("evidenceSequences").add(2);
        ObjectNode add = changes.addObject().put("kind", "add").put("topic", "测试状态").put("scope", "workspace")
                .put("workspace", folder.toString()).put("readWhen", "复查验收时读").put("text", "已验收");
        add.putArray("evidenceSequences").add(2);
        ToolResult missing = tools
                .execute(new ToolCallBlock("missing", TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments));
        assertEquals(ToolResult.Status.FAILURE, missing.status());
        assertTrue(missing.output().contains("changes[0]"));
        assertTrue(missing.output().contains("readWhen"));
        update.put("readWhen", "检查异常恢复时读");
        ToolResult excessive = tools.execute(new ToolCallBlock("over", TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments));
        assertEquals(ToolResult.Status.FAILURE, excessive.status());
        assertTrue(excessive.output().contains("100001"));
        assertTrue(excessive.output().contains("还需压减 1 "));
        assertTrue(tools.submission().isEmpty());

        add.put("text", "通过");
        ToolResult accepted = tools.execute(new ToolCallBlock("fixed", TaskCuratorTools.SUBMIT_TASK_MEMORY, arguments));
        assertEquals(ToolResult.Status.SUCCESS, accepted.status(), accepted.output());
        var plan = TaskCurationValidator.validate(new CurationContext(base, List.of(), List.of()),
                tools.submission().orElseThrow(), java.util.Set.of(), 0);
        assertEquals(List.of("长期规则", "测试状态"), plan.memory().stream().map(MemoryItem::topic).toList());
        assertEquals(100_000,
                plan.memory().stream().mapToInt(item -> item.text().codePointCount(0, item.text().length())).sum());
    }

    /**
     * 目录字段的交叉行输入会退回 Curator，同行内的多句提示及多行正文可按结构入库。
     */
    @Test
    void requiresSingleLineDirectoryFieldsAndAllowsMultilineBody() {
        String body = "失败后回滚。\n保留原版本记录。";
        String hint = "检查事务时读。复查错误恢复时也读。";
        ObjectNode args = JsonNodeFactory.instance.objectNode().put("baselineVersion", 1);
        args.putArray("reviewedMaterials").add("note:note-1");
        ObjectNode add = args.putArray("changes").addObject().put("kind", "add").put("topic", "回滚")
                .put("scope", "shared").put("readWhen", hint).put("text", body);
        add.putArray("evidenceSequences").add(1);
        add.putArray("sourceMaterials").add("note:note-1");
        TaskCuratorTools tools = new TaskCuratorTools(context(), settings());
        tools.execute(readCall("read", "note:note-1"));
        tools.promotePendingReads();
        for (String separator : List.of("\r", "\n", "\r\n", "\u000B", "\f", "\u0085", "\u2028", "\u2029")) {
            for (String field : List.of("topic", "readWhen")) {
                String original = add.path(field).textValue();
                add.put(field, original + separator);
                ToolResult rejected = tools
                        .execute(new ToolCallBlock("rejected", TaskCuratorTools.SUBMIT_TASK_MEMORY, args));
                assertEquals(ToolResult.Status.FAILURE, rejected.status());
                assertTrue(rejected.output().contains("changes[0]"));
                assertTrue(rejected.output().contains(field));
                assertTrue(tools.submission().isEmpty());
                add.put(field, original);
            }
        }
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryItem("回滚", Scope.shared(), "复查\u2028事务", body, List.of(1L)));
        ToolResult accepted = tools.execute(new ToolCallBlock("fixed", TaskCuratorTools.SUBMIT_TASK_MEMORY, args));
        assertEquals(ToolResult.Status.SUCCESS, accepted.status(), accepted.output());
        var stored = TaskMemoryEditor.apply(List.of(), tools.submission().orElseThrow().edits()).getFirst();
        assertEquals(hint, stored.readWhen());
        assertEquals(body, stored.text());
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
            assertEquals(List.of("task-1"), database.taskStore().tasksWithPendingMaintenance());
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
        MemoryItem item = new MemoryItem("候选主题".repeat(25), Scope.shared(), "复查长材料时读",
                "长正文😀继续读取".repeat(27), List.of(1L));
        TaskSnapshot base = new TaskSnapshot("task-1", 1, 1,
                new TaskDefinition("较长的任务定义".repeat(20), List.of()), List.of(item), List.of());
        return new CurationContext(base, List.of(), List.of(new MemoryNote("note-1", "session-1",
                new MemoryFact(item.topic(), item.scope(), item.text(), item.evidenceSequences()))));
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
                new MemoryFact("笔记", Scope.shared(), "唯一材料正文标记-XYZ", List.of(1L)));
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
