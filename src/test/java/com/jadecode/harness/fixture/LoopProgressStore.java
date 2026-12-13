package com.jadecode.harness.fixture;

import com.jadecode.harness.storage.ExecutionStore;
import com.jadecode.harness.storage.ExecutionStore.ModelProgress;
import com.jadecode.harness.tool.ToolResult;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * 限定 Loop 对模型断点的读取方式。测试可模拟断点不可见、等待原因或工具回执保存失败。
 */
public final class LoopProgressStore {

    /** 只通过静态入口建立测试存储。 */
    private LoopProgressStore() {
    }

    /**
     * 拒绝按请求 ID 读取断点，其余存储操作交给原实例。
     *
     * @param store 保存实际请求、回复和工具进度的执行存储
     * @return 仅供 Loop 使用的验证存储
     */
    public static ExecutionStore guard(ExecutionStore store) {
        return guard(store, UnaryOperator.identity(), reason -> {
        }, result -> {
        });
    }

    /**
     * 拒绝按请求 ID 读取断点，将最新 Executor 断点交给测试转换，在写入等待原因和工具回执前调用测试回调。
     * 保留原存储的写入和异常语义。
     *
     * @param store 保存实际请求、回复和工具进度的执行存储
     * @param executorCheckpoint 需要返回给 Loop 的 Executor 最新断点
     * @param beforeWaitingReason 保存非空等待原因前接收原因的测试回调
     * @param beforeToolResult 保存最终回执前接收结果的测试回调
     * @return 仅供 Loop 使用的验证存储
     */
    public static ExecutionStore guard(ExecutionStore store,
            UnaryOperator<Optional<ModelProgress>> executorCheckpoint, Consumer<String> beforeWaitingReason,
            Consumer<ToolResult> beforeToolResult) {
        return (ExecutionStore) Proxy.newProxyInstance(ExecutionStore.class.getClassLoader(),
                new Class<?>[] { ExecutionStore.class }, (proxy, method, args) -> {
                    if (method.getName().equals("readTurnProgress")) {
                        throw new AssertionError("Loop 按请求 ID 重读了模型断点: " + args[0]);
                    }
                    if (method.getName().equals("readLatestExecutorTurn")) {
                        return executorCheckpoint.apply(store.readLatestExecutorTurn((String) args[0]));
                    }
                    if (method.getName().equals("recordWaitingReason")
                            && args[1] instanceof Optional<?> reason && reason.isPresent()) {
                        beforeWaitingReason.accept((String) reason.orElseThrow());
                    }
                    if (method.getName().equals("saveToolResult")) {
                        beforeToolResult.accept((ToolResult) args[0]);
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }
}
