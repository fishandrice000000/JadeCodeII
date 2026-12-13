package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.tool.DockerSandbox.ContainerPolicy;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Observation;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** 约束分叉环境的挂载与联网，只在源 Session 首次领取时恢复封存层。 */
final class ForkContainerPolicy implements ContainerPolicy {
    /** 核对本地镜像和容器的专用控制器。 */
    private final ForkDocker docker = new ForkDocker();

    /** 一次初始化的持久化回执。 */
    private final Path receipt;

    /** 已核对不声明额外卷的不可变镜像。 */
    private final Set<String> verifiedImages = new HashSet<>();

    /** 派生状态，普通共同前缀运行时为空对象。 */
    private final ObjectNode restore;

    /** 目标 Session 的封存镜像信息，可能为空。 */
    private final JsonNode image;

    /**
     * 将一次初始化的恢复记录和本地证据限定在当前试次。
     * @param scratch 本次试次控制目录
     * @param restore 已读取的恢复记录或共同前缀空对象
     */
    ForkContainerPolicy(Path scratch, ObjectNode restore) {
        receipt = scratch.resolve("seed.json");
        this.restore = restore;
        image = restore.path("image");
    }

    /**
     * 确认工作及正式验收均只使用离线的声明镜像和主工作目录挂载。
     * @param environment 当前工具创建环境的声明
     * @throws IOException 试次请求外部授权、工具联网、缓存或镜像卷
     * @throws InterruptedException Docker 检查被中断
     */
    @Override
    public synchronized void validate(Environment environment) throws IOException, InterruptedException {
        if (environment.externalToolCallId().isPresent() || !environment.networkTargets().isEmpty()
                || !environment.cacheMounts().isEmpty()) {
            throw new IOException("分叉容器不支持外部目录、工具联网和额外缓存挂载");
        }
        String baseImage = environment.registration().imageIdentity();
        if (!verifiedImages.contains(baseImage)) {
            docker.checkImageVolumes(baseImage);
            verifiedImages.add(baseImage);
        }
    }

    /**
     * 为目标主容器首次创建选择快照镜像，其他环境照常使用正式配置的基础镜像。
     * @param environment 本次持久领取的逻辑环境
     * @param owner 本次环境池归属
     * @param definition 当前逻辑环境签名
     * @param trusted 当前可信镜像 ID
     * @return 当前物理容器使用的镜像 ID
     * @throws IOException 恢复内容、目标归属或初始化状态不符
     * @throws InterruptedException Docker 查验被中断
     */
    @Override
    public synchronized String initialImage(Environment environment, String owner, String definition, String trusted)
            throws IOException, InterruptedException {
        Registration registration = environment.registration();
        if (!image.isObject() || !owner.equals("main:" + ForkFiles.required(restore, "sessionId"))) {
            return registration.imageIdentity();
        }
        if (Files.exists(receipt)) {
            var previous = ForkFiles.object(receipt);
            String reason = "目标 Session 已领取封存文件系统，物理容器不能再次初始化";
            fail(previous, reason);
            throw new IOException(reason);
        }
        var seed = ForkFiles.JSON.createObjectNode().put("status", "PREPARING");
        seed.put("sessionId", ForkFiles.required(restore, "sessionId")).put("runId", registration.runId());
        seed.put("registrationId", registration.id()).put("containerName", registration.containerName());
        seed.put("baseImageId", registration.imageIdentity()).put("imageId", ForkFiles.required(image, "imageId"));
        ForkFiles.write(receipt, seed);
        try {
            if (!environment.workingDirectory().toString().equals(ForkFiles.required(restore, "workspace"))
                    || !registration.imageIdentity().equals(ForkFiles.required(image, "baseImageId"))
                    || !definition.equals(ForkFiles.required(image, "definition"))
                    || !trusted.equals(ForkFiles.required(image, "trustedImageId"))) {
                throw new IOException("待创建环境的基础镜像、可信镜像或挂载与检查点不同");
            }
            String selected = ForkFiles.required(image, "imageId");
            docker.requireImage(ForkFiles.required(image, "tag"), selected);
            docker.checkImageVolumes(selected);
            return selected;
        } catch (IOException failure) {
            fail(seed, failure.getMessage());
            throw failure;
        }
    }

    /**
     * 记录 Docker 创建结果，并在恢复或再次领取时核对同一个新物理容器。
     * @param physical 当前观察的物理容器登记
     * @param observation 已核对的实际容器状态，明确缺失时为空
     * @throws IOException 已记录的封存容器身份不再匹配，或无法保存回执
     * @throws InterruptedException Docker 状态核对被中断
     */
    @Override
    public synchronized void observed(Registration physical, Optional<Observation> observation)
            throws IOException, InterruptedException {
        if (!image.isObject() || !Files.exists(receipt)) {
            return;
        }
        var seed = ForkFiles.object(receipt);
        if (!physical.id().equals(ForkFiles.required(seed, "registrationId"))
                || !physical.containerName().equals(ForkFiles.required(seed, "containerName"))) {
            return;
        }
        if (observation.isEmpty()) {
            fail(seed, "已经登记的封存容器不存在，禁止重建为共同前缀环境");
            return;
        }
        if ("FAILED".equals(seed.path("status").asText())) {
            throw new IOException("已失效的封存容器不能再次接管或派发");
        }
        if ("ACTIVE".equals(seed.path("status").asText())) {
            // SessionSandbox 此后按每代已登记的 Docker ID 查验归属，无需每条工具重复读取镜像元数据。
            return;
        }
        var container = docker.container(physical.containerName());
        String id = ForkFiles.required(container, "Id");
        if (!ForkFiles.required(seed, "imageId").equals(container.path("Image").asText())
                || id.equals(ForkFiles.required(image, "dockerId"))
                || (seed.has("dockerId") && !id.equals(ForkFiles.required(seed, "dockerId")))) {
            String reason = "当前物理容器没有使用已封存的私有镜像或错误沿用了前缀容器";
            fail(seed, reason);
            throw new IOException(reason);
        }
        if (!seed.has("dockerId")) {
            seed.put("dockerId", id);
            ForkFiles.write(receipt, seed);
        }
    }

    /**
     * 只在正式接管检查完成并提交后发布成功的初始化证据。
     * @param physical 已启动的物理容器登记
     * @param dockerId 已提交的容器 ID
     * @throws IOException 目标容器状态或身份不符，或无法发布回执
     */
    @Override
    public synchronized void ready(Registration physical, String dockerId) throws IOException {
        if (!image.isObject() || !Files.exists(receipt)) {
            return;
        }
        var seed = ForkFiles.object(receipt);
        if (!physical.id().equals(ForkFiles.required(seed, "registrationId"))) {
            return;
        }
        if (!dockerId.equals(ForkFiles.required(seed, "dockerId")) || "FAILED".equals(seed.path("status").asText())) {
            String reason = "正式领取使用的 Docker ID 与封存层初始化回执不符";
            fail(seed, reason);
            throw new IOException(reason);
        }
        if (!"ACTIVE".equals(seed.path("status").asText())) {
            seed.put("status", "ACTIVE");
            ForkFiles.write(receipt, seed);
        }
    }

    /**
     * 将无法确认或丢失的初始化作为不可重试结果落盘，保留首个原因。
     * @param seed 本次初始化已有回执
     * @param reason 当前核验失败原因
     * @throws IOException 不能发布失败回执
     */
    private void fail(ObjectNode seed, String reason) throws IOException {
        if (!"FAILED".equals(seed.path("status").asText())) {
            seed.put("status", "FAILED").put("reason", reason);
            ForkFiles.write(receipt, seed);
        }
    }
}
