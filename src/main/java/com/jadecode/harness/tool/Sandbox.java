package com.jadecode.harness.tool;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

/** 提供按持久登记创建、检查和停止工具执行环境的能力。 */
public interface Sandbox {

    /**
     * 按已持久化的登记和工作目录创建执行环境。
     *
     * @param environment 容器登记、工作目录、缓存与网络设置
     * @throws IOException 无法创建指定环境或准备所需资源
     * @throws InterruptedException 创建期间执行线程被中断
     */
    void create(Environment environment) throws IOException, InterruptedException;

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
     * 对绑定了联网调用的临时环境，调用身份须与登记一致。
     *
     * @param registration 执行使用的 Sandbox 登记
     * @param call 已授权且已有启动记录的调用
     * @param timeout 等待 Worker 回执的时限
     * @return Worker 返回的执行结果
     * @throws IOException 环境或 Worker 通信出错，无法取得执行回执
     * @throws TimeoutException 时限内未收到 Worker 回执
     * @throws InterruptedException 等待执行期间线程被中断
     */
    WorkerResult execute(Registration registration, ToolCall call, Duration timeout)
            throws IOException, TimeoutException, InterruptedException;

    /**
     * 核对登记归属，停止该环境和在途执行。
     * 返回时已确认对应环境停止或不存在。
     *
     * @param registration 需要停止的 Sandbox 登记
     * @throws IOException 无法核对实例归属或确认其执行已经停止
     * @throws InterruptedException 停止期间执行线程被中断
     */
    void stop(Registration registration) throws IOException, InterruptedException;

    /**
     * 核对登记归属后移除已经停止的环境。
     *
     * @param registration 需要清理的 Sandbox 登记
     * @throws IOException 无法核对归属、确认停止或清理环境
     * @throws InterruptedException 清理期间执行线程被中断
     */
    void remove(Registration registration) throws IOException, InterruptedException;

    /**
     * 保存创建或恢复 Sandbox 所需的持久身份。
     *
     * @param id Sandbox 实例的持久 ID
     * @param turnId 所属大轮次 ID
     * @param executionId 当前 Agent 执行实例的 ID
     * @param containerName 容器创建前登记的唯一名称
     * @param imageIdentity 本环境使用的确定镜像标识
     * @param networkToolCallId 临时联网环境所绑定的调用 ID，常规环境使用空值
     */
    record Registration(String id, String turnId, String executionId, String containerName, String imageIdentity,
            Optional<String> networkToolCallId) {

        /**
         * 创建能够定位 Sandbox 并核对归属的登记。
         *
         * @param id Sandbox 实例的持久 ID
         * @param turnId 所属大轮次 ID
         * @param executionId 当前 Agent 执行实例的 ID
         * @param containerName 容器创建前登记的唯一名称
         * @param imageIdentity 本环境使用的确定镜像标识
         * @param networkToolCallId 临时联网环境所绑定的调用 ID，常规环境使用空值
         */
        public Registration {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(turnId, "turnId");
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
     * 表示 Worker 已返回的结构化执行回执。
     *
     * @param successful 工具是否执行成功
     * @param payload 完整的结果载荷，执行失败时包含错误详情
     */
    record WorkerResult(boolean successful, String payload) {

        /**
         * 保存 Worker 报告的结果和完整载荷。
         *
         * @param successful 工具是否执行成功
         * @param payload 完整的结果载荷，执行失败时包含错误详情
         */
        public WorkerResult {
            Objects.requireNonNull(payload, "payload");
        }
    }
}
