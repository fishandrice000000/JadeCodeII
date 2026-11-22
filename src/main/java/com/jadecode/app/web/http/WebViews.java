package com.jadecode.app.web.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.app.web.SessionApi.DecisionResult;
import com.jadecode.app.web.SessionApi.PendingApproval;
import com.jadecode.app.web.SessionApi.SessionDetails;
import com.jadecode.harness.model.ContentBlock;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.Session;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.HistorySnapshot;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.MemoryEdit;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.Scope;
import com.jadecode.harness.task.TaskStore.TaskDefinition;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.task.TaskStore.TaskSummary;
import com.jadecode.harness.task.TaskStore.VersionChange;
import com.jadecode.harness.tool.ToolCall;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把已提交的领域记录转换为稳定的 HTTP 响应形状。
 * 所有可选字段使用空值，列表保持非空；思考块只保留位置，不复制供应商原始载荷。
 */
final class WebViews {

    /** 工具类隐藏构造器。 */
    private WebViews() {
    }

    /**
     * 转换 Session 身份与归属。
     *
     * @param session 已提交会话
     * @return 会话响应
     */
    static WebDtos.SessionView session(Session session) {
        return new WebDtos.SessionView(session.id(), session.workspace().toString(), session.taskId());
    }

    /**
     * 转换打开会话所需的详情。
     *
     * @param details 已提交会话和模式
     * @return 会话详情响应
     */
    static WebDtos.SessionDetailsView sessionDetails(SessionDetails details) {
        return new WebDtos.SessionDetailsView(session(details.session()), details.mode().name());
    }

    /**
     * 转换 run 状态。
     *
     * @param run 已提交 run
     * @return run 响应
     */
    static WebDtos.RunView run(Run run) {
        return new WebDtos.RunView(run.id(), run.sessionId(), run.number(), run.acceptedOrder(),
                run.status().name(), run.phase().map(Enum::name).orElse(null), run.reason().orElse(null));
    }

    /**
     * 转换 Task 摘要。
     *
     * @param summary 已提交摘要
     * @return Task 摘要响应
     */
    static WebDtos.TaskSummaryView taskSummary(TaskSummary summary) {
        return new WebDtos.TaskSummaryView(summary.taskId(), summary.goal(), summary.version());
    }

    /**
     * 转换 Task 完整快照。
     *
     * @param snapshot 已提交快照
     * @return Task 快照响应
     */
    static WebDtos.TaskSnapshotView taskSnapshot(TaskSnapshot snapshot) {
        return new WebDtos.TaskSnapshotView(snapshot.taskId(), snapshot.version(), snapshot.contentVersion(),
                definition(snapshot.definition()), memory(snapshot.memory()), ranges(snapshot.coveredHistory()));
    }

    /**
     * 转换 Shared Task 目标与约束。
     *
     * @param definition 已发布定义
     * @return 定义响应
     */
    static WebDtos.TaskDefinitionView definition(TaskDefinition definition) {
        return new WebDtos.TaskDefinitionView(definition.goal(), definition.constraints());
    }

    /**
     * 转换记忆列表。
     *
     * @param items 已发布记忆
     * @return 记忆响应列表
     */
    static List<WebDtos.MemoryItemView> memory(List<MemoryItem> items) {
        List<WebDtos.MemoryItemView> views = new ArrayList<>();
        for (MemoryItem item : items) {
            views.add(new WebDtos.MemoryItemView(item.topic(), scope(item.scope()), item.text(),
                    item.evidenceSequences()));
        }
        return views;
    }

    /**
     * 转换记忆作用域。
     *
     * @param scope 已发布作用域
     * @return 作用域响应
     */
    static WebDtos.MemoryScopeView scope(Scope scope) {
        return new WebDtos.MemoryScopeView(scope.workspace().map(Object::toString).orElse(null));
    }

    /**
     * 转换证据区间列表。
     *
     * @param ranges 已提交区间
     * @return 区间响应列表
     */
    static List<WebDtos.HistoryRangeView> ranges(List<HistoryRange> ranges) {
        List<WebDtos.HistoryRangeView> views = new ArrayList<>();
        for (HistoryRange range : ranges) {
            views.add(new WebDtos.HistoryRangeView(range.sessionId(), range.afterEvidenceSequence(),
                    range.throughEvidenceSequence()));
        }
        return views;
    }

    /**
     * 转换 Task 变更记录列表。
     *
     * @param changes 已提交变更
     * @return 变更响应列表
     */
    static List<WebDtos.VersionChangeView> changes(List<VersionChange> changes) {
        List<WebDtos.VersionChangeView> views = new ArrayList<>();
        for (VersionChange change : changes) {
            views.add(change(change));
        }
        return views;
    }

    /**
     * 转换一条 Task 变更记录。
     *
     * @param change 已提交变更
     * @return 变更响应
     */
    static WebDtos.VersionChangeView change(VersionChange change) {
        return new WebDtos.VersionChangeView(change.version(), change.description(), ranges(change.sourceHistory()),
                change.completedRolloutIds(), change.incorporatedNoteIds(), edits(change.memoryEdits()),
                change.definitionChanged(), change.contentChanged());
    }

    /**
     * 转换显式记忆改动列表。
     *
     * @param edits 已提交改动
     * @return 改动响应列表
     */
    static List<WebDtos.MemoryEditView> edits(List<MemoryEdit> edits) {
        List<WebDtos.MemoryEditView> views = new ArrayList<>();
        for (MemoryEdit edit : edits) {
            views.add(edit(edit));
        }
        return views;
    }

    /**
     * 转换一条显式记忆改动。
     *
     * @param edit 已提交改动
     * @return 改动响应
     */
    static WebDtos.MemoryEditView edit(MemoryEdit edit) {
        boolean removed = edit.kind() == MemoryEdit.Kind.REMOVE;
        return new WebDtos.MemoryEditView(edit.kind().name(), edit.topic(), scope(edit.scope()),
                removed ? null : edit.text(), edit.reason().isBlank() ? null : edit.reason(),
                edit.evidenceSequences(), edit.sourceMaterials());
    }

    /**
     * 转换会话 History。
     *
     * @param history 已提交 History
     * @return History 响应
     */
    static WebDtos.HistoryView history(SessionHistory history) {
        List<WebDtos.RunView> runs = new ArrayList<>();
        for (Run run : history.runs()) {
            runs.add(run(run));
        }
        List<WebDtos.MessageEvidenceView> messages = new ArrayList<>();
        for (Evidence<SessionMessage> message : history.messages()) {
            messages.add(message(message));
        }
        List<WebDtos.TurnView> turns = new ArrayList<>();
        for (ModelTurn turn : history.turns()) {
            turns.add(turn(turn));
        }
        return new WebDtos.HistoryView(runs, messages, turns);
    }

    /**
     * 转换一条消息及其证据序号。
     *
     * @param evidence 已提交消息
     * @return 消息证据响应
     */
    static WebDtos.MessageEvidenceView message(Evidence<SessionMessage> evidence) {
        SessionMessage message = evidence.value();
        return new WebDtos.MessageEvidenceView(evidence.sequence(),
                new WebDtos.MessageView(message.id(), message.sessionId(), message.originalRunId(), message.number(),
                        message.source().name(), message.body(), message.clientRequestId().orElse(null),
                        message.includedModelRequestId().orElse(null)));
    }

    /**
     * 转换一个模型 turn。
     *
     * @param turn 已提交 turn
     * @return turn 响应
     */
    static WebDtos.TurnView turn(ModelTurn turn) {
        WebDtos.ReplyEvidenceView reply = turn.reply().map(WebViews::reply).orElse(null);
        List<WebDtos.ToolResultEvidenceView> results = new ArrayList<>();
        for (Evidence<ToolResult> result : turn.results()) {
            results.add(toolResult(result));
        }
        return new WebDtos.TurnView(turn.runId(), turn.requestId(), turn.turnNumber(), reply, results);
    }

    /**
     * 转换完整模型回复及其证据序号。
     *
     * @param evidence 已提交回复
     * @return 回复证据响应
     */
    static WebDtos.ReplyEvidenceView reply(Evidence<StoredModelReply> evidence) {
        return new WebDtos.ReplyEvidenceView(evidence.sequence(), reply(evidence.value()));
    }

    /**
     * 转换完整模型回复。
     *
     * @param reply 已提交回复
     * @return 回复响应
     */
    static WebDtos.ReplyView reply(StoredModelReply reply) {
        return new WebDtos.ReplyView(reply.id(), reply.requestId(), blocks(reply));
    }

    /**
     * 按原块顺序转换回复内容块。
     * 工具调用块从回复的持久调用引用读取 ID，保持与工具结果的关联。
     *
     * @param reply 已提交回复
     * @return 内容块响应列表
     * @throws IllegalStateException 调用块缺少持久引用
     */
    static List<WebDtos.ContentBlockView> blocks(StoredModelReply reply) {
        Map<Integer, ToolCall> calls = new HashMap<>();
        for (ToolCall call : reply.toolCalls()) {
            calls.put(call.blockIndex(), call);
        }
        List<WebDtos.ContentBlockView> blocks = new ArrayList<>();
        for (int index = 0; index < reply.message().content().size(); index++) {
            ContentBlock block = reply.message().content().get(index);
            if (block instanceof ContentBlock.TextBlock text) {
                blocks.add(new WebDtos.ContentBlockView.Text(index, text.text()));
            } else if (block instanceof ContentBlock.ThinkingBlock) {
                blocks.add(new WebDtos.ContentBlockView.Thinking(index));
            } else if (block instanceof ContentBlock.ToolCallBlock call) {
                ToolCall reference = calls.get(index);
                if (reference == null) {
                    throw new IllegalStateException("工具调用块缺少持久引用: " + reply.id() + " 块 " + index);
                }
                blocks.add(new WebDtos.ContentBlockView.ToolCall(index, reference.id(), call.providerCallId(),
                        call.name(), call.arguments()));
            } else if (block instanceof ContentBlock.ToolResultContent result) {
                blocks.add(new WebDtos.ContentBlockView.ToolResultContent(index, result.providerCallId(),
                        result.content()));
            } else {
                throw new IllegalStateException("未知内容块类型: " + block.getClass().getName());
            }
        }
        return blocks;
    }

    /**
     * 转换工具结果及其证据序号。
     *
     * @param evidence 已提交结果
     * @return 工具结果证据响应
     */
    static WebDtos.ToolResultEvidenceView toolResult(Evidence<ToolResult> evidence) {
        ToolResult result = evidence.value();
        return new WebDtos.ToolResultEvidenceView(evidence.sequence(),
                new WebDtos.ToolResultView(result.toolCallId(), result.status().name(), result.output(),
                        result.source().name(), result.evidence().orElse(null)));
    }

    /**
     * 转换快照。
     *
     * @param snapshot 已提交快照
     * @return 快照响应
     */
    static WebDtos.SnapshotView snapshot(HistorySnapshot snapshot) {
        return new WebDtos.SnapshotView(history(snapshot.history()),
                snapshot.latestRun().map(WebViews::run).orElse(null), cursor(snapshot.cursor()));
    }

    /**
     * 转换回放游标。
     *
     * @param cursor 已提交游标
     * @return 游标响应
     */
    static WebDtos.CursorView cursor(ReplayCursor cursor) {
        return new WebDtos.CursorView(cursor.sessionId(), cursor.commitPosition());
    }

    /**
     * 转换验收报告列表。
     *
     * @param reports 已提交报告
     * @return 报告证据响应列表
     */
    static List<WebDtos.VerificationReportEvidenceView> reports(List<Evidence<VerificationReport>> reports) {
        List<WebDtos.VerificationReportEvidenceView> views = new ArrayList<>();
        for (Evidence<VerificationReport> evidence : reports) {
            VerificationReport report = evidence.value();
            views.add(new WebDtos.VerificationReportEvidenceView(evidence.sequence(),
                    new WebDtos.VerificationReportView(report.verificationId(), report.passed(), report.summary(),
                            report.evidence())));
        }
        return views;
    }

    /**
     * 转换待审批投影。
     *
     * @param approval 待审批原调用
     * @return 待审批响应
     */
    static WebDtos.PendingApprovalView pendingApproval(PendingApproval approval) {
        ObjectNode arguments = approval.arguments();
        return new WebDtos.PendingApprovalView(approval.toolCallId(), approval.runId(),
                approval.verificationId().orElse(null), approval.toolName(), arguments,
                approval.networkTargets());
    }

    /**
     * 转换已经提交的审批决定。
     *
     * @param decision 已保存决定
     * @return 审批决定响应
     */
    static WebDtos.DecisionView decision(DecisionResult decision) {
        return new WebDtos.DecisionView(decision.toolCallId(), decision.runId(),
                decision.verificationId().orElse(null), decision.toolName(), decision.networkTargets(),
                decision.decision().name());
    }

    /**
     * 转换一次已提交更新。
     *
     * @param update 已提交更新
     * @return 已提交事件响应
     */
    static WebDtos.CommittedEventView committed(CommittedUpdate update) {
        SessionHistory changes = update.changes();
        List<WebDtos.RunView> runs = new ArrayList<>();
        for (Run run : changes.runs()) {
            runs.add(run(run));
        }
        List<WebDtos.MessageEvidenceView> messages = new ArrayList<>();
        for (Evidence<SessionMessage> message : changes.messages()) {
            messages.add(message(message));
        }
        List<WebDtos.TurnView> turns = new ArrayList<>();
        for (ModelTurn turn : changes.turns()) {
            turns.add(turn(turn));
        }
        return new WebDtos.CommittedEventView(cursor(update.cursor()),
                new WebDtos.ChangesView(runs, messages, turns));
    }

    /**
     * 转换一条模型片段预览。
     *
     * @param update 运行时片段
     * @return 预览事件响应
     */
    static WebDtos.PreviewEventView preview(ModelUpdate update) {
        ModelAdapter.StreamUpdate stream = update.update();
        WebDtos.PreviewUpdateView payload;
        if (stream instanceof ModelAdapter.TextDelta text) {
            payload = new WebDtos.PreviewUpdateView("text_delta", text.text(), null, null, null);
        } else if (stream instanceof ModelAdapter.ToolArgumentsDelta arguments) {
            payload = new WebDtos.PreviewUpdateView("tool_arguments_delta", null, arguments.providerCallId(),
                    arguments.toolName(), arguments.fragment());
        } else {
            throw new IllegalStateException("未知模型片段类型: " + stream.getClass().getName());
        }
        return new WebDtos.PreviewEventView(update.runId(), update.verificationId().orElse(null),
                update.modelRequestId(), update.attemptNumber(), payload);
    }
}
