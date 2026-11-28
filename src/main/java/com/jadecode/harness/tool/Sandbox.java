package com.jadecode.harness.tool;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.TimeoutException;

/**
 * 提供按持久登记创建、检查和停止工具执行环境的能力。
 * Runtime 负责持久化登记、核对授权、记录启动和确定恢复动作。
 */
public interface Sandbox {

    /**
     * 按已持久化的登记、固定镜像和挂载定义创建可运行的环境。
     * 常规环境断网。临时联网环境仅在对应调用的生命周期内开放登记的授权目标。
     * 恢复时，Runtime 确认旧环境停止后，以新登记和原环境定义创建环境。
     *
     * @param environment 容器登记、工作目录、缓存与网络设置
     * @return 创建结果，缺少登记指定的本地镜像时返回 {@link CreationResult#IMAGE_MISSING}
     * @throws IOException 无法创建环境、核对实例归属或落实挂载及网络范围
     * @throws InterruptedException 创建期间执行线程被中断
     */
    CreationResult create(Environment environment) throws IOException, InterruptedException;

    /**
     * 按登记的容器名观察环境，返回能够与登记核对的实际归属和运行状态。
     *
     * @param containerName 已持久化的容器名
     * @return 找到的实例及其状态，确认不存在时返回空值
     * @throws IOException 无法查明容器是否存在或取得其状态
     * @throws InterruptedException 查询期间执行线程被中断
     */
    Optional<Observation> find(String containerName) throws IOException, InterruptedException;

    /**
     * 在已登记的环境中执行一条获准的调用，并返回 Worker 回执。
     * 每次执行为该 Tool Call 启动一次 Worker，将持久调用 ID、工具名和完整参数交给 Worker。
     * 临时联网环境只接受登记所绑定的 Tool Call。调用返回或抛出异常后，Runtime 停止并清理临时环境。
     * 超时后，Runtime 确认整个旧 Sandbox 停止，再核对已产生的效果。
     *
     * @param registration 执行使用的 Sandbox 登记
     * @param toolCallId 已授权且已有启动记录的持久调用 ID
     * @param block 根据该调用的持久引用从完整模型回复中读取的原始调用块
     * @param timeout 等待 Worker 回执的时限
     * @param excerptChars 读取工具单页回执的字符额度
     * @param edit 已持久提交的编辑计划；准备编辑或执行其他工具时为空
     * @return Worker 返回的执行结果
     * @throws IllegalArgumentException 临时环境登记的调用 ID 与请求不一致，或等待时限小于等于零
     * @throws IOException 实例归属或执行环境异常，或无法取得有效 Worker 回执
     * @throws TimeoutException 时限内未收到 Worker 回执，调用实际结果仍待确认
     * @throws InterruptedException 等待执行期间线程被中断
     */
    WorkerResult execute(Registration registration, String toolCallId, ToolCallBlock block, Duration timeout,
            int excerptChars, Optional<FileEditIntentStore.Intent> edit)
            throws IOException, TimeoutException, InterruptedException;

    /**
     * 核对登记归属，停止整个环境及其在途执行和子进程。
     * 成功返回时已确认对应环境停止或不存在，可以进入效果核对。
     *
     * @param registration 需要停止的 Sandbox 登记
     * @throws IOException 无法核对实例归属或确认其执行已经停止
     * @throws InterruptedException 停止期间执行线程被中断
     */
    void stop(Registration registration) throws IOException, InterruptedException;

    /**
     * 核对登记归属后移除已经停止的环境和该实例的临时网络配置。
     * 已确认环境不存在时同样完成清理。
     *
     * @param registration 需要清理的 Sandbox 登记
     * @throws IOException 无法核对归属、确认停止或清理环境
     * @throws InterruptedException 清理期间执行线程被中断
     */
    void remove(Registration registration) throws IOException, InterruptedException;

    /** 表示按登记创建 Sandbox 的结果。 */
    enum CreationResult {
        /** 已按固定镜像、挂载及网络范围创建可用的环境。 */
        CREATED,
        /** 本地缺少登记中的镜像标识所对应的版本，由 Runtime 向用户报告该版本。 */
        IMAGE_MISSING
    }

    /**
     * 保存创建或恢复 Sandbox 所需的持久身份。
     *
     * @param id Sandbox 实例的持久 ID
     * @param runId 所属 run ID
     * @param executionId 当前 Agent 执行实例的 ID
     * @param containerName 容器创建前登记的唯一名称
     * @param imageIdentity 本环境使用的确定镜像标识
     * @param networkToolCallId 临时联网环境所绑定的调用 ID，常规环境使用空值
     */
    record Registration(String id, String runId, String executionId, String containerName, String imageIdentity,
            Optional<String> networkToolCallId) {

        /**
         * 创建能够定位 Sandbox 并核对归属的登记。
         *
         * @param id Sandbox 实例的持久 ID
         * @param runId 所属 run ID
         * @param executionId 当前 Agent 执行实例的 ID
         * @param containerName 容器创建前登记的唯一名称
         * @param imageIdentity 本环境使用的确定镜像标识
         * @param networkToolCallId 临时联网环境所绑定的调用 ID，常规环境使用空值
         */
        public Registration {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(containerName, "containerName");
            Objects.requireNonNull(imageIdentity, "imageIdentity");
            Objects.requireNonNull(networkToolCallId, "networkToolCallId");
        }
    }

    /**
     * 指定创建 Sandbox 时使用的目录和授权范围。
     *
     * @param registration 已持久化的 Sandbox 登记
     * @param workingDirectory 当前角色使用的宿主机工作目录
     * @param cacheMounts 项目显式声明的依赖缓存挂载
     * @param networkTargets 该次调用获准访问的目标，空列表表示断网
     */
    record Environment(Registration registration, Path workingDirectory, List<CacheMount> cacheMounts,
            List<String> networkTargets) {

        /**
         * 固定 Sandbox 的挂载项和与调用绑定的网络范围。
         *
         * @param registration 已持久化的 Sandbox 登记
         * @param workingDirectory 当前角色使用的宿主机工作目录
         * @param cacheMounts 项目显式声明的依赖缓存挂载
         * @param networkTargets 该次调用获准访问的目标，空列表表示断网
         * @throws IllegalArgumentException 网络目标与登记的联网调用关联不一致
         */
        public Environment {
            Objects.requireNonNull(registration, "registration");
            Objects.requireNonNull(workingDirectory, "workingDirectory");
            cacheMounts = List.copyOf(cacheMounts);
            networkTargets = List.copyOf(networkTargets);
            boolean networkEnabled = !networkTargets.isEmpty();
            if (registration.networkToolCallId().isPresent() != networkEnabled) {
                throw new IllegalArgumentException("Network targets require a matching call registration");
            }
        }
    }

    /**
     * 描述项目声明的一个依赖缓存挂载。
     *
     * @param source 缓存在宿主机上的路径
     * @param destination 缓存在容器内的路径
     */
    record CacheMount(Path source, String destination) {

        /**
         * 保存缓存挂载的源路径和目标路径。
         *
         * @param source 缓存在宿主机上的路径
         * @param destination 缓存在容器内的路径
         */
        public CacheMount {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(destination, "destination");
        }
    }

    /**
     * 表示按容器名查询到的实际归属及运行状态。
     *
     * @param sandboxId 创建容器时记录的 Sandbox ID
     * @param executionId 创建容器时记录的 Agent 执行实例 ID
     * @param running 容器当前是否仍在执行
     */
    record Observation(String sandboxId, String executionId, boolean running) {

        /**
         * 保存从实际容器读取的标识和运行状态。
         *
         * @param sandboxId 创建容器时记录的 Sandbox ID
         * @param executionId 创建容器时记录的 Agent 执行实例 ID
         * @param running 容器当前是否仍在执行
         */
        public Observation {
            Objects.requireNonNull(sandboxId, "sandboxId");
            Objects.requireNonNull(executionId, "executionId");
        }
    }

    /**
     * 表示 Worker 已返回的结构化回执。
     *
     * @param status 执行状态
     * @param payload 工具约定的正文，失败时为错误详情
     * @param exitCode 已完成命令的退出码
     * @param edit 编辑准备阶段返回的目标计划
     */
    record WorkerResult(WorkerStatus status, String payload, OptionalInt exitCode,
            Optional<FileEditIntentStore.Intent> edit) {

        /**
         * 保存 Worker 返回的正文与阶段元数据。
         *
         * @param status 执行状态
         * @param payload 回执正文
         * @param exitCode 已完成命令的退出码
         * @param edit 已准备的编辑计划
         */
        public WorkerResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(payload, "payload");
            Objects.requireNonNull(exitCode, "exitCode");
            Objects.requireNonNull(edit, "edit");
        }

        /**
         * 构造普通工具或执行失败的回执。
         *
         * @param status 执行状态
         * @param payload 工具正文
         */
        public WorkerResult(WorkerStatus status, String payload) {
            this(status, payload, OptionalInt.empty(), Optional.empty());
        }
    }

    /** 标识 Worker 已完成执行并报告的结果类别。 */
    enum WorkerStatus {
        /** 工具成功完成，载荷包含工具约定的输出。 */
        SUCCESS,
        /** 单文件写入的前置条件不成立，目标保持原样。 */
        CONFLICT,
        /** 参数或目标路径不满足工具约定，载荷包含拒绝原因。 */
        INVALID_ARGUMENTS,
        /** 工具执行失败，载荷包含可用于诊断的详情。 */
        FAILURE
    }
}
