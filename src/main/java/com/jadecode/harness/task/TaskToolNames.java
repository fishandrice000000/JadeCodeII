package com.jadecode.harness.task;

import com.jadecode.harness.context.HarnessContextTools;
import java.util.Set;

/** 保存 Task 相关工具名及不参与记忆提炼的内部工具集合。 */
public final class TaskToolNames {

    /** Agent 提出候选记忆的工具名。 */
    public static final String MEMORY_NOTE = "memory_note";

    /** Executor 读取 Task 已发布内容的工具名。 */
    public static final String READ_TASK_MEMORY = "read_task_memory";

    /** 搜索已发布 Task 版本中的条目。 */
    public static final String SEARCH_TASK_MEMORY = "search_task_memory";

    /** Task 更新提醒在 Harness 输入中的固定前缀，提炼时跳过这类提醒。 */
    public static final String TASK_REMINDER_PREFIX = "Task 版本提醒:";

    /** 不进入 rollout 提炼的 harness 内部工具，避免 Task 记忆自反馈或重复引用。 */
    public static final Set<String> INTERNAL_TOOL_NAMES = Set.of(MEMORY_NOTE, READ_TASK_MEMORY, SEARCH_TASK_MEMORY,
            HarnessContextTools.COMPACT_CONTEXT, HarnessContextTools.READ_LOG);

    /** 工具类隐藏构造器。 */
    private TaskToolNames() {
    }
}
