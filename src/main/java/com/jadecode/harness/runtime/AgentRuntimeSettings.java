package com.jadecode.harness.runtime;

import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.model.ExecutionModelOptions;
import com.jadecode.harness.task.TaskToolNames;
import com.jadecode.harness.tool.ToolCatalog;
import com.jadecode.harness.tool.ToolRoute;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 保存 Runtime 与执行循环推进一个 run 所需的本地设置。
 * 工具能力由每个角色一份不可变 {@link ToolCatalog} 表达，目录项同时决定模型可见定义和执行路径。
 * 额度、重试上限、模型路由和工具超时按运行配置固定。受理用户 run 和正式验收时分别保存对应的回复额度。
 * 预授权 Shell 清单按 Workspace 提供完整命令的精确匹配，只用于普通模式下的离线 Shell，
 * 与工具结果丢失后能否自动重试的恢复清单相互独立。
 *
 * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
 * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
 * @param executor 指令、上下文限制、模型选项和工具目录组成的 Executor 设置
 * @param verifier 指令、上下文限制、模型选项和工具目录组成的 Verifier 设置
 * @param defaultSandboxImage 未登记 Workspace 使用的基础镜像
 * @param workspaces 按原 Workspace 实际路径指定的项目执行配置
 * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
 * @param verifierReplyLimit 每次新验收可提交的 Verifier 完整回复条数上限
 */
public record AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit,
        RoleSettings executor, RoleSettings verifier, String defaultSandboxImage,
        Map<Path, WorkspaceExecution> workspaces, Duration toolTimeout, int verifierReplyLimit) {

    /**
     * 固定 Runtime 与执行循环使用的本地设置，并校验验收动作和 Task 工具的角色归属。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
     * @param executor Executor 的指令、窗口、模型选项和工具目录
     * @param verifier Verifier 的指令、窗口、模型选项和工具目录
     * @param defaultSandboxImage 未登记 Workspace 使用的基础镜像
     * @param workspaces 按原 Workspace 实际路径指定的项目执行配置
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param verifierReplyLimit 每次新验收可提交的 Verifier 完整回复条数上限
     * @throws IllegalArgumentException 额度、尝试次数或时限非正，基础镜像为空白，缺少角色设置，
     *         Verifier 未登记报告动作，Executor 登记了验收报告动作，或 Task 工具使用了不适用的执行路径或角色
     */
    public AgentRuntimeSettings {
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        if (executor == null || verifier == null) {
            throw new IllegalArgumentException("必须提供 Executor 和 Verifier 设置");
        }
        if (Objects.requireNonNull(defaultSandboxImage, "defaultSandboxImage").isBlank()) {
            throw new IllegalArgumentException("基础 Sandbox 镜像不能为空");
        }
        workspaces = Map.copyOf(workspaces);
        if (defaultExecutorReplyLimit < 1 || verifierReplyLimit < 1 || modelRetryLimit < 1) {
            throw new IllegalArgumentException("回复额度和模型尝试次数必须为正数");
        }
        if (toolTimeout.isZero() || toolTimeout.isNegative()) {
            throw new IllegalArgumentException("Tool timeout must be positive");
        }
        ToolCatalog executorCatalog = executor.toolCatalog();
        ToolCatalog verifierCatalog = verifier.toolCatalog();
        if (!verifierCatalog.hasRoute(ToolRoute.SUBMIT_VERIFICATION_REPORT)) {
            throw new IllegalArgumentException("Verifier 工具目录必须登记验收报告动作");
        }
        if (executorCatalog.hasRoute(ToolRoute.SUBMIT_VERIFICATION_REPORT)) {
            throw new IllegalArgumentException("Executor 工具目录不能登记验收报告动作");
        }
        for (String taskTool : List.of(TaskToolNames.MEMORY_NOTE, TaskToolNames.READ_TASK_MEMORY,
                TaskToolNames.SEARCH_TASK_MEMORY)) {
            executorCatalog.find(taskTool).ifPresent(entry -> {
                if (entry.route() != ToolRoute.TASK) {
                    throw new IllegalArgumentException("Executor Task 工具必须使用 TASK 执行路径: " + taskTool);
                }
            });
            if (verifierCatalog.find(taskTool).isPresent()) {
                throw new IllegalArgumentException("Verifier 工具目录不能登记 Task 工具: " + taskTool);
            }
        }
    }

    /**
     * 保存一个角色的新请求规则及工具分派目录，随当前执行传给 Loop。
     *
     * @param systemInstructions 当前角色组装模型输入时的系统指令
     * @param contextLimits 当前角色的输入窗口、压缩门限及工具结果片段限制
     * @param modelOptions 当前角色的模型选项模板和持久会话身份派生规则
     * @param toolCatalog 模型可见工具定义及执行路径
     */
    public record RoleSettings(String systemInstructions, ContextAssembler.Limits contextLimits,
            ExecutionModelOptions modelOptions, ToolCatalog toolCatalog) {

        /**
         * 保存新请求和执行当前角色工具所需的全部设置。
         *
         * @param systemInstructions 当前角色的系统指令
         * @param contextLimits 当前角色的上下文组装限制
         * @param modelOptions 当前角色的新请求选项和会话身份派生规则
         * @param toolCatalog 模型可见工具定义及执行路径
         */
        public RoleSettings {
            Objects.requireNonNull(systemInstructions, "systemInstructions");
            Objects.requireNonNull(contextLimits, "contextLimits");
            Objects.requireNonNull(modelOptions, "modelOptions");
            Objects.requireNonNull(toolCatalog, "toolCatalog");
        }
    }

    /**
     * 读取原 Workspace 的执行配置。未登记目录使用基础镜像和空挂载、空预授权清单。
     *
     * @param workspace 原 Session 的实际 Workspace 路径
     * @return 同一 Workspace 下所有 Session 共用的配置
     */
    public WorkspaceExecution workspaceExecution(Path workspace) {
        WorkspaceExecution project = workspaces.get(workspace);
        return project == null ? new WorkspaceExecution(defaultSandboxImage, List.of(), List.of()) : project;
    }

    /**
     * 从 Workspace 配置提取授权评估使用的命令清单。
     *
     * @return 按实际 Workspace 路径定位的完整离线命令清单
     */
    public Map<Path, List<String>> preapprovedShellCommands() {
        Map<Path, List<String>> commands = new LinkedHashMap<>();
        workspaces.forEach((workspace, project) -> commands.put(workspace, project.preapprovedShellCommands()));
        return Map.copyOf(commands);
    }
}
