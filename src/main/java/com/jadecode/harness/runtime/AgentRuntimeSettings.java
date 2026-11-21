package com.jadecode.harness.runtime;

import com.jadecode.harness.context.ContextAssembler;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.Sandbox;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 保存 Runtime 与执行循环推进一个 run 所需的本地设置。
 * 额度、重试上限、模型路由和工具超时按运行配置固定，受理排队时随 run 持久化的额度以这里的默认值为准。
 * 预授权 Shell 清单按 Workspace 提供完整命令的精确匹配，只用于普通模式下的离线 Shell，
 * 与工具结果丢失后能否自动重试的恢复清单相互独立。
 *
 * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
 * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
 * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
 * @param modelOptions 新模型请求选用的供应商、模型与输出上限
 * @param executorSystemInstructions Executor 组装输入时使用的系统指令
 * @param tools 模型请求可使用的工具定义
 * @param contextLimits 上下文组装的窗口与片段限制
 * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
 * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
 * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
 * @param maxShellTimeoutSeconds Shell 调用通过 timeoutSeconds 显式声明时限时允许的最大秒数
 * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
 */
public record AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit, int compactionAttemptLimit,
        ModelInput.Options modelOptions, String executorSystemInstructions, List<ModelInput.ToolDefinition> tools,
        ContextAssembler.Limits contextLimits, String sandboxImageIdentity,
        List<Sandbox.CacheMount> sandboxCacheMounts, Duration toolTimeout, int maxShellTimeoutSeconds,
        Map<Path, List<String>> preapprovedShellCommands) {

    /**
     * 固定 Runtime 与执行循环使用的本地设置。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
     * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
     * @param modelOptions 新模型请求选用的供应商、模型与输出上限
     * @param executorSystemInstructions Executor 组装输入时使用的系统指令
     * @param tools 模型请求可使用的工具定义
     * @param contextLimits 上下文组装的窗口与片段限制
     * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
     * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param maxShellTimeoutSeconds Shell 调用通过 timeoutSeconds 显式声明时限时允许的最大秒数
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     * @throws IllegalArgumentException 任一额度、尝试次数或时限小于一，Shell 限时上限小于一，
     *         或工具超时非正数
     */
    public AgentRuntimeSettings {
        Objects.requireNonNull(modelOptions, "modelOptions");
        Objects.requireNonNull(executorSystemInstructions, "executorSystemInstructions");
        Objects.requireNonNull(contextLimits, "contextLimits");
        Objects.requireNonNull(sandboxImageIdentity, "sandboxImageIdentity");
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        Objects.requireNonNull(preapprovedShellCommands, "preapprovedShellCommands");
        tools = List.copyOf(tools);
        sandboxCacheMounts = List.copyOf(sandboxCacheMounts);
        preapprovedShellCommands = Map.copyOf(preapprovedShellCommands);
        if (defaultExecutorReplyLimit < 1 || modelRetryLimit < 1 || compactionAttemptLimit < 1) {
            throw new IllegalArgumentException("Reply, retry and compaction limits must be positive");
        }
        if (maxShellTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Max shell timeout must be positive");
        }
        if (toolTimeout.isZero() || toolTimeout.isNegative()) {
            throw new IllegalArgumentException("Tool timeout must be positive");
        }
    }
}
