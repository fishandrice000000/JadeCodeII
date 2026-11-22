package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/** 按 Task 独立协调后台记忆整理，并为 Session 提供已发布的共享记忆。 */
public interface TaskMaintainer {

    /**
     * 安排一轮异步整理。相同 Task 同时至多有一轮，已有整理时等待同一轮结果。
     * 每轮先补登记遗漏区间，对尚无摘要的待处理请求各尝试一次提炼，再冻结基线与材料并运行一次 Memory Curator。
     * Curator 启动后到达的材料留到后续轮次。基线过期、额度耗尽或发布失败时结束本轮，
     * 已保存摘要和待处理材料可在后续维护中复用。
     *
     * @param taskId 需要追赶执行记录的 Task ID
     * @return 本轮结束后可读取的最新发布版本
     */
    CompletionStage<TaskSnapshot> maintain(String taskId);

    /**
     * 在开始、重启续接或 Compaction 后重组上下文时触发整理并有限等待。
     * 等待结束或超时后读取当时最新的已发布版本，调用方根据覆盖区间补入续接所需的 History。
     * 创建 Session 时必须绑定 Task，因此正常调用总能读取到 Task；只有 Task 记录缺失时返回空值。
     *
     * @param sessionId 正在组装上下文的 Session ID
     * @param maxWait 允许等待后台维护的最长时间，零表示立即读取
     * @return 已发布的 Task 和覆盖范围，Task 记录缺失时为空
     * @throws java.util.NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 最长等待时间为负
     * @throws InterruptedException 等待维护时执行线程被中断
     */
    Optional<TaskSnapshot> refreshForContext(String sessionId, Duration maxWait) throws InterruptedException;

    /**
     * 查询该 Session 绑定 Task 的最新已发布版本，用于 Executor 的只读工具或版本检查。
     * Runtime 在准备新模型请求时发现较新版本，可以通过待处理消息提示 Executor 查询。
     * 已持久化的请求继续使用原输入快照重试。
     *
     * @param sessionId 查询共享记忆的 Session ID
     * @return 已发布的快照和覆盖范围，Task 记录缺失时为空
     * @throws java.util.NoSuchElementException Session 不存在
     */
    Optional<TaskSnapshot> readForSession(String sessionId);

    /**
     * 按版本号读取该 Session 绑定 Task 的历史快照，用于 Executor 显式查询。
     * 自动注入始终使用最新版本；历史版本只在调用方明确指定版本时返回。
     *
     * @param sessionId 查询历史版本的 Session ID
     * @param version 要读取的版本号
     * @return 指定版本的快照，Session、Task 或版本不存在时为空
     * @throws java.util.NoSuchElementException Session 不存在
     * @throws IllegalArgumentException 版本号小于一
     */
    Optional<TaskSnapshot> readForSessionVersion(String sessionId, long version);
}
