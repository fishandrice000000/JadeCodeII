package com.jadecode.eval;

import com.jadecode.acceptance.BenchmarkServiceSettings;
import com.jadecode.app.InventoryHandoffService;
import com.jadecode.app.LocalService.Settings;
import java.nio.file.Path;

/** 在隔离的库存接手分支启动服务，应用指定的记忆视图并封存送验候选。 */
public final class InventoryHandoffServiceMain {

    /** 入口只通过静态方法调用。 */
    private InventoryHandoffServiceMain() {
    }

    /**
     * 校验库存试次使用独立服务进程，展开新配置后交给库存接手服务启动。
     *
     * @param args 服务模板、展开配置、源仓库、试次 Workspace、镜像覆盖、真实模型许可、空故障目录、关闭的重启开关、库存接手配置
     * @throws Exception 参数或组别无效、未许可真实模型、配置读写失败、服务启动失败或等待被中断
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 9) {
            throw new IllegalArgumentException("用法: InventoryHandoffServiceMain <template> <output> <repository>"
                    + " <workspace> <image-or-empty> <allow-real-model> <empty-fault-directory> <resume-false>"
                    + " <handoff-config>");
        }
        if (!args[6].isEmpty() || !"false".equalsIgnoreCase(args[7])) {
            throw new IllegalArgumentException("库存接手试次需要新的服务进程和独立断点");
        }
        Settings template = BenchmarkServiceSettings.loadTemplate(Path.of(args[0]), Boolean.parseBoolean(args[5]));
        Path config = Path.of(args[1]).toAbsolutePath().normalize();
        Settings trial = BenchmarkServiceSettings.prepare(config, template, Path.of(args[2]), Path.of(args[3]),
                args[4]);
        InventoryHandoffService.run(trial, Path.of(args[8]));
    }
}
