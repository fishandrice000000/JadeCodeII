package com.jadecode.harness.task;

import com.jadecode.harness.task.TaskStore.TaskSnapshot;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/** 按 Task 独立协调后台记忆整理，并为 Session 提供已发布的共享记忆。 */
public interface TaskMaintainer {

    /**
     * 安排一轮异步整理。相同 Task 同时至多有一轮，已有整理时等待同一轮结果。
     * 每轮读取当时所有待处理请求，尝试提取各自的摘要，再合并成功结果和可用笔记。
     * 同一主题、同一适用范围采用较新的证据并替换正文和依据；迟到的同主题旧条目不覆盖结论，
     * 只有形成独立主题的排查事实才单独保留。
     * 发布遇到用户更新时，用最新版本重新合并并保留用户的共享设定。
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
}
