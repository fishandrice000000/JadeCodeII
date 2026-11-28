package com.jadecode.harness.task;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.task.TaskReadPage.Cursor;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/** 使用已发布版本和稳定的条目位置实现 Task 记忆分页。 */
final class StandardTaskMemoryPageReader implements TaskMemoryPageReader {

    /** 每次读取的最大条目数。 */
    private static final int PAGE_SIZE = 50;

    /** 读取 Session 绑定的已发布 Task 版本。 */
    private final TaskMaintainer maintainer;

    /**
     * 创建分页读取器。
     *
     * @param maintainer 已发布版本的查询入口
     */
    StandardTaskMemoryPageReader(TaskMaintainer maintainer) {
        this.maintainer = maintainer;
    }

    /**
     * 按游标固定的版本和位置读取页，并把下一页参数写入回执。
     *
     * @param sessionId 当前执行的 Session
     * @param workspace 当前 Session 的 Workspace
     * @param version 可选的显式版本
     * @param cursor 上一次返回的续读游标
     * @param excerptChars 回执字符额度
     * @return 能直接进入下一次模型输入的 Task 正文
     * @throws NoSuchElementException Task 绑定或指定的版本不存在
     * @throws IllegalArgumentException 游标无效，与绑定不一致或字符额度不足
     */
    @Override
    public String readPage(String sessionId, Path workspace, OptionalLong version, Optional<String> cursor,
            int excerptChars) {
        String workspaceId = java.util.UUID.nameUUIDFromBytes(workspace.toAbsolutePath().normalize().toString()
                .getBytes(StandardCharsets.UTF_8)).toString();
        Optional<Position> position = cursor.map(StandardTaskMemoryPageReader::decode);
        TaskSnapshot latest = maintainer.readForSession(sessionId)
                .orElseThrow(() -> new NoSuchElementException("当前 Session 没有已发布 Task"));
        long selected = position.map(Position::version).orElseGet(() -> version.orElse(latest.version()));
        if (selected < 1 || (version.isPresent() && version.getAsLong() != selected)
                || position.filter(value -> !value.taskId().equals(latest.taskId())
                        || !value.workspace().equals(workspaceId)).isPresent()) {
            throw new IllegalArgumentException("游标与当前 Task 或指定版本不一致");
        }
        TaskSnapshot snapshot = selected == latest.version() ? latest
                : maintainer.readForSessionVersion(sessionId,
                        selected).orElseThrow(() -> new NoSuchElementException("Task 版本不存在: " + selected));

        boolean historical = position.map(Position::historical).orElse(selected != latest.version());
        List<Supplier<String>> entries = TaskMemoryText.toolEntries(snapshot, workspace, historical);
        Cursor start = position.map(Position::cursor).orElseGet(() -> new Cursor(0, 0));
        if (start.offset() >= entries.size()) {
            throw new IllegalArgumentException("游标超出 Task 内容范围");
        }
        String header = "Task " + snapshot.taskId() + " 版本 " + selected + "（内容版本 "
                + snapshot.contentVersion() + "）\n";
        int remaining = excerptChars - header.length();
        if (remaining < 1) {
            throw new IllegalArgumentException("字符额度不足以返回 Task 版本和正文");
        }
        TaskReadPage page = TaskReadPage.read(start, PAGE_SIZE, entries.size(), remaining,
                index -> entries.get(index).get(), next -> next.offset() >= entries.size() ? ""
                        : "\n下一页：read_task_memory(" + JsonNodeFactory.instance.objectNode().put("cursor",
                                new Position(snapshot.taskId(), workspaceId, selected, next, historical).encode())
                                + ")");
        return header + page.text();
    }

    /**
     * 解码并校验位置格式，实际版本和 Task 归属由读取入口确认。
     *
     * @param token 模型传回的上页游标
     * @return 版本、条目和字符位置
     * @throws IllegalArgumentException 游标编码或字段无效
     */
    private static Position decode(String token) {
        if (token.length() > 32_768) {
            throw new IllegalArgumentException("Task 续读游标无效，请复制上一页给出的 cursor");
        }
        try {
            String[] fields = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8)
                    .split("\n", -1);
            if (fields.length != 6 || (!"1".equals(fields[4]) && !"0".equals(fields[4]))) {
                throw new IllegalArgumentException("游标字段无效");
            }
            long version = Long.parseLong(fields[1]);
            int item = Integer.parseInt(fields[2]);
            int column = Integer.parseInt(fields[3]);
            if (version < 1 || item < 0 || column < 0) {
                throw new IllegalArgumentException("游标位置无效");
            }
            return new Position(fields[0], fields[5], version, new Cursor(item, column), "1".equals(fields[4]));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Task 续读游标无效，请复制上一页给出的 cursor", invalid);
        }
    }

    /**
     * 记录续读位置和使该版本内容保持稳定的显示参数。
     *
     * @param taskId 固定的 Task 标识
     * @param workspace 固定分组顺序使用的 Workspace
     * @param version 固定的已发布版本
     * @param cursor 条目位置
     * @param historical 第一次读取时是否显示历史版本说明
     */
    private record Position(String taskId, String workspace, long version, Cursor cursor, boolean historical) {

        /**
         * 生成可直接复制到工具参数的游标。
         *
         * @return URL 安全的 Base64 文本
         */
        private String encode() {
            String value = taskId + "\n" + version + "\n" + cursor.offset() + "\n" + cursor.charOffset() + "\n"
                    + (historical ? "1" : "0") + "\n" + workspace;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }
    }
}
