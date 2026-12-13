package com.jadecode.harness.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 本地 HTTP 桩服务，捕获适配器发出的请求并按登记顺序回放固定响应。
 * 供 Anthropic 协议适配器验收使用，不访问外部网络。
 */
final class AnthropicStubServer implements AutoCloseable {

    /** 解析捕获请求正文使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 桩服务实例。 */
    private final HttpServer server;

    /** 已捕获的请求，按到达顺序供测试断言。 */
    private final LinkedBlockingQueue<CapturedRequest> requests = new LinkedBlockingQueue<>();

    /** 按登记顺序回放的固定响应。 */
    private final LinkedBlockingQueue<StubResponse> responses = new LinkedBlockingQueue<>();

    /**
     * 在临时端口启动桩服务。
     *
     * @throws IOException 无法绑定本地端口
     */
    private AnthropicStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            CapturedRequest captured = new CapturedRequest(exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(), flatten(exchange.getRequestHeaders()),
                    exchange.getRequestBody().readAllBytes());
            requests.add(captured);
            StubResponse response = responses.poll();
            byte[] payload = response == null ? new byte[0]
                    : response.body().getBytes(StandardCharsets.UTF_8);
            if (response != null && response.contentType() != null) {
                exchange.getResponseHeaders().set("Content-Type", response.contentType());
            }
            if (response == null || response.status() != 200) {
                exchange.sendResponseHeaders(response == null ? 500 : response.status(), payload.length);
            } else {
                exchange.sendResponseHeaders(200, 0);
            }
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
                out.flush();
            }
            exchange.close();
        });
        server.start();
    }

    /**
     * 启动一个新的桩服务。
     *
     * @return 已监听临时端口的桩服务
     * @throws IOException 无法绑定本地端口
     */
    static AnthropicStubServer start() throws IOException {
        return new AnthropicStubServer();
    }

    /**
     * 登记下一请求要回放的固定响应。
     *
     * @param response 固定响应
     */
    void enqueue(StubResponse response) {
        responses.add(Objects.requireNonNull(response, "response"));
    }

    /**
     * 等待并返回下一个已捕获的请求。
     *
     * @return 适配器发出的请求
     * @throws InterruptedException 等待期间线程被中断
     */
    CapturedRequest awaitRequest() throws InterruptedException {
        CapturedRequest request = requests.poll(5, TimeUnit.SECONDS);
        if (request == null) {
            throw new IllegalStateException("桩服务在时限内未收到请求");
        }
        return request;
    }

    /**
     * 检查尚未由测试读取的请求记录。
     *
     * @return 已捕获但尚未读取请求时为 true
     */
    boolean hasCapturedRequests() {
        return !requests.isEmpty();
    }

    /**
     * 返回桩服务的 Base URL，不带末尾斜杠。
     *
     * @return 适配器应使用的 Base URL
     */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 停止桩服务。
     */
    @Override
    public void close() {
        server.stop(0);
    }

    /**
     * 把多值请求头压平为单值映射，保留原始字段名。
     *
     * @param headers 原始多值请求头
     * @return 各请求头的首个取值
     */
    private static Map<String, String> flatten(Map<String, List<String>> headers) {
        Map<String, String> flattened = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            flattened.put(header.getKey(), header.getValue().getFirst());
        }
        return flattened;
    }

    /** 一次固定响应的回放定义。 */
    record StubResponse(int status, String contentType, String body) {
    }

    /** 一次被捕获请求的方法、路径、请求头和正文。 */
    record CapturedRequest(String method, String path, Map<String, String> headers, byte[] body) {

        /**
         * 返回指定请求头的取值，按字段名忽略大小写。
         *
         * @param name 请求头名称
         * @return 该请求头的取值，未发送时为空
         */
        Optional<String> header(String name) {
            String direct = headers.get(name);
            if (direct != null) {
                return Optional.of(direct);
            }
            return headers.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(name)).findFirst()
                    .map(Map.Entry::getValue);
        }

        /**
         * 把请求正文解析为 JSON 节点。
         *
         * @return 已解析的请求体
         * @throws IllegalStateException 正文不是有效 JSON
         */
        JsonNode bodyJson() {
            try {
                return JSON.readTree(body);
            } catch (IOException invalid) {
                throw new IllegalStateException("捕获的请求体不是有效 JSON", invalid);
            }
        }
    }
}
