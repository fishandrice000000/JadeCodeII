package com.jadecode.harness.task;

import com.jadecode.harness.session.Session;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** 保存 Task、固定的 Session 绑定、记忆来源及版本发布记录。 */
public interface TaskStore {

    /**
     * 根据用户明确指定的共享目标和约束创建 Task 的初始版本。
     *
     * @param definition 用户给出的共享定义
     * @return 已发布的初始版本
     */
    TaskSnapshot createTask(TaskDefinition definition);

    /**
     * 在创建 Session 时原子保存首次绑定，选择创建新 Task 时一起保存其初始版本。
     *
     * @param workspace 新 Session 的 Workspace
     * @param target 用户选择的已有 Task 或新 Task 定义
     * @return 已提交且绑定归属固定的 Session
     * @throws java.util.NoSuchElementException 所选已有 Task 不存在
     */
    Session createBoundSession(Path workspace, BindingTarget target);

    /**
     * 首次绑定已有 Session。在同一事务中确认空闲且尚未绑定，保存固定归属并登记用户选中的既有 History 区间。
     * 排队和进行中的 run 均占用 Session。绑定事务与消息受理事务按提交顺序生效。
     *
     * @param sessionId 待绑定的原 Session ID
     * @param target 用户选择的已有 Task 或新 Task 定义
     * @param initialHistory 用户选中的该 Session 绑定前区间，未选中时为空
     * @return 已提交的 Session，后续 run 按此归属获取 Task 执行资格
     * @throws java.util.NoSuchElementException Session 或所选已有 Task 不存在
     * @throws IllegalArgumentException 区间超出该 Session 的已提交 History
     * @throws IllegalStateException Session 已绑定或存在未结束的 run
     */
    Session bindSession(String sessionId, BindingTarget target, Optional<HistoryRange> initialHistory);

    /**
     * 在同一事务发布用户明确设定的新目标和约束及对应变更历史。
     * 已发布的语义记忆和覆盖范围沿用原有内容，用户变更在提交后立即可查询。
     *
     * @param taskId 用户明确要编辑的 Task ID
     * @param definition 新的共享目标和约束
     * @return 已发布的版本
     * @throws java.util.NoSuchElementException Task 不存在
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
     * @throws java.util.NoSuchElementException Task 不存在
     */
    List<VersionChange> readChanges(String taskId);

    /**
     * 为原 {@code memory_note} 调用保存候选记忆，通过调用所属 Session 确定 Task。
     * 重复登记同一调用及候选内容时返回原笔记。
     *
     * @param toolCallId 原 {@code memory_note} 工具调用的持久 ID
     * @param candidate Agent 提出的候选记忆和依据
     * @return 已提交的候选笔记
     * @throws java.util.NoSuchElementException 工具调用不存在
     * @throws IllegalStateException 原 Session 尚未绑定 Task，或同一调用已保存不同内容
     */
    MemoryNote saveMemoryNote(String toolCallId, MemoryItem candidate);

    /**
     * 为已绑定 Task 的 Session 登记可提炼的新增 History 区间。
     * run 终结时登记，可在压缩或会话切换时提前登记。相同 Task 和区间重复登记时返回原请求。
     *
     * @param range 作为 rollout 来源的已提交会话区间
     * @return 已保存的 rollout 请求
     * @throws java.util.NoSuchElementException 来源 Session 不存在
     * @throws IllegalArgumentException 指定区间超出该 Session 的已提交 History
     * @throws IllegalStateException 来源 Session 尚未绑定 Task
     */
    RolloutRequest registerRollout(HistoryRange range);

    /**
     * 在同一个已提交视图中读取维护基线、本轮开始时已登记的所有待处理 rollout 请求和可用笔记。
     * Task Maintainer 在同一 Task 的单轮维护区间内调用。
     *
     * @param taskId 本轮整理对应的 Task ID
     * @return 本轮维护所需的已发布基线和材料
     * @throws java.util.NoSuchElementException Task 不存在
     */
    MaintenanceBatch readPendingMaintenance(String taskId);

    /**
     * 在同一事务校验基线版本、保存合并后的记忆与变更历史，并标记本次已纳入的 rollout 请求。
     * 覆盖范围按实际纳入的来源计算。摘要失败或尚未纳入的请求保持待处理。
     * 基线变化时返回空值，调用方读取最新版本、保留用户设定，并复用仍适用的摘要重新合并。
     *
     * @param publication 基线、整理结果及本次实际采用的来源
     * @return 已发布的新版本，基线版本已经变化时为空
     * @throws java.util.NoSuchElementException Task 或声明纳入的来源不存在
     * @throws IllegalArgumentException 采用的来源不属于当前 Task
     * @throws IllegalStateException 声明纳入的 rollout 请求已完成
     */
    Optional<TaskSnapshot> publish(Publication publication);

    /** 用户首次绑定 Session 时选择的 Task 来源。 */
    sealed interface BindingTarget permits ExistingTask, NewTask {
    }

    /**
     * 选择绑定一个已有的 Task。
     *
     * @param taskId 要绑定的 Task ID
     */
    record ExistingTask(String taskId) implements BindingTarget {
    }

    /**
     * 选择创建 Task 并与 Session 一起保存首次绑定。
     *
     * @param definition 用户指定的新 Task 定义
     */
    record NewTask(TaskDefinition definition) implements BindingTarget {
    }

    /**
     * 用户明确设定的跨 Session 共享定义。会话临时要求留在原 Session History。
     *
     * @param goal 共享目标
     * @param constraints 用户规定的共享约束
     */
    record TaskDefinition(String goal, List<String> constraints) {
    }

    /**
     * 表示 Task 的已发布版本，供其他 Session 读入。
     *
     * @param taskId Task 的持久 ID
     * @param version 已发布的版本号
     * @param definition 当前共享目标和约束
     * @param memory 已发布的计划、进展、决策或阻塞等语义记忆
     * @param coveredHistory 已实际纳入记忆的来源区间
     */
    record TaskSnapshot(String taskId, long version, TaskDefinition definition, List<MemoryItem> memory,
            List<HistoryRange> coveredHistory) {
    }

    /**
     * 表示一项候选或已发布的语义记忆。
     *
     * @param topic 用于识别并合并同一事项的主题
     * @param scope 该结论适用的 Workspace 和交付
     * @param text 计划、进展、决策或阻塞等语义内容
     * @param evidenceSequences 支持结论的原始证据序号，笔记也可由其原调用溯源
     */
    record MemoryItem(String topic, Scope scope, String text, List<Long> evidenceSequences) {
    }

    /**
     * 描述结论可用于哪些执行范围。
     *
     * @param workspace 适用的 Workspace，空值表示结论适用于共享范围
     * @param deliveryId 适用的交付标识，空值表示适用于当前 Workspace 或 Task 的共享范围
     */
    record Scope(Optional<Path> workspace, Optional<String> deliveryId) {
    }

    /**
     * 按原始证据序号界定单一 Session 的有界 History。
     *
     * @param sessionId 记录所属的 Session ID
     * @param afterEvidenceSequence 排除的下界，零表示从首条证据开始
     * @param throughEvidenceSequence 包含的上界
     */
    record HistoryRange(String sessionId, long afterEvidenceSequence, long throughEvidenceSequence) {
    }

    /**
     * 保存记忆候选及其原始来源。
     *
     * @param toolCallId 原 memory_note 的持久调用 ID
     * @param sessionId 提出笔记的原 Session ID
     * @param candidate 供 Task Maintainer 整理的候选
     */
    record MemoryNote(String toolCallId, String sessionId, MemoryItem candidate) {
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
    }

    /**
     * 提供本轮后台整理开始时可用的完整材料。
     *
     * @param base 本轮开始时最新的 Task 版本
     * @param requests 当时所有仍待处理的 rollout 请求
     * @param notes 本轮可用于整理的候选笔记
     */
    record MaintenanceBatch(TaskSnapshot base, List<RolloutRequest> requests, List<MemoryNote> notes) {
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
    }
}
