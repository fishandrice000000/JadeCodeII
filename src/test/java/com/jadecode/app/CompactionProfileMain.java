package com.jadecode.app;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.harness.model.ExecutionModelOptions.RequestRole;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/** 离线展开摘要对照的各类请求额度，直接使用正式服务装配使用的窗口计算。 */
public final class CompactionProfileMain {

    /** 工具只通过静态入口执行。 */
    private CompactionProfileMain() {
    }

    /**
     * 读取服务模板，输出模型路线、各用途的输入输出额度及可用的压缩门限。
     * 只解析配置和计算额度，无需模型凭据或运行中的服务。
     *
     * @param args 单个服务模板文件的路径
     * @throws IOException 配置无法读取或结果无法序列化
     * @throws IllegalArgumentException 参数、模型路线或额度配置不合法
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("用法: CompactionProfileMain <service-template>");
        }
        Settings settings = LocalServiceConfig.load(Path.of(args[0]));
        if (!(settings.modelSource() instanceof DeepSeekModel model)) {
            throw new IllegalArgumentException("摘要对照模板要求 DeepSeek 模型");
        }
        ExecutionSettings execution = settings.execution();
        TaskMaintenanceConfig maintenance = settings.taskMaintenance();
        int input = execution.inputWindowTokens();
        Map<RequestRole, Integer> outputs = execution.maxOutputTokens();
        System.out.println(new JsonMapper().writeValueAsString(Map.of(
                "provider", ServiceModel.providerId(model.provider()),
                "model", ServiceModel.modelId(model.provider()),
                "reasoningEffort", model.reasoningEffort().orElse(""),
                "roles", Map.of(
                        "executor", compactable(execution, outputs.get(RequestRole.EXECUTOR)),
                        "verifier", compactable(execution, outputs.get(RequestRole.VERIFIER)),
                        "delivery", window(execution, input, outputs.get(RequestRole.DELIVERY)),
                        "compaction", window(execution, input, execution.summaryOutputTokens()),
                        "rollout", window(execution, maintenance.extractionInputWindowTokens().orElse(input),
                                maintenance.extractionOutputTokens()),
                        "curator", window(execution, maintenance.curationInputWindowTokens().orElse(input),
                                maintenance.curationOutputTokens())))));
    }

    /**
     * 展开支持自动压缩的请求所用的窗口和门限。
     *
     * @param execution 模板中的执行配置
     * @param output 当前请求用途的输出上限
     * @return 请求的有效输入、输出和压缩门限
     * @throws IllegalArgumentException 模型窗口无法容纳请求配置
     */
    private static Map<String, Integer> compactable(ExecutionSettings execution, int output) {
        var limits = StandardLocalService.contextLimits(execution, output);
        return Map.of("inputWindowTokens", limits.inputWindowTokens(), "maxOutputTokens", output,
                "compactionThresholdTokens", limits.compactionThresholdTokens());
    }

    /**
     * 计算辅助请求使用的有效输入窗口及输出额度。
     *
     * @param execution 模板中的窗口预留配置
     * @param input 请求用途配置的输入上限
     * @param output 请求用途配置的输出上限
     * @return 请求的有效输入和输出上限
     * @throws IllegalArgumentException 模型窗口无法容纳请求配置
     */
    private static Map<String, Integer> window(ExecutionSettings execution, int input, int output) {
        return Map.of("inputWindowTokens", StandardLocalService.inputWindow(execution, input, output),
                "maxOutputTokens", output);
    }
}
