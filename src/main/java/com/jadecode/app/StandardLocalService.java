package com.jadecode.app;

import com.jadecode.harness.FaultHook;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.net.URI;

/** 用标准业务组件装配正式本地服务。 */
public final class StandardLocalService implements LocalService {

    /** 持有 SQLite、执行器及接入组件的共享服务。 */
    private final HarnessService harness;

    /** 使用标准组件和无动作故障边界。 */
    public StandardLocalService() {
        this(FaultHook.NONE);
    }

    /**
     * 使用标准组件并转发已登记的故障边界。
     *
     * @param faultHook 接收持久化和容器故障边界的处理器
     */
    public StandardLocalService(FaultHook faultHook) {
        harness = new HarnessService(faultHook, HarnessService.Components.STANDARD);
    }

    /** {@inheritDoc} */
    @Override
    public URI start(Settings settings) throws IOException {
        return harness.start(settings);
    }

    /**
     * 使用指定 Docker 组件启动同一套正式服务。
     *
     * @param settings 本地服务设置
     * @param sandbox 解析镜像并执行 Worker 的 Docker 组件
     * @return 服务开始接收请求的地址
     * @throws IOException 初始化失败、启动恢复被中断或模型来源冲突
     */
    URI start(Settings settings, DockerSandbox sandbox) throws IOException {
        return harness.start(settings, sandbox);
    }

    /** {@inheritDoc} */
    @Override
    public void close() throws IOException {
        harness.close();
    }
}
