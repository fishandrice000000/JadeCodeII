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
     * 首次执行前读取显式声明的执行时限，并按当前配置校验。参数不合法时拒绝调用。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 显式声明的执行时限，未声明或不适用时为空
     * @throws IllegalArgumentException 调用参数不符合工具契约，或超出当前配置的允许范围
     */
    Optional<Duration> explicitTimeout(ToolCallBlock block);

    /**
     * 读取已持久化调用中显式声明的执行时限，供恢复重放使用。
     * 该调用在首次启动前已经校验，这里不再按当前上限复核，因此重启后下调上限仍按原值重放。
     * 只读取正整数，缺少字段或数值不合法时为空，由 Runtime 使用默认时限。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @return 已持久化的显式时限，未声明或不适用时为空
     */
    Optional<Duration> persistedTimeout(ToolCallBlock block);
}
