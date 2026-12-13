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
import com.jadecode.harness.task.MemoryCurator.SummaryMaterial;
import com.jadecode.harness.session.SessionMessage.Source;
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

    /** 写回冻结基线的正文、提示和原始证据时保留修订回执并释放净改动额度。 */
    @Test
    void restoringPublishedContentLeavesNoNetEdit() {
        var scope = Scope.shared();
        var item = new MemoryItem("范围", scope, "提示", "原文", List.of(1L));
        var base = List.of(item);
        var remove = TaskStore.MemoryEdit.remove("范围", scope, "撤回", List.of(1L), List.of());
        var add = TaskStore.MemoryEdit.add("范围", scope, "提示", "原文", List.of(1L), List.of());
        var restored = TaskMemoryDraft.EMPTY.edit(base, remove).edit(base, add);
        assertEquals(2, restored.revision());
        assertTrue(restored.edits().isEmpty());
        assertEquals(base, TaskMemoryEditor.apply(base, restored.edits()));
    }

    /** 满额草稿先增后并，暂存超长正文，仅重写问题主题即可通过两项最终发布上限。 */
    @Test
    void revisesOnlyOneEntryAfterFinalCapacityChecks() {
        String body = "😀".repeat(1500);
        List<MemoryItem> base = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            base.add(new MemoryItem("主题" + i, i % 2 == 0 ? Scope.shared() : Scope.of(folder),
                    "核对时读", body, List.of(1L)));
        }
        var snapshot = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("目标", List.of()), base, List.of());
        var context = new CurationContext(snapshot, List.of(), List.of());
        var tools = new TaskCuratorTools(context, settings());
        var args = JsonNodeFactory.instance.objectNode().put("kind", "add").put("scope", "shared")
                .put("topic", "新主题").put("readWhen", "排查时读").put("text", body + "😀");
        args.putArray("evidenceSequences").add(1);
        ToolResult warning = tools.execute(new ToolCallBlock("add", TaskCuratorTools.EDIT_TASK_MEMORY, args));
        assertEquals(ToolResult.Status.SUCCESS, warning.status());
        assertTrue(warning.output().contains("还需减少 1 条"));
        assertTrue(warning.output().contains("还需压减 1 个码点"));
        var submit = JsonNodeFactory.instance.objectNode().put("baselineVersion", 1).put("draftRevision", 1);
        submit.putArray("reviewedMaterials");
        var call = new ToolCallBlock("submit", TaskCuratorTools.SUBMIT_TASK_MEMORY, submit);
        assertTrue(tools.execute(call).output().contains("101 条"));
        var remove = JsonNodeFactory.instance.objectNode().put("kind", "remove").put("scope", folder.toString())
                .put("topic", "主题1").put("reason", "已经归并");
        remove.putArray("evidenceSequences").add(1);
        assertEquals(ToolResult.Status.SUCCESS, tools.execute(new ToolCallBlock("remove",
                TaskCuratorTools.EDIT_TASK_MEMORY, remove)).status());
        assertTrue(tools.execute(call).output().contains("当前 draftRevision=2"));
        submit.put("draftRevision", 2);
        ToolResult rejected = tools.execute(new ToolCallBlock("second", TaskCuratorTools.SUBMIT_TASK_MEMORY, submit));
        assertEquals(ToolResult.Status.FAILURE, rejected.status());
        assertTrue(rejected.output().contains("shared / 新主题 正文 1501"));
        assertTrue(rejected.output().contains("上限 1500"));
        assertEquals(2, tools.draft().revision());
        assertTrue(tools.submission().isEmpty());
        args.put("kind", "update").put("text", body);
        assertEquals(ToolResult.Status.SUCCESS, tools.execute(new ToolCallBlock("fix",
                TaskCuratorTools.EDIT_TASK_MEMORY, args)).status());
        submit.put("draftRevision", 3);
        assertEquals(ToolResult.Status.SUCCESS, tools.execute(new ToolCallBlock("final",
                TaskCuratorTools.SUBMIT_TASK_MEMORY, submit)).status());
        var plan = TaskCurationValidator.validate(context, tools.submission().orElseThrow(), java.util.Set.of(), 0);
        assertEquals(2, plan.edits().size());
        assertEquals(100, plan.memory().size());
        assertEquals(150_000, plan.memory().stream().mapToInt(item -> item.text().codePointCount(0,
                item.text().length())).sum());
    }

    /**
     * 目录字段的交叉行输入会退回 Curator，同行内的多句提示及多行正文可按结构入库。
     */
    @Test
    void requiresSingleLineDirectoryFieldsAndAllowsMultilineBody() {
        String body = "失败后回滚。\n保留原版本记录。";
        String hint = "检查事务时读。复查错误恢复时也读。";
        ObjectNode add = JsonNodeFactory.instance.objectNode().put("kind", "add").put("topic", "回滚")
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
                        .execute(new ToolCallBlock("rejected", TaskCuratorTools.EDIT_TASK_MEMORY, add));
                assertEquals(ToolResult.Status.FAILURE, rejected.status());
                assertTrue(rejected.output().contains(field));
                assertTrue(tools.submission().isEmpty());
                add.put(field, original);
            }
        }
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryItem("回滚", Scope.shared(), "复查\u2028事务", body, List.of(1L)));
        ToolResult accepted = tools.execute(new ToolCallBlock("fixed", TaskCuratorTools.EDIT_TASK_MEMORY, add));
        assertEquals(ToolResult.Status.SUCCESS, accepted.status(), accepted.output());
        var stored = TaskMemoryEditor.apply(List.of(), tools.draft().edits()).getFirst();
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
     * 让固定模型跑满三十个 Turn，逐次确认每份请求末尾只有当轮额度，旧历史仍是相同前缀。
     *
     * @throws Exception 整理被中断
     */
    @Test
    void showsOneRemainingTurnNoticePerRequestThroughTurnThirty() throws Exception {
        List<Success> replies = new ArrayList<>();
        for (int turn = 1; turn < 30; turn++) {
            replies.add(reply(readCall("read-" + turn, "note:note-1")));
        }
        replies.add(reply(submitCall("submit", "note:note-1")));
        var adapter = new CurationAdapter(replies);
        var budget = new CurationSettings(30, 1, 100_000, 0, 0, 0, "整理 Task 记忆。", settings().modelOptions());
        assertTrue(curate(adapter, budget).isPresent());
        List<ModelInput> inputs = adapter.inputs();
        assertEquals(30, inputs.size());
        List<Message> history = List.of();
        for (int index = 0; index < inputs.size(); index++) {
            ModelInput input = inputs.get(index);
            assertTurnNotice(input, index + 1, 30);
            assertEquals(inputs.getFirst().systemInstructions(), input.systemInstructions());
            assertEquals(history, input.messages().subList(0, history.size()));
            history = input.messages().subList(0, input.messages().size() - 1);
        }
    }

    /**
     * 重新打开数据库，使用原请求和累计尝试次数继续，在原三轮额度内处理双编辑回执并提交。
     *
     * @throws Exception 搭建持久执行上下文或模型调用失败
     */
    @Test
    void resumesFixedTurnWithPersistedMaterialProgress() throws Exception {
        Path file = folder.resolve("curator-recovery.db");
        List<ModelRequest> sent = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        CurationContext context = context();
        var frozen = new CurationSettings(3, 3, 100_000, 0, 0, 0, "原始指令", settings().modelOptions());
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            TaskSessions.create(database, folder.resolve("workspace"));
            ModelAdapter model = (request, attempt, updates) -> {
                sent.add(request);
                attempts.add(attempt);
                assertEquals(request,
                        database.curatorRunStore().open(context, frozen).lastTurn().orElseThrow().request());
                if (request.turnNumber() == 1) {
                    if (attempt == 1) {
                        return new Failure(FailureKind.REQUEST_FAILED, true, "临时断流", Optional.empty());
                    }
                    return reply(readCall("read-1", "note:note-1"));
                }
                throw new InterruptedException("模拟服务停止");
            };
            var curator = new StandardMemoryCurator(new ModelCalls(model, database.modelAttemptStore()), frozen,
                    database.curatorRunStore());
            assertThrows(InterruptedException.class, () -> curator.curate(context));
        }
        try (SqliteDatabase database = SqliteDatabase.open(file)) {
            var changedSettings = new CurationSettings(30, 1, 100_000, 0, 0, 0,
                    "重启后使用另一配置", settings().modelOptions());
            ModelAdapter model = (request, attempt, updates) -> {
                sent.add(request);
                attempts.add(attempt);
                assertEquals(request, database.curatorRunStore().open(context, changedSettings)
                        .lastTurn().orElseThrow().request());
                if (request.turnNumber() == 2) {
                    assertTrue(textOf(request.input()).contains("唯一材料正文标记-XYZ"));
                    ObjectNode add = JsonNodeFactory.instance.objectNode().put("kind", "add").put("scope", "shared")
                            .put("topic", "规则").put("readWhen", "检查规则时读").put("text", "保留原始依据");
                    add.putArray("evidenceSequences").add(1);
                    add.putArray("sourceMaterials").add("note:note-1");
                    return reply(new ToolCallBlock("edit-a", "edit_task_memory", add),
                            new ToolCallBlock("edit-b", "edit_task_memory", add.deepCopy().put("topic", "另一规则")));
                }
                List<Message> messages = request.input().messages();
                assertEquals(new ToolResultContent("edit-a", "草稿已保存，draftRevision=1，shared / 规则 — 检查规则时读"),
                        messages.get(messages.size() - 3).content().getFirst());
                assertEquals(new ToolResultContent("edit-b", "草稿已保存，draftRevision=2，shared / 另一规则 — 检查规则时读"),
                        messages.get(messages.size() - 2).content().getFirst());
                var submit = submitCall("submit-1", "note:note-1");
                return reply(new ToolCallBlock(submit.providerCallId(), submit.name(),
                        submit.arguments().deepCopy().put("draftRevision", 2)));
            };
            var curator = new StandardMemoryCurator(new ModelCalls(model, database.modelAttemptStore()),
                    changedSettings, database.curatorRunStore());
            assertEquals(List.of("note:note-1"), curator.curate(context).orElseThrow().reviewedMaterials());
            assertEquals(List.of(1L, 1L, 2L, 2L, 3L), sent.stream().map(ModelRequest::turnNumber).toList());
            assertEquals(List.of(1, 2, 1, 2, 1), attempts);
            assertEquals(sent.get(0), sent.get(1));
            assertEquals(sent.get(2), sent.get(3));
            for (ModelRequest request : sent) {
                assertTurnNotice(request.input(), request.turnNumber(), 3);
                assertEquals(sent.getFirst().input().systemInstructions(), request.input().systemInstructions());
            }
            assertEquals(List.of("task-1"), database.taskStore().tasksWithPendingMaintenance());
            var replay = database.curatorRunStore().readReplayAfter(sent.getFirst().runId(), 0);
            assertEquals(1, replay.stream().filter(entry -> entry.recordKind().equals("submission")).count());
            long lastPosition = replay.getLast().commitPosition();
            assertEquals(1, replay.stream().filter(entry -> entry.commitPosition() == lastPosition)
                    .map(entry -> entry.createdAt()).distinct().count());
        }
    }

    /**
     * 核对适配器收到的最后一条 Harness 消息与当前额度一致，且之前的消息中没有旧轮次提示。
     *
     * @param input 实际送到模型的输入
     * @param turn 当前逻辑 Turn
     * @param limit 本轮冻结的 Turn 上限
     */
    private static void assertTurnNotice(ModelInput input, long turn, int limit) {
        String prefix = "【Harness 轮次】";
        String text = prefix + "当前第 " + turn + "/" + limit + " 轮。本次仍可回复，回复后最多还可回复 "
                + (limit - turn) + " 轮。";
        assertEquals(new Message(Message.Role.USER, List.of(new TextBlock(text)), Optional.of(Source.HARNESS)),
                input.messages().getLast());
        assertEquals(1, input.messages().stream().flatMap(message -> message.content().stream())
                .filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                .filter(block -> block.text().startsWith(prefix)).count());
        assertFalse(input.systemInstructions().contains(prefix));
    }

    /**
     * 通过固定模型的实际请求核对短提示。同轮更新成功、删除缺少主题时，只修正删除项，再用成功回执的修订号提交。
     *
     * @throws Exception 模型调用被中断或临时数据库无法打开
     */
    @Test
    void repairsOnlyTheFailedEditAndSubmitsTheReceiptedRevision() throws Exception {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("curator.db"))) {
            var context = publishedHelpSiteContext(database);
            String source = "rollout:rollout-7";
            ObjectNode update = JsonNodeFactory.instance.objectNode().put("kind", "update").put("scope", "shared")
                    .put("topic", "帮助站发布规则").put("readWhen", "发布时读").put("text", "流水线在发布前自动检查站内链接");
            update.putArray("evidenceSequences").add(41).add(86);
            update.putArray("sourceMaterials").add(source);
            ObjectNode remove = JsonNodeFactory.instance.objectNode().put("kind", "remove").put("scope", "shared")
                    .put("reason", "流水线已经启用检查");
            remove.putArray("evidenceSequences").add(86);
            remove.putArray("sourceMaterials").add(source);
            ModelAdapter model = (request, attempt, updates) -> {
                var input = request.input();
                if (request.turnNumber() == 1) {
                    String prompt = input.systemInstructions();
                    assertTrue(prompt.contains("每个 edit_task_memory 调用都要独立写全 kind、scope、topic 和 evidenceSequences"));
                    assertTrue(prompt.contains("删除项引用新材料时也要填写 sourceMaterials"));
                    assertTrue(prompt.contains("安排可选编辑时，可以给提交退回后的修订和再次提交留出轮次。"));
                    assertFalse(prompt.contains("rollout:rollout-7"));
                    return reply(readCall("material", source));
                }
                var receipts = input.messages().stream().flatMap(message -> message.content().stream())
                        .filter(ToolResultContent.class::isInstance).map(ToolResultContent.class::cast).toList();
                if (request.turnNumber() == 2) {
                    assertEquals("material", receipts.getLast().providerCallId());
                    assertTrue(receipts.getLast().content().contains("流水线已启用断链检查"));
                    return reply(new ToolCallBlock("updated", TaskCuratorTools.EDIT_TASK_MEMORY, update),
                            new ToolCallBlock("missing-topic", TaskCuratorTools.EDIT_TASK_MEMORY, remove));
                }
                if (request.turnNumber() == 3) {
                    assertEquals(new ToolResultContent("updated", "草稿已保存，draftRevision=1，shared / 帮助站发布规则 — 发布时读"),
                            receipts.get(1));
                    assertEquals(new ToolResultContent("missing-topic", "失败: edit_task_memory 缺少 topic"),
                            receipts.getLast());
                    return reply(new ToolCallBlock("fixed", TaskCuratorTools.EDIT_TASK_MEMORY,
                            remove.deepCopy().put("topic", "接入断链检查")));
                }
                assertEquals(4, request.turnNumber());
                assertEquals(List.of("material", "updated", "missing-topic", "fixed"),
                        receipts.stream().map(ToolResultContent::providerCallId).toList());
                Matcher saved = Pattern.compile("草稿已保存，draftRevision=(\\d+)，shared / 接入断链检查 — 已移除")
                        .matcher(receipts.getLast().content());
                assertTrue(saved.matches(), receipts.getLast().content());
                long revision = Long.parseLong(saved.group(1));
                assertEquals(2, revision);
                ObjectNode submit = submitCall("final", source).arguments()
                        .put("baselineVersion", context.base().version()).put("draftRevision", revision);
                return reply(new ToolCallBlock("final", TaskCuratorTools.SUBMIT_TASK_MEMORY, submit));
            };
            var curator = new StandardMemoryCurator(new ModelCalls(model, database.modelAttemptStore()), settings(),
                    database.curatorRunStore());
            var submission = curator.curate(context).orElseThrow();
            assertEquals(List.of(source), submission.reviewedMaterials());
            assertEquals(List.of("帮助站发布规则", "接入断链检查"),
                    submission.edits().stream().map(TaskStore.MemoryEdit::topic).toList());
            assertEquals(List.of(new MemoryItem("帮助站发布规则", Scope.shared(), "发布时读",
                    update.path("text").textValue(), List.of(41L, 86L))),
                    TaskMemoryEditor.apply(context.base().memory(), submission.edits()));
        }
    }

    /** 删除基线条目的依据缺少来源时先提醒，仍未修正便提交时，正式校验会退回该主题。 */
    @Test
    void requiresTheRemovalToAttributeItsNewEvidenceAtSubmission() {
        try (SqliteDatabase database = SqliteDatabase.open(folder.resolve("curator.db"))) {
            var context = publishedHelpSiteContext(database);
            String source = "rollout:rollout-7";
            var tools = new TaskCuratorTools(context, settings());
            tools.execute(readCall("material", source));
            tools.promotePendingReads();
            var remove = JsonNodeFactory.instance.objectNode().put("kind", "remove").put("scope", "shared")
                    .put("topic", "接入断链检查").put("reason", "检查已启用");
            remove.putArray("evidenceSequences").add(86);
            ToolResult saved = tools.execute(new ToolCallBlock("remove", TaskCuratorTools.EDIT_TASK_MEMORY, remove));
            assertEquals(ToolResult.Status.SUCCESS, saved.status());
            assertTrue(saved.output().contains("已移除"));
            assertTrue(saved.output().contains("#86") && saved.output().contains(source));
            assertTrue(saved.output().contains("sourceMaterials"));
            ObjectNode submit = submitCall("submit", source).arguments()
                    .put("baselineVersion", context.base().version()).put("draftRevision", tools.draft().revision());
            ToolResult rejected = tools
                    .execute(new ToolCallBlock("submit", TaskCuratorTools.SUBMIT_TASK_MEMORY, submit));
            assertEquals(ToolResult.Status.FAILURE, rejected.status());
            assertTrue(rejected.output().contains("接入断链检查"));
            assertTrue(rejected.output().contains("86"));
        }
    }

    /**
     * 固定模型在读取笔记的同一回复内编辑一条记忆，下一次编辑才可得到这份材料的来源建议。
     *
     * @throws Exception 模型调用中断或测试数据库无法打开
     */
    @Test
    void suggestsOnlyMaterialsAlreadyPresentedInTheEditingRequest() throws Exception {
        String material = "note:note-1";
        ObjectNode edit = JsonNodeFactory.instance.objectNode().put("kind", "add").put("scope", "shared")
                .put("topic", "规则").put("readWhen", "核对时读").put("text", "保留原始依据");
        edit.putArray("evidenceSequences").add(1);
        ObjectNode update = edit.deepCopy().put("kind", "update");
        ObjectNode fixed = update.deepCopy();
        fixed.putArray("sourceMaterials").add(material);
        ObjectNode submit = submitCall("final", material).arguments().put("draftRevision", 3);
        var adapter = new CurationAdapter(List.of(
                reply(readCall("read", material), new ToolCallBlock("early", TaskCuratorTools.EDIT_TASK_MEMORY, edit)),
                reply(new ToolCallBlock("later", TaskCuratorTools.EDIT_TASK_MEMORY, update)),
                reply(new ToolCallBlock("fixed", TaskCuratorTools.EDIT_TASK_MEMORY, fixed),
                        new ToolCallBlock("final", TaskCuratorTools.SUBMIT_TASK_MEMORY, submit))));
        CurationSubmission submission = curate(adapter, settings()).orElseThrow();
        assertEquals(3, adapter.inputs().size());
        var early = receiptBeforeTurnNotice(adapter.inputs().get(1));
        assertEquals("early", early.providerCallId());
        assertTrue(early.content().contains("#1") && early.content().contains("read_material"), early.content());
        assertFalse(early.content().contains(material), early.content());
        var later = receiptBeforeTurnNotice(adapter.inputs().get(2));
        assertEquals("later", later.providerCallId());
        assertTrue(later.content().contains("#1") && later.content().contains(material), later.content());
        assertTrue(later.content().contains("sourceMaterials"));
        assertEquals(List.of(material), submission.edits().getFirst().sourceMaterials());
    }

    /**
     * 返回实际模型输入末尾当轮额度前的工具回执。
     *
     * @param input 固定模型收到的请求输入
     * @return 当轮最后一项工具回执
     */
    private static ToolResultContent receiptBeforeTurnNotice(ModelInput input) {
        List<Message> messages = input.messages();
        return (ToolResultContent) messages.get(messages.size() - 2).content().getFirst();
    }

    /** 已读材料中的重复证据列出全部候选，已覆盖的序号和本轮未呈现的笔记不会被列为缺失来源。 */
    @Test
    void listsOnlyPresentCandidatesForEachMissingNumber() {
        var shared = Scope.shared();
        var base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("目标", List.of()),
                List.of(new MemoryItem("长期规则", shared, "核对时读", "原文", List.of(1L))), List.of());
        var notes = List.of(new MemoryNote("used", "session-1", new MemoryFact("已有依据", shared, "记录", List.of(2L))),
                new MemoryNote("a", "session-1", new MemoryFact("候选甲", shared, "记录", List.of(1L, 3L))),
                new MemoryNote("b", "session-1", new MemoryFact("候选乙", shared, "记录", List.of(3L))),
                new MemoryNote("unseen", "session-1", new MemoryFact("另一个候选", shared, "记录", List.of(3L))));
        var tools = new TaskCuratorTools(new CurationContext(base, List.of(), notes), settings());
        for (String id : List.of("used", "a", "b")) {
            tools.execute(readCall(id, "note:" + id));
        }
        tools.promotePendingReads();
        ToolResult unknownMaterial = tools.execute(readCall("unknown-material", "note:unknown"));
        assertEquals(ToolResult.Status.FAILURE, unknownMaterial.status());
        assertEquals("材料不属于本轮范围: note:unknown。请用 list_materials 核对本轮材料 ID。", unknownMaterial.output());
        ObjectNode add = JsonNodeFactory.instance.objectNode().put("kind", "add").put("scope", "shared")
                .put("topic", "发布规则").put("readWhen", "核对时读").put("text", "发布前检查");
        add.putArray("evidenceSequences").add(1).add(2).add(3);
        add.putArray("sourceMaterials").add("note:used");
        ToolResult warning = tools.execute(new ToolCallBlock("add", TaskCuratorTools.EDIT_TASK_MEMORY, add));
        assertEquals(ToolResult.Status.SUCCESS, warning.status());
        String text = warning.output();
        assertTrue(text.contains("#3") && text.contains("note:a") && text.contains("note:b"), text);
        assertFalse(text.contains("#1") || text.contains("#2") || text.contains("note:unseen"), text);
        assertEquals(List.of("note:used"), tools.draft().edits().getFirst().sourceMaterials());
        add.put("kind", "update");
        ObjectNode unseen = add.deepCopy();
        unseen.withArray("sourceMaterials").add("note:unseen");
        String missingRead = tools.execute(new ToolCallBlock("unseen", TaskCuratorTools.EDIT_TASK_MEMORY, unseen))
                .output();
        assertTrue(missingRead.contains("read_material") && missingRead.contains("note:unseen"), missingRead);
        ObjectNode unknown = add.deepCopy();
        unknown.withArray("sourceMaterials").add("note:unknown");
        String invalidId = tools.execute(new ToolCallBlock("unknown", TaskCuratorTools.EDIT_TASK_MEMORY, unknown))
                .output();
        assertTrue(invalidId.contains("list_materials") && invalidId.contains("note:unknown"), invalidId);
        add.withArray("sourceMaterials").add("note:b");
        ToolResult corrected = tools.execute(new ToolCallBlock("fix", TaskCuratorTools.EDIT_TASK_MEMORY, add));
        assertEquals("草稿已保存，draftRevision=4，shared / 发布规则 — 核对时读", corrected.output());

        ObjectNode remove = JsonNodeFactory.instance.objectNode().put("kind", "remove").put("scope", "shared")
                .put("topic", "发布规则").put("reason", "取消本轮新增");
        remove.putArray("evidenceSequences").add(999);
        ToolResult cancelled = tools.execute(new ToolCallBlock("remove", TaskCuratorTools.EDIT_TASK_MEMORY, remove));
        assertEquals("草稿已保存，draftRevision=5，shared / 发布规则 — 已移除", cancelled.output());
        assertTrue(tools.draft().edits().isEmpty());
    }

    /** 同一基线序号支持本 Workspace，改写到共享作用域时需要额外列入已读的共享来源。 */
    @Test
    void warnsOnlyWhenTheNetEditLacksEvidenceForItsScope() {
        var local = Scope.of(folder);
        var localNote = new MemoryItem("局部规则", local, "核对时读", "本地检查", List.of(9L));
        var base = new TaskSnapshot("task-1", 1, 1, new TaskDefinition("目标", List.of()), List.of(localNote), List.of());
        var shared = new MemoryNote("global", "session-1", new MemoryFact("共享规则", Scope.shared(), "全部检查", List.of(9L)));
        var tools = new TaskCuratorTools(new CurationContext(base, List.of(), List.of(shared)), settings());
        tools.execute(readCall("read", "note:global"));
        tools.promotePendingReads();
        ObjectNode add = JsonNodeFactory.instance.objectNode().put("kind", "add").put("scope", folder.toString())
                .put("topic", "发布规则").put("readWhen", "核对时读").put("text", "发布前检查");
        add.putArray("evidenceSequences").add(9);
        assertEquals("草稿已保存，draftRevision=1，" + folder + " / 发布规则 — 核对时读",
                tools.execute(new ToolCallBlock("local", TaskCuratorTools.EDIT_TASK_MEMORY, add)).output());
        add.put("scope", "shared");
        ToolResult warning = tools.execute(new ToolCallBlock("shared", TaskCuratorTools.EDIT_TASK_MEMORY, add));
        assertEquals(ToolResult.Status.SUCCESS, warning.status());
        assertTrue(warning.output().contains("作用域") && warning.output().contains("note:global"), warning.output());
        add.put("kind", "update").putArray("sourceMaterials").add("note:global");
        assertEquals("草稿已保存，draftRevision=3，shared / 发布规则 — 核对时读",
                tools.execute(new ToolCallBlock("fix", TaskCuratorTools.EDIT_TASK_MEMORY, add)).output());
    }

    /**
     * 在测试库中建立帮助站基线版本，提供新证据来自 rollout 材料的发布规则与旧待办。
     *
     * @param database 测试 SQLite 存储
     * @return 含已发布基线和一份待整理材料的上下文
     */
    private CurationContext publishedHelpSiteContext(SqliteDatabase database) {
        var session = TaskSessions.create(database, folder.resolve("workspace"),
                new TaskDefinition("维护帮助站", List.of()));
        var shared = Scope.shared();
        var items = List.of(new MemoryItem("帮助站发布规则", shared, "发布时读", "必须检查站内链接", List.of(41L)),
                new MemoryItem("接入断链检查", shared, "部署时读", "需要接入检查", List.of(42L)));
        var edits = items.stream().map(item -> TaskStore.MemoryEdit.add(item.topic(), item.scope(), item.readWhen(),
                item.text(), item.evidenceSequences(), List.of())).toList();
        var base = database.taskStore().publish(new TaskStore.Publication(session.taskId(), 1, items, edits,
                List.of(), List.of(), List.of(), "建立帮助站基线")).orElseThrow();
        var request = new TaskStore.RolloutRequest("rollout-7", base.taskId(),
                new TaskStore.HistoryRange(session.id(), 42, 86), base.version(), 16_000, false);
        var summary = new TaskStore.RolloutSummary(request.id(),
                List.of(new MemoryFact("检查已接入", shared, "流水线已启用断链检查", List.of(86L))));
        return new CurationContext(base, List.of(new SummaryMaterial(request, folder, summary)), List.of());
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
     * 材料索引的长页头及长条目都能续读，回执连同续读提示一起受字符上限约束。
     */
    @Test
    void materialListCanReadPastAnOversizedPage() {
        CurationContext context = longContext();
        CurationSettings budgets = new CurationSettings(12, 3, 100_000, 0, 50, 0, "整理 Task 记忆。",
                settings().modelOptions());
        TaskCuratorTools tools = new TaskCuratorTools(context, budgets);
        TaskCuratorTools unlimited = new TaskCuratorTools(context, settings());
        ToolCallBlock call = new ToolCallBlock("list", TaskCuratorTools.LIST_MATERIALS,
                JsonNodeFactory.instance.objectNode());
        assertEquals(unlimited.execute(call).output(), readAllPages(tools, call, budgets.readChars(), () -> {
        }));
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
        arguments.put("draftRevision", 0);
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
