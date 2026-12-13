package com.jadecode.eval;

import com.jadecode.acceptance.BenchmarkServiceSettings;
import com.jadecode.acceptance.FileFaultHook;
import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.LocalServiceMain;
import com.jadecode.app.StandardLocalService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** 为单个 Benchmark 试次展开完整服务设置，再启动正式本地服务。 */
public final class BenchmarkServiceMain {

    /** 入口只通过静态方法调用。 */
    private BenchmarkServiceMain() {
    }

    /**
     * 首次启动时展开模板并保存配置，重启时读取原试次有效配置继续使用同一状态目录和 Workspace。
     *
     * @param args 服务模板、展开配置、源仓库、试次 Workspace、镜像覆盖、真实模型许可、故障目录、重启开关
     * @throws Exception 参数数量错误、未许可真实模型、配置读写失败、服务启动失败或等待被中断
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 8) {
            throw new IllegalArgumentException("用法: BenchmarkServiceMain <template> <output> <repository>"
                    + " <workspace> <image-or-empty> <allow-real-model> <fault-directory-or-empty> <resume>");
        }
        Settings template = BenchmarkServiceSettings.loadTemplate(Path.of(args[0]), Boolean.parseBoolean(args[5]));
        Path config = Path.of(args[1]).toAbsolutePath().normalize();
        if (Boolean.parseBoolean(args[7])) {
            launch(restoredSettings(config, template), args[6]);
            return;
        }
        Settings trial = BenchmarkServiceSettings.prepare(config, template, Path.of(args[2]), Path.of(args[3]),
                args[4]);
        launch(trial, args[6]);
    }

    /**
     * 按本代进程的参数启动服务。重启时由父驱动决定是否继续使用故障钩子。
     *
     * @param settings 已展开的本代服务设置
     * @param faultDirectory 本代故障目录，空字符串表示使用普通服务入口
     * @throws Exception 服务启动或等待失败
     */
    private static void launch(Settings settings, String faultDirectory) throws Exception {
        if (faultDirectory.isEmpty()) {
            LocalServiceMain.run(settings);
        } else {
            runWithFault(settings, Path.of(faultDirectory));
        }
    }

    /**
     * 读回试次首代进程的有效设置，凭据仍从模板或服务进程的环境提供。
     *
     * @param config 首代进程写出的有效配置路径
     * @param template 提供本机凭据的原服务模板
     * @return 使用原状态目录、Workspace、额度和模型设置的重启配置
     * @throws IOException 无法读回有效配置
     * @throws IllegalArgumentException 真实模型凭据来源与首代进程的供应商不同
     */
    private static Settings restoredSettings(Path config, Settings template) throws IOException {
        Settings saved = LocalServiceConfig.load(config);
        if (!(saved.modelSource() instanceof DeepSeekModel route)) {
            return saved;
        }
        if (!(template.modelSource() instanceof DeepSeekModel credentials)
                || route.provider() != credentials.provider()) {
            throw new IllegalArgumentException("服务模板的供应商与试次配置不一致");
        }
        DeepSeekModel source = new DeepSeekModel(route.provider(), route.reasoningEffort(), credentials.apiKey());
        return new Settings(saved.stateDirectory(), saved.port(), source, saved.execution(), saved.taskMaintenance(),
                saved.defaultSandboxImage(), saved.workspaces());
    }

    /**
     * 用一次性验收钩子装配正式服务，写出实际监听地址并等待退出。
     *
     * @param settings 已展开的试次设置
     * @param directory 接收登记和保存回执的私有目录
     * @throws IOException 无法创建故障目录或启动服务失败
     * @throws InterruptedException 进程等待被中断
     */
    private static void runWithFault(Settings settings, Path directory) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        StandardLocalService service = new StandardLocalService(new FileFaultHook(directory));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                failure.printStackTrace(System.err);
            }
        }, "benchmark-shutdown"));
        System.out.println("JADECODEII_SERVICE_URL=" + service.start(settings));
        System.out.flush();
        new CountDownLatch(1).await();
    }
}
