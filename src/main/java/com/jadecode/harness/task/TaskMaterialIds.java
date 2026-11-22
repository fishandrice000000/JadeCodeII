package com.jadecode.harness.task;

/** 生成和解析 Memory Curator 使用的材料标识。 */
public final class TaskMaterialIds {

    /** rollout 摘要材料标识前缀。 */
    public static final String ROLLOUT_PREFIX = "rollout:";

    /** 候选笔记材料标识前缀。 */
    public static final String NOTE_PREFIX = "note:";

    /** 工具类隐藏构造器。 */
    private TaskMaterialIds() {
    }

    /**
     * 生成 rollout 摘要的材料标识。
     *
     * @param requestId rollout 请求 ID
     * @return 带前缀的材料标识
     */
    public static String rollout(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("Rollout request ID cannot be blank");
        }
        return ROLLOUT_PREFIX + requestId;
    }

    /**
     * 生成候选笔记的材料标识。
     *
     * @param toolCallId 原 memory_note 调用 ID
     * @return 带前缀的材料标识
     */
    public static String note(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("Memory note ID cannot be blank");
        }
        return NOTE_PREFIX + toolCallId;
    }

    /**
     * 判断材料标识是否表示 rollout 摘要。
     *
     * @param materialId 材料标识
     * @return 是 rollout 摘要时为 true
     */
    public static boolean isRollout(String materialId) {
        return materialId != null && materialId.startsWith(ROLLOUT_PREFIX);
    }

    /**
     * 判断材料标识是否表示候选笔记。
     *
     * @param materialId 材料标识
     * @return 是候选笔记时为 true
     */
    public static boolean isNote(String materialId) {
        return materialId != null && materialId.startsWith(NOTE_PREFIX);
    }

    /**
     * 读取 rollout 摘要的材料标识对应的请求 ID。
     *
     * @param materialId 材料标识
     * @return 请求 ID
     * @throws IllegalArgumentException 标识不是 rollout 摘要或缺少 ID
     */
    public static String requestId(String materialId) {
        return requireSuffix(materialId, ROLLOUT_PREFIX, "rollout");
    }

    /**
     * 读取候选笔记的材料标识对应的调用 ID。
     *
     * @param materialId 材料标识
     * @return 调用 ID
     * @throws IllegalArgumentException 标识不是候选笔记或缺少 ID
     */
    public static String toolCallId(String materialId) {
        return requireSuffix(materialId, NOTE_PREFIX, "note");
    }

    /**
     * 校验前缀并返回非空后缀。
     *
     * @param materialId 材料标识
     * @param prefix 期望前缀
     * @param label 错误信息中的材料类型
     * @return 去掉前缀的 ID
     * @throws IllegalArgumentException 前缀不匹配或后缀为空白
     */
    private static String requireSuffix(String materialId, String prefix, String label) {
        if (materialId == null || !materialId.startsWith(prefix)) {
            throw new IllegalArgumentException("材料标识不是 " + label + " 类型: " + materialId);
        }
        String value = materialId.substring(prefix.length());
        if (value.isBlank()) {
            throw new IllegalArgumentException("材料标识缺少 ID: " + materialId);
        }
        return value;
    }
}
