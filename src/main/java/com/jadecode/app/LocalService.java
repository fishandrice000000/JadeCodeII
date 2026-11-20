package com.jadecode.app;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;

/** 约定 JadeCode II 本地 Java 服务的启动、接线范围和停止边界。 */
public interface LocalService extends AutoCloseable {

    /**
     * 使用设置中的同一 SQLite 文件装配持久化组件。连接模型、Sandbox、Runtime、上下文、
     * Verifier、Task Maintainer 和 HTTP 入口。模型适配器根据设置选择。
     * HTTP 接受新操作前，Runtime 依据已提交记录先处理中止意图，再安排原 run 的续接与排队推进。
     *
     * @param settings 本次服务的本地设置
     * @return 服务开始接收请求后可用的本地 HTTP 地址
     * @throws IOException 数据库、运行环境或 HTTP 监听初始化失败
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
     * @param databaseFile 执行存储与任务记忆共用的持久 SQLite 文件，重启时使用原文件
     * @param port HTTP 在回环地址上监听的端口，零表示由系统分配
     * @param modelSource 此次服务选择的脚本或真实模型来源
     */
    record Settings(Path databaseFile, int port, ModelSource modelSource) {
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
     * 使用选定供应商提供的 DeepSeek V4.1 Flash，服务从对应运行配置读取认证凭据。
     *
     * @param provider 本次服务选择的模型供应商
     */
    record DeepSeekModel(Provider provider) implements ModelSource {
    }

    /** 表示首版可选的真实模型供应商。 */
    enum Provider {
        /** DeepSeek 官方 API。 */
        DEEPSEEK_OFFICIAL,
        /** OpenCode Go 订阅 API。 */
        OPENCODE_GO
    }
}
