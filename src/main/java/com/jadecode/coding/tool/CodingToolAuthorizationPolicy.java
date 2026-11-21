package com.jadecode.coding.tool;

import com.jadecode.coding.tool.CodingTools.Arguments;
import com.jadecode.coding.tool.CodingTools.Shell;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.runtime.ToolAuthorizationPolicy;
import com.jadecode.harness.runtime.ToolAuthorizationStore.Mode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Coding 场景的工具授权评估。
 * 文件读取、搜索与结构化写入无需用户决定；Shell 按模式处理：YOLO 自动放行离线调用，
 * 普通模式按 Workspace 的预授权清单精确匹配完整命令，未命中时逐次审批。
 * 声明非空联网目标的 Shell 无论模式一律逐次审批，目标取自调用自身声明。
 * 参数解析失败按参数错误返回，由调用方保存结构化失败结果。
 */
public final class CodingToolAuthorizationPolicy implements ToolAuthorizationPolicy {

    /** 提供参数契约的 Coding 工具集。 */
    private final CodingTools tools;

    /** 每个 Workspace 预授权的离线 Shell 完整命令清单。 */
    private final Map<Path, List<String>> preapprovedShellCommands;

    /**
     * 创建 Coding 场景的授权评估。
     *
     * @param tools 提供参数契约的 Coding 工具集
     * @param preapprovedShellCommands 每个 Workspace 预授权的离线 Shell 完整命令清单
     */
    public CodingToolAuthorizationPolicy(CodingTools tools, Map<Path, List<String>> preapprovedShellCommands) {
        this.tools = Objects.requireNonNull(tools, "tools");
        this.preapprovedShellCommands = Map.copyOf(preapprovedShellCommands);
    }

    /**
     * 评估原调用的执行授权。
     *
     * @param block 根据持久调用引用从完整模型回复中读取的原始调用块
     * @param runMode 受理该 run 时持久化的授权模式
     * @param workingDirectory 当前角色使用的宿主机工作目录
     * @return 直接执行、申请逐次授权或参数错误的结论
     */
    @Override
    public Assessment assess(ToolCallBlock block, Mode runMode, Path workingDirectory) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(runMode, "runMode");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Arguments arguments;
        try {
            arguments = tools.parseArguments(block);
        } catch (IllegalArgumentException invalid) {
            return new RejectArguments(invalid.getMessage());
        }
        if (!(arguments instanceof Shell shell)) {
            return new Execute();
        }
        if (!shell.networkTargets().isEmpty()) {
            return new RequireApproval(shell.networkTargets());
        }
        if (runMode == Mode.YOLO) {
            return new Execute();
        }
        List<String> allowed = preapprovedShellCommands.getOrDefault(workingDirectory, List.of());
        return allowed.contains(shell.command()) ? new Execute() : new RequireApproval(List.of());
    }
}
