package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.verifier.VerificationWorkspace.Copy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证启动清扫只删除能够确认归属的正式副本和暂存残留。
 */
class FileSystemVerificationWorkspaceTest {

    /** 每个测试独立的临时目录。 */
    @TempDir
    Path folder;

    /**
     * 已确认归属的正式残留被清理，在途副本、无标记目录和标记不匹配目录保留。
     *
     * @throws Exception 文件操作失败
     */
    @Test
    void removesConfirmedCopiesAndRetainsUnconfirmedOrActiveCopies() throws Exception {
        Path workspace = workspace();
        Path root = folder.resolve("verifications");
        FileSystemVerificationWorkspace copies = new FileSystemVerificationWorkspace(root,
                List.of(folder.resolve("store.db")));
        Copy active = copies.prepare(workspace, "call-active");
        Copy residual = copies.prepare(workspace, "call-residual");
        Path unmarked = Files.createDirectories(root.resolve("unmarked"));
        Path mismatched = Files.createDirectories(root.resolve("mismatched"));
        Files.writeString(mismatched.resolve(FileSystemVerificationWorkspace.MARKER),
                "another-copy\n" + workspace + "\n");

        copies.removeOrphans(Set.of(active.id()));

        assertTrue(Files.isDirectory(active.directory()));
        assertFalse(Files.exists(residual.directory()));
        assertTrue(Files.isDirectory(unmarked));
        assertTrue(Files.isDirectory(mismatched));
    }

    /**
     * 暂存目录只有标记中的副本 ID 与名称前缀一致时才清理。
     *
     * @throws Exception 文件操作失败
     */
    @Test
    void removesOnlyOwnedStagingDirectories() throws Exception {
        Path workspace = workspace();
        Path root = folder.resolve("verifications");
        FileSystemVerificationWorkspace copies = new FileSystemVerificationWorkspace(root,
                List.of(folder.resolve("store.db")));
        Files.createDirectories(root);
        Path owned = Files.createDirectories(root.resolve(".copy-owned.tmp-1"));
        Files.writeString(owned.resolve(FileSystemVerificationWorkspace.MARKER),
                "copy-owned\n" + workspace + "\n");
        Path mismatched = Files.createDirectories(root.resolve(".copy-mismatch.tmp-2"));
        Files.writeString(mismatched.resolve(FileSystemVerificationWorkspace.MARKER),
                "copy-other\n" + workspace + "\n");
        Path unmarked = Files.createDirectories(root.resolve(".copy-unmarked.tmp-3"));

        copies.removeOrphans(Set.of());

        assertFalse(Files.exists(owned));
        assertTrue(Files.isDirectory(mismatched));
        assertTrue(Files.isDirectory(unmarked));
    }

    /**
     * 创建含普通文件的测试 Workspace。
     *
     * @return Workspace 路径
     * @throws Exception 文件操作失败
     */
    private Path workspace() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Files.writeString(workspace.resolve("notes.txt"), "hello\n");
        return workspace;
    }
}
