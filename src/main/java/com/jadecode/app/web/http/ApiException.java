package com.jadecode.app.web.http;

import java.util.Objects;

/**
 * 表示 HTTP 接入层可以映射为稳定状态码和错误代码的请求失败。
 * 业务冲突、输入错误和存储故障在这里保持区分，避免把基础设施失败误报为 409。
 */
public final class ApiException extends RuntimeException {

    /** HTTP 状态码。 */
    private final int status;

    /** 稳定的英文错误代码。 */
    private final String code;

    /**
     * 保存可以直接返回给客户端的状态、代码和中文说明。
     *
     * @param status HTTP 状态码
     * @param code 稳定的英文错误代码
     * @param message 可直接展示的中文说明
     * @throws IllegalArgumentException 状态码不在错误范围，或代码、说明为空白
     */
    public ApiException(int status, String code, String message) {
        super(message);
        Objects.requireNonNull(code, "code");
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("API error status must be between 400 and 599");
        }
        if (code.isBlank() || message == null || message.isBlank()) {
            throw new IllegalArgumentException("API error code and message cannot be blank");
        }
        this.status = status;
        this.code = code;
    }

    /**
     * 返回 HTTP 状态码。
     *
     * @return 要写入响应的状态码
     */
    public int status() {
        return status;
    }

    /**
     * 返回稳定的错误代码。
     *
     * @return 响应错误体中的 code
     */
    public String code() {
        return code;
    }

    /**
     * 创建输入无效的 400 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 invalid_input 的异常
     */
    public static ApiException invalidInput(String message) {
        return new ApiException(400, "invalid_input", message);
    }

    /**
     * 创建 Workspace 无效的 400 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 invalid_workspace 的异常
     */
    public static ApiException invalidWorkspace(String message) {
        return new ApiException(400, "invalid_workspace", message);
    }

    /**
     * 创建回放游标无效的 400 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 invalid_cursor 的异常
     */
    public static ApiException invalidCursor(String message) {
        return new ApiException(400, "invalid_cursor", message);
    }

    /**
     * 创建非本地 Host 的 403 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 forbidden_host 的异常
     */
    public static ApiException forbiddenHost(String message) {
        return new ApiException(403, "forbidden_host", message);
    }

    /**
     * 创建外站写请求的 403 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 forbidden_origin 的异常
     */
    public static ApiException forbiddenOrigin(String message) {
        return new ApiException(403, "forbidden_origin", message);
    }

    /**
     * 创建目标不存在的 404 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 not_found 的异常
     */
    public static ApiException notFound(String message) {
        return new ApiException(404, "not_found", message);
    }

    /**
     * 创建请求 ID 正文冲突的 409 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 request_conflict 的异常
     */
    public static ApiException requestConflict(String message) {
        return new ApiException(409, "request_conflict", message);
    }

    /**
     * 创建审批决定冲突的 409 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 decision_conflict 的异常
     */
    public static ApiException decisionConflict(String message) {
        return new ApiException(409, "decision_conflict", message);
    }

    /**
     * 创建会话占用冲突的 409 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 session_busy 的异常
     */
    public static ApiException sessionBusy(String message) {
        return new ApiException(409, "session_busy", message);
    }

    /**
     * 创建 run 已终结的 409 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 run_terminal 的异常
     */
    public static ApiException runTerminal(String message) {
        return new ApiException(409, "run_terminal", message);
    }

    /**
     * 创建方法不允许的 405 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 method_not_allowed 的异常
     */
    public static ApiException methodNotAllowed(String message) {
        return new ApiException(405, "method_not_allowed", message);
    }

    /**
     * 创建请求体过大的 413 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 payload_too_large 的异常
     */
    public static ApiException payloadTooLarge(String message) {
        return new ApiException(413, "payload_too_large", message);
    }

    /**
     * 创建媒体类型不支持的 415 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 unsupported_media_type 的异常
     */
    public static ApiException unsupportedMediaType(String message) {
        return new ApiException(415, "unsupported_media_type", message);
    }

    /**
     * 创建 SQLite 故障的 500 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 storage_failure 的异常
     */
    public static ApiException storageFailure(String message) {
        return new ApiException(500, "storage_failure", message);
    }

    /**
     * 创建未知内部错误的 500 错误。
     *
     * @param message 可直接展示的中文说明
     * @return 对应 internal_error 的异常
     */
    public static ApiException internalError(String message) {
        return new ApiException(500, "internal_error", message);
    }
}
