package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.Scope;
import java.util.List;

/**
 * 将 Curator 已判定的材料或证据错误说明为可修正的工具回执。
 * 调用方保持材料范围、已呈现进度和基线条目校验，在失败回执中展示对应的参数和下一步读取入口。
 */
interface TaskCurationDiagnostics {

    /**
     * 说明读取请求引用了本轮冻结集合之外的材料，提示从 list_materials 获取本轮标识。
     *
     * @param materialId 读取调用提交的材料标识
     * @return 包含无效标识和查询入口的失败说明
     */
    String unknownMaterial(String materialId);

    /**
     * 指出某项改动引用了基线和已声明来源都无法支持的证据，提示核对或续读来源材料。
     *
     * @param changeIndex 从零起算的 changes 数组下标
     * @param unsupportedSequences 未通过当前改动归属校验的具体证据序号
     * @param sourceMaterials 此项改动实际声明的来源材料标识
     * @return 包含字段位置、无效序号和已声明来源的失败说明
     */
    String unsupportedEvidence(int changeIndex, List<Long> unsupportedSequences, List<String> sourceMaterials);

    /**
     * 指出更新或移除操作的基线目标缺失，提示用 read_task 核对条目身份。
     *
     * @param changeIndex 从零起算的 changes 数组下标
     * @param topic 用于定位的主题
     * @param scope 用于定位的共享或 Workspace 作用域
     * @return 包含目标身份和查询入口的失败说明
     */
    String missingTarget(int changeIndex, String topic, Scope scope);
}
