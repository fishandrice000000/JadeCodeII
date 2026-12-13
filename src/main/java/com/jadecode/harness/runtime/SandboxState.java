package com.jadecode.harness.runtime;

import com.jadecode.harness.tool.Sandbox.Environment;
import java.util.Optional;

/** 保存本进程内一次角色执行使用的默认 Sandbox、执行实例 ID 和环境登记序号。 */
final class SandboxState {

    /** 当前进程内该 run 的执行实例 ID。 */
    private final String executionId;

    /** 已创建的默认环境，尚未创建或已停止待重建时为空。 */
    private Environment defaultEnvironment;

    /** 当前执行实例的 Sandbox 登记序号，创建时递增。 */
    private int sandboxSequence;

    /**
     * 以指定执行实例身份创建状态。
     *
     * @param executionId 当前进程内该 run 的执行实例 ID
     */
    SandboxState(String executionId) {
        this.executionId = executionId;
    }

    /**
     * 读取当前执行实例身份。
     *
     * @return 本进程内该 run 的执行实例 ID
     */
    String executionId() {
        return executionId;
    }

    /**
     * 生成本执行实例下一个环境登记的编号。
     *
     * @return 未使用的环境登记 ID
     */
    String nextSandboxId() {
        sandboxSequence += 1;
        return "sb-" + executionId + "-" + sandboxSequence;
    }

    /**
     * 读取当前默认环境。
     *
     * @return 已创建的默认环境，尚未创建时为空
     */
    Optional<Environment> defaultEnvironment() {
        return Optional.ofNullable(defaultEnvironment);
    }

    /**
     * 记录新建的默认环境。
     *
     * @param environment 新建的默认环境
     */
    void replaceDefaultEnvironment(Environment environment) {
        this.defaultEnvironment = environment;
    }

    /**
     * 清除已停止待重建的默认环境。
     */
    void clearDefaultEnvironment() {
        this.defaultEnvironment = null;
    }
}
