package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.tool.DockerSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 负责停机检查点的 Java 和 Docker 状态封存、派生及定向回收。 */
public final class ForkStateMain {
    /** 标准 SQLite 备份制品名。 */
    private static final String TRACE = "trace.sqlite";

    /** 私有镜像归档名。 */
    private static final String ARCHIVE = "sandbox-image.tar";

    /** 记录捕获或本地加载的镜像清理责任。 */
    private static final String IMAGE_RESOURCE = "fork-image-resource.json";

    /** 通过静态入口选择停机操作。 */
    private ForkStateMain() {
    }

    /**
     * 在专用试次状态路径独占执行封存、派生或回收。
     * @param args 操作、试次控制目录、检查点目录和源 Session ID，前缀清理用空 ID
     * @throws Exception 路径、状态、Docker 或 SQLite 核对失败
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            throw new IllegalArgumentException("用法: <capture|derive|cleanup> <scratch> <checkpoint> <sessionId>");
        }
        Path scratch = Path.of(args[1]).toRealPath();
        Path checkpoint = Path.of(args[2]).toRealPath();
        try (var lock = ForkDatabase.lock(scratch)) {
            switch (args[0]) {
                case "capture" -> capture(scratch, checkpoint, args[3]);
                case "derive" -> derive(scratch, checkpoint, args[3]);
                case "cleanup" -> cleanup(scratch, checkpoint, args[3]);
                default -> throw new IllegalArgumentException("未知状态操作: " + args[0]);
            }
        }
    }

    /**
     * 建立分叉入口使用的 Docker 控制器，只有派生的目标会话可选择封存镜像。
     * @param scratch 本次试次的私有控制目录
     * @return 使用同一生产容器实现的受限实例
     * @throws IOException 恢复记录不完整或无法读取
     */
    public static DockerSandbox sandbox(Path scratch) throws IOException {
        Path restore = scratch.resolve("restore.json");
        ObjectNode record = Files.exists(restore) ? ForkFiles.object(restore) : ForkFiles.JSON.createObjectNode();
        if (!record.isEmpty()) {
            try {
                if (!ForkDatabase.resources(ForkDatabase.file(scratch)).databaseId().equals(
                        ForkFiles.required(record, "databaseId"))) {
                    throw new IOException("当前试次数据库与恢复回执的库身份不一致");
                }
            } catch (java.sql.SQLException failure) {
                throw new IOException("无法核对派生数据库身份", failure);
            }
        }
        return new DockerSandbox("docker", new ForkContainerPolicy(scratch, record));
    }

    /**
     * 确认停机库和封存 Trace 描述同一现场，再封存带归属的停车容器文件系统。
     * @param scratch 共同前缀试次控制目录
     * @param checkpoint 新建的检查点目录
     * @param session 断点最后一条消息的会话
     * @throws Exception SQLite 非终态、物理容器归属不明或制品创建失败
     */
    private static void capture(Path scratch, Path checkpoint, String session) throws Exception {
        requireAbsent(checkpoint.resolve("sandbox.json"));
        requireAbsent(checkpoint.resolve(ARCHIVE));
        requireAbsent(scratch.resolve(IMAGE_RESOURCE));
        var actual = ForkDatabase.inspect(ForkDatabase.file(scratch), session);
        if (!actual.equals(ForkDatabase.inspect(checkpoint.resolve(TRACE), session))) {
            throw new IOException("封存 Trace 与停机库的身份和环境登记不一致");
        }
        requireWorkspace(actual);
        var docker = new ForkDocker();
        var names = new HashSet<String>();
        String trusted = null;
        for (var use : actual.parked()) {
            var trustedImage = docker.parked(use, actual.workspace());
            names.add(use.physical().containerName());
            if (session.equals(use.sessionId())) {
                trusted = trustedImage;
            }
        }
        for (var registration : actual.registrations()) {
            if (!names.contains(registration.containerName()) && docker.exists(registration)) {
                throw new IOException("存在检查点停放登记以外的容器: " + registration.containerName());
            }
        }
        ObjectNode record = header(actual);
        if (actual.target().isPresent()) {
            var target = actual.target().orElseThrow();
            String tag = "jadecodeii-fork-checkpoint:" + UUID.randomUUID();
            imageResource(scratch, tag, "");
            Path temporary = Files.createTempFile(checkpoint, ".sandbox-", ".tar");
            try {
                String id = docker.capture(target.dockerId(), tag, temporary);
                imageResource(scratch, tag, id);
                var image = record.putObject("image");
                image.put("artifact", ARCHIVE).put("sha256", ForkFiles.digest(temporary));
                image.put("imageId", id).put("tag", tag).put("trustedImageId", trusted);
                image.put("baseImageId", target.physical().imageIdentity()).put("dockerId", target.dockerId());
                image.put("containerName", target.physical().containerName());
                image.put("registrationId", target.registrationId()).put("physicalRegistrationId",
                        target.physical().id());
                image.put("generation", target.generation()).put("definition", target.definition());
                Files.move(temporary, checkpoint.resolve(ARCHIVE), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } else {
            record.putNull("image");
        }
        ForkFiles.write(checkpoint.resolve("sandbox.json"), record);
    }

    /**
     * 校验原件和私有 SQLite 副本并完成数据库身份调整、旧代退役和镜像加载。
     * @param scratch 新试次控制目录
     * @param checkpoint 已封存的检查点目录
     * @param session 原断点的目标会话
     * @throws Exception 原件、迟留的源容器或派生状态无法验证
     */
    private static void derive(Path scratch, Path checkpoint, String session) throws Exception {
        requireAbsent(scratch.resolve("restore.json"));
        requireAbsent(scratch.resolve("seed.json"));
        requireAbsent(scratch.resolve(IMAGE_RESOURCE));
        Path source = checkpoint.resolve(TRACE);
        Path destination = ForkDatabase.file(scratch);
        if (Files.isSameFile(source, destination) || !ForkFiles.digest(source).equals(ForkFiles.digest(destination))) {
            throw new IOException("派生库必须是共同 Trace 的独立等值文件副本");
        }
        var saved = ForkFiles.object(checkpoint.resolve("sandbox.json"));
        var before = ForkDatabase.inspect(destination, session);
        requireWorkspace(before);
        var record = header(before);
        for (var field : record.properties()) {
            if (!field.getValue().equals(saved.get(field.getKey()))) {
                throw new IOException("派生状态与检查点不一致: " + field.getKey());
            }
        }
        var names = record.putArray("preexistingContainerNames");
        var docker = new ForkDocker();
        for (var registration : before.registrations()) {
            if (docker.exists(registration)) {
                throw new IOException("原件的容器未完成回收: " + registration.containerName());
            }
            names.add(registration.containerName());
        }
        JsonNode image = saved.path("image");
        if (before.target().isPresent()) {
            var target = before.target().orElseThrow();
            verifySourceImage(image, target);
            Path archive = checkpoint.resolve(ARCHIVE);
            if (!ForkFiles.digest(archive).equals(ForkFiles.required(image, "sha256"))) {
                throw new IOException("私有镜像制品摘要不一致");
            }
            String tag = ForkFiles.required(image, "tag");
            String id = ForkFiles.required(image, "imageId");
            docker.checkLoad(archive, tag, id);
            imageResource(scratch, tag, id);
            docker.load(archive, tag, id);
            record.set("image", ((ObjectNode) image.deepCopy()).put("imageArchive", archive.toString()));
        } else if (image.isNull()) {
            record.putNull("image");
        } else {
            throw new IOException("检查点镜像与目标 Session 的容器历史不符");
        }
        record.put("sourceDatabaseId", before.databaseId());
        record.put("databaseId", ForkDatabase.derive(destination, before.databaseId()));
        ForkFiles.write(scratch.resolve("restore.json"), record);
    }

    /**
     * 将制品归属与 SQLite 中同一个源停放代次核对。
     * @param image 检查点中的私有镜像记录
     * @param target 源 SQLite 的目标停放代次
     * @throws IOException 镜像记录或物理归属不匹配
     */
    private static void verifySourceImage(JsonNode image, ForkDatabase.Parked target) throws IOException {
        if (!image.isObject() || !ARCHIVE.equals(ForkFiles.required(image, "artifact"))
                || !target.dockerId().equals(ForkFiles.required(image, "dockerId"))
                || !target.registrationId().equals(ForkFiles.required(image, "registrationId"))
                || !target.physical().id().equals(ForkFiles.required(image, "physicalRegistrationId"))
                || !target.definition().equals(ForkFiles.required(image, "definition"))
                || !target.physical().containerName().equals(ForkFiles.required(image, "containerName"))
                || !target.physical().imageIdentity().equals(ForkFiles.required(image, "baseImageId"))
                || target.generation() != image.path("generation").asLong(-1)) {
            throw new IOException("封存文件系统与源停放容器登记不符");
        }
    }

    /**
     * 核对 Workspace 仍位于原真实路径，派生前由驱动独占恢复该专用目录。
     * @param state SQLite 记录的断点状态
     * @throws IOException 工作树路径不可解析或不等于原真实路径
     */
    private static void requireWorkspace(ForkDatabase.State state) throws IOException {
        var workspace = state.workspace();
        if (!workspace.isAbsolute() || !Files.isDirectory(workspace) || !workspace.equals(workspace.toRealPath())) {
            throw new IOException("没有恢复到断点登记的真实 Workspace: " + workspace);
        }
    }

    /**
     * 写入包含库、会话、工作树和原 Run 身份的控制记录。
     * @param state 当前已核对的 SQLite 状态
     * @return 可补充资源字段的 JSON 对象
     */
    private static ObjectNode header(ForkDatabase.State state) {
        return ForkFiles.JSON.createObjectNode().put("schemaVersion", ForkDatabase.VERSION)
                .put("databaseId", state.databaseId()).put("sessionId", state.sessionId())
                .put("taskId", state.taskId()).put("workspace", state.workspace().toString())
                .put("runId", state.runId());
    }

    /**
     * 在 Docker 创建或装载之前持久登记镜像回收责任，查到实际身份后更新记录。
     * @param scratch 本轮试次控制目录
     * @param tag 本轮将占用的有效私有名称
     * @param id 已知镜像 ID，尚未创建时为空字符串
     * @throws IOException 不能登记镜像回收责任
     */
    private static void imageResource(Path scratch, String tag, String id) throws IOException {
        ForkFiles.write(scratch.resolve(IMAGE_RESOURCE),
                ForkFiles.JSON.createObjectNode().put("tag", tag).put("imageId", id));
    }

    /**
     * 定向回收本轮的容器和镜像，保留失败诊断并以错误退出。
     * @param scratch 本次试次控制目录
     * @param checkpoint 检查点目录，派生试次用其 Trace 排除原件资源
     * @param session 源会话，前缀回收为空字符串
     * @throws IOException 有资源不能核对、回收或写回执
     */
    private static void cleanup(Path scratch, Path checkpoint, String session) throws IOException {
        Path output = scratch.resolve("cleanup.json");
        var record = ForkFiles.JSON.createObjectNode();
        var containers = record.putArray("removedContainers");
        var images = record.putArray("removedImages");
        var errors = record.putArray("errors");
        var docker = new ForkDocker();
        try {
            Path database = ForkDatabase.file(scratch);
            if (Files.exists(database) && Files.size(database) > 0) {
                var resources = ForkDatabase.resources(database);
                Set<String> inherited = inheritedNames(scratch, checkpoint, session, resources.databaseId());
                if (!session.isEmpty() && !Files.exists(scratch.resolve("restore.json"))
                        && resources.registrations().stream()
                                .anyMatch(registration -> !inherited.contains(registration.containerName()))) {
                    throw new IOException("无派生回执的分支含有额外容器登记，无法确认资源归属");
                }
                for (var registration : resources.registrations()) {
                    if (!inherited.contains(registration.containerName())) {
                        try {
                            if (docker.exists(registration)) {
                                docker.remove(registration,
                                        Optional.ofNullable(resources.physicalIds().get(registration.id())));
                                containers.add(registration.containerName());
                            }
                        } catch (IOException failure) {
                            errors.add(registration.containerName() + ": " + failure.getMessage());
                        }
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            errors.add("容器清理被中断");
        } catch (Exception failure) {
            errors.add("容器归属核对失败: " + failure.getMessage());
        }
        try {
            Path resource = scratch.resolve(IMAGE_RESOURCE);
            if (Files.exists(resource)) {
                var owner = ForkFiles.object(resource);
                String tag = ForkFiles.required(owner, "tag");
                if (docker.removeImage(tag, owner.path("imageId").asText())) {
                    images.add(tag);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            errors.add("镜像清理被中断");
        } catch (IOException failure) {
            errors.add("镜像清理失败: " + failure.getMessage());
        }
        record.put("status", errors.isEmpty() ? "CLEANED" : "ERROR");
        ForkFiles.write(output, record);
        if (!errors.isEmpty()) {
            throw new IOException("分叉状态未完全清理，详情见 " + output);
        }
    }

    /**
     * 从原件读取全部前缀登记，并核对分支回执与本地数据库归属。
     * @param scratch 当前试次控制目录
     * @param checkpoint 原检查点目录
     * @param session 源会话；空字符串表示当前就是前缀
     * @param databaseId 当前活动目录的库身份
     * @return 不允许分支回收的源容器名称集合
     * @throws Exception 归属记录不可确认
     */
    private static Set<String> inheritedNames(Path scratch, Path checkpoint, String session, String databaseId)
            throws Exception {
        Set<String> names = new HashSet<>();
        if (!session.isEmpty()) {
            var source = ForkDatabase.resources(checkpoint.resolve(TRACE));
            Path restore = scratch.resolve("restore.json");
            if (Files.exists(restore)) {
                var record = ForkFiles.object(restore);
                if (!databaseId.equals(ForkFiles.required(record, "databaseId"))
                        || !source.databaseId().equals(ForkFiles.required(record, "sourceDatabaseId"))
                        || !session.equals(ForkFiles.required(record, "sessionId"))) {
                    throw new IOException("待清理分支的归属与派生回执不符");
                }
            }
            for (var registration : source.registrations()) {
                names.add(registration.containerName());
            }
        }
        return names;
    }

    /**
     * 保护已存在的控制文件及制品，拒绝覆盖。
     * @param path 预期尚未使用的输出路径
     * @throws IOException 路径已存在
     */
    private static void requireAbsent(Path path) throws IOException {
        if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("试次状态文件已存在: " + path);
        }
    }
}
