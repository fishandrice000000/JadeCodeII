package com.jadecode.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.tool.Sandbox.CreationResult;
import com.jadecode.harness.tool.Sandbox.Environment;
import com.jadecode.harness.tool.Sandbox.Observation;
import com.jadecode.harness.tool.Sandbox.Registration;
import com.jadecode.harness.tool.Sandbox.WorkerResult;
import com.jadecode.harness.tool.Sandbox.WorkerStatus;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 以真实 Docker 与指定镜像验收沙箱：结构化写入与编辑、按容器名定位与重建、
 * 超时停止与副作用核对、受控联网的范围限定、遗留实例的定位与清理。
 */
class DockerSandboxTest {

    /** 验收使用的执行镜像，先运行 scripts/build-sandbox-image.sh 构建。 */
    private static final String IMAGE = "jadecodeii-sandbox:dev";

    /** 构造调用块使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 每个测试独立的临时目录，存放工作目录。 */
    @TempDir
    Path folder;

    /** 本测试使用的沙箱实现。 */
    private final DockerSandbox sandbox = new DockerSandbox();

    /** 本测试创建的登记，测试结束后统一清理。 */
    private final List<Registration> created = new ArrayList<>();

    /** 本测试启动的容器化受控目标，测试结束后统一移除。 */
    private final List<String> targetContainers = new ArrayList<>();

    /**
     * 确认 docker、openssl 可用且两个镜像已构建。
     *
     * @throws Exception docker、openssl 或镜像不可用
     */
    @BeforeAll
    static void requireDockerAndImage() throws Exception {
        Process check = new ProcessBuilder("docker", "image", "inspect", IMAGE).start();
        assertTrue(check.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, check.exitValue(), "缺少执行镜像 " + IMAGE + "，先运行 scripts/build-sandbox-image.sh");
        Process proxyImage = new ProcessBuilder("docker", "image", "inspect", "jadecodeii-gatekeeper:dev").start();
        assertTrue(proxyImage.waitFor(60, TimeUnit.SECONDS), "docker 命令不可用");
        assertEquals(0, proxyImage.exitValue(), "缺少代理镜像 jadecodeii-gatekeeper:dev");
        Process openssl = new ProcessBuilder("openssl", "version").start();
        assertTrue(openssl.waitFor(30, TimeUnit.SECONDS), "openssl 不可用");
        assertEquals(0, openssl.exitValue(), "本机缺少 openssl，无法生成测试证书");
    }

    /**
     * 清理本测试创建的全部容器化受控目标与沙箱。目标容器先于沙箱清理，
     * 否则仍接在出口网络上的容器会让网络移除失败并残留。
     *
     * @throws Exception 清理失败
     */
    @AfterEach
    void cleanUpSandboxes() throws Exception {
        for (String target : targetContainers) {
            new ProcessBuilder("docker", "rm", "-f", target).start().waitFor(30, TimeUnit.SECONDS);
        }
        targetContainers.clear();
        for (Registration registration : created) {
            try {
                sandbox.stop(registration);
                sandbox.remove(registration);
            } catch (IOException failure) {
                // 单个实例清理失败不影响其余清理，由容器名唯一性避免累积影响
            }
        }
        created.clear();
    }

    /**
     * 真实 Worker 创建、覆盖和编辑普通文件，路径规则拒绝越界与符号链接。
     */
    @Test
    void workerWritesAndEditsFiles() throws Exception {
        Registration registration = offlineRegistration("sandbox-a1");
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(registration, workspace)));
        created.add(registration);
        assertEquals(WorkerStatus.SUCCESS, execute(registration, "tool-1", "write_file",
                NODES.objectNode().put("path", "notes.txt").put("content", "hello\n")).status());
        assertEquals(WorkerStatus.SUCCESS, execute(registration, "tool-2", "write_file",
                NODES.objectNode().put("path", "notes.txt").put("content", "first\nworld\nend\n")).status());
        ObjectNode edits = NODES.objectNode().put("path", "notes.txt");
        edits.putArray("edits").addObject().put("oldText", "first").put("newText", "begin");
        edits.withArray("edits").addObject().put("oldText", "end").put("newText", "finish");
        ToolCallBlock edit = new ToolCallBlock("provider-edit", "edit_file", edits);
        WorkerResult plan = sandbox.execute(registration, "tool-edit", edit, Duration.ofSeconds(10), 4000,
                Optional.empty());
        assertEquals(WorkerStatus.SUCCESS, plan.status());
        assertEquals("first\nworld\nend\n", Files.readString(workspace.resolve("notes.txt")));
        assertEquals(WorkerStatus.SUCCESS, sandbox.execute(registration, "tool-edit", edit, Duration.ofSeconds(10),
                4000, plan.edit()).status());
        WorkerResult read = execute(registration, "tool-5", "read_file",
                NODES.objectNode().put("path", "notes.txt").put("offset", 2).put("limit", 1));
        assertEquals(WorkerStatus.SUCCESS, read.status());
        assertTrue(read.payload().contains("\nworld\n"));
        assertTrue(read.payload().contains("\"offset\":3"));
        assertFalse(read.payload().contains("\nfinish\n"));
        WorkerResult grep = execute(registration, "tool-grep", "grep",
                NODES.objectNode().put("pattern", "world|other").put("context", 1).put("glob", "*.txt"));
        assertEquals(WorkerStatus.SUCCESS, grep.status());
        assertTrue(grep.payload().contains("notes.txt:2:world"));
        assertTrue(grep.payload().contains("notes.txt-3-finish"));
        // 越界路径与符号链接拒绝
        WorkerResult escape = execute(registration, "tool-6", "write_file",
                NODES.objectNode().put("path", "../escape.txt").put("content", "x"));
        assertEquals(WorkerStatus.INVALID_ARGUMENTS, escape.status());
        assertEquals(WorkerStatus.SUCCESS, execute(registration, "tool-7", "shell",
                NODES.objectNode().put("command", "ln -s /etc linkdir")).status());
        WorkerResult symlink = execute(registration, "tool-8", "write_file",
                NODES.objectNode().put("path", "linkdir/passwd").put("content", "x"));
        assertEquals(WorkerStatus.INVALID_ARGUMENTS, symlink.status());
        // 宿主核对：Workspace 只出现已执行的写入
        assertEquals("begin\nworld\nfinish\n", Files.readString(workspace.resolve("notes.txt")));
        assertFalse(Files.exists(workspace.resolve("escape.txt")));
    }

    /**
     * 按唯一容器名定位、核对归属、停止并按原环境重建，挂载的工作目录内容保留。
     */
    @Test
    void sandboxIsLocatedStoppedAndRebuiltFromRegistration() throws Exception {
        Registration registration = offlineRegistration("sandbox-a1");
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Files.writeString(workspace.resolve("kept.txt"), "kept\n");
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(registration, workspace)));
        created.add(registration);
        Observation observation = sandbox.find(registration.containerName()).orElseThrow();
        assertEquals(registration.id(), observation.sandboxId());
        assertEquals(registration.executionId(), observation.executionId());
        assertTrue(observation.running());
        WorkerResult read = execute(registration, "tool-1", "read_file",
                NODES.objectNode().put("path", "kept.txt"));
        assertEquals(WorkerStatus.SUCCESS, read.status());
        assertTrue(read.payload().endsWith("kept\n"));
        // 停止后可核对为未运行，归属不符的登记被拒绝
        sandbox.stop(registration);
        assertFalse(sandbox.find(registration.containerName()).orElseThrow().running());
        Registration foreign = new Registration("other-sandbox", "run-x", "other-execution",
                registration.containerName(), IMAGE, Optional.empty());
        assertThrows(IOException.class, () -> sandbox.stop(foreign));
        assertThrows(IOException.class, () -> sandbox.remove(foreign));
        // 移除后按原环境重建，沿用原容器名与同一工作目录
        sandbox.remove(registration);
        assertTrue(sandbox.find(registration.containerName()).isEmpty());
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(registration, workspace)));
        assertTrue(sandbox.find(registration.containerName()).orElseThrow().running());
        assertTrue(execute(registration, "tool-2", "read_file",
                NODES.objectNode().put("path", "kept.txt")).payload().endsWith("kept\n"));
    }

    /**
     * 工具超时后整个旧沙箱停止，Workspace 副作用仍可核对，后续调用在重建环境中执行。
     */
    @Test
    void shellTimeoutStopsWholeSandboxAndSideEffectsRemain() throws Exception {
        Registration registration = offlineRegistration("sandbox-a1");
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(registration, workspace)));
        created.add(registration);
        // 超时的调用先写入再挂起
        assertThrows(TimeoutException.class, () -> execute(registration, "tool-slow", "shell",
                NODES.objectNode().put("command", "echo done > before.txt; sleep 300"), Duration.ofSeconds(2)));
        assertTrue(sandbox.find(registration.containerName()).orElseThrow().running());
        // 停止整个沙箱并确认
        sandbox.stop(registration);
        assertFalse(sandbox.find(registration.containerName()).orElseThrow().running());
        // 宿主核对超时前已产生的副作用
        assertEquals("done\n", Files.readString(workspace.resolve("before.txt")));
        // 后续调用在按原环境重建的沙箱中执行
        sandbox.remove(registration);
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(registration, workspace)));
        WorkerResult after = execute(registration, "tool-after", "read_file",
                NODES.objectNode().put("path", "before.txt"));
        assertEquals(WorkerStatus.SUCCESS, after.status());
        assertTrue(after.payload().endsWith("done\n"));
    }

    /**
     * 默认断网沙箱无法访问测试目标；联网临时沙箱经代理只可达获准的 HTTPS 目标，
     * 裸主机登记按 443 放行，TLS 由客户端校验，明文请求与未登记目标拒绝，
     * 宿主网桥不分配 IPv4 地址且宿主服务不可直连，临时环境只接受登记绑定的调用。
     */
    @Test
    void networkedSandboxReachesOnlyAuthorizedTargets() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        String targetA = uniqueContainerName() + "-target-a";
        String targetB = uniqueContainerName() + "-target-b";
        Path certificatesA = generateCertificates(targetA);
        Path certificatesB = generateCertificates(targetB);
        // 默认断网沙箱：访问失败
        Registration offline = offlineRegistration("sandbox-offline");
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(offline, workspace)));
        created.add(offline);
        WorkerResult direct = execute(offline, "tool-off", "shell", NODES.objectNode()
                .put("command", "curl -sSf --max-time 20 https://" + targetA + "/hello"));
        assertFalse(direct.payload().contains("TARGET-A-OK"), direct.payload());
        // 联网临时沙箱：证书目录以依赖缓存挂载进沙箱供客户端校验，裸主机登记 A（默认 443），B 不登记
        Registration networked = new Registration("sandbox-net", "run-x", "execution-x", uniqueContainerName(),
                IMAGE, Optional.of("tool-net"));
        Environment networkedEnvironment = new Environment(networked, workspace,
                List.of(new Sandbox.CacheMount(certificatesA.toAbsolutePath(), "/certs")), List.of(targetA),
                Optional.empty());
        assertEquals(CreationResult.CREATED, sandbox.create(networkedEnvironment));
        created.add(networked);
        // 两个受控 TLS 测试目标挂在出口网络上，代理只能按登记放行 CONNECT
        startTlsTarget(targetA, networked.containerName() + "-egress", "TARGET-A-OK", certificatesA);
        startTlsTarget(targetB, networked.containerName() + "-egress", "TARGET-B-OK", certificatesB);
        WorkerResult reach = execute(networked, "tool-net", "shell", NODES.objectNode()
                .put("command", "curl --cacert /certs/server.pem -sSf --max-time 20 https://" + targetA + "/hello"));
        assertTrue(reach.payload().contains("TARGET-A-OK"), reach.payload());
        // 未登记目标拒绝
        WorkerResult blocked = execute(networked, "tool-net", "shell", NODES.objectNode()
                .put("command", "curl --cacert /certs/server.pem -sSf --max-time 20 https://" + targetB + "/hello"));
        assertFalse(blocked.payload().contains("TARGET-B-OK"), blocked.payload());
        // 明文 HTTP 一律拒绝
        WorkerResult plainRejected = execute(networked, "tool-net", "shell",
                NODES.objectNode().put("command", "curl --cacert /certs/server.pem -sS -o /dev/null "
                        + "-w %{http_code} --max-time 20 http://" + targetA + "/hello"));
        assertTrue(plainRejected.payload().contains("403"), plainRejected.payload());
        // 内部网桥不分配 IPv4 地址：网段无网关，宿主侧接口无 IPv4
        String ipam = dockerOutput("network", "inspect", "--format", "{{json .IPAM.Config}}",
                networked.containerName() + "-net");
        assertFalse(ipam.contains("Gateway"), ipam);
        String networkId = dockerOutput("network", "inspect", "--format", "{{.Id}}",
                networked.containerName() + "-net");
        Process bridgeAddress = new ProcessBuilder("ip", "-4", "-o", "addr", "show",
                "br-" + networkId.substring(0, 12)).start();
        ByteArrayOutputStream bridgeOutput = new ByteArrayOutputStream();
        Thread bridgeDrain = new Thread(() -> {
            try {
                bridgeAddress.getInputStream().transferTo(bridgeOutput);
            } catch (IOException failure) {
                // 流中断按已读内容处理
            }
        });
        bridgeDrain.setDaemon(true);
        bridgeDrain.start();
        assertTrue(bridgeAddress.waitFor(30, TimeUnit.SECONDS), "ip 命令超时");
        bridgeDrain.join(2000);
        assertEquals(0, bridgeAddress.exitValue(), "网桥接口查询失败");
        assertTrue(bridgeOutput.toString(StandardCharsets.UTF_8).isBlank(),
                "宿主侧网桥不应分配 IPv4 地址: " + bridgeOutput);
        // 宿主网桥地址上的服务（含 0.0.0.0 监听）不可直连
        HttpServer hostService = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        hostService.createContext("/hello", exchange -> {
            byte[] body = "HOST-SERVICE-OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        hostService.start();
        try {
            String hostAddress = "http://172.17.0.1:" + hostService.getAddress().getPort() + "/hello";
            WorkerResult directHost = execute(networked, "tool-net", "shell", NODES.objectNode()
                    .put("command", "curl --noproxy '*' -sSf --max-time 8 " + hostAddress));
            assertFalse(directHost.payload().contains("HOST-SERVICE-OK"), directHost.payload());
        } finally {
            hostService.stop(0);
        }
        // 无代理直连获准目标也无法解析，范围限定只能经代理
        WorkerResult directTarget = execute(networked, "tool-net", "shell", NODES.objectNode()
                .put("command", "curl --noproxy '*' --cacert /certs/server.pem -sSf --max-time 8 https://"
                        + targetA + "/hello"));
        assertFalse(directTarget.payload().contains("TARGET-A-OK"), directTarget.payload());
        // 后续普通调用仍使用默认断网环境
        WorkerResult stillOffline = execute(offline, "tool-off-2", "shell", NODES.objectNode()
                .put("command", "curl -sSf --max-time 20 https://" + targetA + "/hello"));
        assertFalse(stillOffline.payload().contains("TARGET-A-OK"), stillOffline.payload());
        // 临时联网环境只接受登记绑定的调用
        assertThrows(IllegalArgumentException.class, () -> execute(networked, "tool-other", "shell",
                NODES.objectNode().put("command", "true")));
    }

    /**
     * docker 查询失败不能被当作容器不存在：命令不可执行时按核对失败抛出。
     */
    @Test
    void queryFailureIsNotTreatedAsAbsence() {
        DockerSandbox broken = new DockerSandbox("docker-definitely-missing-command");
        assertThrows(IOException.class, () -> broken.find("some-container"));
        assertThrows(IOException.class, () -> broken
                .create(offlineEnvironment(offlineRegistration("sandbox-broken"), folder.resolve("ws"))));
    }

    /**
     * 外层进程退出后的遗留联网沙箱按已登记容器名定位并清理，容器与网络一并移除。
     */
    @Test
    void leftoverNetworkedSandboxIsLocatedAndCleanedUp() throws Exception {
        Path workspace = Files.createDirectories(folder.resolve("workspace"));
        Registration networked = new Registration("sandbox-net", "run-x", "execution-x", uniqueContainerName(),
                IMAGE, Optional.of("tool-net"));
        Environment networkedEnvironment = new Environment(networked, workspace, List.of(), List.of("example.invalid"),
                Optional.empty());
        assertEquals(CreationResult.CREATED, sandbox.create(networkedEnvironment));
        created.add(networked);
        // 模拟外层进程退出后的遗留：实例仍在运行，按登记定位并直接清理
        Observation leftover = sandbox.find(networked.containerName()).orElseThrow();
        assertEquals(networked.id(), leftover.sandboxId());
        assertTrue(leftover.running());
        sandbox.remove(networked);
        assertTrue(sandbox.find(networked.containerName()).isEmpty());
        // 内部网络、出口网络与代理容器一并清理
        assertEquals(1, new ProcessBuilder("docker", "network", "inspect",
                networked.containerName() + "-net").start().waitFor());
        assertEquals(1, new ProcessBuilder("docker", "network", "inspect",
                networked.containerName() + "-egress").start().waitFor());
        assertEquals(1, new ProcessBuilder("docker", "container", "inspect",
                networked.containerName() + "-proxy").start().waitFor());
        // 清理后默认沙箱不受影响
        Registration offline = offlineRegistration("sandbox-after");
        assertEquals(CreationResult.CREATED, sandbox.create(offlineEnvironment(offline, workspace)));
        created.add(offline);
        assertEquals(WorkerStatus.SUCCESS, execute(offline, "tool-after", "shell",
                NODES.objectNode().put("command", "echo ok")).status());
    }

    /**
     * 本地缺少登记镜像时不创建容器并报告缺失版本。
     */
    @Test
    void missingImageIsReportedWithoutCreatingContainer() throws Exception {
        Registration registration = new Registration("sandbox-missing", "run-x", "execution-x",
                uniqueContainerName(), "jadecodeii-sandbox:missing-version", Optional.empty());
        assertEquals(CreationResult.IMAGE_MISSING,
                sandbox.create(offlineEnvironment(registration, Files.createDirectories(folder.resolve("ws")))));
        assertTrue(sandbox.find(registration.containerName()).isEmpty());
    }

    /**
     * 在已登记环境中执行一条调用并等待回执。
     *
     * @param registration 执行使用的登记
     * @param toolCallId 持久调用 ID
     * @param name 工具名
     * @param arguments 参数对象
     * @return Worker 回执
     * @throws Exception 执行失败
     */
    private WorkerResult execute(Registration registration, String toolCallId, String name, ObjectNode arguments)
            throws Exception {
        return execute(registration, toolCallId, name, arguments, Duration.ofSeconds(60));
    }

    /**
     * 在已登记环境中执行一条调用并按指定时限等待回执。
     *
     * @param registration 执行使用的登记
     * @param toolCallId 持久调用 ID
     * @param name 工具名
     * @param arguments 参数对象
     * @param timeout 等待时限
     * @return Worker 回执
     * @throws Exception 执行失败或超时
     */
    private WorkerResult execute(Registration registration, String toolCallId, String name, ObjectNode arguments,
            Duration timeout) throws Exception {
        return sandbox.execute(registration, toolCallId, new ToolCallBlock("provider-call", name, arguments),
                timeout, 4000, Optional.empty());
    }

    /**
     * 构造一个默认断网的环境定义。
     *
     * @param registration 沙箱登记
     * @param workspace 宿主机工作目录
     * @return 环境定义
     */
    private static Environment offlineEnvironment(Registration registration, Path workspace) {
        return new Environment(registration, workspace, List.of(), List.of(), Optional.empty());
    }

    /**
     * 构造默认断网环境的登记。
     *
     * @param sandboxId 沙箱实例 ID
     * @return 登记记录
     */
    private Registration offlineRegistration(String sandboxId) {
        return new Registration(sandboxId, "run-x", "execution-x", uniqueContainerName(), IMAGE, Optional.empty());
    }

    /**
     * 生成唯一的容器名。
     *
     * @return 带随机后缀的容器名
     */
    private static String uniqueContainerName() {
        return "jadecodeii-test-" + UUID.randomUUID();
    }

    /**
     * 执行一条 docker 命令并返回标准输出。
     *
     * @param arguments 不含 docker 可执行文件的命令参数
     * @return 标准输出文本
     * @throws Exception 命令失败或中断
     */
    private static String dockerOutput(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> {
            try {
                process.getInputStream().transferTo(output);
            } catch (IOException failure) {
                // 流中断按已读内容处理
            }
        });
        drain.setDaemon(true);
        drain.start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "docker 命令超时: " + String.join(" ", arguments));
        assertEquals(0, process.exitValue(), "docker 命令失败: " + String.join(" ", arguments));
        drain.join(2000);
        return output.toString(StandardCharsets.UTF_8).trim();
    }

    /**
     * 为指定主机名生成自签名的服务证书与私钥。
     *
     * @param host 证书对应的主机名
     * @return 含 server.pem 与 server.key 的目录
     * @throws Exception 证书生成失败
     */
    private Path generateCertificates(String host) throws Exception {
        Path directory = Files.createDirectories(folder.resolve("certs-" + host));
        Process generate = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days",
                "1", "-keyout", directory.resolve("server.key").toString(),
                "-out", directory.resolve("server.pem").toString(), "-subj", "/CN=" + host,
                "-addext", "subjectAltName=DNS:" + host).start();
        assertTrue(generate.waitFor(60, TimeUnit.SECONDS), "openssl 生成证书超时: " + host);
        assertEquals(0, generate.exitValue(), "openssl 生成证书失败: " + host);
        return directory;
    }

    /**
     * 在出口网络上启动一个返回固定正文的容器化受控 TLS 目标。
     *
     * @param containerName 目标容器名
     * @param egressNetwork 目标接入的出口网络
     * @param marker 目标返回的正文标记
     * @param certificateDirectory 含服务证书与私钥的目录
     * @throws Exception 目标创建或启动失败
     */
    private void startTlsTarget(String containerName, String egressNetwork, String marker,
            Path certificateDirectory) throws Exception {
        Process create = new ProcessBuilder("docker", "create", "--name", containerName, "--network", egressNetwork,
                "-v", certificateDirectory.toAbsolutePath() + ":/certs:ro", "--entrypoint",
                "/usr/local/bin/jadecode-worker", IMAGE, "-tlsserve", marker, "/certs/server.pem",
                "/certs/server.key").start();
        assertTrue(create.waitFor(60, TimeUnit.SECONDS), "目标容器创建超时");
        assertEquals(0, create.exitValue(), "目标容器创建失败: " + containerName);
        Process start = new ProcessBuilder("docker", "start", containerName).start();
        assertTrue(start.waitFor(60, TimeUnit.SECONDS), "目标容器启动超时");
        assertEquals(0, start.exitValue(), "目标容器启动失败: " + containerName);
        targetContainers.add(containerName);
    }
}
