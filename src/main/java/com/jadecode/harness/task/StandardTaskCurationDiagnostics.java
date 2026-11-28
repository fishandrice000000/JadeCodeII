package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.Scope;
import java.util.List;

/** 为材料范围、证据归属和目标条目错误给出可执行的修正提示。 */
final class StandardTaskCurationDiagnostics implements TaskCurationDiagnostics {

    /** 创建用于格式化 Curator 参数错误的诊断器。 */
    StandardTaskCurationDiagnostics() {
    }

    /**
     * 提示从本轮材料索引获取可读标识。
     *
     * @param materialId 无效的材料标识
     * @return 带查询入口的说明
     */
    @Override
    public String unknownMaterial(String materialId) {
        return "材料不属于本轮范围: " + materialId + "。请用 list_materials 核对本轮材料 ID。";
    }

    /**
     * 提示核对改动引用的证据及来源。
     *
     * @param changeIndex 改动下标
     * @param unsupportedSequences 无法支持的证据序号
     * @param sourceMaterials 原改动引用的材料
     * @return 含字段路径及对应查询入口的说明
     */
    @Override
    public String unsupportedEvidence(int changeIndex, List<Long> unsupportedSequences, List<String> sourceMaterials) {
        return "changes[" + changeIndex + "].evidenceSequences 引用了未呈现的证据 " + unsupportedSequences
                + "，sourceMaterials=" + sourceMaterials + "。请用 read_task 核对基线，或用 read_material 核对材料。";
    }

    /**
     * 提示按完整作用域核对更新或移除的目标。
     *
     * @param changeIndex 改动下标
     * @param topic 目标条目的主题
     * @param scope 目标条目的作用域
     * @return 指明目标和基线读取入口的说明
     */
    @Override
    public String missingTarget(int changeIndex, String topic, Scope scope) {
        return "changes[" + changeIndex + "] 的记忆条目不存在，topic=" + topic + "，scope="
                + scope.workspace().map(Object::toString).orElse("shared") + "。请用 read_task 核对基线目标。";
    }
}
