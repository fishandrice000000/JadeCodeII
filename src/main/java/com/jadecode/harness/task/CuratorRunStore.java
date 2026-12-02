package com.jadecode.harness.task;

import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.model.StoredModelReply;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.task.MemoryCurator.CurationContext;
import com.jadecode.harness.task.MemoryCurator.CurationSubmission;
import com.jadecode.harness.task.TaskMaintenanceSettings.CurationSettings;
import com.jadecode.harness.tool.ToolResult;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 保存 Curator 的执行断点和已提交记录。 */
public interface CuratorRunStore {

    /**
     * 开始新一轮整理，或读取同一 Task 已登记的在途整理。
     *
     * @param context 本轮基线与材料
     * @param settings 首次启动时使用的设置
     * @return 已保存的整理断点
     */
    Checkpoint open(CurationContext context, CurationSettings settings);

    /**
     * 将固定输入和本次实际呈现的材料一并保存。
     *
     * @param request 已组装的 Curator 请求
     * @param progress 本次请求提交后的材料阅读进度
     */
    void saveCuratorTurn(ModelRequest request, ReadProgress progress);

    /**
     * 保存已接受的完整回复和它产生的全部工具调用。
     *
     * @param runId 整理轮 ID
     * @param reply 完整回复
     * @param attemptId 该回复来自的同一 Turn 已登记尝试
     * @param inputTokens 可用的实测输入量
     */
    void saveModelReply(String runId, StoredModelReply reply, String attemptId, Optional<Integer> inputTokens);

    /**
     * 登记一次进程内工具尝试。
     *
     * @param runId 整理轮 ID
     * @param toolCallId 工具调用 ID
     */
    void recordToolAttempt(String runId, String toolCallId);

    /**
     * 原子保存工具回执、更新材料进度并登记可用的正式提交。
     *
     * @param runId 整理轮 ID
     * @param result 此次调用的最终结果
     * @param progress 执行工具后的材料阅读进度
     * @param edited 本次编辑受理后的草稿，其他调用为空
     * @param submission 此调用接受的提交，普通读取工具为空
     */
    void saveToolResult(String runId, ToolResult result, ReadProgress progress, Optional<TaskMemoryDraft> edited,
            Optional<CurationSubmission> submission);

    /**
     * 保存未形成有效提交的整理终态。
     *
     * @param runId 整理轮 ID
     * @param reason 结束原因
     */
    void abortCuratorRun(String runId, String reason);

    /**
     * 本次整理可用于续跑的执行断点。
     *
     * @param runId 整理轮 ID
     * @param settings 本轮冻结的配置
     * @param draft 冻结基线上的私有草稿
     * @param readProgress 本轮已提交的阅读进度
     * @param lastTurn 最近一条固定请求及已提交回复，尚无请求时为空
     * @param lastResults 最近回复下已经提交的工具结果，按调用 ID 索引
     * @param toolCalls 已提交结果的工具调用总数
     * @param submission 已接受且待发布的整理提交
     */
    record Checkpoint(String runId, CurationSettings settings, TaskMemoryDraft draft, ReadProgress readProgress,
            Optional<ModelProgress> lastTurn, Map<String, ToolResult> lastResults, int toolCalls,
            Optional<CurationSubmission> submission) {
    }

    /**
     * 保存材料分页读取和实际进入模型输入的进度。
     *
     * @param readItems 按材料保存已完整读取的条目下标
     * @param partialReads 按材料和条目保存已读取的字符位置
     * @param completedMaterials 已完整返回正文的材料
     * @param presentedMaterials 已随模型请求呈现完整正文的材料
     */
    record ReadProgress(Map<String, Set<Integer>> readItems, Map<String, Map<Integer, Integer>> partialReads,
            Set<String> completedMaterials, Set<String> presentedMaterials) {

        /**
         * 创建首轮尚未读取材料时的断点。
         *
         * @return 空的阅读进度
         */
        public static ReadProgress empty() {
            return new ReadProgress(Map.of(), Map.of(), Set.of(), Set.of());
        }
    }
}
