package com.jadecode.acceptance;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.LocalServiceMain;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 为单个 Benchmark 试次展开完整服务设置，再启动正式本地服务。 */
public final class BenchmarkServiceMain {

    /** 入口只通过静态方法调用。 */
    private BenchmarkServiceMain() {
    }

    /**
     * 读取服务模板，为试次分配独立状态目录和 Workspace，并保存展开后的配置供归档。
     *
     * @param args 服务模板、输出配置、源仓库路径、试次 Workspace、镜像覆盖及真实模型开关
     * @throws Exception 参数不完整、真实模型未启用、配置读取或服务启动失败
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 6) {
            throw new IllegalArgumentException("用法: BenchmarkServiceMain <template> <output> <repository>"
                    + " <workspace> <image-or-empty> <allow-real-model>");
        }
        Settings template = LocalServiceConfig.load(Path.of(args[0]));
        if (template.modelSource() instanceof DeepSeekModel && !Boolean.parseBoolean(args[5])) {
            throw new IllegalArgumentException("真实模型试次需要 --allow-real-model");
        }
        Path config = Path.of(args[1]).toAbsolutePath().normalize();
        Path repository = Path.of(args[2]).toRealPath();
        Path workspace = Path.of(args[3]).toRealPath();
        WorkspaceExecution original = template.workspaces().getOrDefault(repository,
                new WorkspaceExecution(template.defaultSandboxImage(), List.of(), List.of()));
        String image = args[4].isEmpty() ? original.image() : args[4];
        WorkspaceExecution environment = new WorkspaceExecution(image, original.cacheMounts(),
                original.preapprovedShellCommands());
        Settings trial = new Settings(config.resolveSibling("state"), 0, template.modelSource(), template.execution(),
                template.taskMaintenance(), image, Map.of(workspace, environment));
        LocalServiceConfig.write(config, trial);
        LocalServiceMain.main(new String[] { config.toString() });
    }
}
