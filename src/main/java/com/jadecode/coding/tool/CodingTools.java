package com.jadecode.coding.tool;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.tool.ToolRecovery;
import com.jadecode.harness.tool.ToolTimeoutPolicy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 提供 Coding 工具的模型定义、参数契约和恢复所需的文件核对。
 * Runtime 通过 Sandbox 把原调用交给 Worker 执行。
 * 文件读取和搜索可安全重试，单文件写入按原调用的预期内容核对，Shell 按显式安全清单判定。
 */
public interface CodingTools extends ToolRecovery, ToolTimeoutPolicy {

    /**
     * 返回模型可调用的文件读取、搜索、单文件写入和 Shell 工具定义。
     * 定义中的名称和参数结构与 Worker 及 {@link #parseArguments(ToolCallBlock)} 的输入契约一致。
     *
     * @return 工具名、用途和参数 JSON Schema
     */
    List<ModelInput.ToolDefinition> definitions();

    /**
     * 根据工具名读取参数对象中的字段，转换为授权及恢复所用的结构化请求。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 工具对应的参数记录
     * @throws IllegalArgumentException 工具名未知，参数形状错误，或文件写入提供了相互冲突的前置条件
     */
    Arguments parseArguments(ToolCallBlock block);

    /**
     * 读取目标普通文件实际字节的 SHA-256 摘要。用于恢复核对时，由调用方先确认旧执行停止。
     * 路径解析以指定的工作目录为根，目标及其父目录均按禁止经过符号链接的写入路径规则核验。
     *
     * @param workingDirectory 原调用工作目录，验收时为该次验收副本
     * @param relativePath 结构化写入所声明的相对路径
     * @return 实际内容的 SHA-256 十六进制摘要，确认目标不存在时为空
     * @throws IllegalArgumentException 路径为空、是绝对路径或指向工作目录范围之外
     * @throws IOException 无法核对该目标，例如路径经过符号链接、目标不是普通文件或读取失败
     * @throws InterruptedException 读取期间执行线程被中断
     */
    Optional<String> readFileDigest(Path workingDirectory, String relativePath)
            throws IOException, InterruptedException;

    /** 表示 Coding 工具的结构化参数。每次模型请求可使用的工具以实际装配的目录为准。 */
    sealed interface Arguments permits ReadFile, SearchFiles, Grep, WriteFile, EditFile, Shell {
    }

    /**
     * {@code read_file} 的参数。Worker 读取指定文件的文本内容。
     *
     * @param path 相对于当前工作目录的文件路径
     */
    record ReadFile(String path) implements Arguments {
    }

    /**
     * {@code search_files} 的参数。Worker 在指定范围内查找匹配的文件内容。
     *
     * @param query 要搜索的文本
     * @param path 相对于当前工作目录的搜索范围，空值表示工作目录
     */
    record SearchFiles(String query, Optional<String> path) implements Arguments {
    }

    /**
     * 描述 grep 的搜索条件。匹配行附带相对路径和行号，前后文另行标识。
     * 达到匹配数或回执字符额度时提示缩小范围或用 read_file 查看对应行。
     * 有效范围内零匹配返回成功，路径或表达式无效时返回参数错误。
     *
     * @param pattern 正则表达式，literal 为真时按字面文本匹配
     * @param path 相对文件或目录，缺省使用工作目录
     * @param glob 文件过滤模式，缺省包含搜索范围内所有符合读取规则的文件
     * @param literal 是否按字面文本搜索
     * @param context 每个匹配前后附带的行数，缺省为零
     * @param limit 匹配行数上限，缺省为二百
     */
    record Grep(String pattern, Optional<String> path, Optional<String> glob, boolean literal, int context,
            int limit) implements Arguments {
    }

    /**
     * 描述一次针对单个普通文件的精确编辑。每段原文在同一编辑前版本中须恰好出现一次，
     * 各段互不重叠。先检查全部替换，再一次写回；定位失败时返回冲突并保留原文件。
     *
     * @param path 当前工作目录内目标普通文件的相对路径
     * @param edits 按模型声明顺序排列的一组替换，至少有一项
     */
    record EditFile(String path, List<Replacement> edits) implements Arguments {

        /**
         * 固定本次调用声明的替换列表。
         *
         * @param path 目标文件相对路径
         * @param edits 单文件替换列表
         * @throws IllegalArgumentException 替换列表为空
         */
        public EditFile {
            edits = List.copyOf(edits);
            if (edits.isEmpty()) {
                throw new IllegalArgumentException("edit_file 至少需要一项替换");
            }
        }
    }

    /**
     * 描述针对编辑前原文的一处替换。定位时保留空白和换行，空的新文本表示删除。
     *
     * @param oldText 用于唯一定位的非空原文
     * @param newText 替换后的完整文本
     */
    record Replacement(String oldText, String newText) {
    }

    /**
     * {@code write_file} 的参数。Worker 检查工作目录内的相对路径、目标及父目录，
     * 然后根据前置条件创建或覆盖一个普通文件。条件不符时返回冲突，保留原内容。
     * 参数 JSON 允许通过 {@code expectedContent} 或 {@code expectedSha256} 声明覆盖条件，两者均缺省时请求创建。
     *
     * @param path 工作目录内的相对路径，目标及父目录均须避开符号链接
     * @param content 写入目标文件的新内容，以 UTF-8 编码
     * @param precondition 目标缺失、旧内容匹配或旧摘要匹配
     */
    record WriteFile(String path, String content, WritePrecondition precondition) implements Arguments {
    }

    /**
     * {@code shell} 的参数。Worker 在已授权的 Sandbox 中执行命令，输出保留退出码、标准输出和标准错误。
     * 常规环境断网；声明非空 networkTargets 的调用申请受控联网，授权后在临时联网环境执行。
     * 显式声明的 timeout 只替换本次调用的等待时限，其余工具继续使用运行配置的默认时限。
     *
     * @param command 提交给工作环境 Shell 的命令正文
     * @param networkTargets 该调用申请访问的联网目标，缺省或空列表表示离线执行
     * @param timeout 原调用显式声明的等待上限，省略时为空并沿用默认时限
     */
    record Shell(String command, List<String> networkTargets, Optional<Duration> timeout) implements Arguments {

        /**
         * 保存 Shell 调用的命令正文、联网目标和可选的显式时限。
         *
         * @param command 提交给工作环境 Shell 的命令正文
         * @param networkTargets 该调用申请访问的联网目标，缺省或空列表表示离线执行
         * @param timeout 原调用显式声明的等待上限，省略时为空
         * @throws IllegalArgumentException 联网目标为 null，或显式时限不是正数
         */
        public Shell {
            Objects.requireNonNull(command, "command");
            Objects.requireNonNull(networkTargets, "networkTargets");
            Objects.requireNonNull(timeout, "timeout");
            networkTargets = List.copyOf(networkTargets);
            if (timeout.isPresent() && (timeout.orElseThrow().isZero() || timeout.orElseThrow().isNegative())) {
                throw new IllegalArgumentException("Shell 显式时限必须为正数");
            }
        }

    }

    /** 描述结构化单文件写入执行前必须满足的目标状态。 */
    sealed interface WritePrecondition permits TargetAbsent, ExpectedContent, ExpectedDigest {
    }

    /** 当目标路径尚不存在时允许创建文件。 */
    record TargetAbsent() implements WritePrecondition {
    }

    /**
     * 当目标是普通文件且现有字节符合声明的内容时允许覆盖。
     *
     * @param content 现有文件须匹配的旧内容，以 UTF-8 编码
     */
    record ExpectedContent(String content) implements WritePrecondition {
    }

    /**
     * 当目标是普通文件且现有字节的 SHA-256 摘要匹配时允许覆盖。
     *
     * @param sha256 现有文件须匹配的十六进制 SHA-256 摘要
     */
    record ExpectedDigest(String sha256) implements WritePrecondition {
    }
}
