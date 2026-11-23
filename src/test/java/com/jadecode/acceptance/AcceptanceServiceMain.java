package com.jadecode.acceptance;

import com.jadecode.app.LocalService;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.StandardLocalService;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * 首版验收子进程入口。复用正式服务装配，注入文件故障处理器并在启动完成后写出地址。
 * 父测试随后通过 HTTP 驱动业务，通过共享临时目录登记故障并等待退出。
 */
public final class AcceptanceServiceMain {

    /** 隐藏构造器，入口只通过静态 main 使用。 */
    private AcceptanceServiceMain() {
    }

    /**
     * 启动验收服务并等待进程终止。
     *
     * @param args 配置路径、故障目录和就绪文件路径
     * @throws Exception 配置读取或服务启动失败
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("用法: AcceptanceServiceMain <config> <faultDir> <readyFile>");
        }
        Path config = Path.of(args[0]).toAbsolutePath().normalize();
        Path faultDirectory = Path.of(args[1]).toAbsolutePath().normalize();
        Path readyFile = Path.of(args[2]).toAbsolutePath().normalize();
        Files.createDirectories(faultDirectory);
        LocalService.Settings settings = LocalServiceConfig.load(config);
        StandardLocalService service = new StandardLocalService(new FileFaultHook(faultDirectory));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                failure.printStackTrace(System.err);
            }
        }, "acceptance-shutdown"));
        URI address = service.start(settings);
        Files.writeString(readyFile, address + System.lineSeparator(), StandardCharsets.UTF_8);
        new CountDownLatch(1).await();
    }
}
