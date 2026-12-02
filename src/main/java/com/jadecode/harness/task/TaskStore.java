package com.jadecode.harness.task;

import com.jadecode.harness.session.Session;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 保存 Task、Session 的固定归属、rollout 请求与摘要、候选笔记和不可变版本。 */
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
     * 按 Task 创建顺序列出当前已发布版本的摘要，供创建 Session 时选择已有 Task。
     * 摘要只包含身份、共享目标和当前版本，完整定义、记忆和覆盖范围按 Task ID 单独读取。
     *
     * @return 按创建顺序排列的 Task 摘要，没有 Task 时返回空列表
     */
    List<TaskSummary> listSummaries();

    /**
     * 在同一事务发布用户明确设定的新目标和约束及对应版本。
     * 已发布的语义记忆和覆盖范围沿用原有内容，用户变更在提交后立即可查询。
     * 定义与当前版本相同时不创建新版本。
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
     * 按版本号读取不可变快照，包含发布时冻结的定义、记忆和覆盖范围。
     *
     * @param taskId Task ID
     * @param version 要读取的版本号
     * @return 该版本快照，Task 或版本不存在时为空
     * @throws IllegalArgumentException 版本号小于一
     */
    Optional<TaskSnapshot> findVersion(String taskId, long version);

    /**
     * 按版本顺序读取 Task 的变更历史，包含实际改动、来源区间和材料。
     *
     * @param taskId Task ID
     * @return 已提交的各版本变更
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
    MemoryNote saveMemoryNote(String toolCallId, MemoryFact candidate);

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
     * @param baselineVersion 规划本批分组时使用的 Task 版本
     * @param topicBudgetTokens 登记时渲染主题清单使用的估算 token 上限
     * @return 按登记顺序排列的请求，空列表入参返回空列表
     * @throws NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 区间不连续、超出证据范围或与已登记位置冲突
     */
    List<RolloutRequest> registerRolloutGroups(String sessionId, List<HistoryRange> groups, long baselineVersion,
            int topicBudgetTokens);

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
     * 在同一个已提交视图中读取维护基线、全部待处理请求、已保存摘要和待审阅笔记。
     * Task Maintainer 在本轮提炼结束后再次调用，以冻结 Memory Curator 的基线版本和材料集合。
     *
     * @param taskId 本轮维护对应的 Task ID
     * @return 本轮维护所需的已发布基线和材料
     * @throws NoSuchElementException Task 不存在
     */
    MaintenanceBatch readPendingMaintenance(String taskId);

    /**
     * 列出有未完成 rollout 请求、待审阅笔记或未结束整理的 Task。请求保存摘要后仍待处理，直到发布推进覆盖范围。
     *
     * @return 按 Task ID 排序的去重列表
     */
    List<String> tasksWithPendingMaintenance();

    /**
     * 读取尚未结束的 Curator Run 冻结的输入。
     *
     * @param taskId 所属 Task
     * @return 原基线及原材料，当前没有待续接整理时为空
     */
    Optional<MemoryCurator.CurationContext> readUnfinishedCuration(String taskId);

    /**
     * 读取已受理的 Curator Run 的发布校验依据。
     *
     * @param taskId 所属 Task
     * @param baselineVersion 本轮基线版本
     * @return 冻结的改动额度和已随模型请求呈现的材料，直接发布时为空
     */
    Optional<CurationReview> pendingCurationReview(String taskId, long baselineVersion);

    /**
     * 发布前复核模型实际见过的材料和本轮净改动额度。
     *
     * @param maxEdits 本轮冻结的最大净改动数，零表示不限
     * @param presentedMaterials 完整正文已进入本轮模型输入的材料标识
     */
    record CurationReview(int maxEdits, Set<String> presentedMaterials) {
    }

    /**
     * 结束无法发布的已接受整理提交。
     *
     * @param taskId 所属 Task
     * @param baselineVersion 本轮基线版本
     * @param outcome 结束结局
     * @param reason 可用的原因
     */
    void endCurationPublication(String taskId, long baselineVersion, CurationPublicationOutcome outcome, String reason);

    /** 发布阶段没有产生新版本时保存的结局。 */
    enum CurationPublicationOutcome {
        /** 提交未产生材料覆盖或正文变化。 */
        NO_CHANGE,
        /** 发布前重新校验未通过。 */
        REJECTED,
        /** 执行发布或审阅标记时发生错误。 */
        FAILED
    }

    /**
     * 为一条尚未完成的 rollout 请求保存提炼结果。每条请求最多保留一份成功摘要，
     * 空条目列表同样表示提炼成功。相同内容重复保存保持幂等，不同内容被拒绝。
     *
     * @param requestId 摘要对应的 rollout 请求 ID
     * @param items 候选事实，可以为空列表
     * @return 已保存的摘要
     * @throws NoSuchElementException 请求不存在
     * @throws IllegalStateException 请求已经完成，或同一请求已保存不同摘要
     */
    RolloutSummary saveRolloutSummary(String requestId, List<MemoryFact> items);

    /**
     * 在同一事务校验基线版本、保存完整不可变快照与变更记录、推进当前版本，
     * 并更新本次处理完成的 rollout 与笔记标记。覆盖范围按实际完成的请求计算。
     * 基线变化时返回空值，调用方结束本轮并保留下轮可复用的摘要与待处理材料。
     *
     * @param publication 基线、最终记忆、实际改动及本次处理的材料
     * @return 已发布的新版本，基线版本已经变化时为空
     * @throws NoSuchElementException Task、请求或笔记不存在
     * @throws IllegalArgumentException 最终记忆与改动不一致、材料不属于当前 Task 或内容不合法
     * @throws IllegalStateException 声明完成的 rollout 或笔记已处理
     */
    Optional<TaskSnapshot> publish(Publication publication);

    /**
     * 在没有新版本可发布时把已审阅但未采用的笔记标为已审阅。
     * 仅当当前版本仍等于基线版本时提交；版本已变化时不修改任何笔记。
     *
     * @param taskId 笔记所属 Task ID
     * @param expectedVersion 本轮冻结的基线版本
     * @param noteToolCallIds 本轮已审阅但未采用的笔记调用 ID
     * @return 当前版本仍等于基线且标记已提交时为 true
     * @throws NoSuchElementException Task 或笔记不存在
     * @throws IllegalStateException 笔记已处理
     */
    boolean markNotesReviewed(String taskId, long expectedVersion, List<String> noteToolCallIds);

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
     * 保存创建 Session 时选择已有 Task 所需的摘要。
     *
     * @param taskId Task 的持久 ID
     * @param goal 当前版本的共享目标
     * @param version 当前已发布版本号
     */
    record TaskSummary(String taskId, String goal, long version) {

        /**
         * 保存 Task 摘要并校验版本。
         *
         * @param taskId Task 的持久 ID
         * @param goal 当前版本的共享目标
         * @param version 当前已发布版本号
         * @throws IllegalArgumentException Task ID 或目标为空白，或版本号小于一
         */
        public TaskSummary {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(goal, "goal");
            if (taskId.isBlank() || goal.isBlank() || version < 1) {
                throw new IllegalArgumentException("Task summary requires identity, goal and version");
            }
        }
    }

    /**
     * 表示 Task 的已发布版本，供其他 Session 读入。
     *
     * @param taskId Task 的持久 ID
     * @param version 已发布的版本号
     * @param contentVersion 截至该版本最近一次定义或记忆内容变化的版本号
     * @param definition 该版本冻结的共享目标和约束
     * @param memory 该版本冻结的语义记忆
     * @param coveredHistory 该版本发布时实际纳入记忆的来源区间
     */
    record TaskSnapshot(String taskId, long version, long contentVersion, TaskDefinition definition,
            List<MemoryItem> memory, List<HistoryRange> coveredHistory) {

        /**
         * 保存 Task 的已发布快照。
         *
         * @param taskId Task 的持久 ID
         * @param version 已发布的版本号
         * @param contentVersion 最近一次内容变化的版本号
         * @param definition 该版本冻结的共享目标和约束
         * @param memory 该版本冻结的语义记忆
         * @param coveredHistory 该版本实际纳入记忆的来源区间
         * @throws IllegalArgumentException 版本号小于一，或内容版本不在有效范围内
         */
        public TaskSnapshot {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(definition, "definition");
            memory = List.copyOf(memory);
            coveredHistory = List.copyOf(coveredHistory);
            if (contentVersion < 1 || contentVersion > version) {
                throw new IllegalArgumentException("Task version and content version are invalid");
            }
        }
    }

    /**
     * 表示 rollout 摘要或候选笔记提供的事实和依据。
     *
     * @param topic 用于识别并合并同一事项的主题
     * @param scope 该结论适用的 Workspace；空值表示共享范围
     * @param text 计划、进展、决策或阻塞等语义内容
     * @param evidenceSequences 支持结论的原始证据序号，按升序排列
     */
    record MemoryFact(String topic, Scope scope, String text, List<Long> evidenceSequences) {

        /**
         * 保存候选事实并规范化证据序号。
         *
         * @param topic 识别同一事项的主题
         * @param scope 该结论适用的 Workspace；空值表示共享范围
         * @param text 语义内容
         * @param evidenceSequences 支持结论的原始证据序号
         * @throws IllegalArgumentException 主题或内容为空白，或证据序号不是正数
         */
        public MemoryFact {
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
     * 保存随一个 Task 版本发布的条目与读取提示。
     *
     * @param topic 用于检索的主题
     * @param scope 条目适用的范围
     * @param readWhen 提示 Executor 何时读取正文
     * @param text 该版本冻结的正文
     * @param evidenceSequences 支持正文的原始证据序号
     */
    record MemoryItem(String topic, Scope scope, String readWhen, String text, List<Long> evidenceSequences) {

        /** 匹配可将一个目录条目拆成多行的 Unicode 换行序列。 */
        private static final Pattern LINE_BREAK = Pattern.compile("\\R");

        /**
         * 校验已发布条目并按升序保存去重后的证据。
         *
         * @param topic 用于检索的主题
         * @param scope 条目适用的范围
         * @param readWhen 提示 Executor 何时读取正文
         * @param text 本版正文
         * @param evidenceSequences 支持正文的原始证据序号
         * @throws IllegalArgumentException 主题、读取提示或正文为空白，主题或提示含换行，或证据序号缺失或小于一
         */
        public MemoryItem {
            topic = directoryLine("topic", topic);
            readWhen = directoryLine("readWhen", readWhen);
            MemoryFact fact = new MemoryFact(topic, scope, text, evidenceSequences);
            evidenceSequences = fact.evidenceSequences();
            if (evidenceSequences.isEmpty()) {
                throw new IllegalArgumentException("已发布条目需要 evidenceSequences 证据序号: " + topic);
            }
        }

        /**
         * 检查目录字段只占一行并去掉首尾空白。
         *
         * @param field 供错误回执指明的字段名
         * @param value Curator 提交或版本中保存的原始值
         * @return 去掉首尾空白的单行文本
         * @throws IllegalArgumentException 字段为空白或包含 Unicode 换行序列
         */
        private static String directoryLine(String field, String value) {
            Objects.requireNonNull(value, field);
            if (value.isBlank() || LINE_BREAK.matcher(value).find()) {
                throw new IllegalArgumentException(field + " 必须是非空单行文本");
            }
            return value.strip();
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
     * @param candidate 供 Memory Curator 整理的候选，证据序号含原调用所在回复
     */
    record MemoryNote(String toolCallId, String sessionId, MemoryFact candidate) {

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
     * @param baselineVersion 规划分组时采用的不可变 Task 版本
     * @param topicBudgetTokens 该版本主题清单的估算 token 上限
     * @param completed 该区间是否已通过发布事务纳入 Task
     */
    record RolloutRequest(String id, String taskId, HistoryRange range, long baselineVersion, int topicBudgetTokens,
            boolean completed) {

        /**
         * 保存 rollout 请求。
         *
         * @param id rollout 请求的持久 ID
         * @param taskId 本次整理所属的 Task ID
         * @param range 供提炼使用的来源区间
         * @param baselineVersion 规划分组时采用的不可变 Task 版本
         * @param topicBudgetTokens 该版本主题清单的估算 token 上限
         * @param completed 该区间是否已通过发布事务纳入 Task
         * @throws IllegalArgumentException 基线版本无效或预算不足以容纳主题计数
         */
        public RolloutRequest {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(range, "range");
            if (baselineVersion < 1 || topicBudgetTokens < TaskMaintenanceSettings.MIN_TOPIC_BUDGET_TOKENS) {
                throw new IllegalArgumentException(
                        "rollout 登记需要正数版本，主题预算至少为 " + TaskMaintenanceSettings.MIN_TOPIC_BUDGET_TOKENS);
            }
        }
    }

    /**
     * 表示一条 rollout 请求已成功提炼的候选事实。空条目列表表示该区间没有新增事实。
     *
     * @param requestId 对应的原 rollout 请求 ID
     * @param items 候选结论、适用范围和证据
     */
    record RolloutSummary(String requestId, List<MemoryFact> items) {

        /**
         * 保存提炼结果。
         *
         * @param requestId 对应的原 rollout 请求 ID
         * @param items 候选结论、适用范围和证据
         */
        public RolloutSummary {
            Objects.requireNonNull(requestId, "requestId");
            items = List.copyOf(items);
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
     * 提供本轮后台维护开始时可用的完整材料。
     *
     * @param base 本轮开始时最新的 Task 版本
     * @param requests 当时所有仍待处理的 rollout 请求
     * @param summaries 已成功保存且尚未发布的摘要
     * @param notes 本轮可用于整理的待处理候选笔记
     */
    record MaintenanceBatch(TaskSnapshot base, List<RolloutRequest> requests, List<RolloutSummary> summaries,
            List<MemoryNote> notes) {

        /**
         * 保存一轮维护材料。
         *
         * @param base 本轮开始时最新的 Task 版本
         * @param requests 当时所有仍待处理的 rollout 请求
         * @param summaries 已成功保存且尚未发布的摘要
         * @param notes 本轮可用于整理的待处理候选笔记
         */
        public MaintenanceBatch {
            Objects.requireNonNull(base, "base");
            requests = List.copyOf(requests);
            summaries = List.copyOf(summaries);
            notes = List.copyOf(notes);
        }
    }

    /**
     * 描述一条显式记忆改动。新增和更新携带新正文与证据；移除携带理由与依据。
     *
     * @param kind 改动类型
     * @param topic 目标条目的主题
     * @param scope 目标条目的适用范围
     * @param readWhen 新增或更新时给出的读取提示，移除时为空
     * @param text 新增或更新后的正文，移除时为空文本
     * @param evidenceSequences 支持结论或移除的依据
     * @param reason 改动说明，移除时必须非空
     * @param sourceMaterials 本次改动依据的材料标识，可以为空
     */
    record MemoryEdit(Kind kind, String topic, Scope scope, String readWhen, String text, List<Long> evidenceSequences,
            String reason, List<String> sourceMaterials) {

        /**
         * 保存一条显式改动并规范化证据序号。
         *
         * @param kind 改动类型
         * @param topic 目标条目的主题
         * @param scope 目标条目的适用范围
         * @param readWhen 新增或更新时给出的读取提示
         * @param text 新增或更新后的正文，移除时为空文本
         * @param evidenceSequences 支持结论或移除的依据
         * @param reason 改动说明
         * @param sourceMaterials 本次改动依据的材料标识
         * @throws IllegalArgumentException 主题、正文、理由或证据不符合改动类型的要求
         */
        public MemoryEdit {
            Objects.requireNonNull(kind, "kind");
            topic = MemoryItem.directoryLine("topic", topic);
            Objects.requireNonNull(scope, "scope");
            readWhen = kind == Kind.REMOVE ? "" : MemoryItem.directoryLine("readWhen", readWhen);
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(reason, "reason");
            evidenceSequences = List.copyOf(evidenceSequences);
            sourceMaterials = List.copyOf(sourceMaterials);
            if (evidenceSequences.isEmpty()) {
                throw new IllegalArgumentException("Memory edit requires evidence");
            }
            for (Long sequence : evidenceSequences) {
                if (sequence == null || sequence < 1) {
                    throw new IllegalArgumentException("Memory edit evidence sequences must be positive");
                }
            }
            for (String material : sourceMaterials) {
                if (material == null || material.isBlank()) {
                    throw new IllegalArgumentException("Memory edit source materials cannot be blank");
                }
            }
            if (kind != Kind.REMOVE && text.isBlank()) {
                throw new IllegalArgumentException("Added or updated memory requires text");
            }
            if (kind == Kind.REMOVE && reason.isBlank()) {
                throw new IllegalArgumentException("Removed memory requires a reason");
            }
            evidenceSequences = evidenceSequences.stream().distinct().sorted().toList();
        }

        /**
         * 创建新增改动。
         *
         * @param topic 新条目的主题
         * @param scope 新条目的适用范围
         * @param readWhen 新增或更新时给出的读取提示
         * @param text 新条目正文
         * @param evidence 支持结论的证据
         * @param sourceMaterials 依据的材料标识
         * @return 新增改动
         */
        public static MemoryEdit add(String topic, Scope scope, String readWhen, String text, List<Long> evidence,
                List<String> sourceMaterials) {
            return new MemoryEdit(Kind.ADD, topic, scope, readWhen, text, evidence, "", sourceMaterials);
        }

        /**
         * 创建更新改动。
         *
         * @param topic 目标条目的主题
         * @param scope 目标条目的适用范围
         * @param readWhen 新增或更新时给出的读取提示
         * @param text 更新后的正文
         * @param evidence 支持结论的证据
         * @param sourceMaterials 依据的材料标识
         * @return 更新改动
         */
        public static MemoryEdit update(String topic, Scope scope, String readWhen, String text, List<Long> evidence,
                List<String> sourceMaterials) {
            return new MemoryEdit(Kind.UPDATE, topic, scope, readWhen, text, evidence, "", sourceMaterials);
        }

        /**
         * 创建移除改动。
         *
         * @param topic 目标条目的主题
         * @param scope 目标条目的适用范围
         * @param reason 移除理由
         * @param evidence 移除依据
         * @param sourceMaterials 依据的材料标识
         * @return 移除改动
         */
        public static MemoryEdit remove(String topic, Scope scope, String reason, List<Long> evidence,
                List<String> sourceMaterials) {
            return new MemoryEdit(Kind.REMOVE, topic, scope, "", "", evidence, reason, sourceMaterials);
        }

        /** 改动类型。 */
        public enum Kind {
            /** 新增条目。 */
            ADD,
            /** 更新已有条目。 */
            UPDATE,
            /** 移除已有条目。 */
            REMOVE
        }
    }

    /**
     * 描述一次后台整理实际准备发布的变更。
     *
     * @param taskId 该批整理所属的 Task ID
     * @param expectedVersion 合并时采用的当前版本号
     * @param memory 应用显式改动后的完整记忆
     * @param edits 本次实际应用的显式改动
     * @param completedRolloutIds 本次实际审阅并计入覆盖的 rollout 请求 ID
     * @param incorporatedNoteIds 本次实际采用的笔记调用 ID
     * @param reviewedNoteIds 本次已审阅但未采用的笔记调用 ID
     * @param description 对此次实际变更的简要说明
     */
    record Publication(String taskId, long expectedVersion, List<MemoryItem> memory, List<MemoryEdit> edits,
            List<String> completedRolloutIds, List<String> incorporatedNoteIds, List<String> reviewedNoteIds,
            String description) {

        /**
         * 保存一次待发布变更。
         *
         * @param taskId 该批整理所属的 Task ID
         * @param expectedVersion 合并时采用的当前版本号
         * @param memory 应用显式改动后的完整记忆
         * @param edits 本次实际应用的显式改动
         * @param completedRolloutIds 本次实际审阅并计入覆盖的 rollout 请求 ID
         * @param incorporatedNoteIds 本次实际采用的笔记调用 ID
         * @param reviewedNoteIds 本次已审阅但未采用的笔记调用 ID
         * @param description 对此次实际变更的简要说明
         * @throws IllegalArgumentException 版本号小于一，或说明为空白
         */
        public Publication {
            Objects.requireNonNull(taskId, "taskId");
            memory = List.copyOf(memory);
            edits = List.copyOf(edits);
            completedRolloutIds = List.copyOf(completedRolloutIds);
            incorporatedNoteIds = List.copyOf(incorporatedNoteIds);
            reviewedNoteIds = List.copyOf(reviewedNoteIds);
            Objects.requireNonNull(description, "description");
            if (expectedVersion < 1 || description.isBlank()) {
                throw new IllegalArgumentException("Publication requires a version and description");
            }
        }
    }

    /**
     * 记录某个已发布版本的实际变化和来源。
     *
     * @param version 对应的已发布版本号
     * @param description 本次实际变化
     * @param sourceHistory 本版本实际纳入的原始会话区间
     * @param completedRolloutIds 本版本实际完成的 rollout 请求 ID
     * @param incorporatedNoteIds 本版本实际采用的笔记调用 ID
     * @param memoryEdits 本版本应用的显式记忆改动
     * @param definitionChanged 本版本是否修改了共享目标和约束
     * @param contentChanged 本版本是否修改了定义或记忆正文
     */
    record VersionChange(long version, String description, List<HistoryRange> sourceHistory,
            List<String> completedRolloutIds, List<String> incorporatedNoteIds, List<MemoryEdit> memoryEdits,
            boolean definitionChanged, boolean contentChanged) {

        /**
         * 保存版本变更记录。
         *
         * @param version 对应的已发布版本号
         * @param description 本次实际变化
         * @param sourceHistory 本版本实际纳入的原始会话区间
         * @param completedRolloutIds 本版本实际完成的 rollout 请求 ID
         * @param incorporatedNoteIds 本版本实际采用的笔记调用 ID
         * @param memoryEdits 本版本应用的显式记忆改动
         * @param definitionChanged 本版本是否修改了共享目标和约束
         * @param contentChanged 本版本是否修改了定义或记忆正文
         */
        public VersionChange {
            Objects.requireNonNull(description, "description");
            sourceHistory = List.copyOf(sourceHistory);
            completedRolloutIds = List.copyOf(completedRolloutIds);
            incorporatedNoteIds = List.copyOf(incorporatedNoteIds);
            memoryEdits = List.copyOf(memoryEdits);
        }
    }
}
