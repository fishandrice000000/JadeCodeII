package com.jadecode.harness.runtime;

import com.jadecode.harness.runtime.AgentLoop.Execution;
import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.StateConflictException;
import com.jadecode.harness.storage.StorageException;
import com.jadecode.harness.tool.ToolResult;
import com.jadecode.harness.tool.ToolResultOutput;
import java.util.Optional;

/** 保存 Loop 与 Sandbox 调用的最终回执，并应用当前角色的读取错误字符限制。 */
final class ToolResults {

    /** 工具回执通过静态方法处理。 */
    private ToolResults() {
    }

    /**
     * 保存一条工具回执，读取工具的错误正文按当前角色的额度裁剪。
     *
     * @param store 保存最终回执的执行存储
     * @param execution 提供当前角色的回执字符额度
     * @param name 原调用的工具名
     * @param result 待保存的最终回执
     */
    static void save(ExecutionStore store, Execution execution, String name, ToolResult result) {
        store.saveToolResult(boundReadError(execution, name, result));
    }

    /**
     * 尝试保存一条 Harness 失败回执。该调用已有最终结果时沿用已提交回执。
     *
     * @param store 保存最终回执的执行存储
     * @param execution 提供当前角色的回执字符额度
     * @param name 原调用的工具名
     * @param toolCallId 待收尾调用的持久 ID
     * @param message 失败原因
     * @throws StorageException 最终结果写入或提交失败
     * @throws IllegalStateException 执行存储无法开启写入事务
     */
    static void saveFailureIfAbsent(ExecutionStore store, Execution execution, String name, String toolCallId,
            String message) {
        try {
            save(store, execution, name,
                    new ToolResult(toolCallId, ToolResult.Status.FAILURE, message, ToolResult.Source.HARNESS,
                            Optional.empty()));
        } catch (StateConflictException alreadySettled) {
            // 已提交的结果和证据序号由存储保留。
        }
    }

    /**
     * 裁剪读取工具的失败、未知和未执行正文，保留成功页与其他工具的原回执。
     *
     * @param execution 提供当前角色的回执字符额度
     * @param name 原调用的工具名
     * @param result 待保存的最终回执
     * @return 符合读取额度的错误回执，其他回执原样返回
     */
    static ToolResult boundReadError(Execution execution, String name, ToolResult result) {
        int budget = execution.roleSettings().contextLimits().toolResultExcerptChars();
        if (!ToolResultOutput.isBoundedRead(name) || result.status() == ToolResult.Status.SUCCESS
                || result.output().length() <= budget) {
            return result;
        }
        return new ToolResult(result.toolCallId(), result.status(), ToolResultOutput.excerpt(result.output(), budget),
                result.source(), result.evidence(), result.exitCode());
    }
}
