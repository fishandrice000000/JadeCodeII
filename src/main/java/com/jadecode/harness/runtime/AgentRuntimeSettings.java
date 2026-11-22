package com.jadecode.harness.runtime;

import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.Sandbox;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.tool.ToolRoute;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * 保存 Runtime 与执行循环推进一个 run 所需的本地设置。
 * 工具能力由每个角色一份不可变 {@link ToolCatalog} 表达，目录项同时决定模型可见定义和执行路径。
 * 额度、重试上限、模型路由和工具超时按运行配置固定，受理排队时随 run 持久化的额度以这里的默认值为准。
 * 预授权 Shell 清单按 Workspace 提供完整命令的精确匹配，只用于普通模式下的离线 Shell，
 * 与工具结果丢失后能否自动重试的恢复清单相互独立。
 *
 * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
 * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
 * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
 * @param modelOptions 新模型请求选用的供应商、模型与输出上限
 * @param executorSystemInstructions Executor 组装输入时使用的系统指令
 * @param contextLimits 上下文组装的窗口与片段限制
 * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
 * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
 * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
 * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
 * @param verifierReplyLimitMinimum 单次 Verifier 完整回复额度的配置下限
 * @param verifierSystemInstructions Verifier 组装输入时使用的系统指令
 * @param toolCatalogs Executor 与 Verifier 的完整工具目录
 */
public record AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit, int compactionAttemptLimit,
        ModelInput.Options modelOptions, String executorSystemInstructions,
        ContextAssembler.Limits contextLimits, String sandboxImageIdentity,
        List<Sandbox.CacheMount> sandboxCacheMounts, Duration toolTimeout,
        Map<Path, List<String>> preapprovedShellCommands, int verifierReplyLimitMinimum,
        String verifierSystemInstructions, Map<AgentRole, ToolCatalog> toolCatalogs) {

    /**
     * 固定 Runtime 与执行循环使用的本地设置，并校验角色目录与验收动作的归属。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数
     * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
     * @param modelOptions 新模型请求选用的供应商、模型与输出上限
     * @param executorSystemInstructions Executor 组装输入时使用的系统指令
     * @param contextLimits 上下文组装的窗口与片段限制
     * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
     * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     * @param verifierReplyLimitMinimum 单次 Verifier 完整回复额度的配置下限
     * @param verifierSystemInstructions Verifier 组装输入时使用的系统指令
     * @param toolCatalogs Executor 与 Verifier 的完整工具目录
     * @throws IllegalArgumentException 任一额度、尝试次数或时限小于一，缺少 Executor 或 Verifier 目录，
     *         Executor 未登记提交动作，Verifier 未登记报告动作，角色目录登记了另一角色的验收动作，
     *         Task 工具未使用 TASK 路径或出现在 Verifier 目录
     */
    public AgentRuntimeSettings {
        Objects.requireNonNull(modelOptions, "modelOptions");
        Objects.requireNonNull(executorSystemInstructions, "executorSystemInstructions");
        Objects.requireNonNull(contextLimits, "contextLimits");
        Objects.requireNonNull(sandboxImageIdentity, "sandboxImageIdentity");
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        Objects.requireNonNull(preapprovedShellCommands, "preapprovedShellCommands");
        Objects.requireNonNull(verifierSystemInstructions, "verifierSystemInstructions");
        Objects.requireNonNull(toolCatalogs, "toolCatalogs");
        sandboxCacheMounts = List.copyOf(sandboxCacheMounts);
        preapprovedShellCommands = Map.copyOf(preapprovedShellCommands);
        toolCatalogs = Map.copyOf(toolCatalogs);
        if (defaultExecutorReplyLimit < 1 || modelRetryLimit < 1 || compactionAttemptLimit < 1) {
            throw new IllegalArgumentException("Reply, retry and compaction limits must be positive");
        }
        if (verifierReplyLimitMinimum < 1) {
            throw new IllegalArgumentException("Verifier reply limit minimum must be positive");
        }
        if (toolTimeout.isZero() || toolTimeout.isNegative()) {
            throw new IllegalArgumentException("Tool timeout must be positive");
        }
        ToolCatalog executor = toolCatalogs.get(AgentRole.EXECUTOR);
        if (executor == null) {
            throw new IllegalArgumentException("必须提供 Executor 工具目录");
        }
        ToolCatalog verifier = toolCatalogs.get(AgentRole.VERIFIER);
        if (verifier == null) {
            throw new IllegalArgumentException("必须提供 Verifier 工具目录");
        }
        if (!executor.hasRoute(ToolRoute.SUBMIT_VERIFICATION)) {
            throw new IllegalArgumentException("Executor 工具目录必须登记提交验收动作");
        }
        if (!verifier.hasRoute(ToolRoute.SUBMIT_VERIFICATION_REPORT)) {
            throw new IllegalArgumentException("Verifier 工具目录必须登记验收报告动作");
        }
        if (executor.hasRoute(ToolRoute.SUBMIT_VERIFICATION_REPORT)) {
            throw new IllegalArgumentException("Executor 工具目录不能登记验收报告动作");
        }
        if (verifier.hasRoute(ToolRoute.SUBMIT_VERIFICATION)) {
            throw new IllegalArgumentException("Verifier 工具目录不能登记提交验收动作");
        }
        for (String taskTool : List.of(TaskToolNames.MEMORY_NOTE, TaskToolNames.READ_TASK_MEMORY)) {
            executor.find(taskTool).ifPresent(entry -> {
                if (entry.route() != ToolRoute.TASK) {
                    throw new IllegalArgumentException("Executor Task 工具必须使用 TASK 执行路径: " + taskTool);
                }
            });
            if (verifier.find(taskTool).isPresent()) {
                throw new IllegalArgumentException("Verifier 工具目录不能登记 Task 工具: " + taskTool);
            }
        }
    }

    /**
     * 按角色读取工具目录。
     *
     * @param role Agent 角色
     * @return 该角色的完整工具目录
     * @throws NoSuchElementException 该角色没有启用目录
     */
    public ToolCatalog toolCatalog(AgentRole role) {
        Objects.requireNonNull(role, "role");
        ToolCatalog catalog = toolCatalogs.get(role);
        if (catalog == null) {
            throw new NoSuchElementException("角色没有工具目录: " + role);
        }
        return catalog;
    }

    /**
     * 按对应 run 的 Executor 总回复额度计算一次正式验收的 Verifier 额度。
     * 额度取配置下限与 Executor 额度一半中的较大值；结果与 Executor 额度相同时再加一，
     * 保证两个角色始终使用不同的额度。正式默认值和换算比例留待代表性任务校准。
     *
     * @param executorReplyLimit 该 run 受理时持久化的 Executor 总回复额度
     * @return 本次 Verifier 的正数完整回复额度，且不等于 Executor 额度
     * @throws IllegalArgumentException Executor 额度小于一
     */
    public int verifierReplyLimit(int executorReplyLimit) {
        if (executorReplyLimit < 1) {
            throw new IllegalArgumentException("Executor reply limit must be positive");
        }
        int candidate = Math.max(verifierReplyLimitMinimum, executorReplyLimit / 2);
        return candidate == executorReplyLimit ? executorReplyLimit + 1 : candidate;
    }
}
