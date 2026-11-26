package com.jadecode.acceptance;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.Settings;
import com.jadecode.app.LocalServiceConfig;
import com.jadecode.app.ServiceModel;
import com.jadecode.harness.runtime.WorkspaceExecution;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 在线真实模型评估的显式开关和配置装配。
 * 测试只有显式启用后才读取服务 JSON；模型 Provider 和凭据名称由配置及
 * {@link ServiceModel} 的同一套供应商映射决定，评估任务自行覆盖状态目录、监听端口和 Workspace 环境，
 * 并沿用服务 JSON 的执行和 Task 维护预算。
 */
final class OnlineEvaluationConfig {

    /** 显式启用在线评估的 Maven 系统属性。 */
    static final String ENABLED_PROPERTY = "jadecodeii.realModelEvaluation";

    /** 在线评估服务 JSON 路径的 Maven 系统属性。 */
    static final String CONFIG_PROPERTY = "jadecodeii.realModelConfig";

    /** 评估任务使用的项目镜像。 */
    static final String IMAGE = "jadecodeii-eval-python:dev";

    /** 隐藏构造器，仅提供静态加载入口。 */
    private OnlineEvaluationConfig() {
    }

    /**
     * 检查在线评估开关。
     *
     * @return 系统属性明确为 true 时为 true
     */
    static boolean enabled() {
        return enabled(System.getProperty(ENABLED_PROPERTY));
    }

    /**
     * 解析显式开关值，不依赖任何 Provider 凭据是否已导出。
     *
     * @param value 系统属性值
     * @return 值为 true 时为 true
     */
    static boolean enabled(String value) {
        return value != null && Boolean.parseBoolean(value);
    }

    /**
     * 读取系统属性中的服务 JSON 路径并确认文件存在。
     *
     * @return 规范化后的配置文件
     */
    static Path configPath() {
        return configPath(System.getProperty(CONFIG_PROPERTY));
    }

    /**
     * 校验显式配置路径。
     *
     * @param value 系统属性值
     * @return 存在且可读的文件
     * @throws IllegalStateException 未提供配置属性
     * @throws IllegalArgumentException 路径为空或文件不存在
     */
    static Path configPath(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("启用在线评估时必须提供 -D" + CONFIG_PROPERTY + "=<service.json>");
        }
        Path path = Path.of(value).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("在线评估配置不存在: " + path);
        }
        return path;
    }

    /**
     * 从服务 JSON 读取模型配置，校验所选 Provider 的凭据，并替换为评估专用状态和 Workspace。
     *
     * @param configFile 服务 JSON
     * @param stateDirectory 本次评估临时状态目录
     * @param workspace 本次评估临时 Workspace
     * @return 在线评估设置和实际模型信息
     * @throws IOException 配置读取失败
     * @throws IllegalArgumentException 配置不是真实模型来源或凭据环境变量名称无效
     * @throws IllegalStateException 所选 Provider 的凭据缺失
     */
    static Loaded load(Path configFile, Path stateDirectory, Path workspace) throws IOException {
        return load(configFile, stateDirectory, workspace, System::getenv);
    }

    /**
     * 使用可注入的环境变量读取器加载配置，供缺凭据分支的定向测试使用。
     *
     * @param configFile 服务 JSON
     * @param stateDirectory 临时状态目录
     * @param workspace 临时 Workspace
     * @param environment 环境变量读取器
     * @return 在线评估设置和实际模型信息
     * @throws IOException 配置读取失败
     * @throws IllegalArgumentException 配置不是真实模型来源
     * @throws IllegalStateException 所选 Provider 的凭据缺失
     */
    static Loaded load(Path configFile, Path stateDirectory, Path workspace,
            Function<String, String> environment) throws IOException {
        Objects.requireNonNull(configFile, "configFile");
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(environment, "environment");
        Settings configured = LocalServiceConfig.load(configFile);
        if (!(configured.modelSource() instanceof DeepSeekModel deepSeek)) {
            throw new IllegalArgumentException("在线评估配置必须选择 deepseek 模型来源: " + configFile);
        }
        Provider provider = deepSeek.provider();
        String credentialName = ServiceModel.credentialName(provider);
        String credential = deepSeek.apiKey().orElseGet(() -> environment.apply(credentialName));
        if (credential == null || credential.isBlank()) {
            throw new IllegalStateException("缺少模型凭据环境变量: " + credentialName
                    + "（Provider: " + ServiceModel.displayName(provider) + "）");
        }
        Files.createDirectories(stateDirectory);
        Settings settings = new Settings(stateDirectory, 0, configured.modelSource(), configured.execution(),
                configured.taskMaintenance(), IMAGE,
                Map.of(workspace, new WorkspaceExecution(IMAGE, List.of(), List.of())));
        return new Loaded(settings, provider, ServiceModel.displayName(provider), ServiceModel.modelId(provider));
    }

    /**
     * 保存本次在线评估实际选择的设置和模型身份。
     *
     * @param settings 正式服务设置
     * @param provider 配置选择的供应商
     * @param providerLabel 供应商展示名称
     * @param modelId 实际请求模型 ID
     */
    record Loaded(Settings settings, Provider provider, String providerLabel, String modelId) {

        /**
         * 固定在线评估身份。
         *
         * @param settings 正式服务设置
         * @param provider 配置选择的供应商
         * @param providerLabel 供应商展示名称
         * @param modelId 实际请求模型 ID
         */
        Loaded {
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(providerLabel, "providerLabel");
            Objects.requireNonNull(modelId, "modelId");
        }
    }
}
