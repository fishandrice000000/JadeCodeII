package com.jadecode.harness.verifier;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** 准备和清理 Verifier 使用的可写 Workspace 副本。 */
public interface VerificationWorkspace {

    /**
     * 从当前 Workspace 准备包含未提交改动的完整可写副本。
     * 准备期间中断且提交尚未受理时，按原提交动作定位并清理遗留的临时副本，再按恢复时的 Workspace 重建。
     * 正式受理后，恢复直接使用已登记的同一副本。
     *
     * @param workspace Executor 当前使用的原 Workspace
     * @param submissionToolCallId 尚未受理的提交验收动作 ID
     * @return 已准备就绪的副本标识和路径
     * @throws IOException 无法清理遗留副本或完整复制工作目录
     * @throws InterruptedException 准备副本期间执行线程被中断
     */
    Copy prepare(Path workspace, String submissionToolCallId) throws IOException, InterruptedException;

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
    default void removeOrphans(Set<String> retainedCopyIds) throws IOException, InterruptedException {
        // 不支持清扫的替身实现保持无操作，真实实现覆盖此方法
    }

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
