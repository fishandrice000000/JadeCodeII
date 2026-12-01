package com.jadecode.harness.task;

import com.jadecode.harness.model.ModelInputTokenEstimator;

import com.jadecode.harness.session.Run;
import com.jadecode.harness.session.SessionMessage;
import com.jadecode.harness.storage.HistoryReader.Evidence;
import com.jadecode.harness.storage.HistoryReader.ModelTurn;
import com.jadecode.harness.storage.HistoryReader.SessionHistory;
import com.jadecode.harness.task.TaskMemoryExtractor.RolloutContext;
import com.jadecode.harness.task.TaskStore.HistoryRange;
import com.jadecode.harness.task.TaskStore.RolloutState;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.verifier.VerificationStore.VerificationReport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 把尚未登记的 Session 证据按完整 turn 划分为 rollout 分组。
 * 固定输入按该版本的 Task 定义、实际主题清单和提炼指令估算，再从旧到新装入 turn；
 * 下一个 turn 放不下时在当前 turn 末尾切分。长工具输出按片段计入估算。
 */
final class TaskRolloutPlanner {

    /** 工具类隐藏构造器。 */
    private TaskRolloutPlanner() {
    }

    /**
     * 计算本次可安全登记的末尾证据序号。
     * 最新 run 仍在排队或进行时只登记到最后一个完整 turn；run 已终结时登记到当前最大证据，
     * 使中止 run 的残缺 turn 也能进入记忆。
     *
     * @param history 完整会话历史
     * @param latestEvidence 当前最大证据序号
     * @return 可登记的末尾证据序号，没有完整证据时为零
     */
    static long availableThrough(SessionHistory history, long latestEvidence) {
        Optional<Run> latestRun = history.runs().stream().max(Comparator.comparingLong(Run::number));
        if (latestRun.isEmpty()) {
            return latestEvidence;
        }
        Run.Status status = latestRun.orElseThrow().status();
        if (status != Run.Status.RUNNING && status != Run.Status.QUEUED) {
            return latestEvidence;
        }
        Map<String, List<Evidence<SessionMessage>>> included = TaskRolloutPrompts.includedEvidence(history);
        long through = 0;
        for (ModelTurn turn : history.turns()) {
            if (!complete(turn)) {
                continue;
            }
            through = Math.max(through, turnEnd(turn, included.getOrDefault(turn.requestId(), List.of())));
        }
        return through;
    }

    /**
     * 规划从登记游标到可登记末尾的分组。
     *
     * @param sessionId 来源 Session ID
     * @param history 完整会话历史
     * @param base 规划时使用的 Task 已发布版本
     * @param workspace 来源 Workspace
     * @param reports Session 内全部验收报告
     * @param state 当前登记状态
     * @param settings 提炼窗口与片段配置
     * @return 按证据序号连续排列的分组，没有可登记证据时为空
     */
    static List<HistoryRange> plan(String sessionId, SessionHistory history, TaskSnapshot base, Path workspace,
            List<Evidence<VerificationReport>> reports, RolloutState state,
            TaskMaintenanceSettings.ExtractionSettings settings) {
        long cursor = state.registeredThrough();
        long available = availableThrough(history, state.latestEvidenceSequence());
        if (available <= cursor) {
            return List.of();
        }
        RolloutContext context = new RolloutContext(base, workspace, history, reports);
        int fixedTokens = TaskRolloutPrompts.fixedTokens(context, settings);
        List<Block> blocks = blocks(history, reports, cursor, available, settings);
        if (blocks.isEmpty()) {
            return List.of(new HistoryRange(sessionId, cursor, available));
        }
        List<Block> ordered = new ArrayList<>(blocks);
        ordered.sort(
                Comparator.comparingLong(Block::end).thenComparing(Block::turnBoundary, Comparator.reverseOrder()));
        List<HistoryRange> groups = new ArrayList<>();
        long groupStart = cursor;
        long groupEnd = cursor;
        int tokens = fixedTokens;
        for (Block block : ordered) {
            if (block.end() <= groupEnd) {
                // 组范围已覆盖该证据，报告或孤立消息仍占用说明空间
                tokens += block.tokens();
                continue;
            }
            boolean over = tokens + block.tokens() > settings.inputWindowTokens();
            if (over && block.turnBoundary() && groupEnd > groupStart) {
                groups.add(new HistoryRange(sessionId, groupStart, groupEnd));
                groupStart = groupEnd;
                tokens = fixedTokens + block.tokens();
                groupEnd = block.end();
            } else {
                tokens += block.tokens();
                groupEnd = Math.max(groupEnd, block.end());
            }
        }
        if (groupEnd > groupStart) {
            groups.add(new HistoryRange(sessionId, groupStart, groupEnd));
        }
        if (groups.isEmpty()) {
            return List.of(new HistoryRange(sessionId, cursor, available));
        }
        HistoryRange last = groups.getLast();
        if (last.throughEvidenceSequence() < available) {
            // 末尾的孤立消息或报告不构成新的完整 turn，并入最后一组
            groups.set(groups.size() - 1,
                    new HistoryRange(sessionId, last.afterEvidenceSequence(), available));
        }
        return List.copyOf(groups);
    }

    /**
     * 构造参与规划的 turn、孤立消息和验收报告块。
     *
     * @param history 完整会话历史
     * @param reports 验收报告
     * @param cursor 登记游标
     * @param available 可登记末尾
     * @param settings 提炼配置
     * @return 证据块
     */
    private static List<Block> blocks(SessionHistory history, List<Evidence<VerificationReport>> reports, long cursor,
            long available, TaskMaintenanceSettings.ExtractionSettings settings) {
        Map<String, List<Evidence<SessionMessage>>> included = TaskRolloutPrompts.includedEvidence(history);
        Map<String, Run> runs = TaskRolloutPrompts.runsById(history);
        java.util.Set<String> turnRequests = new java.util.HashSet<>();
        for (ModelTurn turn : history.turns()) {
            turnRequests.add(turn.requestId());
        }
        List<Block> blocks = new ArrayList<>();
        for (ModelTurn turn : history.turns()) {
            List<Evidence<SessionMessage>> messages = included.getOrDefault(turn.requestId(), List.of());
            long end = turnEnd(turn, messages);
            if (end <= cursor || end > available) {
                continue;
            }
            String text = TaskRolloutPrompts.turnBlock(turn, messages, runs, settings.toolResultExcerptChars());
            blocks.add(new Block(text, ModelInputTokenEstimator.estimateText(text), end, true));
        }
        for (Evidence<VerificationReport> report : reports) {
            if (report.sequence() <= cursor || report.sequence() > available) {
                continue;
            }
            String text = TaskRolloutPrompts.reportBlock(report);
            blocks.add(new Block(text, ModelInputTokenEstimator.estimateText(text), report.sequence(), false));
        }
        for (Evidence<SessionMessage> message : history.messages()) {
            if (message.sequence() <= cursor || message.sequence() > available) {
                continue;
            }
            if (message.value().includedModelRequestId().filter(turnRequests::contains).isPresent()) {
                continue;
            }
            String text = TaskRolloutPrompts.messageBlock(message);
            if (!text.isEmpty()) {
                blocks.add(new Block(text, ModelInputTokenEstimator.estimateText(text), message.sequence(), false));
            }
        }
        return List.copyOf(blocks);
    }

    /**
     * 判断 turn 是否已形成完整工具批次。
     *
     * @param turn 模型 turn
     * @return 回复已提交且全部调用都有结果时为 true
     */
    private static boolean complete(ModelTurn turn) {
        if (turn.reply().isEmpty()) {
            return false;
        }
        return turn.results().size() == turn.reply().orElseThrow().value().toolCalls().size();
    }

    /**
     * 计算 turn 的最大证据序号。
     *
     * @param turn 模型 turn
     * @param included 实际纳入该请求的消息证据
     * @return 该 turn 的最大证据序号
     */
    private static long turnEnd(ModelTurn turn, List<Evidence<SessionMessage>> included) {
        long end = 0;
        for (Evidence<SessionMessage> message : included) {
            end = Math.max(end, message.sequence());
        }
        if (turn.reply().isPresent()) {
            end = Math.max(end, turn.reply().orElseThrow().sequence());
        }
        for (Evidence<ToolResult> result : turn.results()) {
            end = Math.max(end, result.sequence());
        }
        return end;
    }

    /**
     * 保存一块参与窗口估算的文本。
     *
     * @param text 说明文本
     * @param tokens 估算占用
     * @param end 该块覆盖到的证据序号
     * @param turnBoundary 是否为一个完整 turn 的末尾
     */
    private record Block(String text, int tokens, long end, boolean turnBoundary) {
    }
}
