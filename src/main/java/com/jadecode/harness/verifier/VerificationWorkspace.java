package com.jadecode.harness.verifier;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** 准备和清理 Verifier 使用的可写 Workspace 副本。 */
public interface VerificationWorkspace {

    /**
     * 取得完工回复对应的稳定副本位置。
     *
     * @param replyId 已持久化的 Executor 回复
     * @return 可登记到准备记录的副本位置
     */
    Copy location(String replyId);

    /**
     * 计算将纳入候选的相对路径、文件内容、可执行权限和符号链接目标的摘要。
     *
     * @param directory 已停止写入的工作目录
     * @return 候选内容摘要
     * @throws IOException 无法读取目录或文件
     * @throws InterruptedException 计算期间线程被中断
     */
    String contentDigest(Path directory) throws IOException, InterruptedException;

    /**
     * 核对已发布的副本或从原 Workspace 重新准备，完整内容与登记摘要相符才交付验收。
     *
     * @param workspace 原工作目录
     * @param copy 已登记的副本位置
     * @param expectedDigest 准备记录中保存的候选摘要
     * @return 副本完整且摘要相同；工作目录内容发生改变时返回 false
     * @throws IOException 无法读取或复制 Workspace，或已发布目录归属不符
     * @throws InterruptedException 准备期间线程被中断
     */
    boolean prepare(Path workspace, Copy copy, String expectedDigest) throws IOException, InterruptedException;

    /**
     * 在正式验收结束且该副本中的执行已停止后清理副本。
     * 已清理的副本可以重复确认，原 Workspace 中的文件继续按用户工作目录使用。
     *
     * @param copy 待清理的已登记副本
     * @throws IOException 无法确认副本归属或移除副本
     * @throws InterruptedException 清理副本期间执行线程被中断
     */
    void remove(Copy copy) throws IOException, InterruptedException;

    /**
     * 删除副本根下不属于任何在途验收的残留目录，包括受理前中断留下的不完整副本。
     * 实现通过副本归属标记确认目录身份，不删除无法确认归属的目录。
     *
     * @param retainedCopyIds 当前在途验收仍需保留的副本 ID
     * @throws IOException 无法确认副本根或删除已确认归属的残留目录
     * @throws InterruptedException 清理期间执行线程被中断
     */
    void removeOrphans(Set<String> retainedCopyIds) throws IOException, InterruptedException;

    /**
     * 标识验收工具应使用的独立工作目录。
     *
     * @param id 验收副本的持久标识
     * @param directory 供 Verifier Sandbox 挂载的宿主机目录
     */
    record Copy(String id, Path directory) {

        /**
         * 保存验收副本的持久身份和挂载目录。
         *
         * @param id 验收副本的持久标识
         * @param directory 供 Verifier Sandbox 挂载的宿主机目录
         * @throws IllegalArgumentException 标识为空或目录不是绝对路径
         */
        public Copy {
            java.util.Objects.requireNonNull(id, "id");
            java.util.Objects.requireNonNull(directory, "directory");
            if (id.isBlank() || !directory.isAbsolute()) {
                throw new IllegalArgumentException("Verification copy identity and absolute directory are required");
            }
        }
    }
}
