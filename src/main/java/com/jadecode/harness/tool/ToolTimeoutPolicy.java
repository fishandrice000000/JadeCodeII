package com.jadecode.harness.tool;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import java.time.Duration;
import java.util.Optional;

/**
 * 读取工具调用显式声明的执行时限。
 * 场景实现负责解析和校验工具参数，Runtime 只使用解析结果推进调用；
 * 未声明时限或工具不支持显式时限时为空，由 Runtime 使用配置的默认时限。
 * 该方法读取已持久化的原始调用块，恢复重放时仍得到原调用的限时。
 */
public interface ToolTimeoutPolicy {

    /**
     * 返回原调用显式声明的执行时限。
     * 调用参数在授权评估阶段已经校验；首次执行与恢复重放都使用同一份持久化参数。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 显式声明的执行时限，未声明或不适用时为空
     * @throws IllegalArgumentException 调用参数不符合工具契约
     */
    Optional<Duration> explicitTimeout(ToolCallBlock block);
}
