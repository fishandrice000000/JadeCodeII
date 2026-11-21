package com.jadecode.harness.verifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在 Workspace 之外的持久根目录中复制完整可写验收副本。
 * 副本保留符号链接、文件属性、未提交改动、`.git` 和已有构建产物；调用方显式排除 Harness 数据库及附属文件。
 * 每个副本目录写入归属标记，清理和残留清扫只删除标记与副本 ID 一致的目录。
 * 同一提交动作的准备和清理按副本 ID 串行，受理前中断留下的不完整目录会先删除再重新复制。
 */
public final class FileSystemVerificationWorkspace implements VerificationWorkspace {

    /** 副本目录内的归属标记文件名。 */
    static final String MARKER = ".jadecode-verification-copy";

    /** 副本根目录。 */
    private final Path root;

    /** 复制时排除的绝对路径，包括 Harness 数据库及附属文件。 */
    private final List<Path> excluded;

    /** 同一副本 ID 的准备与清理监视器。 */
    private final ConcurrentHashMap<String, Object> monitors = new ConcurrentHashMap<>();

    /** 暂存目录使用的进程内随机前缀，避免并发复制互相覆盖。 */
    private final String stagingPrefix = UUID.randomUUID().toString();

    /**
     * 创建文件系统副本工作区。
     *
     * @param root 存放验收副本的持久根目录，必须位于 Workspace 之外
     * @param excluded 复制时排除的绝对路径
     */
    public FileSystemVerificationWorkspace(Path root, List<Path> excluded) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        Objects.requireNonNull(excluded, "excluded");
        List<Path> paths = new ArrayList<>();
        for (Path path : excluded) {
            paths.add(path.toAbsolutePath().normalize());
        }
        this.excluded = List.copyOf(paths);
    }

    /**
     * 从当前 Workspace 准备完整副本。已有同提交动作的残留目录先删除，再重新复制。
     *
     * @param workspace Executor 当前使用的原 Workspace
     * @param submissionToolCallId 尚未受理的提交验收动作 ID
     * @return 已准备就绪的副本标识和路径
     * @throws IOException 无法清理残留副本或完整复制工作目录
     * @throws InterruptedException 复制期间执行线程被中断
     */
    @Override
    public Copy prepare(Path workspace, String submissionToolCallId) throws IOException, InterruptedException {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(submissionToolCallId, "submissionToolCallId");
        Path source = workspace.toAbsolutePath().normalize();
        if (!Files.isDirectory(source)) {
            throw new IOException("Workspace 不是目录: " + source);
        }
        if (root.startsWith(source)) {
            throw new IllegalArgumentException("验收副本根必须位于 Workspace 之外: " + root);
        }
        String copyId = copyIdFor(submissionToolCallId);
        synchronized (monitor(copyId)) {
            Files.createDirectories(root);
            Path target = root.resolve(copyId);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                removeOwnedCopy(target, copyId);
            }
            Path staging = root.resolve("." + copyId + ".tmp-" + stagingPrefix + "-" + UUID.randomUUID());
            try {
                Files.createDirectories(staging);
                writeMarker(staging, copyId, source);
                copyTree(source, staging);
                moveIntoPlace(staging, target);
            } catch (IOException | RuntimeException failure) {
                deleteRecursively(staging);
                throw failure;
            } catch (InterruptedException interrupted) {
                deleteRecursively(staging);
                throw interrupted;
            }
            return new Copy(copyId, target);
        }
    }

    /**
     * 删除已经登记归属的验收副本。目录不存在时视为已经清理。
     *
     * @param copy 待清理的已登记副本
     * @throws IOException 无法确认副本归属或移除副本
     * @throws InterruptedException 清理期间执行线程被中断
     */
    @Override
    public void remove(Copy copy) throws IOException, InterruptedException {
        Objects.requireNonNull(copy, "copy");
        Path directory = copy.directory().toAbsolutePath().normalize();
        if (!directory.startsWith(root)) {
            throw new IOException("副本目录不在验收根内: " + directory);
        }
        synchronized (monitor(copy.id())) {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            removeOwnedCopy(directory, copy.id());
        }
    }

    /**
     * 清扫副本根下不属于在途验收的残留目录。
     * 只删除带归属标记的目录和本实例留下的暂存目录，无法确认归属的目录保持原样。
     *
     * @param retainedCopyIds 当前在途验收仍需保留的副本 ID
     * @throws IOException 无法列出或删除残留目录
     * @throws InterruptedException 清理期间执行线程被中断
     */
    @Override
    public void removeOrphans(Set<String> retainedCopyIds) throws IOException, InterruptedException {
        Objects.requireNonNull(retainedCopyIds, "retainedCopyIds");
        if (!Files.isDirectory(root)) {
            return;
        }
        try (var children = Files.list(root)) {
            for (Path child : children.toList()) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = child.getFileName().toString();
                boolean staging = name.startsWith(".") && name.contains(".tmp-");
                Optional<String> owner = markerOwner(child);
                if (owner.isEmpty()) {
                    continue;
                }
                if (staging) {
                    // 暂存目录以 .<copyId>.tmp- 命名，只有标记内容与名称归属一致时才清理
                    if (name.startsWith("." + owner.orElseThrow() + ".tmp-")) {
                        removeOwnedCopy(child, owner.orElseThrow());
                    }
                    continue;
                }
                if (retainedCopyIds.contains(name)) {
                    continue;
                }
                // 正式副本复用既有归属校验，标记内容必须与目录名对应的副本 ID 一致
                if (name.equals(owner.orElseThrow())) {
                    removeOwnedCopy(child, name);
                }
            }
        }
    }

    /**
     * 把归属标记写入副本或暂存目录。
     *
     * @param directory 目标目录
     * @param copyId 副本 ID
     * @param source 原 Workspace
     * @throws IOException 无法写入标记
     */
    private static void writeMarker(Path directory, String copyId, Path source) throws IOException {
        Files.writeString(directory.resolve(MARKER), copyId + "\n" + source + "\n", StandardCharsets.UTF_8);
    }

    /**
     * 读取目录归属标记的第一行。标记缺失或无法读取时返回空值，由清扫跳过该目录。
     *
     * @param directory 待检查目录
     * @return 标记中的副本 ID，无法确认时为空
     */
    private static Optional<String> markerOwner(Path directory) {
        Path marker = directory.resolve(MARKER);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Files.readString(marker, StandardCharsets.UTF_8).lines().findFirst()
                    .filter(owner -> !owner.isBlank());
        } catch (IOException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * 生成提交动作对应的稳定副本 ID。动作 ID 中不适合路径的字符会替换，并附加摘要避免碰撞。
     *
     * @param submissionToolCallId 提交验收动作 ID
     * @return 稳定副本 ID
     */
    public static String copyIdFor(String submissionToolCallId) {
        Objects.requireNonNull(submissionToolCallId, "submissionToolCallId");
        String safe = submissionToolCallId.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.length() > 72) {
            safe = safe.substring(0, 72);
        }
        return "copy-" + safe + "-" + digest(submissionToolCallId).substring(0, 10);
    }

    /**
     * 取得副本 ID 的独占监视器。
     *
     * @param copyId 副本 ID
     * @return 用于同步准备和清理的监视器
     */
    private Object monitor(String copyId) {
        return monitors.computeIfAbsent(copyId, ignored -> new Object());
    }

    /**
     * 把工作目录复制到暂存目录，跳过调用方显式排除的路径和归属标记。
     *
     * @param source 原 Workspace
     * @param staging 暂存目录
     * @throws IOException 复制失败
     * @throws InterruptedException 复制期间线程被中断
     */
    private void copyTree(Path source, Path staging) throws IOException, InterruptedException {
        Files.createDirectories(staging);
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                        throws IOException {
                    checkInterrupted();
                    if (!directory.equals(source) && isExcluded(directory)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path relative = source.relativize(directory);
                    Files.createDirectories(staging.resolve(relative));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    checkInterrupted();
                    if (isExcluded(file) || MARKER.equals(file.getFileName().toString())) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path target = staging.resolve(source.relativize(file));
                    if (Files.isSymbolicLink(file)) {
                        Files.createSymbolicLink(target, Files.readSymbolicLink(file));
                    } else if (attributes.isRegularFile()) {
                        try {
                            Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                        } catch (UnsupportedOperationException unsupported) {
                            Files.copy(file, target, LinkOption.NOFOLLOW_LINKS);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    throw failure;
                }
            });
        } catch (CopyInterrupted interrupted) {
            throw new InterruptedException("验收副本复制被中断");
        }
    }

    /**
     * 判断路径是否属于显式排除范围。
     *
     * @param path 待检查的绝对路径
     * @return 与任一排除路径相同或位于其下时为 true
     */
    private boolean isExcluded(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        for (Path excludedPath : excluded) {
            if (normalized.equals(excludedPath) || normalized.startsWith(excludedPath)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把暂存目录移动到最终位置。
     *
     * @param staging 暂存目录
     * @param target 最终目录
     * @throws IOException 移动失败
     */
    private static void moveIntoPlace(Path staging, Path target) throws IOException {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(staging, target);
        }
    }

    /**
     * 核对归属标记后删除副本目录。
     *
     * @param directory 待删除目录
     * @param copyId 期望的副本 ID
     * @throws IOException 无法确认归属或删除失败
     * @throws InterruptedException 删除期间线程被中断
     */
    private static void removeOwnedCopy(Path directory, String copyId) throws IOException, InterruptedException {
        Path marker = directory.resolve(MARKER);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("无法确认副本归属，缺少标记: " + directory);
        }
        String owner = Files.readString(marker, StandardCharsets.UTF_8).lines().findFirst().orElse("");
        if (!owner.equals(copyId)) {
            throw new IOException("副本归属标记不匹配: " + directory);
        }
        deleteRecursively(directory);
    }

    /**
     * 递归删除目录或文件，不跟随符号链接。
     *
     * @param path 待删除路径
     * @throws IOException 删除失败
     * @throws InterruptedException 删除期间线程被中断
     */
    private static void deleteRecursively(Path path) throws IOException, InterruptedException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path);
            return;
        }
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    checkInterrupted();
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    checkInterrupted();
                    if (failure != null) {
                        throw failure;
                    }
                    Files.deleteIfExists(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (CopyInterrupted interrupted) {
            throw new InterruptedException("验收副本清理被中断");
        }
    }

    /**
     * 把线程中断转换为可中断的复制失败。
     *
     * @throws IOException 当前线程已被中断
     */
    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CopyInterrupted();
        }
    }

    /**
     * 表示复制或清理线程已被中断的内部控制异常，由外层转换为可中断失败。
     */
    private static final class CopyInterrupted extends RuntimeException {

        /**
         * 创建中断标记。
         */
        private CopyInterrupted() {
            super("验收副本操作被中断", null, false, false);
        }
    }

    /**
     * 计算文本的 SHA-256 十六进制摘要。
     *
     * @param value 待摘要文本
     * @return 十六进制摘要
     */
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("运行环境缺少 SHA-256 算法", impossible);
        }
    }
}
