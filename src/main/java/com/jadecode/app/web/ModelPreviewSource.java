package com.jadecode.app.web;

import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import java.util.function.Consumer;

/**
 * 提供 Runtime 正在产生的模型片段。订阅方只接收当前进程内的临时预览，
 * 已提交的回复仍由会话更新组件从 SQLite 回放。
 */
@FunctionalInterface
public interface ModelPreviewSource {

    /**
     * 登记一个长期存在的片段接收方。
     * 实现方通常持有 Runtime 的监听列表，进程生命周期内不要求移除。
     *
     * @param listener 接收模型片段的回调
     */
    void addListener(Consumer<ModelUpdate> listener);
}
