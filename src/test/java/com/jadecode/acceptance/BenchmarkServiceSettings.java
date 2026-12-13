package com.jadecode.acceptance;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 为评测试次读取模型设置并展开首代服务配置。 */
public final class BenchmarkServiceSettings {

    /** 配置展开通过静态方法调用。 */
    private BenchmarkServiceSettings() {
    }

    /**
     * 读取原服务模板，遇到真实模型时核对试次是否已明确许可。
     *
     * @param path 原服务模板路径
     * @param allowRealModel 调用方是否明确许可真实模型
     * @return 通过模型来源检查的模板设置
     * @throws IOException 无法读取服务模板
     * @throws IllegalArgumentException 模板选择真实模型但调用方没有明确许可
     */
    public static Settings loadTemplate(Path path, boolean allowRealModel) throws IOException {
        Settings template = LocalServiceConfig.load(path);
        if (template.modelSource() instanceof DeepSeekModel && !allowRealModel) {
            throw new IllegalArgumentException("真实模型试次需要 --allow-real-model");
        }
        return template;
    }

    /**
     * 将源仓库的镜像、缓存和预授权命令应用到本试次的 Workspace，并保存省去模型凭据的有效配置。
     *
     * @param config 展开配置的绝对路径，同级的 state 目录用于本试次服务
     * @param template 通过模型来源检查的模板设置
     * @param repository 从模板选择 Workspace 配置的源仓库路径
     * @param workspace 本试次的 Workspace 路径
     * @param imageOverride 本试次使用的镜像，空字符串表示沿用模板
     * @return 含原模型来源和本试次工作目录的服务设置
     * @throws IOException 无法解析源仓库或 Workspace 路径，或者无法保存展开配置
     */
    public static Settings prepare(Path config, Settings template, Path repository, Path workspace,
            String imageOverride)
            throws IOException {
        WorkspaceExecution original = template.workspaces().getOrDefault(repository.toRealPath(),
                new WorkspaceExecution(template.defaultSandboxImage(), List.of(), List.of()));
        String image = imageOverride.isEmpty() ? original.image() : imageOverride;
        WorkspaceExecution environment = new WorkspaceExecution(image, original.cacheMounts(),
                original.preapprovedShellCommands());
        Settings trial = new Settings(config.resolveSibling("state"), 0, template.modelSource(), template.execution(),
                template.taskMaintenance(), image, Map.of(workspace.toRealPath(), environment));
        LocalServiceConfig.write(config, trial);
        return trial;
    }
}
