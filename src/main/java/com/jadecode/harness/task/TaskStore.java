package com.jadecode.harness.task;

import com.jadecode.harness.session.Session;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/** 保存 Task、Session 的固定归属、rollout 请求、候选笔记和版本发布记录。 */
public interface TaskStore {

    /**
     * 创建 Session 并原子保存创建时选定的 Task。
     * 选择已有 Task 时复核其存在；选择新 Task 时在同一个事务中保存初始版本和 Session。
     * Session 的 Task 归属在剩余生命周期内固定，不再提供事后绑定。
     *
     * @param workspace 新 Session 的 Workspace
     * @param target 用户选择的已有 Task 或新 Task 定义
     * @return 已提交且绑定归属固定的 Session
     * @throws NoSuchElementException 所选已有 Task 不存在
     */
    Session createSession(Path workspace, BindingTarget target);

    /**
     * 在同一事务发布用户明确设定的新目标和约束及对应变更历史。
     * 已发布的语义记忆和覆盖范围沿用原有内容，用户变更在提交后立即可查询。
     *
     * @param taskId 用户明确要编辑的 Task ID
     * @param definition 新的共享目标和约束
     * @return 已发布的版本，内容与当前版本相同时返回当前版本
     * @throws NoSuchElementException Task 不存在
     */
    TaskSnapshot updateDefinition(String taskId, TaskDefinition definition);

    /**
     * 读取最新已发布的 Task 版本及其实际覆盖范围，供会话只读查询。
     *
     * @param taskId Task ID
     * @return 已发布的快照，Task 不存在时为空
     */
    Optional<TaskSnapshot> findLatest(String taskId);

    /**
     * 按版本顺序读取 Task 的轻量变更历史。
     *
     * @param taskId Task ID
     * @return 已提交的各版本变更及其来源
     * @throws NoSuchElementException Task 不存在
     */
    List<VersionChange> readChanges(String taskId);

    /**
     * 为原 {@code memory_note} 调用保存候选记忆，通过调用所属 Session 确定 Task 和来源。
     * 笔记的证据序号至少包含包含该调用的助手回复序号。重复登记同一调用及候选内容时返回原笔记。
     *
     * @param toolCallId 原 {@code memory_note} 工具调用的持久 ID
     * @param candidate Agent 提出的候选记忆和依据
     * @return 已提交的候选笔记，证据序号已补入原调用来源
     * @throws NoSuchElementException 工具调用不存在
     * @throws IllegalArgumentException 候选内容不合法，或候选 Workspace 与来源 Session 不一致
     * @throws IllegalStateException 同一调用已保存不同内容
     */
    MemoryNote saveMemoryNote(String toolCallId, MemoryItem candidate);

    /**
     * 读取 Session 的 rollout 登记游标和当前最大原始证据序号。
     *
     * @param sessionId 需要登记的 Session ID
     * @return 已绑定的 Task、已登记位置和当前最大证据序号
     * @throws NoSuchElementException Session 不存在
     */
    RolloutState readRolloutState(String sessionId);

    /**
     * 在同一事务登记一组按证据序号连续排列的 rollout 请求，并推进 Session 的登记游标。
     * 每组对应一条待处理请求。相同区间重复登记时返回原请求，不重复写入。
     * 第一组的起点须等于当前登记游标，后续每组紧接前一组；最后不得超出当前最大证据序号。
     *
     * @param sessionId 来源 Session ID
     * @param groups 按证据序号从旧到新排列的非空区间组
     * @return 按登记顺序排列的请求，空列表入参返回空列表
     * @throws NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 区间不连续、超出证据范围或与已登记位置冲突
     */
    List<RolloutRequest> registerRolloutGroups(String sessionId, List<HistoryRange> groups);

    /**
     * 列出绑定到同一 Task 的全部 Session，用于补登记遗漏区间和跨 Session 读取材料。
     *
     * @param taskId Task ID
     * @return 按 Session ID 排列的会话，Task 不存在时返回空列表
     */
    List<Session> findSessionsByTask(String taskId);

    /**
     * 按登记顺序读取 Task 的全部 rollout 请求，包括已完成和待处理项。
     *
     * @param taskId Task ID
     * @return 全部请求，尚无请求时返回空列表
     * @throws NoSuchElementException Task 不存在
     */
    List<RolloutRequest> readRolloutRequests(String taskId);

    /**
     * 在同一个已提交视图中读取维护基线、本轮开始时已登记的所有待处理 rollout 请求和可用笔记。
     * Task Maintainer 在同一 Task 的单轮维护区间内调用。
     *
     * @param taskId 本轮整理对应的 Task ID
     * @return 本轮维护所需的已发布基线和材料
     * @throws NoSuchElementException Task 不存在
     */
    MaintenanceBatch readPendingMaintenance(String taskId);

    /**
     * 在同一事务校验基线版本、保存合并后的记忆与变更历史，并标记本次已纳入的 rollout 请求。
     * 覆盖范围按实际纳入的来源计算。摘要失败或尚未纳入的请求保持待处理。
     * 基线变化时返回空值，调用方读取最新版本、保留用户设定，并复用仍适用的摘要重新合并。
     *
     * @param publication 基线、整理结果及本次实际采用的来源
     * @return 已发布的新版本，基线版本已经变化时为空
     * @throws NoSuchElementException Task、请求或笔记不存在
     * @throws IllegalArgumentException 采用的来源不属于当前 Task，或内容不合法
     * @throws IllegalStateException 声明纳入的 rollout 请求已完成或笔记已处理
     */
    Optional<TaskSnapshot> publish(Publication publication);

    /**
     * 在维护轮结束后把未采用的待处理笔记标为已审阅，不改变 Task 版本。
     * 已采用或已审阅的笔记保持原状态，重复调用保持幂等。
     *
     * @param taskId 笔记所属 Task ID
     * @param noteToolCallIds 本轮已审阅但未采用的笔记调用 ID
     * @throws NoSuchElementException Task 不存在
     */
    void markNotesReviewed(String taskId, List<String> noteToolCallIds);

    /** 用户创建 Session 时选择的 Task 来源。 */
    sealed interface BindingTarget permits ExistingTask, NewTask {
    }

    /**
     * 选择复用已有 Task。
     *
     * @param taskId 要绑定的 Task ID
     */
    record ExistingTask(String taskId) implements BindingTarget {

        /**
         * 保存已有 Task ID。
         *
         * @param taskId 要绑定的 Task ID
         * @throws IllegalArgumentException Task ID 为空白
         */
        public ExistingTask {
            Objects.requireNonNull(taskId, "taskId");
            if (taskId.isBlank()) {
                throw new IllegalArgumentException("Task ID cannot be blank");
            }
        }
    }

    /**
     * 选择创建 Task 并与 Session 一起保存初始版本。
     *
     * @param definition 用户指定的新 Task 定义
     */
    record NewTask(TaskDefinition definition) implements BindingTarget {

        /**
         * 保存新 Task 定义。
         *
         * @param definition 用户指定的新 Task 定义
         */
        public NewTask {
            Objects.requireNonNull(definition, "definition");
        }
    }

    /**
     * 用户明确设定的跨 Session 共享定义。只适用于当前 Session 的要求留在该 Session 的 History。
     *
     * @param goal 共享目标
     * @param constraints 用户规定的共享约束
     */
    record TaskDefinition(String goal, List<String> constraints) {

        /**
         * 保存共享目标和约束。
         *
         * @param goal 共享目标
         * @param constraints 用户规定的共享约束
         * @throws IllegalArgumentException 目标为空白，或约束含空白项
         */
        public TaskDefinition {
            Objects.requireNonNull(goal, "goal");
            constraints = List.copyOf(constraints);
            if (goal.isBlank()) {
                throw new IllegalArgumentException("Task goal cannot be blank");
            }
            for (String constraint : constraints) {
                if (constraint == null || constraint.isBlank()) {
                    throw new IllegalArgumentException("Task constraints cannot contain blank entries");
                }
            }
        }
    }

    /**
     * 表示 Task 的已发布版本，供其他 Session 读入。
     *
     * @param taskId Task 的持久 ID
     * @param version 已发布的版本号
     * @param definition 当前共享目标和约束
     * @param memory 已发布的计划、进展、决策或阻塞等语义记忆
     * @param coveredHistory 已实际纳入记忆的来源区间，按 Session 和证据序号合并相邻范围
     */
    record TaskSnapshot(String taskId, long version, TaskDefinition definition, List<MemoryItem> memory,
            List<HistoryRange> coveredHistory) {

        /**
         * 保存 Task 的已发布快照。
         *
         * @param taskId Task 的持久 ID
         * @param version 已发布的版本号
         * @param definition 当前共享目标和约束
         * @param memory 已发布的语义记忆
         * @param coveredHistory 已实际纳入记忆的来源区间
         * @throws IllegalArgumentException 版本号小于一
         */
        public TaskSnapshot {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(definition, "definition");
            memory = List.copyOf(memory);
            coveredHistory = List.copyOf(coveredHistory);
            if (version < 1) {
                throw new IllegalArgumentException("Task version starts at one");
            }
        }
    }

    /**
     * 表示一项候选或已发布的语义记忆。
     *
     * @param topic 用于识别并合并同一事项的主题
     * @param scope 该结论适用的 Workspace；空值表示共享范围
     * @param text 计划、进展、决策或阻塞等语义内容
     * @param evidenceSequences 支持结论的原始证据序号，按升序排列
     */
    record MemoryItem(String topic, Scope scope, String text, List<Long> evidenceSequences) {

        /**
         * 保存一项语义记忆并规范化证据序号。
         *
         * @param topic 识别同一事项的主题
         * @param scope 该结论适用的 Workspace；空值表示共享范围
         * @param text 语义内容
         * @param evidenceSequences 支持结论的原始证据序号
         * @throws IllegalArgumentException 主题或内容为空白，或证据序号不是正数
         */
        public MemoryItem {
            Objects.requireNonNull(topic, "topic");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(text, "text");
            topic = topic.strip();
            evidenceSequences = List.copyOf(evidenceSequences);
            if (topic.isBlank() || text.isBlank()) {
                throw new IllegalArgumentException("Memory topic and text cannot be blank");
            }
            for (Long sequence : evidenceSequences) {
                if (sequence == null || sequence < 1) {
                    throw new IllegalArgumentException("Memory evidence sequences must be positive");
                }
            }
            evidenceSequences = evidenceSequences.stream().distinct().sorted().toList();
        }
    }

    /**
     * 描述结论可用于哪些执行范围。首版只区分共享和具体 Workspace。
     *
     * @param workspace 适用的 Workspace，空值表示结论适用于共享范围
     */
    record Scope(Optional<Path> workspace) {

        /**
         * 保存结论的适用范围。
         *
         * @param workspace 适用的 Workspace，空值表示共享范围
         */
        public Scope {
            Objects.requireNonNull(workspace, "workspace");
            workspace = workspace.map(path -> path.toAbsolutePath().normalize());
        }

        /**
         * 返回共享范围。
         *
         * @return 不限定 Workspace 的范围
         */
        public static Scope shared() {
            return new Scope(Optional.empty());
        }

        /**
         * 返回限定到指定 Workspace 的范围。
         *
         * @param workspace 适用的 Workspace
         * @return 规范化后的 Workspace 范围
         */
        public static Scope of(Path workspace) {
            return new Scope(Optional.of(Objects.requireNonNull(workspace, "workspace")));
        }
    }

    /**
     * 按原始证据序号界定单一 Session 的非空 History 区间。
     *
     * @param sessionId 记录所属的 Session ID
     * @param afterEvidenceSequence 排除的下界
     * @param throughEvidenceSequence 包含的上界
     */
    record HistoryRange(String sessionId, long afterEvidenceSequence, long throughEvidenceSequence) {

        /**
         * 保存非空证据区间。
         *
         * @param sessionId 记录所属的 Session ID
         * @param afterEvidenceSequence 排除的下界
         * @param throughEvidenceSequence 包含的上界
         * @throws IllegalArgumentException Session ID 为空白，下界为负数，或上界未超过下界
         */
        public HistoryRange {
            Objects.requireNonNull(sessionId, "sessionId");
            if (sessionId.isBlank()) {
                throw new IllegalArgumentException("History range requires a session ID");
            }
            if (afterEvidenceSequence < 0 || throughEvidenceSequence <= afterEvidenceSequence) {
                throw new IllegalArgumentException("History range must advance evidence sequences");
            }
        }
    }

    /**
     * 保存记忆候选及其原始来源。
     *
     * @param toolCallId 原 memory_note 的持久调用 ID
     * @param sessionId 提出笔记的原 Session ID
     * @param candidate 供 Task Maintainer 整理的候选，证据序号含原调用所在回复
     */
    record MemoryNote(String toolCallId, String sessionId, MemoryItem candidate) {

        /**
         * 保存候选笔记。
         *
         * @param toolCallId 原 memory_note 的持久调用 ID
         * @param sessionId 提出笔记的原 Session ID
         * @param candidate 供整理的候选
         */
        public MemoryNote {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(candidate, "candidate");
        }
    }

    /**
     * 跟踪某段 History 的提炼和纳入进度。
     *
     * @param id rollout 请求的持久 ID
     * @param taskId 本次整理所属的 Task ID
     * @param range 供提炼使用的来源区间
     * @param completed 该区间是否已通过发布事务纳入 Task
     */
    record RolloutRequest(String id, String taskId, HistoryRange range, boolean completed) {

        /**
         * 保存 rollout 请求。
         *
         * @param id rollout 请求的持久 ID
         * @param taskId 本次整理所属的 Task ID
         * @param range 供提炼使用的来源区间
         * @param completed 该区间是否已通过发布事务纳入 Task
         */
        public RolloutRequest {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(range, "range");
        }
    }

    /**
     * 提供一个 Session 的 rollout 登记位置。
     *
     * @param taskId Session 固定的 Task ID
     * @param registeredThrough 已登记到的证据序号，尚无登记时为零
     * @param latestEvidenceSequence 该 Session 当前最大原始证据序号，尚无证据时为零
     */
    record RolloutState(String taskId, long registeredThrough, long latestEvidenceSequence) {

        /**
         * 保存登记状态。
         *
         * @param taskId Session 固定的 Task ID
         * @param registeredThrough 已登记到的证据序号
         * @param latestEvidenceSequence 当前最大原始证据序号
         * @throws IllegalArgumentException 序号为负数，或登记位置超出当前证据
         */
        public RolloutState {
            Objects.requireNonNull(taskId, "taskId");
            if (registeredThrough < 0 || latestEvidenceSequence < registeredThrough) {
                throw new IllegalArgumentException("Rollout registration cursor is invalid");
            }
        }
    }

    /**
     * 提供本轮后台整理开始时可用的完整材料。
     *
     * @param base 本轮开始时最新的 Task 版本
     * @param requests 当时所有仍待处理的 rollout 请求
     * @param notes 本轮可用于整理的待处理候选笔记
     */
    record MaintenanceBatch(TaskSnapshot base, List<RolloutRequest> requests, List<MemoryNote> notes) {

        /**
         * 保存一轮维护材料。
         *
         * @param base 本轮开始时最新的 Task 版本
         * @param requests 当时所有仍待处理的 rollout 请求
         * @param notes 本轮可用于整理的待处理候选笔记
         */
        public MaintenanceBatch {
            Objects.requireNonNull(base, "base");
            requests = List.copyOf(requests);
            notes = List.copyOf(notes);
        }
    }

    /**
     * 描述一次后台整理实际准备发布的变更。
     *
     * @param taskId 该批整理所属的 Task ID
     * @param expectedVersion 合并时采用的当前版本号
     * @param memory 合并后的完整语义记忆
     * @param incorporatedRolloutIds 本次成功摘要且实际纳入的请求 ID
     * @param noteToolCallIds 本次实际采用的笔记调用 ID
     * @param description 对此次实际变更的简要说明
     */
    record Publication(String taskId, long expectedVersion, List<MemoryItem> memory,
            List<String> incorporatedRolloutIds, List<String> noteToolCallIds, String description) {

        /**
         * 保存一次待发布变更。
         *
         * @param taskId 该批整理所属的 Task ID
         * @param expectedVersion 合并时采用的当前版本号
         * @param memory 合并后的完整语义记忆
         * @param incorporatedRolloutIds 本次成功摘要且实际纳入的请求 ID
         * @param noteToolCallIds 本次实际采用的笔记调用 ID
         * @param description 对此次实际变更的简要说明
         * @throws IllegalArgumentException 版本号小于一，或说明为空白
         */
        public Publication {
            Objects.requireNonNull(taskId, "taskId");
            memory = List.copyOf(memory);
            incorporatedRolloutIds = List.copyOf(incorporatedRolloutIds);
            noteToolCallIds = List.copyOf(noteToolCallIds);
            Objects.requireNonNull(description, "description");
            if (expectedVersion < 1 || description.isBlank()) {
                throw new IllegalArgumentException("Publication requires a version and description");
            }
        }
    }

    /**
     * 记录某个已发布版本的变更和来源。
     *
     * @param version 对应的已发布版本号
     * @param description 本次实际变化
     * @param sourceHistory 本版本实际纳入的原始会话区间
     * @param noteToolCallIds 本版本采用的原笔记调用 ID
     */
    record VersionChange(long version, String description, List<HistoryRange> sourceHistory,
            List<String> noteToolCallIds) {

        /**
         * 保存版本变更记录。
         *
         * @param version 对应的已发布版本号
         * @param description 本次实际变化
         * @param sourceHistory 本版本实际纳入的原始会话区间
         * @param noteToolCallIds 本版本采用的原笔记调用 ID
         */
        public VersionChange {
            Objects.requireNonNull(description, "description");
            sourceHistory = List.copyOf(sourceHistory);
            noteToolCallIds = List.copyOf(noteToolCallIds);
        }
    }
}
