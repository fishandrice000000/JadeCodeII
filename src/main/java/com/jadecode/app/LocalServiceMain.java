package com.jadecode.app;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * 启动 JadeCode II 本地服务的命令行入口。
 * 第一个参数是 JSON 配置路径；未提供时读取环境变量 {@code JADECODEII_CONFIG}。
 * 启动成功后向标准输出打印实际回环地址，并在进程收到终止信号时关闭服务。
 */
public final class LocalServiceMain {

    /** 配置路径环境变量。 */
    private static final String CONFIG_ENV = "JADECODEII_CONFIG";

    /** 输出地址时使用的固定前缀。 */
    private static final String ADDRESS_PREFIX = "JADECODEII_SERVICE_URL=";

    /** 隐藏构造器，入口只通过静态 main 使用。 */
    private LocalServiceMain() {
    }

    /**
     * 读取配置、启动服务并等待进程终止。
     *
     * @param args 第一个参数可指定 JSON 配置路径
     * @throws Exception 配置无法读取或服务启动失败
     */
    public static void main(String[] args) throws Exception {
        run(LocalServiceConfig.load(configPath(args)));
    }

    /**
     * 启动正式服务，公布回环地址并等待进程收到终止信号。
     *
     * @param settings 已解析的服务配置和本机凭据
     * @throws IOException 服务启动失败
     * @throws InterruptedException 等待进程结束时被中断
     */
    public static void run(LocalService.Settings settings) throws IOException, InterruptedException {
        StandardLocalService service = new StandardLocalService();
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                System.err.println("关闭 JadeCode II 服务失败: " + failure.getMessage());
                failure.printStackTrace(System.err);
            } finally {
                stopped.countDown();
            }
        }, "jadecodeii-shutdown"));
        URI address;
        try {
            address = service.start(settings);
        } catch (IOException | RuntimeException failure) {
            System.err.println("启动 JadeCode II 服务失败: " + failure.getMessage());
            failure.printStackTrace(System.err);
            throw failure;
        }
        System.out.println(ADDRESS_PREFIX + address);
        System.out.flush();
        stopped.await();
    }

    /**
     * 解析配置路径。
     *
     * @param args 命令行参数
     * @return 配置文件路径
     */
    private static Path configPath(String[] args) {
        if (args.length > 1) {
            throw new IllegalArgumentException("用法: LocalServiceMain [config.json]");
        }
        String value = args.length == 1 ? args[0] : System.getenv(CONFIG_ENV);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少配置文件；传入路径或设置 " + CONFIG_ENV);
        }
        return Path.of(value).toAbsolutePath().normalize();
    }
}
