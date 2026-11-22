package com.jadecode.harness.storage;

/**
 * 表示调用方请求与已经提交的业务状态冲突。
 * 继承 {@link IllegalStateException}，保持既有调用方按状态异常捕获的行为，
 * 同时让接入层只把明确的业务冲突映射为 HTTP 409。
 */
public final class StateConflictException extends IllegalStateException {

    /**
     * 使用冲突说明创建业务状态冲突。
     *
     * @param message 可直接说明冲突原因的中文描述
     */
    public StateConflictException(String message) {
        super(message);
    }
}
