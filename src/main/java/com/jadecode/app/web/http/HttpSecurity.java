package com.jadecode.app.web.http;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * 校验本地 HTTP 访问边界，并读取受大小限制的 JSON 请求正文。
 * 服务只接受回环 Host；写请求拒绝外站 Origin，正文必须是 JSON。
 */
final class HttpSecurity {

    /** 允许的最大请求体字节数。 */
    static final int MAX_BODY_BYTES = 1024 * 1024;

    /** 需要校验来源和媒体类型的写方法。 */
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    /** 允许的 Host 值。 */
    private final Set<String> allowedHosts;

    /** 允许的 Origin 值。 */
    private final Set<String> allowedOrigins;

    /**
     * 按实际监听端口创建访问校验。
     *
     * @param port 服务实际监听的端口
     */
    HttpSecurity(int port) {
        this.allowedHosts = Set.of("127.0.0.1:" + port, "localhost:" + port);
        this.allowedOrigins = Set.of("http://127.0.0.1:" + port, "http://localhost:" + port);
    }

    /**
     * 校验请求的 Host 指向本地回环地址。
     *
     * @param exchange 当前 HTTP 交换
     * @throws ApiException Host 缺失或不是允许的本地地址
     */
    void validateHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null || host.isBlank()) {
            throw ApiException.invalidInput("缺少 Host 请求头");
        }
        if (!allowedHosts.contains(host.strip().toLowerCase(Locale.ROOT))) {
            throw ApiException.forbiddenHost("只接受本地回环地址访问");
        }
    }

    /**
     * 校验写请求的来源和媒体类型。
     *
     * @param exchange 当前 HTTP 交换
     * @param hasBody 请求是否带有正文
     * @throws ApiException 来源为外站，或带正文的写请求不是 JSON
     */
    void validateWrite(HttpExchange exchange, boolean hasBody) {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        if (!WRITE_METHODS.contains(method)) {
            return;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !allowedOrigins.contains(origin.strip().toLowerCase(Locale.ROOT))) {
            throw ApiException.forbiddenOrigin("拒绝外站来源的写请求");
        }
        if (hasBody) {
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !mediaType(contentType).equals("application/json")) {
                throw ApiException.unsupportedMediaType("写请求必须使用 application/json");
            }
        }
    }

    /**
     * 判断请求是否携带正文。
     *
     * @param exchange 当前 HTTP 交换
     * @return 存在正长度或分块传输正文时为 true
     */
    boolean hasBody(HttpExchange exchange) {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try {
                return Long.parseLong(length) > 0;
            } catch (NumberFormatException invalid) {
                throw ApiException.invalidInput("Content-Length 无效");
            }
        }
        String transfer = exchange.getRequestHeaders().getFirst("Transfer-Encoding");
        return transfer != null && !transfer.isBlank();
    }

    /**
     * 读取请求正文，并限制最大字节数。
     *
     * @param exchange 当前 HTTP 交换
     * @return UTF-8 解码后的正文
     * @throws ApiException 正文超过限制或读取失败
     */
    String readBody(HttpExchange exchange) {
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared) > MAX_BODY_BYTES) {
                    throw ApiException.payloadTooLarge("请求正文超过 1 MiB");
                }
            } catch (NumberFormatException invalid) {
                throw ApiException.invalidInput("Content-Length 无效");
            }
        }
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw ApiException.payloadTooLarge("请求正文超过 1 MiB");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw ApiException.invalidInput("读取请求正文失败");
        }
    }

    /**
     * 读取必填的 JSON 请求。
     *
     * @param exchange 当前 HTTP 交换
     * @param type 目标类型
     * @param <T> 目标类型
     * @return 解析后的请求对象
     * @throws ApiException 正文缺失或不是有效 JSON
     */
    <T> T readJson(HttpExchange exchange, Class<T> type) {
        if (!hasBody(exchange)) {
            throw ApiException.invalidInput("请求正文不能为空");
        }
        return JsonCodec.read(readBody(exchange), type);
    }

    /**
     * 读取可选的 JSON 请求。
     *
     * @param exchange 当前 HTTP 交换
     * @param type 目标类型
     * @param <T> 目标类型
     * @return 解析后的请求对象，没有正文时为空
     * @throws ApiException 正文不是有效 JSON
     */
    <T> T readOptionalJson(HttpExchange exchange, Class<T> type) {
        if (!hasBody(exchange)) {
            return null;
        }
        return JsonCodec.read(readBody(exchange), type);
    }

    /**
     * 提取媒体类型并忽略参数。
     *
     * @param contentType Content-Type 头的值
     * @return 小写的主媒体类型
     */
    private static String mediaType(String contentType) {
        int separator = contentType.indexOf(';');
        String value = separator >= 0 ? contentType.substring(0, separator) : contentType;
        return value.strip().toLowerCase(Locale.ROOT);
    }
}
