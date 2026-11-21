package com.jadecode.coding.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.ToolResult;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 首版 Coding 工具的模型定义、参数契约、恢复策略与文件核对。
 * 工具名和参数结构与沙箱 Worker 的输入契约一致：read_file 与 search_files 可安全重试，
 * write_file 按原调用声明的新内容核对，shell 只对显式安全清单内的单条只读命令允许自动重试，
 * 声明联网目标的 shell 一律按结果不可自动重试处理。
 * 文件核对在宿主机上进行，路径以工作目录为根按相对路径解析并核验符号链接。
 */
public final class StandardCodingTools implements CodingTools {

    /** 构造工具 Schema 使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** shell 允许自动重试的只读命令首词清单，清单外命令按副作用不明的恢复规则处理。 */
    private static final Set<String> SAFE_SHELL_COMMANDS = Set.of("cat", "ls", "head", "tail", "grep", "find", "wc",
            "sha256sum", "stat", "pwd", "echo", "sort", "uniq", "diff", "file", "du", "date", "which");

    /** shell 中出现管道、重定向、命令串接、替换或换行时不允许自动重试。 */
    private static final Pattern SHELL_OPERATORS = Pattern.compile("[;&|<>`$(\\)\r\n]");

    /** 未显式配置时允许的 Shell 单次最长时限（秒），接线时按应用配置校准。 */
    public static final int DEFAULT_MAX_SHELL_TIMEOUT_SECONDS = 3600;

    /** 与实例上限无关的三个工具定义，名称和参数结构与 Worker 的输入契约一致。 */
    private static final List<ModelInput.ToolDefinition> FIXED_DEFINITIONS = List.of(
            new ModelInput.ToolDefinition("read_file", "读取工作目录内一个文本文件的完整内容",
                    schema(descriptions("path", "要读取的文件相对路径"), List.of("path"))),
            new ModelInput.ToolDefinition("search_files", "在指定范围内查找匹配的文件内容，返回「路径:行号:正文」",
                    schema(descriptions("query", "要搜索的文本", "path", "可选的搜索范围相对路径，缺省为整个工作目录"),
                            List.of("query"))),
            new ModelInput.ToolDefinition("write_file",
                    "按前置条件创建或覆盖工作目录内的普通文件。无前置条件时要求目标不存在，"
                            + "声明 expectedContent 或 expectedSha256 时要求现有内容匹配，不符返回冲突",
                    schema(descriptions("path", "工作目录内的相对路径", "content", "写入目标文件的新内容，UTF-8 编码",
                            "expectedContent", "覆盖条件：现有文件须匹配的旧内容", "expectedSha256",
                            "覆盖条件：现有字节的 SHA-256 摘要"), List.of("path", "content"))));

    /** 该工具集允许的 Shell 单次最长时限（秒）。 */
    private final int maxShellTimeoutSeconds;

    /** 按实例上限生成的四个工具定义，Shell 的 Schema 声明 timeoutSeconds 的取值范围。 */
    private final List<ModelInput.ToolDefinition> definitions;

    /**
     * 创建使用默认 Shell 限时上限的 Coding 工具集。
     */
    public StandardCodingTools() {
        this(DEFAULT_MAX_SHELL_TIMEOUT_SECONDS);
    }

    /**
     * 创建 Coding 工具集。恢复策略与核对无状态，可由多个角色共用。
     *
     * @param maxShellTimeoutSeconds Shell 单次显式时限允许的最大秒数，含该上限
     * @throws IllegalArgumentException 上限小于一
     */
    public StandardCodingTools(int maxShellTimeoutSeconds) {
        if (maxShellTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Shell 限时上限必须为正数");
        }
        this.maxShellTimeoutSeconds = maxShellTimeoutSeconds;
        List<ModelInput.ToolDefinition> tools = new ArrayList<>(FIXED_DEFINITIONS);
        tools.add(new ModelInput.ToolDefinition("shell",
                "在工作环境内执行一条 Shell 命令，正文保留退出码与输出。缺省或不声明 networkTargets 时"
                        + "在断网环境执行；声明非空 networkTargets 时申请受控联网，批准后在临时联网环境执行。"
                        + "可用 timeoutSeconds 为本次调用单独指定等待上限",
                shellSchema(maxShellTimeoutSeconds)));
        this.definitions = List.copyOf(tools);
    }

    /**
     * 返回模型可调用的工具定义。
     *
     * @return 工具名、用途和参数 JSON Schema
     */
    @Override
    public List<ModelInput.ToolDefinition> definitions() {
        return definitions;
    }

    /**
     * 读取 Shell 调用显式声明的执行时限，并按当前上限校验。其他工具不支持显式时限。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 显式声明的等待上限，未声明或工具不适用时为空
     * @throws IllegalArgumentException Shell 参数不符合工具契约，或超出当前配置的上限
     */
    @Override
    public Optional<Duration> explicitTimeout(ToolCallBlock block) {
        Objects.requireNonNull(block, "block");
        if (!"shell".equals(block.name())) {
            return Optional.empty();
        }
        return ((Shell) parseArguments(block)).timeout();
    }

    /**
     * 读取已启动调用在参数中保存的显式时限，不再按当前上限校验。
     * 该调用首次启动前已经过校验；重启后下调上限时仍按原值重放。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 已持久化的等待上限，未声明、工具不适用或数值不合法时为空
     */
    @Override
    public Optional<Duration> persistedTimeout(ToolCallBlock block) {
        Objects.requireNonNull(block, "block");
        if (!"shell".equals(block.name())) {
            return Optional.empty();
        }
        JsonNode value = block.arguments().get("timeoutSeconds");
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            return Optional.empty();
        }
        long seconds = value.asLong();
        return seconds >= 1 ? Optional.of(Duration.ofSeconds(seconds)) : Optional.empty();
    }

    /**
     * 根据工具名读取参数对象中的字段，转换为授权及恢复所用的结构化请求。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 工具对应的参数记录
     * @throws IllegalArgumentException 工具名未知、参数形状错误，或文件写入提供了相互冲突的前置条件
     */
    @Override
    public Arguments parseArguments(ToolCallBlock block) {
        Objects.requireNonNull(block, "block");
        ObjectNode arguments = block.arguments();
        switch (block.name()) {
            case "read_file":
                return new ReadFile(requireText(arguments, "read_file", "path"));
            case "search_files":
                return new SearchFiles(requireText(arguments, "search_files", "query"),
                        optionalText(arguments, "path"));
            case "write_file":
                String path = requireText(arguments, "write_file", "path");
                String content = requireText(arguments, "write_file", "content");
                Optional<String> expectedContent = optionalText(arguments, "expectedContent");
                Optional<String> expectedSha256 = optionalText(arguments, "expectedSha256");
                if (expectedContent.isPresent() && expectedSha256.isPresent()) {
                    throw new IllegalArgumentException("expectedContent 与 expectedSha256 不能同时声明");
                }
                WritePrecondition precondition;
                if (expectedContent.isPresent()) {
                    precondition = new ExpectedContent(expectedContent.get());
                } else if (expectedSha256.isPresent()) {
                    precondition = new ExpectedDigest(expectedSha256.get());
                } else {
                    precondition = new TargetAbsent();
                }
                return new WriteFile(path, content, precondition);
            case "shell":
                String command = requireText(arguments, "shell", "command");
                if (command.isBlank()) {
                    throw new IllegalArgumentException("shell 命令不能为空白");
                }
                return new Shell(command, optionalStringArray(arguments, "networkTargets"),
                        optionalTimeoutSeconds(arguments));
            default:
                throw new IllegalArgumentException("未知工具: " + block.name());
        }
    }

    /**
     * 根据工具名和已持久化参数确定恢复策略：读取与搜索可安全重试，单文件写入按声明内容核对，
     * shell 仅对安全清单内的单条只读命令允许自动重试，其余按副作用不明处理。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 调用的恢复策略
     */
    @Override
    public RetryPolicy retryPolicy(ToolCallBlock block) {
        Objects.requireNonNull(block, "block");
        switch (block.name()) {
            case "read_file":
            case "search_files":
                return RetryPolicy.SAFE_RETRY;
            case "write_file":
                return RetryPolicy.RECONCILE;
            case "shell":
                JsonNode command = block.arguments().get("command");
                if (command == null || !command.isTextual()) {
                    return RetryPolicy.NO_AUTO_RETRY;
                }
                JsonNode targets = block.arguments().get("networkTargets");
                boolean networked = targets != null && !targets.isNull()
                        && (!targets.isArray() || !targets.isEmpty());
                if (networked) {
                    return RetryPolicy.NO_AUTO_RETRY;
                }
                return safeToRetry(command.asText()) ? RetryPolicy.SAFE_RETRY : RetryPolicy.NO_AUTO_RETRY;
            default:
                return RetryPolicy.NO_AUTO_RETRY;
        }
    }

    /**
     * 核对原调用的预期效果：单文件写入比较目标实际字节与原调用声明的新内容，
     * 摘要一致时返回带核对依据的结果，目标缺失或内容不符时为空。其余工具无可核对效果，返回空。
     *
     * @param toolCallId 已有启动记录且缺少最终结果的原调用 ID
     * @param block 根据该调用的持久引用读取的原始调用块
     * @param workingDirectory 原调用使用的宿主机工作目录，验收时为该次验收副本
     * @return 关联原调用且来源为核对的工具结果，证据不足时为空
     * @throws IOException 无法读取核对所需的状态
     */
    @Override
    public Optional<ToolResult> reconcile(String toolCallId, ToolCallBlock block, Path workingDirectory)
            throws IOException {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        if (!"write_file".equals(block.name())) {
            return Optional.empty();
        }
        WriteFile write = (WriteFile) parseArguments(block);
        Optional<String> actual = readFileDigest(workingDirectory, write.path());
        if (actual.isEmpty()) {
            return Optional.empty();
        }
        String expected = sha256Hex(write.content().getBytes(StandardCharsets.UTF_8));
        if (!expected.equalsIgnoreCase(actual.get())) {
            return Optional.empty();
        }
        return Optional.of(new ToolResult(toolCallId, ToolResult.Status.SUCCESS, "写入已核对。",
                ToolResult.Source.RECONCILIATION, Optional.of("目标字节与原调用声明的新内容一致，摘要 " + expected)));
    }

    /**
     * 读取目标普通文件实际字节的 SHA-256 摘要。目标及其父目录按禁止经过符号链接的规则核验，
     * 确认目标不存在时返回空。
     *
     * @param workingDirectory 原调用工作目录，验收时为该次验收副本
     * @param relativePath 结构化写入所声明的相对路径
     * @return 实际内容的 SHA-256 十六进制摘要，确认目标不存在时为空
     * @throws IllegalArgumentException 路径为空、是绝对路径或指向工作目录范围之外
     * @throws IOException 路径经过符号链接、目标不是普通文件或读取失败
     */
    @Override
    public Optional<String> readFileDigest(Path workingDirectory, String relativePath) throws IOException {
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Path target = resolveTarget(workingDirectory, relativePath);
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        } catch (IOException unreadable) {
            throw new IOException("无法核验目标状态: " + relativePath, unreadable);
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("目标不是普通文件: " + relativePath);
        }
        try (InputStream input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            return Optional.of(HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("运行环境缺少 SHA-256 算法", impossible);
        }
    }

    /**
     * 判断一条 shell 命令是否属于可自动重试的安全清单：不含命令串接、管道、重定向、
     * 替换或换行，且首词在只读命令清单内。
     *
     * @param command 原调用声明的命令正文
     * @return 满足全部保守条件时为 true
     */
    private static boolean safeToRetry(String command) {
        String trimmed = command.trim();
        if (SHELL_OPERATORS.matcher(trimmed).find()) {
            return false;
        }
        String first = trimmed.split("\\s+", 2)[0];
        return SAFE_SHELL_COMMANDS.contains(first);
    }

    /**
     * 把相对路径解析到工作目录下并逐段核验符号链接。
     *
     * @param workingDirectory 工作目录
     * @param relativePath 结构化写入声明的相对路径
     * @return 解析后的绝对目标路径
     * @throws IllegalArgumentException 路径为空、是绝对路径或指向工作目录范围之外
     * @throws IOException 已存在的路径组件经过符号链接或无法核验
     */
    private static Path resolveTarget(Path workingDirectory, String relativePath) throws IOException {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("路径为空");
        }
        Path cleaned = Path.of(relativePath).normalize();
        if (cleaned.isAbsolute() || cleaned.startsWith("..")) {
            throw new IllegalArgumentException("路径必须是工作目录内的相对路径: " + relativePath);
        }
        Path current = workingDirectory;
        for (int index = 0; index < cleaned.getNameCount(); index++) {
            current = current.resolve(cleaned.getName(index));
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                // 尚不存在的尾部组件由写入方创建，继续核验其余父级。
                continue;
            } catch (IOException unreadable) {
                throw new IOException("无法核验路径组件: " + cleaned.getName(index), unreadable);
            }
            if (attributes.isSymbolicLink()) {
                throw new IOException("路径经过符号链接: " + cleaned.getName(index));
            }
        }
        return workingDirectory.resolve(cleaned);
    }

    /**
     * 读取必填的字符串参数字段。
     *
     * @param arguments 原调用块中的参数对象
     * @param tool 工具名，用于错误信息
     * @param field 字段名
     * @return 字段文本
     * @throws IllegalArgumentException 字段缺失或不是字符串
     */
    private static String requireText(ObjectNode arguments, String tool, String field) {
        JsonNode node = arguments.get(field);
        if (node == null || !node.isTextual()) {
            throw new IllegalArgumentException(tool + " 需要 string 类型的 " + field + " 参数");
        }
        return node.asText();
    }

    /**
     * 读取可选的字符串参数字段。
     *
     * @param arguments 原调用块中的参数对象
     * @param field 字段名
     * @return 字段文本，缺失时为空
     * @throws IllegalArgumentException 字段存在但不是字符串
     */
    private static Optional<String> optionalText(ObjectNode arguments, String field) {
        JsonNode node = arguments.get(field);
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException(field + " 参数必须是 string 类型");
        }
        return Optional.of(node.asText());
    }

    /**
     * 以「名称、说明」成对参数构造保持声明顺序的参数说明映射。
     *
     * @param pairs 交替排列的参数名与说明
     * @return 有序映射
     * @throws IllegalArgumentException 参数数量不是成对的
     */
    private static LinkedHashMap<String, String> descriptions(String... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("参数说明必须成对提供");
        }
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put(pairs[index], pairs[index + 1]);
        }
        return map;
    }

    /**
     * 构造 shell 工具的参数 Schema，命令为必填，联网目标为可选的字符串数组。
     *
     * @return 完整的 Schema 对象
     */
    private ObjectNode shellSchema(int maxTimeoutSeconds) {
        ObjectNode root = schema(descriptions("command", "提交给 Shell 的命令正文"), List.of("command"));
        ObjectNode properties = (ObjectNode) root.get("properties");
        ObjectNode targets = NODES.objectNode();
        targets.put("type", "array");
        targets.set("items", property("允许访问的联网目标，例如主机或主机:端口"));
        targets.put("description", "可选的联网目标列表，非空时申请受控联网并逐次审批");
        properties.set("networkTargets", targets);
        ObjectNode timeout = NODES.objectNode();
        timeout.put("type", "integer");
        timeout.put("minimum", 1);
        timeout.put("maximum", maxTimeoutSeconds);
        timeout.put("description", "可选：本次调用等待执行结束的最大秒数，1 到 " + maxTimeoutSeconds
                + "；缺省使用运行配置的默认时限");
        properties.set("timeoutSeconds", timeout);
        return root;
    }

    /**
     * 读取可选的 Shell 显式时限参数。字段缺失时返回空值，字段存在时必须是区间内的整数。
     *
     * @param arguments 原调用块中的参数对象
     * @return 显式声明的等待上限，字段缺失时为空
     * @throws IllegalArgumentException 字段为 null、不是整数、小于一或超过实例上限
     */
    private Optional<Duration> optionalTimeoutSeconds(ObjectNode arguments) {
        JsonNode value = arguments.get("timeoutSeconds");
        if (value == null) {
            return Optional.empty();
        }
        if (value.isNull() || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalArgumentException(
                    "timeoutSeconds 必须是 1 到 " + maxShellTimeoutSeconds + " 之间的整数");
        }
        long seconds = value.asLong();
        if (seconds < 1 || seconds > maxShellTimeoutSeconds) {
            throw new IllegalArgumentException(
                    "timeoutSeconds 必须在 1 到 " + maxShellTimeoutSeconds + " 秒之间，收到: " + seconds);
        }
        return Optional.of(Duration.ofSeconds(seconds));
    }

    /**
     * 读取可选的字符串数组参数字段，字段缺失或为空数组时返回空列表。
     *
     * @param arguments 原调用块中的参数对象
     * @param field 字段名
     * @return 目标列表，缺失时为空列表
     * @throws IllegalArgumentException 字段存在但不是字符串数组，或含有非字符串元素
     */
    private static List<String> optionalStringArray(ObjectNode arguments, String field) {
        JsonNode node = arguments.get(field);
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException(field + " 参数必须是 string 数组类型");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new IllegalArgumentException(field + " 参数的元素必须是 string 类型");
            }
            values.add(item.asText());
        }
        return List.copyOf(values);
    }

    /**
     * 按参数说明构造工具参数 JSON Schema。
     *
     * @param descriptions 各参数名到说明的映射，保持声明顺序
     * @param required 必填参数名列表
     * @return 完整的 Schema 对象
     */
    private static ObjectNode schema(LinkedHashMap<String, String> descriptions, List<String> required) {
        ObjectNode properties = NODES.objectNode();
        for (Map.Entry<String, String> description : descriptions.entrySet()) {
            properties.set(description.getKey(), property(description.getValue()));
        }
        ObjectNode root = NODES.objectNode();
        root.put("type", "object");
        root.set("properties", properties);
        ArrayNode requiredNames = NODES.arrayNode();
        for (String name : required) {
            requiredNames.add(name);
        }
        root.set("required", requiredNames);
        return root;
    }

    /**
     * 构造一个字符串参数的属性对象。
     *
     * @param description 参数说明
     * @return 属性对象
     */
    private static ObjectNode property(String description) {
        ObjectNode node = NODES.objectNode();
        node.put("type", "string");
        node.put("description", description);
        return node;
    }

    /**
     * 计算字节的十六进制 SHA-256 摘要。
     *
     * @param data 待摘要的字节
     * @return 十六进制摘要
     */
    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("运行环境缺少 SHA-256 算法", impossible);
        }
    }
}
