package com.jadecode.app;

import com.jadecode.harness.runtime.WorkspaceExecution;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 约定 JadeCode II 本地 Java 服务的启动、接线范围和停止边界。 */
public interface LocalService extends AutoCloseable {

    /**
     * 使用设置中的同一 SQLite 文件装配持久化组件。连接模型、Sandbox、Runtime、上下文、
     * Verifier、Task Maintainer 和 HTTP 入口。模型适配器根据设置选择。
     * 在开放 HTTP 前处理旧中止意图，各 run 提交中止终态或记录等待停止确认。
     * 模型来源必须能续接同一数据库中尚未结束的 run。恢复完成启动边界后，安排续接与排队推进。
     *
     * @param settings 本次服务的本地设置
     * @return 服务开始接收请求后可用的本地 HTTP 地址
     * @throws IOException 初始化失败、启动恢复被中断或原执行的模型来源与启动设置冲突
     * @throws IllegalArgumentException 端口超出允许范围，或选择的模型设置无效
     * @throws IllegalStateException 此服务实例已经启动，或已关闭
     */
    URI start(Settings settings) throws IOException;

    /**
     * 停止本地 HTTP 监听和服务后台执行，关闭服务持有的资源。
     * 已提交的 Session、run 和恢复断点供下次启动使用。客户端主动取消 run 通过 Runtime 单独受理。
     *
     * @throws IOException 停止服务执行或关闭资源失败
     */
    @Override
    void close() throws IOException;

    /**
     * 指定一轮服务启动及后续崩溃恢复需要的本地设置。
     *
     * @param stateDirectory 保存数据库和验收副本的目录，重启复用原目录
     * @param port HTTP 在回环地址上监听的端口，零表示由系统分配
     * @param modelSource 此次服务选择的脚本或真实模型来源
     * @param execution 执行、推理和工具等待的数值配置
     * @param taskMaintenance Task 等待和维护模型预算
     * @param defaultSandboxImage 未登记 Workspace 使用的基础 Worker 镜像
     * @param workspaces 按实际 Workspace 路径登记的项目执行配置
     */
    record Settings(Path stateDirectory, int port, ModelSource modelSource, ExecutionSettings execution,
            TaskMaintenanceConfig taskMaintenance, String defaultSandboxImage,
            Map<Path, WorkspaceExecution> workspaces) {

        /**
         * 固定服务启动参数，校验端口和基础镜像。
         *
         * @param stateDirectory 保存数据库和验收副本的目录
         * @param port 回环监听端口，零表示由系统分配
         * @param modelSource 本次服务的模型来源
         * @param execution 执行、推理和工具等待的数值配置
         * @param taskMaintenance Task 等待和维护模型预算
         * @param defaultSandboxImage 未登记 Workspace 使用的基础 Worker 镜像
         * @param workspaces 已显式配置的项目环境
         * @throws IllegalArgumentException 端口越界或基础镜像为空白
         */
        public Settings {
            stateDirectory = stateDirectory.toAbsolutePath().normalize();
            Objects.requireNonNull(modelSource, "modelSource");
            Objects.requireNonNull(execution, "execution");
            Objects.requireNonNull(taskMaintenance, "taskMaintenance");
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("端口必须在 0 到 65535 之间");
            }
            if (Objects.requireNonNull(defaultSandboxImage, "defaultSandboxImage").isBlank()) {
                throw new IllegalArgumentException("基础 Sandbox 镜像不能为空");
            }
            workspaces = Map.copyOf(workspaces);
        }

        /**
         * 读取服务状态目录中的执行数据库路径。
         *
         * @return 本次启动和后续恢复使用的 SQLite 文件
         */
        public Path databaseFile() {
            return stateDirectory.resolve("jadecodeii.db");
        }

        /**
         * 读取服务状态目录中的验收副本根路径。
         *
         * @return 为正式验收保存副本的目录
         */
        public Path verificationCopies() {
            return stateDirectory.resolve("verification-copies");
        }
    }

    /** 选择固定脚本或真实 DeepSeek V4.1 Flash 作为模型来源。 */
    sealed interface ModelSource permits ScriptedModel, DeepSeekModel {
    }

    /**
     * 从验收脚本向模型适配器提供固定回复或错误。
     *
     * @param scriptFile 测试准备的脚本文件，恢复时复用相同脚本
     */
    record ScriptedModel(Path scriptFile) implements ModelSource {
    }

    /**
     * 使用选定供应商提供的 DeepSeek V4.1 Flash。
     *
     * @param provider 本次服务选择的模型供应商
     * @param reasoningEffort 所有真实模型请求使用的思考档位，缺省时采用供应商默认行为
     * @param apiKey 本机服务配置中的凭据，缺省时读取对应供应商的环境变量
     */
    record DeepSeekModel(Provider provider, Optional<String> reasoningEffort, Optional<String> apiKey)
            implements ModelSource {

        /**
         * 提供可用于日志的模型来源说明。
         *
         * @return 供应商和思考档位
         */
        @Override
        public String toString() {
            return "DeepSeekModel[provider=" + provider + ", reasoningEffort=" + reasoningEffort + "]";
        }
    }

    /** 表示首版可选的真实模型供应商。 */
    enum Provider {
        /** DeepSeek 官方 API。 */
        DEEPSEEK_OFFICIAL,
        /** OpenCode Go 订阅 API。 */
        OPENCODE_GO
    }
}
