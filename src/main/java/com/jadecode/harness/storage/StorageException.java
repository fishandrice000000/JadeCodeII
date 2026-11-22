package com.jadecode.harness.storage;

/**
 * 表示 SQLite 读写无法完成的可恢复基础设施故障。
 * 继承 {@link IllegalStateException}，保持既有调用方按状态异常捕获的行为，
 * 同时让接入层能把存储故障与明确的业务状态冲突区分开。
 */
public final class StorageException extends IllegalStateException {

    /**
     * 使用说明和原始失败创建存储故障。
     *
     * @param message 描述读写动作和失败上下文的说明
     * @param cause 原始 SQLite 或 JDBC 失败
     */
    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
