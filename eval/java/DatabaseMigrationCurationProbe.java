package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ModelRequest;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;

/** 在正式模型适配器发送前保存 C1 的提炼输入，整理输入由生产 SQLite 保存。 */
public final class DatabaseMigrationCurationProbe {

    /** 此类仅提供命令行入口。 */
    private DatabaseMigrationCurationProbe() {
    }

    /**
     * 从隔离状态目录恢复登记的历史区间，并核对允许调用的模型和请求身份。
     *
     * @param args 服务配置文件、模型来源 scripted 或 real、提炼输入归档目录
     * @throws Exception 模式和配置不符、归档失败、服务启动失败或等待被中断
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("需要服务配置、模型来源和输入归档目录");
        }
        var settings = LocalServiceConfig.load(Path.of(args[0]));
        String mode = settings.modelSource() instanceof LocalService.DeepSeekModel ? "real" : "scripted";
        if (!mode.equals(args[1])) {
            throw new IllegalArgumentException("配置与已选择的模型来源不符");
        }
        Path archive = Files.createDirectory(Path.of(args[2]));
        var service = new StandardLocalService();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                service.close();
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }, "curation-probe-shutdown"));
        var address = service.start(settings, upstream -> (request, attempt, updates) -> {
            if (request.id().equals("task-rollout-36")) {
                recordExtractor(archive, request, attempt, mode);
            } else if (!request.id().startsWith("curation-task-1/")) {
                throw new IllegalStateException("C1 意外产生额外请求 " + request.id());
            }
            return upstream.prepare(request).send(attempt, updates);
        }, (request, input) -> input, new DockerSandbox());
        System.out.println("JADECODEII_SERVICE_URL=" + address);
        System.out.flush();
        new CountDownLatch(1).await();
    }

    /**
     * 按原顺序记录实际发送的每个提炼消息块和角色，同时保存系统指令、路由和工具名。
     *
     * @param archive 当前试次私有归档目录
     * @param request 即将发送的正式提炼请求
     * @param attempt 本逻辑请求内的一次尝试
     * @param mode 经服务配置核对的模型来源
     * @throws IllegalStateException 提炼输入包含非文本块或回执无法写入
     */
    private static void recordExtractor(Path archive, ModelRequest request, int attempt, String mode) {
        var mapper = JsonMapper.builder().build();
        var input = request.input();
        var record = mapper.createObjectNode();
        record.put("mode", mode);
        record.put("requestId", request.id());
        record.put("attempt", attempt);
        record.put("provider", input.options().provider());
        record.put("model", input.options().model());
        record.put("systemInstructions", input.systemInstructions());
        var messages = record.putArray("messages");
        for (var message : input.messages()) {
            var item = messages.addObject();
            item.put("role", message.role().name());
            var blocks = item.putArray("blocks");
            for (var block : message.content()) {
                if (!(block instanceof TextBlock text)) {
                    throw new IllegalStateException("提炼消息出现非文本块");
                }
                blocks.add(text.text());
            }
        }
        var tools = record.putArray("tools");
        input.tools().forEach(tool -> tools.add(tool.name()));
        try {
            Files.write(archive.resolve("extractor-" + attempt + ".json"), mapper.writeValueAsBytes(record),
                    StandardOpenOption.CREATE_NEW);
        } catch (IOException failure) {
            throw new IllegalStateException("提炼输入归档失败", failure);
        }
    }
}
