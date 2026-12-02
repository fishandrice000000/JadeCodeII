package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.MemoryItem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

/** 将可见条目的三个字段送到同一次 rg 搜索，按命中行找回条目。 */
final class TaskMemoryRegex {

    /** 工具类隐藏构造器。 */
    private TaskMemoryRegex() {
    }

    /**
     * 用 rg 默认引擎逐行匹配各字段，忽略进程外的 rg 配置。每个条目只返回一次。
     *
     * @param items 查询范围内的条目
     * @param query 模型给出的表达式
     * @return 至少有一个字段命中的条目
     * @throws IllegalArgumentException 表达式无效或 rg 执行失败
     */
    static List<MemoryItem> matches(List<MemoryItem> items, String query) {
        StringBuilder input = new StringBuilder();
        List<MemoryItem> owners = new ArrayList<>();
        for (MemoryItem item : items) {
            for (String field : List.of(item.topic(), item.readWhen(), item.text())) {
                input.append(field);
                for (int at = field.indexOf('\n'); at >= 0; at = field.indexOf('\n', at + 1)) {
                    owners.add(item);
                }
                if (!field.endsWith("\n")) {
                    input.append('\n');
                    owners.add(item);
                }
            }
        }
        try {
            Process process = new ProcessBuilder("rg", "--no-config", "--engine=default", "--text",
                    "--no-filename", "--line-number", "--color=never", "--max-columns=1", "-e", query, "--", "-")
                    .redirectErrorStream(true).start();
            try (var io = Executors.newVirtualThreadPerTaskExecutor()) {
                // 同时写入正文和排空匹配行，宽查询也能处理超过管道容量的输入与输出。
                var write = io.submit(() -> {
                    try (var stdin = process.getOutputStream()) {
                        stdin.write(input.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    return null;
                });
                try (var stdout = process.getInputStream()) {
                    String output = new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
                    int status = process.waitFor();
                    if (status != 0 && status != 1) {
                        throw new IllegalArgumentException("rg 正则搜索失败：" + output.strip());
                    }
                    write.get();
                    Set<MemoryItem> hits = new LinkedHashSet<>();
                    for (String line : output.split("\n")) {
                        if (!line.isEmpty()) {
                            int number = Integer.parseInt(line.substring(0, line.indexOf(':')));
                            hits.add(owners.get(number - 1));
                        }
                    }
                    return List.copyOf(hits);
                } finally {
                    process.destroyForcibly();
                }
            }
        } catch (IOException | ExecutionException failure) {
            throw new IllegalArgumentException("无法执行 rg 搜索：" + failure.getMessage(), failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("rg 搜索被中断", interrupted);
        }
    }
}
