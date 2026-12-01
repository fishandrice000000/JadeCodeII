package com.jadecode.harness.verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        Copy active = copies.location("reply-active");
        Copy residual = copies.location("reply-residual");
        String digest = copies.contentDigest(workspace);
        assertTrue(copies.prepare(workspace, active, digest));
        assertTrue(copies.prepare(workspace, residual, digest));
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
     * 已发布的完整副本可按原摘要复用。未发布时内容变更会拒绝当前复制，旧候选不会指向新内容。
     *
     * @throws Exception 文件、摘要或复制操作失败
     */
    @Test
    void resumesPublishedCopyAndDetectsChangedBytesBeforePublication() throws Exception {
        Path workspace = workspace();
        Path database = workspace.resolve("store.db");
        Files.writeString(database, "数据库原状态");
        FileSystemVerificationWorkspace copies = new FileSystemVerificationWorkspace(folder.resolve("copies"),
                List.of(database));
        Copy published = copies.location("final-one");
        String digest = copies.contentDigest(workspace);
        Files.writeString(database, "改变排除在外的数据库");
        assertEquals(digest, copies.contentDigest(workspace));
        assertTrue(copies.prepare(workspace, published, digest));
        assertFalse(Files.exists(published.directory().resolve("store.db")));
        assertEquals(digest, copies.contentDigest(published.directory()));

        Files.writeString(workspace.resolve("notes.txt"), "retry\n");
        assertNotEquals(digest, copies.contentDigest(workspace));
        assertTrue(copies.prepare(workspace, published, digest));
        assertEquals("hello\n", Files.readString(published.directory().resolve("notes.txt")));
        Copy pending = copies.location("final-two");
        assertFalse(copies.prepare(workspace, pending, digest));
        assertFalse(Files.exists(pending.directory()));
    }

    /**
     * 副本根的管理标记与项目子目录中的同名条目分属不同路径；子目录业务内容随候选参加摘要。
     *
     * @throws Exception 文件、摘要或复制操作失败
     */
    @Test
    void includesNestedMarkerNamedDirectoryInCandidateContent() throws Exception {
        Path workspace = workspace();
        Path nested = Files
                .createDirectories(workspace.resolve("module").resolve(FileSystemVerificationWorkspace.MARKER));
        Files.writeString(nested.resolve("config"), "old");
        FileSystemVerificationWorkspace copies = new FileSystemVerificationWorkspace(folder.resolve("copies"),
                List.of());
        String digest = copies.contentDigest(workspace);
        Files.writeString(nested.resolve("config"), "new");
        assertNotEquals(digest, copies.contentDigest(workspace));
        assertFalse(copies.prepare(workspace, copies.location("outdated"), digest));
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
