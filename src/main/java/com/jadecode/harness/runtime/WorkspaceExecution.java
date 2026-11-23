package com.jadecode.harness.runtime;

import com.jadecode.harness.tool.Sandbox.CacheMount;
import java.util.List;
import java.util.Objects;

/**
 * 保存同一 Workspace 的 Session 共用的执行配置。
 *
 * @param image 创建环境时选定的镜像引用
 * @param cacheMounts 项目显式声明的依赖缓存
 * @param preapprovedShellCommands 普通模式下预授权的离线 Shell 完整命令
 */
public record WorkspaceExecution(String image, List<CacheMount> cacheMounts,
        List<String> preapprovedShellCommands) {

    /**
     * 固定项目环境配置，复制挂载和命令列表。
     *
     * @param image 创建环境时选定的镜像引用
     * @param cacheMounts 项目显式声明的依赖缓存
     * @param preapprovedShellCommands 普通模式下预授权的离线 Shell 完整命令
     * @throws IllegalArgumentException 镜像引用为空白
     */
    public WorkspaceExecution {
        if (Objects.requireNonNull(image, "image").isBlank()) {
            throw new IllegalArgumentException("Workspace 镜像不能为空");
        }
        cacheMounts = List.copyOf(cacheMounts);
        preapprovedShellCommands = List.copyOf(preapprovedShellCommands);
    }
}
