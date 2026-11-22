package com.jadecode.app.web.http;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 从类路径提供 Web UI 的固定静态资源。
 * 路径只按显式映射解析，不拼接用户输入，因此不会暴露目录遍历。
 */
final class StaticResources {

    /** 静态资源的类路径位置和媒体类型。 */
    private static final Map<String, Resource> RESOURCES = resources();

    /**
     * 判断请求路径是否属于静态资源。
     *
     * @param path 请求路径
     * @return 有对应资源时为 true
     */
    boolean handles(String path) {
        return RESOURCES.containsKey(path);
    }

    /**
     * 写出静态资源。只允许 GET 和 HEAD。
     *
     * @param exchange 当前 HTTP 交换
     * @param path 请求路径
     * @throws IOException 读取资源或写出响应失败
     * @throws ApiException 方法不允许或资源缺失
     */
    void serve(HttpExchange exchange, String path) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        if (!method.equals("GET") && !method.equals("HEAD")) {
            throw ApiException.methodNotAllowed("静态资源只支持 GET 和 HEAD");
        }
        Resource resource = RESOURCES.get(path);
        if (resource == null) {
            throw ApiException.notFound("静态资源不存在");
        }
        InputStream input = StaticResources.class.getClassLoader().getResourceAsStream(resource.path());
        if (input == null) {
            throw ApiException.notFound("静态资源不存在");
        }
        byte[] bytes;
        try (input) {
            bytes = input.readAllBytes();
        }
        exchange.getResponseHeaders().set("Content-Type", resource.contentType());
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (method.equals("HEAD")) {
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    /**
     * 构造固定资源映射。
     *
     * @return 路径到类路径资源的映射
     */
    private static Map<String, Resource> resources() {
        Map<String, Resource> resources = new LinkedHashMap<>();
        resources.put("/", new Resource("web/index.html", "text/html; charset=utf-8"));
        resources.put("/index.html", new Resource("web/index.html", "text/html; charset=utf-8"));
        resources.put("/app.js", new Resource("web/app.js", "text/javascript; charset=utf-8"));
        resources.put("/styles.css", new Resource("web/styles.css", "text/css; charset=utf-8"));
        resources.put("/favicon.svg", new Resource("web/favicon.svg", "image/svg+xml"));
        return Map.copyOf(resources);
    }

    /**
     * 保存一个静态资源的类路径位置和媒体类型。
     *
     * @param path 类路径位置
     * @param contentType 响应的 Content-Type
     */
    private record Resource(String path, String contentType) {
    }
}
