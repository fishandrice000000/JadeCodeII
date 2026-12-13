package com.jadecode.harness.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.storage.ExternalWorkspaceStore.Binding;
import com.jadecode.harness.tool.Sandbox.CreationResult;
import com.jadecode.harness.tool.Sandbox.Observation;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 以 Docker CLI 实现的沙箱。默认沙箱使用 {@code --init} 与断网创建，挂载当前角色的工作目录和
 * 显式声明的依赖缓存；按登记创建后用 {@code docker exec} 启动容器内的按次 Worker 执行单个调用。
 * 临时联网沙箱使用独立内部网络与网关上的白名单代理，容器只能经代理访问获准目标。
 * 归属信息以容器标签保存，定位、停止与清理前都按登记核对。
 */
public final class DockerSandbox implements Sandbox {

    /** Harness 只读镜像挂载提供的静态可执行文件。 */
    static final String TRUSTED_WORKER = "/jadecode-runtime/jadecode-worker";
    /** 容器内 Worker 的安装路径。 */
    private static final String WORKER_PATH = "/usr/local/bin/jadecode-worker";

    /** 工作目录在容器内的挂载点。 */
    private static final String WORKSPACE_MOUNT = "/workspace";

    /** 临时联网沙箱的内部网络名后缀。 */
    private static final String NETWORK_SUFFIX = "-net";

    /** 临时联网沙箱的出口网络名后缀。 */
    private static final String EGRESS_SUFFIX = "-egress";

    /** 临时联网代理容器的名称后缀。 */
    private static final String PROXY_SUFFIX = "-proxy";

    /** 代理容器监听端口。 */
    private static final int PROXY_PORT = 8080;

    /** 每次联网调用专属内部网络上的代理短别名。 */
    private static final String PROXY_ALIAS = "jcii-proxy";

    /** Harness 固定的可信代理镜像，与项目选定的执行镜像分离。 */
    static final String PROXY_IMAGE = "jadecodeii-gatekeeper:dev";

    /** 容器标签：沙箱实例 ID。 */
    private static final String LABEL_SANDBOX = "jadecodeii.sandbox.id";

    /** 容器标签：所属执行实例 ID。 */
    private static final String LABEL_EXECUTION = "jadecodeii.execution.id";

    /** 容器标签：临时联网环境绑定的调用 ID。 */
    private static final String LABEL_TOOL_CALL = "jadecodeii.tool-call";

    /** 读取容器归属与运行状态的目标格式。 */
    private static final String INSPECT_FORMAT = "{{index .Config.Labels \"jadecodeii.sandbox.id\"}}|"
            + "{{index .Config.Labels \"jadecodeii.execution.id\"}}|{{.State.Running}}";

    /** 解析 Worker 回执与写出请求包络使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造请求包络使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** docker 命令的可执行文件。 */
    private final String dockerBinary;

    /** 校验创建范围以及选取和核对停放容器初始镜像的策略。 */
    private final ContainerPolicy containerPolicy;

    /** 对物理容器创建范围、初始镜像和容器观测应用附加约束。 */
    public interface ContainerPolicy {
        /** 正式服务采用登记所指定的镜像，无附加约束。 */
        ContainerPolicy STANDARD = new ContainerPolicy() {
        };

        /**
         * 创建或领取环境之前检查挂载、网络或镜像范围。
         * @param environment 环境的逻辑登记和请求配置
         * @throws IOException 环境超出允许的范围
         * @throws InterruptedException 核对过程被中断
         */
        default void validate(Environment environment) throws IOException, InterruptedException {
        }

        /**
         * 在领取已持久登记而物理容器即将新建时选择启动镜像。
         * @param environment 环境的逻辑登记和请求配置
         * @param owner 该环境的池归属
         * @param definition 逻辑环境的复用签名
         * @param trusted 可信 Worker 镜像 ID
         * @return 实际用于创建的固定镜像
         * @throws IOException 无法确定合法的初始镜像
         * @throws InterruptedException 核对过程被中断
         */
        default String initialImage(Environment environment, String owner, String definition, String trusted)
                throws IOException, InterruptedException {
            return environment.registration().imageIdentity();
        }

        /**
         * 记录或核对停放容器的物理观测。存在的对象已与登记的标签和已知物理 ID 核对。
         * @param registration 原物理容器登记
         * @param observation 实际状态，已确认消失时为空
         * @throws IOException 物理状态与策略要求不符，或无法保存观测
         * @throws InterruptedException 核对过程被中断
         */
        default void observed(Registration registration, Optional<Observation> observation)
                throws IOException, InterruptedException {
        }

        /**
         * 容器已通过可信入口核对并提交使用代次后确认可以派发。
         * @param registration 物理容器登记
         * @param dockerId 已核实并持久化的 Docker ID
         * @throws IOException 实际容器与策略要求不符，或无法保存确认
         */
        default void ready(Registration registration, String dockerId) throws IOException {
        }
    }

    /**
     * 使用 PATH 上的 docker 命令创建沙箱。
     */
    public DockerSandbox() {
        this("docker");
    }

    /**
     * 创建使用指定 Docker 命令检查镜像、控制容器及运行 Worker 的沙箱。
     *
     * @param dockerBinary Docker 命令路径或名称
     * @throws IllegalArgumentException 路径为空白
     */
    public DockerSandbox(String dockerBinary) {
        this(dockerBinary, ContainerPolicy.STANDARD);
    }

    /**
     * 使用指定的 Docker 命令和容器创建策略。
     * @param dockerBinary Docker 命令路径或名称
     * @param containerPolicy 附加的环境约束及物理容器恢复策略
     * @throws IllegalArgumentException Docker 命令路径为空白
     */
    public DockerSandbox(String dockerBinary, ContainerPolicy containerPolicy) {
        Objects.requireNonNull(dockerBinary, "dockerBinary");
        if (dockerBinary.isBlank()) {
            throw new IllegalArgumentException("Docker binary cannot be blank");
        }
        this.dockerBinary = dockerBinary;
        this.containerPolicy = Objects.requireNonNull(containerPolicy, "containerPolicy");
    }

    /**
     * 按已登记的环境定义创建并启动沙箱容器。普通环境断网；联网环境创建内部网络与出口网络，
     * 并启动登记了授权目标的白名单代理容器：代理在内部网络接收沙箱请求、经出口网络访问
     * 获准目标，沙箱只能经代理出网。创建失败时清理已建立的网络与代理，不留半成品。
     *
     * @param environment 容器登记、工作目录、缓存与网络设置
     * @return 创建结果，本地缺少登记中的镜像时返回 {@link CreationResult#IMAGE_MISSING}
     * @throws IOException 无法核对镜像、创建网络或创建与启动容器
     * @throws InterruptedException 创建期间执行线程被中断
     */
    @Override
    public CreationResult create(Sandbox.Environment environment) throws IOException, InterruptedException {
        Objects.requireNonNull(environment, "environment");
        containerPolicy.validate(environment);
        if (environment.externalToolCallId().isPresent())
            throw new IOException("外部目录须由 Executor 接管");
        Registration registration = environment.registration();
        if (!imagePresent(registration.imageIdentity())) {
            return CreationResult.IMAGE_MISSING;
        }
        String internalNetwork = null;
        String egressNetwork = null;
        if (!environment.networkTargets().isEmpty()) {
            if (!imagePresent(PROXY_IMAGE)) {
                throw new IOException("Harness 代理镜像缺失: " + PROXY_IMAGE + "，先运行 scripts/build-sandbox-image.sh");
            }
            internalNetwork = registration.containerName() + NETWORK_SUFFIX;
            egressNetwork = registration.containerName() + EGRESS_SUFFIX;
            // 内部网桥启用 IPv4 isolated 网关模式：网桥不分配 IPv4 网关地址，
            // 容器没有到宿主网桥的路径，范围限定只能经代理出网。
            requireSuccess(List.of(dockerBinary, "network", "create", "--internal", "-o",
                    "com.docker.network.bridge.gateway_mode_ipv4=isolated", "--label",
                    LABEL_SANDBOX + "=" + registration.id(), internalNetwork));
            requireSuccess(List.of(dockerBinary, "network", "create", "--label",
                    LABEL_SANDBOX + "=" + registration.id(), egressNetwork));
            try {
                startProxyContainer(registration, environment, internalNetwork, egressNetwork, PROXY_IMAGE, 0);
            } catch (IOException | InterruptedException | RuntimeException failure) {
                cleanUpNetworkTopology(registration, internalNetwork, egressNetwork);
                throw failure;
            }
        }
        try {
            requireSuccess(createArguments(environment, internalNetwork));
            requireSuccess(List.of(dockerBinary, "start", registration.containerName()));
        } catch (IOException | InterruptedException | RuntimeException failure) {
            cleanUpNetworkTopology(registration, internalNetwork, egressNetwork);
            throw failure;
        }
        return CreationResult.CREATED;
    }

    /**
     * 按登记的容器名观察环境，返回能够与登记核对的实际归属和运行状态。
     *
     * @param containerName 已持久化的容器名
     * @return 找到的实例及其状态，确认不存在时返回空值
     * @throws IOException 无法查明容器是否存在或取得其状态
     * @throws InterruptedException 查询期间执行线程被中断
     */
    @Override
    public Optional<Observation> find(String containerName) throws IOException, InterruptedException {
        Objects.requireNonNull(containerName, "containerName");
        CommandResult result = run(List.of(dockerBinary, "inspect", "--format", INSPECT_FORMAT, containerName));
        if (result.exitCode() != 0) {
            if (result.stderr().toLowerCase(java.util.Locale.ROOT).contains("no such object")) {
                return Optional.empty();
            }
            // 查询失败与确认不存在必须区分：daemon 不可达不能当作容器已消失。
            throw new IOException("无法核对容器状态: " + containerName + " " + excerpt(result.stderr()));
        }
        String[] fields = result.stdout().split("\\|");
        if (fields.length < 3) {
            throw new IOException("容器检查输出无法解析: " + result.stdout());
        }
        return Optional.of(new Observation(fields[0], fields[1], "true".equals(fields[2])));
    }

    /**
     * 在已登记的环境中执行一条获准的调用：以请求包络启动容器内的按次 Worker，
     * 在时限内等待回执并转换为结构化结果。临时联网环境只接受登记所绑定的调用。
     * 超时后本地等待结束、容器内进程仍在运行，由调用方停止整个沙箱。
     *
     * @param registration 执行使用的 Sandbox 登记
     * @param toolCallId 已授权且已有启动记录的持久调用 ID
     * @param block 根据该调用的持久引用从完整模型回复中读取的原始调用块
     * @param timeout 等待 Worker 回执的时限
     * @param excerptChars 读取工具单页回执的字符额度
     * @param edit 已持久提交的编辑计划，存在时 Worker 可在核对后写盘
     * @return Worker 返回的执行结果
     * @throws IllegalArgumentException 临时环境登记的调用 ID 与请求不一致，或等待时限不大于零
     * @throws IOException 实例不存在、归属与登记不符、进程异常退出或回执无效
     * @throws TimeoutException 时限内未收到 Worker 回执，调用实际结果仍待确认
     * @throws InterruptedException 等待执行期间执行线程被中断
     */
    @Override
    public WorkerResult execute(Registration registration, String toolCallId, ToolCallBlock block, Duration timeout,
            int excerptChars, Optional<FileEditIntentStore.Intent> edit)
            throws IOException, TimeoutException, InterruptedException {
        return executeWorker(registration, toolCallId, block, timeout, excerptChars, edit, WORKER_PATH, List.of(),
                WORKSPACE_MOUNT, null);
    }

    /**
     * 通过 Docker exec 启动选定的 Worker，仅本次进程接收调用环境变量。
     * @param registration 物理容器登记
     * @param toolCallId 持久调用 ID
     * @param block 原工具参数
     * @param timeout 剩余时限
     * @param excerptChars 回执字符额度
     * @param edit 编辑意图
     * @param cwd 容器内的工作目录
     * @param binding 需由可信 Worker 核对的只读挂载身份，主容器为空
     * @param worker 固定的 Worker 路径
     * @param options 本次进程的环境参数
     * @return Worker 回执
     * @throws IOException 容器异常或回执无效
     * @throws TimeoutException 执行超过时限
     * @throws InterruptedException 执行等待被中断
     */
    WorkerResult executeWorker(Registration registration, String toolCallId, ToolCallBlock block, Duration timeout,
            int excerptChars,
            Optional<FileEditIntentStore.Intent> edit, String worker, List<String> options, String cwd, Binding binding)
            throws IOException, TimeoutException, InterruptedException {
        Objects.requireNonNull(registration, "registration");
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("等待时限必须大于零");
        }
        registration.networkToolCallId().ifPresent(linked -> {
            if (!linked.equals(toolCallId)) {
                throw new IllegalArgumentException("临时联网环境只接受登记绑定的调用: " + toolCallId);
            }
        });
        Observation observation = find(registration.containerName())
                .orElseThrow(() -> new IOException("沙箱实例不存在: " + registration.containerName()));
        requireOwnership(observation, registration);
        ObjectNode envelope = NODES.objectNode();
        envelope.put("toolCallId", toolCallId);
        envelope.put("name", block.name());
        ObjectNode arguments = block.arguments();
        arguments.remove("workdir");
        envelope.set("arguments", arguments);
        if (binding != null) {
            envelope.put("rootIdentity", binding.grant().identity());
            envelope.put("cwdIdentity", binding.identity());
        }
        envelope.put("excerptChars", excerptChars);
        edit.ifPresent(intent -> envelope.set("edit", JSON.valueToTree(intent)));
        List<String> command = new ArrayList<>(List.of(dockerBinary, "exec", "-i", "-w", cwd));
        command.addAll(options);
        command.addAll(List.of(registration.containerName(), worker));
        Process process = new ProcessBuilder(command).start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outputDrain = drainTo(process.getInputStream(), stdout);
        Thread errorDrain = drainTo(process.getErrorStream(), stderr);
        try (OutputStream input = process.getOutputStream()) {
            input.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
            input.flush();
        }
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            throw interrupted;
        }
        if (!finished) {
            process.destroyForcibly();
            outputDrain.join(1000);
            errorDrain.join(1000);
            throw new TimeoutException("Worker 执行超过时限: " + toolCallId);
        }
        outputDrain.join(2000);
        errorDrain.join(2000);
        int exitCode = process.exitValue();
        String receiptText = stdout.toString(StandardCharsets.UTF_8).trim();
        if (exitCode != 0) {
            throw new IOException("Worker 进程异常退出 (" + exitCode + "): "
                    + excerpt(stderr.toString(StandardCharsets.UTF_8)));
        }
        WorkerResult result = parseReceipt(receiptText);
        if (result.status() == WorkerStatus.SUCCESS
                && ("shell".equals(block.name()) != result.exitCode().isPresent()
                        || ("edit_file".equals(block.name()) && edit.isEmpty()) != result.edit().isPresent())) {
            throw new IOException("Worker 回执与工具阶段不匹配: " + block.name());
        }
        return result;
    }

    /**
     * 核对登记归属，停止整个环境及其在途执行和子进程。容器不存在时同样视为已确认停止。
     *
     * @param registration 需要停止的 Sandbox 登记
     * @throws IOException 无法核对实例归属或确认其已经停止
     * @throws InterruptedException 停止期间执行线程被中断
     */
    @Override
    public void stop(Registration registration) throws IOException, InterruptedException {
        Objects.requireNonNull(registration, "registration");
        Optional<Observation> found = find(registration.containerName());
        if (found.isEmpty()) {
            return;
        }
        requireOwnership(found.get(), registration);
        if (found.get().running()) {
            requireSuccess(List.of(dockerBinary, "stop", "-t", "0", registration.containerName()));
        }
        // 停止后容器已消失同样视为已确认停止。
        Optional<Observation> after = find(registration.containerName());
        if (after.isPresent() && after.get().running()) {
            throw new IOException("无法确认容器已停止: " + registration.containerName());
        }
    }

    /**
     * 核对登记归属后移除环境和该实例的临时网络配置，同时停止网关代理。
     * 已确认环境不存在时同样完成清理。
     *
     * @param registration 需要清理的 Sandbox 登记
     * @throws IOException 无法核对归属、移除容器或复核清理结果
     * @throws InterruptedException 清理期间执行线程被中断
     */
    @Override
    public void remove(Registration registration) throws IOException, InterruptedException {
        Objects.requireNonNull(registration, "registration");
        Optional<Observation> found = find(registration.containerName());
        if (found.isPresent()) {
            requireOwnership(found.get(), registration);
            CommandResult removed = run(List.of(dockerBinary, "rm", "-f", "-v", registration.containerName()));
            if (removed.exitCode() != 0 && find(registration.containerName()).isPresent()) {
                throw new IOException("无法移除容器: " + excerpt(removed.stderr()));
            }
        }
        if (registration.networkToolCallId().isPresent()) {
            // 联网环境按归属核对后清理代理容器与内部、出口两个网络，逐项确认结果。
            removeOwnedProxy(registration);
            removeOwnedNetwork(registration.containerName() + NETWORK_SUFFIX, registration.id());
            removeOwnedNetwork(registration.containerName() + EGRESS_SUFFIX, registration.id());
        }
        if (find(registration.containerName()).isPresent()) {
            throw new IOException("容器未被移除: " + registration.containerName());
        }
    }

    /**
     * 按登记组建容器创建参数。外部调用使用只读工作区和只读容器文件系统，
     * 其他环境挂载可写工作目录。联网环境使用本次调用的代理地址。
     *
     * @param environment 已登记的环境定义
     * @param networkName 联网环境的内部网络名，普通环境为空
     * @return docker create 的参数列表
     */
    private List<String> createArguments(Sandbox.Environment environment, String networkName) {
        Registration registration = environment.registration();
        List<String> arguments = new ArrayList<>();
        arguments.add(dockerBinary);
        arguments.add("create");
        arguments.add("--init");
        arguments.add("--name");
        arguments.add(registration.containerName());
        arguments.add("-w");
        arguments.add(WORKSPACE_MOUNT);
        if (networkName == null) {
            arguments.add("--network");
            arguments.add("none");
        } else {
            arguments.add("--network");
            arguments.add(networkName);
            // 代理容器全名可能超过容器内 DNS 解析上限，内部网络上使用固定短别名。
            String proxy = "http://" + PROXY_ALIAS + ":" + PROXY_PORT;
            for (String variable : List.of("HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy")) {
                arguments.add("-e");
                arguments.add(variable + "=" + proxy);
            }
            for (String variable : List.of("NO_PROXY", "no_proxy")) {
                arguments.add("-e");
                arguments.add(variable + "=");
            }
        }
        arguments.add("--label");
        arguments.add(LABEL_SANDBOX + "=" + registration.id());
        arguments.add("--label");
        arguments.add(LABEL_EXECUTION + "=" + registration.executionId());
        if (registration.networkToolCallId().isPresent()) {
            arguments.add("--label");
            arguments.add(LABEL_TOOL_CALL + "=" + registration.networkToolCallId().get());
        }
        Path workspace = environment.workingDirectory().toAbsolutePath().normalize();
        if (environment.externalToolCallId().isPresent()) {
            var user = new com.sun.security.auth.module.UnixSystem();
            arguments.addAll(List.of("--user", user.getUid() + ":" + user.getGid()));
            String source = "\"src=" + workspace.toString().replace("\"", "\"\"") + "\"";
            arguments.addAll(
                    List.of("--mount", "type=bind," + source + ",dst=/workspace,readonly,bind-recursive=disabled",
                            "--read-only", "--tmpfs", "/tmp:rw,nosuid,nodev", "--cap-drop=ALL",
                            "--security-opt=no-new-privileges"));
        } else {
            arguments.add("-v");
            arguments.add(workspace + ":" + WORKSPACE_MOUNT);
        }
        for (Sandbox.CacheMount cache : environment.cacheMounts()) {
            arguments.add("-v");
            arguments.add(cache.source().toAbsolutePath().normalize() + ":" + cache.destination());
        }
        arguments.add("--entrypoint");
        arguments.add("sleep");
        arguments.add(registration.imageIdentity());
        arguments.add("infinity");
        return arguments;
    }

    /** 生成包含全部挂载、镜像和运行参数的复用签名。
     * @param env 预期环境
     * @param trusted 可信镜像 ID
     * @return 参数摘要
     */
    String definition(Environment env, String trusted) {
        var fixed = new Registration("definition", "definition", "definition", "definition",
                env.registration().imageIdentity(), Optional.empty());
        var normalized = new Environment(fixed, env.workingDirectory(), env.cacheMounts(), List.of(),
                env.externalToolCallId());
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (String item : createArguments(normalized, null)) {
                digest.update(item.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(digest.digest(trusted.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 以只读镜像中的静态空闲程序创建可接管容器，禁用项目健康检查。
     * @param env 离线容器的逻辑定义
     * @param trusted 固定的可信镜像 ID
     * @param owner 环境的池归属
     * @param definition 逻辑环境的复用签名
     * @throws IOException 创建失败
     * @throws InterruptedException 创建被中断
     */
    void createRetained(Environment env, String trusted, String owner, String definition)
            throws IOException, InterruptedException {
        String image = containerPolicy.initialImage(env, owner, definition, trusted);
        List<String> args = createArguments(env, null);
        if (!imagePresent(image))
            throw new IOException("缺少 Sandbox 镜像: " + image);
        String volumes = control("image", "inspect", "--format",
                "{{range $name, $v := .Config.Volumes}}{{println $name}}{{end}}", image);
        Path runtime = Path.of(TRUSTED_WORKER).getParent();
        for (String volume : volumes.lines().toList()) {
            Path target = Path.of(volume).normalize();
            if (env.externalToolCallId().isPresent())
                throw new IOException("外部工作区镜像不得声明额外的数据卷: " + target);
            if (target.startsWith(runtime) || runtime.startsWith(target)) {
                throw new IOException("镜像卷与可信运行目录重叠: " + target);
            }
        }
        int entry = args.size() - 4;
        args.subList(entry, args.size()).clear();
        args.addAll(List.of("--pull=never", "--no-healthcheck", "--mount",
                "type=image,src=" + trusted + ",dst=/jadecode-runtime,image-subpath=usr/local/bin,readonly",
                "--entrypoint", TRUSTED_WORKER, image, "-idle"));
        requireSuccess(args);
    }

    /**
     * 在 Executor 领取之前对请求环境应用创建约束。
     * @param environment 领取请求的逻辑环境
     * @throws IOException 环境超出允许范围
     * @throws InterruptedException 核对过程被中断
     */
    void validateRetained(Environment environment) throws IOException, InterruptedException {
        containerPolicy.validate(environment);
    }

    /**
     * 将核对过的物理容器状态交给创建策略记录或复核。
     * @param physical 物理容器登记
     * @param observation 实际状态或已确认消失
     * @throws IOException 物理容器状态与策略不符，或无法保存观测
     * @throws InterruptedException 核查过程被中断
     */
    void observeRetained(Registration physical, Optional<Observation> observation)
            throws IOException, InterruptedException {
        containerPolicy.observed(physical, observation);
    }

    /**
     * 在 Sandbox 派发第一条 Worker 前向物理创建策略确认容器已就绪。
     * @param physical 物理容器登记
     * @param dockerId 已核实且提交的物理 ID
     * @throws IOException 无法确认或保存就绪状态
     */
    void retainedReady(Registration physical, String dockerId) throws IOException {
        containerPolicy.ready(physical, dockerId);
    }

    /** 运行容器控制命令并返回去除首尾空白的输出。
     * @param args Docker 子命令及参数
     * @return 命令输出
     * @throws IOException Docker 操作失败
     * @throws InterruptedException 操作被中断
     */
    String control(String... args) throws IOException, InterruptedException {
        var command = new ArrayList<String>();
        command.add(dockerBinary);
        command.addAll(List.of(args));
        var result = run(command);
        if (result.exitCode() != 0)
            throw new IOException("docker " + args[0] + " 失败: " + excerpt(result.stderr()));
        return result.stdout();
    }

    /** 读取容器实际端点，容器创建时的网络模式不随切换更新。
     * @param name 物理容器
     * @return 实际接入的网络名
     * @throws IOException 查验失败
     * @throws InterruptedException 查验被中断
     */
    List<String> endpoints(String name) throws IOException, InterruptedException {
        return control("inspect", "--format", "{{range $k, $v := .NetworkSettings.Networks}}{{println $k}}{{end}}",
                name).lines().toList();
    }

    /** 为调用创建隔离内网、出口网及到期退出的代理。
     * @param env 调用登记
     * @param name 工作容器
     * @param trusted 代理镜像 ID
     * @param deadline 固定截止毫秒
     * @throws IOException 拓扑创建或检查失败
     * @throws InterruptedException 开网被中断
     */
    void openNetwork(Environment env, String name, String trusted, long deadline)
            throws IOException, InterruptedException {
        Registration reg = env.registration();
        String inner = reg.containerName() + NETWORK_SUFFIX;
        String egress = reg.containerName() + EGRESS_SUFFIX;
        String label = LABEL_SANDBOX + "=" + reg.id();
        String callLabel = LABEL_TOOL_CALL + "=" + reg.networkToolCallId().orElseThrow();
        control("network", "create", "--internal", "-o", "com.docker.network.bridge.gateway_mode_ipv4=isolated",
                "--label", label, "--label", callLabel, inner);
        control("network", "create", "--label", label, "--label", callLabel, egress);
        control("network", "disconnect", "none", name);
        control("network", "connect", inner, name);
        if (!endpoints(name).equals(List.of(inner)))
            throw new IOException("工作容器实际联网端点不符");
        startProxyContainer(reg, env, inner, egress, trusted, deadline);
    }

    /** 获取本次代理在专属内网的地址，供单次 Worker 使用。
     * @param reg 联网登记
     * @return docker exec 的环境参数
     * @throws IOException 无法定位代理
     * @throws InterruptedException 查看代理被中断
     */
    List<String> proxyOptions(Registration reg) throws IOException, InterruptedException {
        String name = reg.containerName();
        String ip = control("inspect", "--format",
                "{{(index .NetworkSettings.Networks \"" + name + NETWORK_SUFFIX + "\").IPAddress}}",
                name + PROXY_SUFFIX);
        if (ip.isBlank())
            throw new IOException("代理内网端点缺失");
        var args = new ArrayList<String>();
        for (String key : List.of("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")) {
            args.addAll(List.of("-e", key + "=http://" + ip + ":" + PROXY_PORT));
        }
        args.addAll(List.of("-e", "NO_PROXY=", "-e", "no_proxy="));
        return args;
    }

    /** 撤销代理并恢复容器的断网端点，最后停止工作容器。
     * @param reg 单次联网登记
     * @param physical 物理容器登记
     * @param observation 已核对归属的容器状态
     * @throws IOException 停止或资源清理未确认
     * @throws InterruptedException 清理被中断
     */
    void closeNetwork(Registration reg, Registration physical, Optional<Observation> observation)
            throws IOException, InterruptedException {
        String name = physical.containerName();
        String inner = reg.containerName() + NETWORK_SUFFIX;
        try {
            removeOwnedProxy(reg);
            if (observation.isPresent()) {
                var nets = endpoints(name);
                if (!nets.equals(List.of("none"))) {
                    if (!nets.isEmpty() && !nets.equals(List.of(inner)))
                        throw new IOException("容器挂载了登记以外的网络");
                    if (nets.contains(inner) && !ownsNetwork(inner, reg.id()))
                        throw new IOException("联网登记的内部网络已消失");
                    if (!observation.get().running())
                        control("start", name);
                    if (nets.contains(inner))
                        control("network", "disconnect", inner, name);
                    control("network", "connect", "none", name);
                    if (!endpoints(name).equals(List.of("none")))
                        throw new IOException("未确认断网");
                }
            }
        } finally {
            if (observation.isPresent())
                stop(physical);
        }
        removeOwnedNetwork(inner, reg.id());
        removeOwnedNetwork(reg.containerName() + EGRESS_SUFFIX, reg.id());
    }

    /**
     * 把镜像标签或名称解析成本地不可变镜像 ID。正式服务在装配时用它固定环境定义，
     * 避免同名标签重新构建后改变已登记 run 或验收实例使用的镜像。
     *
     * @param image 镜像标签、名称或 ID
     * @return docker 报告的 {@code sha256:...} 镜像 ID
     * @throws IllegalArgumentException 镜像引用为空白
     * @throws IOException 镜像不存在或无法查询
     * @throws InterruptedException 查询期间执行线程被中断
     */
    public String resolveImageIdentity(String image) throws IOException, InterruptedException {
        Objects.requireNonNull(image, "image");
        if (image.isBlank()) {
            throw new IllegalArgumentException("镜像引用不能为空");
        }
        CommandResult result = run(List.of(dockerBinary, "image", "inspect", "--format", "{{.Id}}", image));
        if (result.exitCode() != 0) {
            throw new IOException("无法解析镜像 " + image + ": " + excerpt(result.stderr()));
        }
        String id = result.stdout().strip();
        if (id.isBlank()) {
            throw new IOException("镜像检查未返回 ID: " + image);
        }
        return id;
    }

    /**
     * 判断本地是否存在指定镜像标识。
     *
     * @param imageIdentity 镜像标识
     * @return 本地存在该镜像时为 true
     * @throws IOException 无法执行镜像检查
     * @throws InterruptedException 检查期间执行线程被中断
     */
    private boolean imagePresent(String imageIdentity) throws IOException, InterruptedException {
        CommandResult result = run(List.of(dockerBinary, "image", "inspect", imageIdentity));
        return result.exitCode() == 0;
    }

    /**
     * 创建并启动联网环境的白名单代理容器，并接入出口网络。
     * 代理运行 Harness 固定的可信镜像与按只读、无附加能力加固，
     * 与项目选定的执行镜像分离，按登记目标放行转发。
     *
     * @param registration 沙箱登记
     * @param environment 已登记的环境定义，提供获准访问的目标
     * @param internalNetwork 代理接收沙箱请求的内部网络
     * @param proxyImage 可信代理镜像
     * @param deadline 绝对截止毫秒，零表示由独立临时环境管理
     * @param egressNetwork 代理访问获准目标的出口网络
     * @throws IOException 创建或启动代理容器失败
     * @throws InterruptedException 创建期间执行线程被中断
     */
    private void startProxyContainer(Registration registration, Sandbox.Environment environment,
            String internalNetwork, String egressNetwork, String proxyImage, long deadline)
            throws IOException, InterruptedException {
        String proxyName = registration.containerName() + PROXY_SUFFIX;
        List<String> arguments = new ArrayList<>();
        arguments.add(dockerBinary);
        arguments.add("create");
        arguments.add("--name");
        arguments.add(proxyName);
        arguments.add("--network");
        arguments.add(internalNetwork);
        arguments.add("--network-alias");
        arguments.add(PROXY_ALIAS);
        // 代理只运行 Harness 固定的可信镜像，只读文件系统且不保留任何附加能力。
        arguments.add("--read-only");
        arguments.add("--cap-drop");
        arguments.add("ALL");
        arguments.add("--label");
        arguments.add(LABEL_SANDBOX + "=" + registration.id());
        arguments.add("--label");
        arguments.add(LABEL_EXECUTION + "=" + registration.executionId());
        arguments.add("--label");
        arguments.add(LABEL_TOOL_CALL + "=" + registration.networkToolCallId().orElse(""));
        arguments.add("--entrypoint");
        arguments.add(WORKER_PATH);
        arguments.add(proxyImage);
        if (deadline > 0) {
            arguments.add("-proxy-until");
            arguments.add(Long.toString(deadline));
        } else {
            arguments.add("-proxy");
        }
        for (String target : environment.networkTargets()) {
            arguments.add("-allow");
            arguments.add(target);
        }
        requireSuccess(arguments);
        requireSuccess(List.of(dockerBinary, "start", proxyName));
        requireSuccess(List.of(dockerBinary, "network", "connect", egressNetwork, proxyName));
    }

    /**
     * 按登记归属核对并移除代理容器，复核其已消失。容器不存在同样视为清理完成。
     *
     * @param registration 沙箱登记
     * @throws IOException 无法核对归属、移除容器或复核结果
     * @throws InterruptedException 清理期间执行线程被中断
     */
    void removeOwnedProxy(Registration registration) throws IOException, InterruptedException {
        String proxyName = registration.containerName() + PROXY_SUFFIX;
        Optional<Observation> proxy = find(proxyName);
        if (proxy.isEmpty()) {
            return;
        }
        requireOwnership(proxy.get(), registration);
        CommandResult removed = run(List.of(dockerBinary, "rm", "-f", proxyName));
        if (removed.exitCode() != 0 || find(proxyName).isPresent()) {
            throw new IOException("无法移除代理容器: " + proxyName + " " + excerpt(removed.stderr()));
        }
    }

    /**
     * 按标签归属核对后移除 Docker 网络，以 {@code docker network rm} 的成功回执作为
     * 清理完成依据。网络不存在同样视为清理完成，移除失败按错误返回。
     *
     * @param networkName 网络名
     * @param sandboxId 期望归属的沙箱实例 ID
     * @throws IOException 无法核对状态、归属不符或移除失败
     * @throws InterruptedException 清理期间执行线程被中断
     */
    private void removeOwnedNetwork(String networkName, String sandboxId) throws IOException, InterruptedException {
        if (!ownsNetwork(networkName, sandboxId))
            return;
        CommandResult removed = run(List.of(dockerBinary, "network", "rm", networkName));
        if (removed.exitCode() != 0) {
            throw new IOException("无法移除网络，可能有容器仍接入: " + networkName + " " + excerpt(removed.stderr()));
        }
    }

    /**
     * 核对实际网桥带有本次登记的标签。
     * @param networkName 网桥名
     * @param sandboxId 本次调用的沙箱登记
     * @return 网络存在且归属相符时为真
     * @throws IOException 归属不符或无法查验
     * @throws InterruptedException 查验被中断
     */
    private boolean ownsNetwork(String networkName, String sandboxId) throws IOException, InterruptedException {
        CommandResult inspected = run(List.of(dockerBinary, "network", "inspect", "--format",
                "{{index .Labels \"jadecodeii.sandbox.id\"}}", networkName));
        if (inspected.exitCode() != 0) {
            if (inspected.stderr().contains("not found") || inspected.stderr().contains("No such network")) {
                return false;
            }
            throw new IOException("无法核对网络状态: " + networkName + " " + excerpt(inspected.stderr()));
        }
        if (!inspected.stdout().equals(sandboxId)) {
            throw new IOException("网络归属与登记不符: " + networkName);
        }
        return true;
    }

    /**
     * 尽力清理联网环境已建立的代理容器与网络，清理失败不掩盖原始异常。
     *
     * @param registration 沙箱登记
     * @param internalNetwork 内部网络名
     * @param egressNetwork 出口网络名
     */
    private void cleanUpNetworkTopology(Registration registration, String internalNetwork, String egressNetwork) {
        if (internalNetwork == null)
            return;
        try {
            removeOwnedProxy(registration);
            removeOwnedNetwork(internalNetwork, registration.id());
            removeOwnedNetwork(egressNetwork, registration.id());
        } catch (IOException ignored) {
            // 持久登记保留资源名，后续停止确认会继续核对归属。
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 复核容器标签与登记一致。
     *
     * @param observation 容器的实际归属与状态
     * @param registration 期望的沙箱登记
     * @throws IOException 归属不一致
     */
    private static void requireOwnership(Observation observation, Registration registration) throws IOException {
        if (!observation.sandboxId().equals(registration.id())
                || !observation.executionId().equals(registration.executionId())) {
            throw new IOException("实例归属与登记不符: " + registration.containerName());
        }
    }

    /**
     * 解析 Worker 的单行 JSON 回执。
     *
     * @param receiptText Worker 标准输出文本
     * @return 结构化执行结果
     * @throws IOException 回执缺失、不是对象、字段无效或状态未知
     */
    private static WorkerResult parseReceipt(String receiptText) throws IOException {
        JsonNode root;
        try {
            root = JSON.readTree(receiptText);
        } catch (IOException invalid) {
            throw new IOException("Worker 回执不是有效 JSON: " + excerpt(receiptText));
        }
        if (root == null || !root.isObject() || !root.path("status").isTextual()
                || !root.path("payload").isTextual()) {
            throw new IOException("Worker 回执缺少状态或正文: " + excerpt(receiptText));
        }
        WorkerStatus status;
        try {
            status = WorkerStatus.valueOf(root.path("status").asText());
        } catch (IllegalArgumentException unknown) {
            throw new IOException("未知的 Worker 状态: " + root.path("status").asText());
        }
        JsonNode exit = root.get("exitCode");
        if (exit != null && (!exit.isIntegralNumber() || !exit.canConvertToInt())) {
            throw new IOException("Worker 退出码不是整数");
        }
        Optional<FileEditIntentStore.Intent> edit = Optional.empty();
        if (root.has("edit")) {
            FileEditIntentStore.Intent intent = JSON.treeToValue(root.get("edit"), FileEditIntentStore.Intent.class);
            if (intent == null || intent.path() == null || intent.originalSha256() == null
                    || intent.resultSha256() == null || !intent.originalSha256().matches("[0-9a-f]{64}")
                    || !intent.resultSha256().matches("[0-9a-f]{64}")) {
                throw new IOException("Worker 编辑准备回执缺少有效摘要");
            }
            edit = Optional.of(intent);
        }
        return new WorkerResult(status, root.path("payload").asText(),
                exit == null ? OptionalInt.empty() : OptionalInt.of(exit.intValue()), edit);
    }

    /**
     * 执行一条 docker 命令并收集输出。
     *
     * @param arguments 不含 docker 可执行文件的命令参数
     * @return 退出码与标准输出、标准错误
     * @throws IOException 无法启动进程
     * @throws InterruptedException 等待期间执行线程被中断
     */
    private CommandResult run(List<String> arguments) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(arguments).start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread errorDrain = drainTo(process.getErrorStream(), stderr);
        try (InputStream output = process.getInputStream()) {
            output.transferTo(stdout);
        }
        // 中断不撤回已送至 Docker 的变更，待原命令实际退出才释放本代操作锁。
        int exitCode;
        try {
            exitCode = process.waitFor();
            errorDrain.join();
        } catch (InterruptedException interrupted) {
            process.onExit().join();
            throw interrupted;
        }
        return new CommandResult(exitCode, stdout.toString(StandardCharsets.UTF_8).trim(),
                stderr.toString(StandardCharsets.UTF_8).trim());
    }

    /**
     * 执行一条 docker 命令，非零退出按失败抛出。
     *
     * @param arguments 命令参数
     * @throws IOException 命令以非零码退出
     * @throws InterruptedException 等待期间执行线程被中断
     */
    private void requireSuccess(List<String> arguments) throws IOException, InterruptedException {
        CommandResult result = run(arguments);
        if (result.exitCode() != 0) {
            throw new IOException("docker 命令失败: " + arguments.get(1) + " " + excerpt(result.stderr()));
        }
    }

    /**
     * 建立把一个流完整复制到缓冲区的后台线程。
     *
     * @param from 来源流
     * @param into 目标缓冲区
     * @return 已启动的后台线程
     */
    private static Thread drainTo(InputStream from, ByteArrayOutputStream into) {
        Thread drain = new Thread(() -> {
            try {
                from.transferTo(into);
            } catch (IOException failure) {
                // 流中断按已读内容处理
            }
        });
        drain.setDaemon(true);
        drain.start();
        return drain;
    }

    /**
     * 截取文本首段用于错误信息。
     *
     * @param text 原始文本
     * @return 不超过两百字符的截断文本
     */
    private static String excerpt(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    /**
     * 保存一次 docker 命令的退出码与输出。
     *
     * @param exitCode 进程退出码
     * @param stdout 标准输出文本
     * @param stderr 标准错误文本
     */
    private record CommandResult(int exitCode, String stdout, String stderr) {
    }
}
