package com.jadecode.app.web;

import com.jadecode.harness.runtime.AgentLoop.ModelUpdate;
import com.jadecode.harness.storage.HistoryReader.CommittedUpdate;
import com.jadecode.harness.storage.HistoryReader.ReplayCursor;
import java.util.NoSuchElementException;
import java.util.concurrent.Flow.Publisher;

/**
 * 为一条 Web 连接提供某个会话的提交回放和实时展示片段。
 * 断开连接只结束本次订阅，服务端继续运行原 run。
 */
public interface SessionUpdates {

    /**
     * 从客户端已经应用的排他游标继续订阅。先按提交顺序补发遗漏的更新，再接续之后的更新。
     * 每项已提交更新携带新的游标。快照读取与订阅接通之间的提交也按这个顺序发出。
     * 进入实时阶段后可以发送当前模型尝试的临时片段，其交付随连接生命周期结束。
     *
     * <p>客户端完成一次已提交更新的应用后才推进本地游标，并按持久 ID 更新相应记录。
     * 同一请求开始新尝试时替换旧预览。已提交的回复接替该请求的预览。</p>
     *
     * @param after 指定会话与已应用提交位置的快照或更新游标
     * @return 按订阅需求发送事件的发布者，会话不存在时以 {@link NoSuchElementException} 结束订阅，
     *         游标超出可读范围时以 {@link IllegalArgumentException} 结束订阅
     */
    Publisher<Event> updatesAfter(ReplayCursor after);

    /** 表示一项可持久回放的更新或一条实时预览。 */
    sealed interface Event permits Committed, Preview {
    }

    /**
     * 交付一个提交位置上的 History 与状态变更。
     *
     * @param update 当前提交的变更和应用成功后可使用的游标
     */
    record Committed(CommittedUpdate update) implements Event {
    }

    /**
     * 展示某个 run 中一次模型尝试的实时片段。重连从已提交记录恢复显示，游标由已提交更新推进。
     *
     * @param update 携带逻辑请求和尝试身份的模型片段
     */
    record Preview(ModelUpdate update) implements Event {
    }
}
