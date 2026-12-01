package com.jadecode.harness.task;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.task.TaskReadPage.Cursor;
import com.jadecode.harness.task.TaskStore.MemoryItem;
import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 固定一次 Task 搜索或精读的范围、文本及续读位置。游标序列化相同的查询和显示参数，读取时核对绑定。
 *
 * @param tool 搜索或读取工具名
 * @param binding 由 Task、角色及当前 Workspace 生成的绑定标识
 * @param version 本次查询的不可变版本
 * @param scope 指定的作用域，空串表示使用角色默认范围
 * @param term 搜索词或精读主题，完整分页读取时为空串
 * @param historical 首次选版时是否为历史版本
 * @param offset 稳定结果列表中首个未读条目下标
 * @param charOffset 首个未读条目中的字符位置
 */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
record TaskMemoryLookup(String tool, UUID binding, long version, String scope, String term, boolean historical,
        int offset, int charOffset) {

    /** 严格解析本工具生成的分页参数。 */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** 单次读取或搜索最多返回的条目数。 */
    private static final int PAGE_SIZE = 50;

    /**
     * 检查版本、文字字段与位置的基本形状。
     *
     * @param tool 绑定的工具
     * @param binding 请求绑定标识
     * @param version 固定版本号
     * @param scope 查询范围
     * @param term 查询文字
     * @param historical 是否按历史版本显示
     * @param offset 结果下标
     * @param charOffset 条目内字符位置
     */
    TaskMemoryLookup {
        Objects.requireNonNull(tool);
        Objects.requireNonNull(binding);
        Objects.requireNonNull(scope);
        Objects.requireNonNull(term);
        if (TaskToolNames.TASK_MEMORY_SEARCH.equals(tool) && term.isBlank()
                || TaskCuratorTools.READ_TASK.equals(tool) && term.isEmpty()
                || !TaskToolNames.TASK_MEMORY_SEARCH.equals(tool) && scope.isEmpty() != term.isEmpty()) {
            throw new IllegalArgumentException("Task 搜索词或精读定位无效");
        }
        if (version < 1 || offset < 0 || charOffset < 0) {
            throw new IllegalArgumentException("Task 版本或游标位置无效");
        }
    }

    /**
     * 从首读参数或游标确定固定版本与读取范围。
     *
     * @param tool 当前工具
     * @param latest 当前 Session 的最新版本或 Curator 的冻结基线
     * @param workspace Executor 的工作区，Curator 传空
     * @param args 通过工具 Schema 校验的参数
     * @param defaultVersion 首读的默认版本，无可见目录时搜索传零
     * @return 固定版本的查询与起始位置
     * @throws IllegalArgumentException 缺少必需参数，版本不可用，或游标绑定与当前请求冲突
     */
    static TaskMemoryLookup parse(String tool, TaskSnapshot latest, Optional<Path> workspace, ObjectNode args,
            long defaultVersion) {
        String owner = workspace.map(path -> path.toAbsolutePath().normalize().toString()).orElse("");
        UUID binding = UUID.nameUUIDFromBytes((latest.taskId() + "\0" + owner).getBytes(StandardCharsets.UTF_8));
        boolean search = TaskToolNames.TASK_MEMORY_SEARCH.equals(tool);
        String key = search ? "query" : "topic";
        String term = args.path(key).asText("");
        String scope = args.path("scope").asText("");
        if (args.has(key) && term.isBlank() || args.has("scope") && scope.isBlank()) {
            throw new IllegalArgumentException(key + " 和 scope 如有指定须为非空文本");
        }
        if (args.has("cursor")) {
            TaskMemoryLookup saved = decode(args.path("cursor").asText());
            if (!saved.tool().equals(tool) || !saved.binding().equals(binding)
                    || args.has("version") && args.path("version").longValue() != saved.version()
                    || args.has("scope") && !scope.equals(saved.scope())
                    || args.has(key) && !term.equals(saved.term())) {
                throw new IllegalArgumentException("游标与当前 Task、工具、Workspace、版本或查询条件不一致");
            }
            if (workspace.isEmpty() && latest.version() != saved.version()) {
                throw new IllegalArgumentException("游标版本与本轮冻结基线不一致");
            }
            return saved;
        }
        long version = args.path("version").asLong(defaultVersion);
        if (version < 1) {
            throw new IllegalArgumentException("无可见的 Task 目录，请显式指定 version");
        }
        if (workspace.isEmpty() && latest.version() != version) {
            throw new IllegalArgumentException("仅可读取本轮冻结基线版本 " + latest.version());
        }
        if (search && term.isBlank()) {
            throw new IllegalArgumentException("搜索须给出非空 query 或上一页的 cursor");
        }
        if (!search && (!term.isEmpty() || !scope.isEmpty())
                && (term.isEmpty() || scope.isEmpty() || "all".equals(scope)
                        || workspace.isPresent() && !args.has("version"))) {
            throw new IllegalArgumentException("精读须给出具体 scope、topic 和版本（Curator 默认使用冻结版本）");
        }
        if (!scope.isEmpty() && !"all".equals(scope) && !"shared".equals(scope)) {
            Path path = Path.of(scope);
            if (!path.isAbsolute() || !path.normalize().toString().equals(scope)) {
                throw new IllegalArgumentException("scope 须为 shared、规范的 Workspace 绝对路径或搜索用的 all");
            }
        }
        return new TaskMemoryLookup(tool, binding, version, scope, term, version != latest.version(), 0, 0);
    }

    /**
     * 在固定快照上执行全文搜索、定点精读或完整分页。
     *
     * @param snapshot 已按查询版本解析的不可变快照
     * @param workspace Executor 的工作区，Curator 传空
     * @param maxChars 本页字符额度，Curator 配置零时沿用按条目分页
     * @return 能直接作为持久工具回执的一页
     * @throws IllegalArgumentException 范围或目标不存在、游标越界，或额度不足以返回可继续的一页
     */
    String page(TaskSnapshot snapshot, Optional<Path> workspace, int maxChars) {
        String header = "Task " + snapshot.taskId() + " 版本 " + version + "（内容版本 " + snapshot.contentVersion() + "）\n";
        int budget = maxChars == 0 ? Integer.MAX_VALUE : maxChars - header.length();
        if (scope.startsWith("/")
                && workspace.filter(path -> path.toAbsolutePath().normalize().toString().equals(scope)).isEmpty()
                && snapshot.memory().stream().noneMatch(item -> scope.equals(scopeOf(item)))) {
            throw new IllegalArgumentException("scope 在该版本没有对应 Workspace: " + scope);
        }
        if (budget <= 0) {
            throw new IllegalArgumentException("字符额度不足以返回 Task 版本和正文");
        }
        if (TaskToolNames.TASK_MEMORY_SEARCH.equals(tool)) {
            return header + search(snapshot, workspace, budget);
        }
        List<Supplier<String>> entries;
        if (term.isEmpty()) {
            entries = TaskMemoryText.toolEntries(snapshot, workspace.orElseThrow(), historical);
        } else {
            MemoryItem item = snapshot.memory().stream()
                    .filter(value -> scope.equals(scopeOf(value)) && term.equals(value.topic())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "scope、topic 在版本 " + version + " 中没有对应条目: " + scope + " / " + term));
            entries = List.of(() -> TaskCurationPrompts.memoryItem(snapshot.memory().indexOf(item), item));
        }
        if (offset >= entries.size()) {
            throw new IllegalArgumentException("游标超出 Task 内容范围");
        }
        TaskReadPage page = TaskReadPage.read(new Cursor(offset, charOffset), PAGE_SIZE, entries.size(), budget,
                index -> entries.get(index).get(), next -> continuation(next, entries.size()));
        return header + page.text();
    }

    /**
     * 按字段优先级查找字面命中。只返回完整的定位行和短片段，按稳定顺序继续下一页。
     *
     * @param snapshot 查询的版本
     * @param workspace 限定默认可见范围的工作区，Curator 传空
     * @param budget 已扣除版本头的页额度
     * @return 一页完整命中与必要的续读游标
     * @throws IllegalArgumentException 游标无效或回执容不下一个命中的定位行
     */
    private String search(TaskSnapshot snapshot, Optional<Path> workspace, int budget) {
        List<Hit> hits = new ArrayList<>();
        for (MemoryItem item : snapshot.memory()) {
            String actual = scopeOf(item);
            boolean visible = workspace.isEmpty() || "shared".equals(actual)
                    || workspace.orElseThrow().toAbsolutePath().normalize().toString().equals(actual);
            if (!("all".equals(scope) || scope.equals(actual) || scope.isEmpty() && visible)) {
                continue;
            }
            if (item.topic().contains(term)) {
                hits.add(new Hit(item, item.topic().equals(term) ? 0 : 1, "主题", item.topic()));
            } else if (item.readWhen().contains(term)) {
                hits.add(new Hit(item, 2, "读取提示", item.readWhen()));
            } else if (item.text().contains(term)) {
                hits.add(new Hit(item, 3, "正文", item.text()));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::rank).thenComparing(hit -> scopeOf(hit.item()))
                .thenComparing(hit -> hit.item().topic()));
        if (charOffset != 0 || offset > 0 && offset >= hits.size()) {
            throw new IllegalArgumentException("搜索游标超出命中范围");
        }
        if (hits.isEmpty()) {
            String empty = "无匹配。";
            if (budget < empty.length()) {
                throw new IllegalArgumentException("字符额度不足以返回搜索结果");
            }
            return empty;
        }
        String readTool = workspace.isEmpty() ? TaskCuratorTools.READ_TASK : TaskToolNames.READ_TASK_MEMORY;
        StringBuilder body = new StringBuilder();
        int next = offset;
        while (next < hits.size() && next - offset < PAGE_SIZE) {
            Hit hit = hits.get(next);
            ObjectNode locator = JsonNodeFactory.instance.objectNode().put("version", version)
                    .put("scope", scopeOf(hit.item())).put("topic", hit.item().topic());
            String field = hit.field() + "：";
            String readCall = "\n  " + readTool + "(" + locator + ")\n";
            int room = budget - body.length() - field.length() - readCall.length()
                    - continuation(new Cursor(next + 1, 0), hits.size()).length();
            String snippet = snippet(hit.text());
            if (snippet.length() > room) {
                if (!body.isEmpty()) {
                    break;
                }
                // 小页优先保留可复制的定位和匹配词，从匹配处截取实际放得下的文字。
                int at = hit.text().indexOf(term);
                if (room < Character.charCount(hit.text().codePointAt(at))) {
                    throw new IllegalArgumentException("字符额度无法容纳搜索定位、片段和续读位置");
                }
                int end = at + Math.min(room, hit.text().length() - at);
                if (end < hit.text().length() && Character.isLowSurrogate(hit.text().charAt(end))) {
                    end--;
                }
                snippet = hit.text().substring(at, end).replace('\n', ' ').replace('\r', ' ');
            }
            body.append(field).append(snippet).append(readCall);
            next++;
        }
        return body.append(continuation(new Cursor(next, 0), hits.size())).toString();
    }

    /**
     * 取查询词首次出现处前后的一小段文字，切点不拆开代理对。
     *
     * @param text 命中的原始字段
     * @return 带省略标记的单行片段
     */
    private String snippet(String text) {
        int at = text.indexOf(term);
        int from = text.offsetByCodePoints(at, -Math.min(24, text.codePointCount(0, at)));
        int to = text.offsetByCodePoints(at, Math.min(72, text.codePointCount(at, text.length())));
        return (from > 0 ? "…" : "") + text.substring(from, to).replace('\n', ' ').replace('\r', ' ')
                + (to < text.length() ? "…" : "");
    }

    /**
     * 给出条目唯一定位所用的作用域文本。
     *
     * @param item 已发布条目
     * @return shared 或工作区规范路径
     */
    private static String scopeOf(MemoryItem item) {
        return item.scope().workspace().map(Path::toString).orElse("shared");
    }

    /**
     * 将下一个位置与当前查询一起编码为可复制的工具调用。
     *
     * @param next 第一处未返回的位置
     * @param count 结果总数
     * @return 到末尾时为空，否则为续读行
     */
    private String continuation(Cursor next, int count) {
        if (next.offset() >= count) {
            return "";
        }
        TaskMemoryLookup position = new TaskMemoryLookup(tool, binding, version, scope, term, historical,
                next.offset(), next.charOffset());
        try {
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(position));
            return "\n下一页：" + tool + "(" + JsonNodeFactory.instance.objectNode().put("cursor", token) + ")";
        } catch (IOException unexpected) {
            throw new IllegalStateException("Task 游标序列化失败", unexpected);
        }
    }

    /**
     * 解码回执中的固定查询和位置。
     *
     * @param token 上一页返回的编码
     * @return 版本、绑定、参数与位置
     * @throws IllegalArgumentException 编码或内容无效
     */
    private static TaskMemoryLookup decode(String token) {
        try {
            TaskMemoryLookup saved = JSON.readValue(Base64.getUrlDecoder().decode(token), TaskMemoryLookup.class);
            if (saved == null) {
                throw new IllegalArgumentException("游标为空");
            }
            return saved;
        } catch (IllegalArgumentException | IOException invalid) {
            throw new IllegalArgumentException("Task 续读游标无效，请复制上一页的 cursor", invalid);
        }
    }

    /**
     * 保存每个条目的最高优先级命中字段。
     *
     * @param item 已发布条目
     * @param rank 匹配优先级
     * @param field 命中字段名
     * @param text 字段原文
     */
    private record Hit(MemoryItem item, int rank, String field, String text) {
    }
}
