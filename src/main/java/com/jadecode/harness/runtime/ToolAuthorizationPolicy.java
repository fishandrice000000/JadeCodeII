package com.jadecode.harness.runtime;

import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * 按当前授权模式评估一条工具调用能否直接执行、需要逐次授权或参数不成立。
 * 场景提供实现：普通模式下按 Workspace 预授权范围放行，YOLO 只自动放行离线 Shell，
 * 联网调用一律逐次审批并携带调用声明的访问目标。
 */
public interface ToolAuthorizationPolicy {

    /**
     * 评估原调用块的执行授权。参数解析失败时返回参数错误，由调用方保存结构化失败结果并继续批次。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @param runMode 受理该 run 时持久化的授权模式
     * @param workingDirectory 当前角色使用的宿主机工作目录，用于按 Workspace 查找预授权清单
     * @return 直接执行、申请逐次授权或参数错误的结论
     */
    Assessment assess(ToolCallBlock block, Mode runMode, Path workingDirectory);

    /** 表示一次调用在当前授权模式下的处理结论。 */
    sealed interface Assessment permits Execute, RequireApproval, RejectArguments {
    }

    /** 调用无需用户决定，可直接进入执行。 */
    record Execute() implements Assessment {

        /**
         * 创建直接执行的结论。
         */
        public Execute {
        }
    }

    /**
     * 调用需要逐次授权。
     *
     * @param networkTargets 申请访问的联网目标，离线调用使用空列表
     */
    record RequireApproval(List<String> networkTargets) implements Assessment {

        /**
         * 保存申请逐次授权的结论和联网目标。
         *
         * @param networkTargets 申请访问的联网目标，离线调用使用空列表
         */
        public RequireApproval {
            Objects.requireNonNull(networkTargets, "networkTargets");
            networkTargets = List.copyOf(networkTargets);
        }
    }

    /**
     * 调用参数不符合工具契约，不能进入执行。
     *
     * @param reason 解析失败的具体原因
     */
    record RejectArguments(String reason) implements Assessment {

        /**
         * 保存参数错误说明。
         *
         * @param reason 解析失败的具体原因
         */
        public RejectArguments {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
