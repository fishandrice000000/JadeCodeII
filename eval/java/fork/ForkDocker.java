package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.JsonNode;
import com.jadecode.harness.tool.DockerSandbox;
import com.jadecode.harness.tool.Sandbox.Registration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** 封存、加载和回收试次专有的 Docker 镜像，核对物理容器的归属。 */
final class ForkDocker {
    /** 独立镜像的归属标签。 */
    private static final String OWNER_LABEL = "jadecodeii.fork.image";

    /** 正式 DockerSandbox 的可信 Worker 镜像标签。 */
    private static final String TRUSTED = "jadecodeii-gatekeeper:dev";

    /** 评测自己创建的镜像唯一命名空间。 */
    private static final Pattern TAG = Pattern.compile("jadecodeii-fork-checkpoint:[a-f0-9-]{36}");

    /** 不可变的 Docker 镜像标识格式。 */
    private static final Pattern IMAGE_ID = Pattern.compile("sha256:[a-f0-9]{64}");

    /** 复用正式 Sandbox 的归属检查和定向容器回收。 */
    private final DockerSandbox sandbox = new DockerSandbox();

    /**
     * 核对已停放容器的标签、Docker ID、断网和允许的挂载。
     * @param use 已读取的当前停放代次
     * @param workspace 规范的宿主 Workspace
     * @return 已核实的信任镜像 ID
     * @throws IOException 停放登记与物理容器不符
     * @throws InterruptedException Docker 检查被中断
     */
    String parked(ForkDatabase.Parked use, Path workspace) throws IOException, InterruptedException {
        Registration physical = use.physical();
        JsonNode container = container(physical.containerName());
        if (!use.dockerId().equals(container.path("Id").asText())
                || !physical.id().equals(container.path("Config").path("Labels").path("jadecodeii.sandbox.id").asText())
                || !physical.executionId()
                        .equals(container.path("Config").path("Labels").path("jadecodeii.execution.id").asText())
                || !physical.imageIdentity().equals(container.path("Image").asText())
                || container.path("State").path("Running").asBoolean(true)) {
            throw new IOException("容器没有以登记身份停放: " + physical.containerName());
        }
        var networks = container.path("NetworkSettings").path("Networks");
        if (!networks.isObject() || networks.size() != 1 || !networks.has("none")) {
            throw new IOException("停放容器未确认完全断网: " + physical.containerName());
        }
        checkImageVolumes(physical.imageIdentity());
        var binds = container.path("HostConfig").path("Binds");
        if (!binds.isArray() || binds.size() != 1 || !binds.get(0).asText().equals(workspace + ":/workspace")) {
            throw new IOException("停放容器挂载了未登记的目录: " + physical.containerName());
        }
        String trusted = sandbox.resolveImageIdentity(TRUSTED);
        var mounts = container.path("HostConfig").path("Mounts");
        if (!mounts.isArray() || mounts.size() != 1 || !"image".equals(mounts.get(0).path("Type").asText())
                || !"/jadecode-runtime".equals(mounts.get(0).path("Target").asText())
                || !mounts.get(0).path("ReadOnly").asBoolean()
                || !trusted.equals(mounts.get(0).path("Source").asText())) {
            throw new IOException("停放容器不再使用约定的只读可信镜像: " + physical.containerName());
        }
        return trusted;
    }

    /**
     * 检查现存镜像未声明额外的数据卷。
     * @param image 已固定的镜像 ID
     * @throws IOException 镜像身份无法确认或存在额外卷
     * @throws InterruptedException Docker 检查被中断
     */
    void checkImageVolumes(String image) throws IOException, InterruptedException {
        var volumes = single(run("docker", "image", "inspect", image)).path("Config").path("Volumes");
        if (!volumes.isMissingNode() && !volumes.isNull() && (!volumes.isObject() || !volumes.isEmpty())) {
            throw new IOException("分叉容器镜像声明了额外数据卷: " + image);
        }
    }

    /**
     * 只读检查已命名容器的真实状态。
     * @param name 容器登记名
     * @return Docker 报告的单个容器 JSON
     * @throws IOException 查询失败或容器不存在
     * @throws InterruptedException Docker 检查被中断
     */
    JsonNode container(String name) throws IOException, InterruptedException {
        return single(run("docker", "container", "inspect", name));
    }

    /**
     * 判断实际容器是否存在。错误状态不能充当确认不存在。
     * @param registration 容器登记
     * @return 容器存在时为真
     * @throws IOException Docker 查询失败
     * @throws InterruptedException Docker 检查被中断
     */
    boolean exists(Registration registration) throws IOException, InterruptedException {
        return sandbox.find(registration.containerName()).isPresent();
    }

    /**
     * 按持久登记核对标签和已知 Docker ID，之后按物理 ID 定向删除。
     * @param registration 容器登记
     * @param expectedId 已在正常领取阶段入库的 Docker ID，未知时为空
     * @throws IOException 容器归属不符或无法确认回收
     * @throws InterruptedException Docker 清理被中断
     */
    void remove(Registration registration, Optional<String> expectedId) throws IOException, InterruptedException {
        var actual = container(registration.containerName());
        String id = ForkFiles.required(actual, "Id");
        var labels = actual.path("Config").path("Labels");
        if (!registration.id().equals(labels.path("jadecodeii.sandbox.id").asText())
                || !registration.executionId().equals(labels.path("jadecodeii.execution.id").asText())
                || expectedId.filter(value -> !value.equals(id)).isPresent()) {
            throw new IOException("已有容器归属不符，保留现场: " + registration.containerName());
        }
        if (registration.networkToolCallId().isPresent()) {
            throw new IOException("分叉现场包含联网容器，保留现场: " + registration.containerName());
        }
        run("docker", "container", "rm", "--force", "--volumes", id);
        if (exists(registration)) {
            throw new IOException("未确认登记的容器已消失: " + registration.containerName());
        }
    }

    /**
     * 从明确停止的容器创建归属独立的镜像并保存为私有制品。
     * @param containerId 已核对的物理容器 ID
     * @param tag 已预登记且不存在的本次镜像名
     * @param archive Docker 镜像输出文件
     * @return 已保存的镜像 ID
     * @throws IOException 创建、归属核验或镜像保存失败
     * @throws InterruptedException Docker 操作被中断
     */
    String capture(String containerId, String tag, Path archive) throws IOException, InterruptedException {
        validateTag(tag);
        requireAbsent(tag);
        String id = run("docker", "commit", "--change", "LABEL " + OWNER_LABEL + "=" + tag, containerId, tag);
        requireImage(tag, id);
        run("docker", "image", "save", "--output", archive.toString(), tag);
        verifyArchive(archive, tag, id);
        return id;
    }

    /**
     * 核对镜像归属后加载本次派生要用的独立私有镜像。
     * @param archive 已核对文件 SHA-256 的制品
     * @param tag 封存制品中的预期镜像名
     * @param id 封存时识别的不可变镜像 ID
     * @throws IOException 制品镜像归属不符、已有同名镜像或装载失败
     * @throws InterruptedException Docker 操作被中断
     */
    void load(Path archive, String tag, String id) throws IOException, InterruptedException {
        checkLoad(archive, tag, id);
        run("docker", "image", "load", "--input", archive.toString());
        requireImage(tag, id);
    }

    /**
     * 在登记清理责任之前核对本机没有这个镜像，且制品只会安装一个私有引用。
     * @param archive 已核对文件 SHA-256 的镜像制品
     * @param tag 预期私有名称
     * @param id 不可变镜像 ID
     * @throws IOException 制品格式不符或本机已有同身份镜像
     * @throws InterruptedException 查验被中断
     */
    void checkLoad(Path archive, String tag, String id) throws IOException, InterruptedException {
        validateId(id);
        requireAbsent(tag);
        requireAbsent(id);
        verifyArchive(archive, tag, id);
    }

    /**
     * 核对镜像名、唯一归属标签和不可变身份。
     * @param tag 本次生成的私有镜像名
     * @param id 预期镜像 ID
     * @throws IOException 镜像不存在或身份不符
     * @throws InterruptedException Docker 检查被中断
     */
    void requireImage(String tag, String id) throws IOException, InterruptedException {
        validateId(id);
        if (!id.equals(ownedImage(tag).map(image -> image.path("Id").asText()).orElse(null))) {
            throw new IOException("镜像与检查点登记身份不符: " + tag);
        }
    }

    /**
     * 定向删除只有本次登记名称的私有镜像，保留共享的基础镜像和父层。
     * @param tag 本次记录归属的镜像名
     * @param expectedId 已知的镜像 ID，创建中断未登记时允许为空字符串
     * @return 实际删除了镜像时为真
     * @throws IOException 镜像归属不明、镜像 ID 不符或回收失败
     * @throws InterruptedException Docker 清理被中断
     */
    boolean removeImage(String tag, String expectedId) throws IOException, InterruptedException {
        var image = ownedImage(tag);
        if (image.isEmpty()) {
            if (!expectedId.isEmpty() && image(expectedId).isPresent()) {
                throw new IOException("私有镜像失去本次归属标签，保留现场: " + expectedId);
            }
            return false;
        }
        String id = image.orElseThrow().path("Id").asText();
        if (!expectedId.isEmpty() && !expectedId.equals(id)) {
            throw new IOException("已有镜像不属于本次登记: " + tag);
        }
        var tags = image.orElseThrow().path("RepoTags");
        if (!tags.isArray() || tags.size() != 1 || !tag.equals(tags.get(0).asText())) {
            throw new IOException("私有镜像包含其他标签，保留现场: " + tag);
        }
        run("docker", "image", "rm", "--no-prune", tag);
        if (image(tag).isPresent() || image(id).isPresent()) {
            throw new IOException("未确认私有镜像已按登记回收: " + tag);
        }
        return true;
    }

    /**
     * 确认证据只包含指定的单镜像，且归档不含可加载的其他镜像引用。
     * @param archive Docker 镜像制品
     * @param tag 该制品唯一允许的镜像名
     * @param id 预期镜像的 OCI 描述摘要
     * @throws IOException tar 结构或镜像名不符合约定
     * @throws InterruptedException 检查过程被中断
     */
    private static void verifyArchive(Path archive, String tag, String id) throws IOException, InterruptedException {
        validateTag(tag);
        validateId(id);
        var seen = new HashSet<String>();
        for (String entry : run("tar", "-tf", archive.toString()).lines().toList()) {
            if (!seen.add(entry) || !entry.matches(
                    "manifest\\.json|index\\.json|oci-layout|blobs/|blobs/sha256/|blobs/sha256/[a-f0-9]{64}")) {
                throw new IOException("镜像制品包含未预期的 tar 成员: " + entry);
            }
        }
        if (run("tar", "-tvf", archive.toString()).lines()
                .anyMatch(line -> !line.startsWith("-") && !line.startsWith("d"))) {
            throw new IOException("镜像制品中只允许普通文件和目录");
        }
        var manifest = single(tarJson(archive, "manifest.json"));
        var tags = manifest.path("RepoTags");
        if (!tags.isArray() || tags.size() != 1 || !tag.equals(tags.get(0).asText())) {
            throw new IOException("镜像制品的 Docker 标签不符: " + tag);
        }
        var index = ForkFiles.JSON.readTree(tarJson(archive, "index.json")).path("manifests");
        if (!index.isArray() || index.size() != 1) {
            throw new IOException("镜像制品必须包含单镜像 OCI 索引");
        }
        var descriptor = index.get(0);
        var annotation = descriptor.path("annotations");
        if (!annotation.path("io.containerd.image.name").asText().equals("docker.io/library/" + tag)
                || !annotation.path("org.opencontainers.image.ref.name").asText()
                        .equals(tag.substring(tag.indexOf(':') + 1))
                || !id.equals(descriptor.path("digest").asText())
                || !"application/vnd.oci.image.manifest.v1+json".equals(descriptor.path("mediaType").asText())) {
            throw new IOException("镜像制品的 OCI 引用不符: " + tag);
        }
        String imageMember = blob(id);
        var configDigest = ForkFiles.JSON.readTree(tarJson(archive, imageMember)).path("config").path("digest")
                .asText();
        String configMember = blob(configDigest);
        if (!configMember.equals(manifest.path("Config").asText())
                || !tag.equals(ForkFiles.JSON.readTree(tarJson(archive, configMember)).path("config").path("Labels")
                        .path(OWNER_LABEL).asText())) {
            throw new IOException("镜像制品未记录当前私有镜像的归属: " + tag);
        }
    }

    /**
     * 将完整的 OCI 摘要映射到内容寻址归档成员。
     * @param digest 已知 OCI SHA-256 摘要
     * @return OCI 制品内的相对成员名称
     * @throws IOException 摘要格式无效
     */
    private static String blob(String digest) throws IOException {
        validateId(digest);
        return "blobs/" + digest.replace(':', '/');
    }

    /**
     * 读取 tar 中指定的小型 JSON 元数据。
     * @param archive 镜像制品
     * @param member 由实现确定的元数据名称
     * @return 文本内容
     * @throws IOException 无法读取元数据
     * @throws InterruptedException tar 操作被中断
     */
    private static String tarJson(Path archive, String member) throws IOException, InterruptedException {
        return run("tar", "-xOf", archive.toString(), "--", member);
    }

    /**
     * 确认镜像不存在，避免加载覆盖本机其他镜像。
     * @param key 固定镜像 ID 或私有名称
     * @throws IOException 已存在或 Docker 状态无法确认
     * @throws InterruptedException Docker 检查被中断
     */
    private static void requireAbsent(String key) throws IOException, InterruptedException {
        if (image(key).isPresent()) {
            throw new IOException("镜像资源已存在，保留现场: " + key);
        }
    }

    /**
     * 查找私有名称并核对镜像归属标签。
     * @param tag 检查点镜像名
     * @return 独立镜像检查结果，已证实不存在时为空
     * @throws IOException 名称或标签不符、Docker 调用失败
     * @throws InterruptedException Docker 检查被中断
     */
    private static Optional<JsonNode> ownedImage(String tag) throws IOException, InterruptedException {
        validateTag(tag);
        var result = image(tag);
        if (result.isPresent()
                && !tag.equals(result.orElseThrow().path("Config").path("Labels").path(OWNER_LABEL).asText())) {
            throw new IOException("已有镜像归属不符，保留现场: " + tag);
        }
        return result;
    }

    /**
     * 查询镜像元数据，区分镜像不存在与 Docker 失联。
     * @param key 镜像唯一名称或 ID
     * @return 已查询的镜像 JSON，明确不存在时为空
     * @throws IOException Docker 失联或检查输出无效
     * @throws InterruptedException Docker 检查被中断
     */
    private static Optional<JsonNode> image(String key) throws IOException, InterruptedException {
        var result = process("docker", "image", "inspect", key);
        if (result.code() == 0) {
            return Optional.of(single(result.output()));
        }
        String message = result.output().toLowerCase(Locale.ROOT);
        if (message.contains("no such image") || message.contains("no such object")) {
            return Optional.empty();
        }
        throw new IOException("无法核对镜像 " + key + ": " + result.output());
    }

    /**
     * 校验参数仅能引用本实验私有名称。
     * @param value 待验证镜像名
     * @throws IOException 镜像名不在私有命名空间
     */
    private static void validateTag(String value) throws IOException {
        if (!TAG.matcher(value).matches()) {
            throw new IOException("非试次私有的镜像名: " + value);
        }
    }

    /**
     * 校验 Docker 的不可变镜像标识。
     * @param value 待验证标识
     * @throws IOException 标识不是完整 SHA-256 镜像 ID
     */
    private static void validateId(String value) throws IOException {
        if (!IMAGE_ID.matcher(value).matches()) {
            throw new IOException("无效的镜像 ID: " + value);
        }
    }

    /**
     * 解析只允许单个对象的 JSON 数组。
     * @param text Docker 查询或清单文本
     * @return 唯一对象
     * @throws IOException 格式无效
     */
    private static JsonNode single(String text) throws IOException {
        var value = ForkFiles.JSON.readTree(text);
        if (value == null || !value.isArray() || value.size() != 1 || !value.get(0).isObject()) {
            throw new IOException("Docker 数据须包含唯一对象");
        }
        return value.get(0);
    }

    /**
     * 运行 Docker 或 tar，非零退出时提供诊断。
     * @param args 由实现构造的命令和独立参数
     * @return 标准输出文本
     * @throws IOException 命令失败
     * @throws InterruptedException 命令被中断
     */
    private static String run(String... args) throws IOException, InterruptedException {
        var result = process(args);
        if (result.code() != 0) {
            throw new IOException(String.join(" ", List.of(args).subList(0, 2)) + " 失败: " + result.output());
        }
        return result.output();
    }

    /**
     * 收集命令两条输出流及退出状态，控制操作结束前不交还调用方。
     * @param args 已构造的命令及参数
     * @return 退出码与输出
     * @throws IOException 无法启动或读取子进程
     * @throws InterruptedException 等待被中断
     */
    private static Command process(String... args) throws IOException, InterruptedException {
        var process = new ProcessBuilder(new ArrayList<>(List.of(args))).redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            String text = new String(output.readAllBytes(), StandardCharsets.UTF_8).strip();
            return new Command(process.waitFor(), text);
        } catch (InterruptedException interrupted) {
            process.onExit().join();
            throw interrupted;
        }
    }

    /**
     * 保存 Docker 或 tar 命令的结果。
     * @param code 退出码
     * @param output 合并的输出
     */
    private record Command(int code, String output) {
    }
}
