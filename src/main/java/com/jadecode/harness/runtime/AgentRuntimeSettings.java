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
 * Verifier 使用独立的系统指令和工具集，完整回复额度以对应 run 的 Executor 总额度为依据。
 *
 * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
 * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
 * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
 * @param modelOptions 新模型请求选用的供应商、模型与输出上限
 * @param executorSystemInstructions Executor 组装输入时使用的系统指令
 * @param tools Executor 模型请求可使用的工具定义
 * @param contextLimits 上下文组装的窗口与片段限制
 * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
 * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
 * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
 * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
 * @param verifierReplyLimitMinimum 单次 Verifier 完整回复额度的配置下限
 * @param verifierSystemInstructions Verifier 组装输入时使用的系统指令
 * @param verifierTools Verifier 模型请求可使用的工具定义，不包含结构化写入工具
 * @param deliveryJudgementEnabled 是否在新用户消息首次纳入请求前执行独立交付判定
 */
public record AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit, int compactionAttemptLimit,
        ModelInput.Options modelOptions, String executorSystemInstructions, List<ModelInput.ToolDefinition> tools,
        ContextAssembler.Limits contextLimits, String sandboxImageIdentity,
        List<Sandbox.CacheMount> sandboxCacheMounts, Duration toolTimeout,
        Map<Path, List<String>> preapprovedShellCommands, int verifierReplyLimitMinimum,
        String verifierSystemInstructions, List<ModelInput.ToolDefinition> verifierTools,
        boolean deliveryJudgementEnabled) {

    /**
     * 固定 Runtime 与执行循环使用的本地设置，并为较早的调用方提供候选 Verifier 配置。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
     * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
     * @param modelOptions 新模型请求选用的供应商、模型与输出上限
     * @param executorSystemInstructions Executor 组装输入时使用的系统指令
     * @param tools Executor 模型请求可使用的工具定义
     * @param contextLimits 上下文组装的窗口与片段限制
     * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
     * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     */
    public AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit, int compactionAttemptLimit,
            ModelInput.Options modelOptions, String executorSystemInstructions, List<ModelInput.ToolDefinition> tools,
            ContextAssembler.Limits contextLimits, String sandboxImageIdentity,
            List<Sandbox.CacheMount> sandboxCacheMounts, Duration toolTimeout,
            Map<Path, List<String>> preapprovedShellCommands) {
        this(defaultExecutorReplyLimit, modelRetryLimit, compactionAttemptLimit, modelOptions,
                executorSystemInstructions, tools, contextLimits, sandboxImageIdentity, sandboxCacheMounts,
                toolTimeout, preapprovedShellCommands, 10, executorSystemInstructions, tools, false);
    }

    /**
     * 固定 Runtime 设置并启用独立交付判定。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数
     * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
     * @param modelOptions 新模型请求选用的供应商、模型与输出上限
     * @param executorSystemInstructions Executor 组装输入时使用的系统指令
     * @param tools Executor 模型请求可使用的工具定义
     * @param contextLimits 上下文组装的窗口与片段限制
     * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
     * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     * @param verifierReplyLimitMinimum 单次 Verifier 完整回复额度的配置下限
     * @param verifierSystemInstructions Verifier 组装输入时使用的系统指令
     * @param verifierTools Verifier 模型请求可使用的工具定义
     */
    public AgentRuntimeSettings(int defaultExecutorReplyLimit, int modelRetryLimit, int compactionAttemptLimit,
            ModelInput.Options modelOptions, String executorSystemInstructions, List<ModelInput.ToolDefinition> tools,
            ContextAssembler.Limits contextLimits, String sandboxImageIdentity,
            List<Sandbox.CacheMount> sandboxCacheMounts, Duration toolTimeout,
            Map<Path, List<String>> preapprovedShellCommands, int verifierReplyLimitMinimum,
            String verifierSystemInstructions, List<ModelInput.ToolDefinition> verifierTools) {
        this(defaultExecutorReplyLimit, modelRetryLimit, compactionAttemptLimit, modelOptions,
                executorSystemInstructions, tools, contextLimits, sandboxImageIdentity, sandboxCacheMounts,
                toolTimeout, preapprovedShellCommands, verifierReplyLimitMinimum, verifierSystemInstructions,
                verifierTools, true);
    }

    /**
     * 固定 Runtime 与执行循环使用的本地设置。
     *
     * @param defaultExecutorReplyLimit 新建 run 时使用的 Executor 完整回复额度
     * @param modelRetryLimit 同一个逻辑模型请求允许的最大尝试次数，跨重启累计
     * @param compactionAttemptLimit 一次自动或主动压缩允许的摘要生成尝试次数
     * @param modelOptions 新模型请求选用的供应商、模型与输出上限
     * @param executorSystemInstructions Executor 组装输入时使用的系统指令
     * @param tools Executor 模型请求可使用的工具定义
     * @param contextLimits 上下文组装的窗口与片段限制
     * @param sandboxImageIdentity 工具 Sandbox 使用的确定镜像标识
     * @param sandboxCacheMounts 项目显式声明的依赖缓存挂载
     * @param toolTimeout 未显式指定时限时等待单次工具执行回执的时限
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     * @param verifierReplyLimitMinimum 单次 Verifier 完整回复额度的配置下限
     * @param verifierSystemInstructions Verifier 组装输入时使用的系统指令
     * @param verifierTools Verifier 模型请求可使用的工具定义
     * @throws IllegalArgumentException 任一额度、尝试次数或时限小于一，或工具超时非正数
     */
    public AgentRuntimeSettings {
        Objects.requireNonNull(modelOptions, "modelOptions");
        Objects.requireNonNull(executorSystemInstructions, "executorSystemInstructions");
        Objects.requireNonNull(contextLimits, "contextLimits");
        Objects.requireNonNull(sandboxImageIdentity, "sandboxImageIdentity");
        Objects.requireNonNull(toolTimeout, "toolTimeout");
        Objects.requireNonNull(preapprovedShellCommands, "preapprovedShellCommands");
        Objects.requireNonNull(verifierSystemInstructions, "verifierSystemInstructions");
        tools = List.copyOf(tools);
        sandboxCacheMounts = List.copyOf(sandboxCacheMounts);
        preapprovedShellCommands = Map.copyOf(preapprovedShellCommands);
        verifierTools = List.copyOf(verifierTools);
        if (defaultExecutorReplyLimit < 1 || modelRetryLimit < 1 || compactionAttemptLimit < 1) {
            throw new IllegalArgumentException("Reply, retry and compaction limits must be positive");
        }
        if (verifierReplyLimitMinimum < 1) {
            throw new IllegalArgumentException("Verifier reply limit minimum must be positive");
        }
        if (toolTimeout.isZero() || toolTimeout.isNegative()) {
            throw new IllegalArgumentException("Tool timeout must be positive");
        }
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
