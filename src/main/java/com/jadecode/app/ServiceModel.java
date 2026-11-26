package com.jadecode.app;

import com.jadecode.app.LocalService.DeepSeekModel;
import com.jadecode.app.LocalService.ModelSource;
import com.jadecode.app.LocalService.Provider;
import com.jadecode.app.LocalService.ScriptedModel;
import com.jadecode.harness.model.AnthropicModelAdapter;
import com.jadecode.harness.model.AnthropicModelAdapter.Auth;
import com.jadecode.harness.model.AnthropicModelAdapter.Endpoint;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelInput;
import com.jadecode.harness.model.ScriptedModelScript;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 根据服务设置创建一个模型适配器和对应的新请求路由。
 * 脚本来源读取 JSON 文件并以内容摘要作为来源身份；真实来源只接受 DeepSeek 官方或 OpenCode Go，
 * 认证凭据来自本机服务配置或环境变量。
 */
public final class ServiceModel {

    /** DeepSeek V4.1 Flash 在当前接入路线使用的总窗口与共同输出上限，脚本测试沿用相同预算基线。 */
    static final ModelTokenLimits TOKEN_LIMITS = new ModelTokenLimits(1_048_576, 393_216);

    /** DeepSeek 官方 Anthropic 兼容接口地址。 */
    private static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com/anthropic";

    /** OpenCode Go Anthropic 兼容接口地址。 */
    private static final String OPENCODE_GO_BASE_URL = "https://opencode.ai/inference/go/anthropic";

    /** 官方接口使用的模型 ID。 */
    private static final String DEEPSEEK_MODEL = "deepseek-flash";

    /** OpenCode Go 使用的模型 ID。 */
    private static final String OPENCODE_GO_MODEL = "deepseek-v4.1-flash";

    /** 用于数据库来源核对的脚本来源前缀。 */
    private static final String SCRIPT_SOURCE_PREFIX = "script:";

    /** 当前模型来源标识。 */
    private final String sourceId;

    /** 模型适配器。 */
    private final ModelAdapter adapter;

    /** 新请求的基础路由和输出上限。 */
    private final ModelInput.Options baseOptions;

    /**
     * 保存模型来源、适配器和新请求基础选项。
     *
     * @param sourceId 不含凭据的来源标识
     * @param adapter 模型适配器
     * @param baseOptions 新请求的基础选项
     */
    private ServiceModel(String sourceId, ModelAdapter adapter, ModelInput.Options baseOptions) {
        this.sourceId = Objects.requireNonNull(sourceId, "sourceId");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.baseOptions = Objects.requireNonNull(baseOptions, "baseOptions");
    }

    /**
     * 按服务设置创建模型来源。真实来源优先使用本机配置中的凭据，其次读取供应商环境变量。
     *
     * @param source 服务选择的模型来源
     * @param maxOutputTokens Executor 的单请求输出 token 上限
     * @return 可用于新请求和重启来源核对的模型来源
     * @throws IOException 脚本文件无法读取或解析
     * @throws IllegalArgumentException 请求的模型来源或凭据配置无效
     */
    static ServiceModel create(ModelSource source, int maxOutputTokens) throws IOException {
        Objects.requireNonNull(source, "source");
        if (source instanceof ScriptedModel scripted) {
            ScriptedModelScript script = ScriptedModelScript.load(scripted.scriptFile());
            ModelInput.Options options = new ModelInput.Options("scripted", "scripted-model", Optional.empty(),
                    maxOutputTokens, Optional.empty());
            return new ServiceModel(SCRIPT_SOURCE_PREFIX + script.digest(), script, options);
        }
        DeepSeekModel deepSeek = (DeepSeekModel) source;
        Provider provider = deepSeek.provider();
        String providerId = providerId(provider);
        String modelId = modelId(provider);
        String baseUrl = provider == Provider.DEEPSEEK_OFFICIAL ? DEEPSEEK_BASE_URL : OPENCODE_GO_BASE_URL;
        String keyName = credentialName(provider);
        String apiKey = deepSeek.apiKey().orElseGet(() -> System.getenv(keyName));
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("缺少模型凭据: 配置 model.apiKey 或环境变量 " + keyName);
        }
        Auth auth = provider == Provider.DEEPSEEK_OFFICIAL ? Auth.API_KEY : Auth.OPENCODE_GO;
        AnthropicModelAdapter adapter = new AnthropicModelAdapter(
                List.of(new Endpoint(providerId, baseUrl, apiKey, auth)));
        ModelInput.Options options = new ModelInput.Options(providerId, modelId, Optional.empty(),
                maxOutputTokens, deepSeek.reasoningEffort());
        return new ServiceModel("deepseek:" + providerId + ":" + modelId, adapter, options);
    }

    /**
     * 返回供应商在模型请求中使用的稳定标识。
     *
     * @param provider 供应商
     * @return 请求路由标识
     */
    public static String providerId(Provider provider) {
        return provider == Provider.DEEPSEEK_OFFICIAL ? "deepseek" : "opencode-go";
    }

    /**
     * 返回供应商实际调用的模型 ID。
     *
     * @param provider 供应商
     * @return 模型 ID
     */
    public static String modelId(Provider provider) {
        return provider == Provider.DEEPSEEK_OFFICIAL ? DEEPSEEK_MODEL : OPENCODE_GO_MODEL;
    }

    /**
     * 返回供应商读取认证凭据的环境变量名。
     *
     * @param provider 供应商
     * @return 环境变量名
     */
    public static String credentialName(Provider provider) {
        return provider == Provider.DEEPSEEK_OFFICIAL ? "DEEPSEEK_API_KEY" : "OPENCODE_GO_API_KEY";
    }

    /**
     * 返回供报告和错误信息使用的供应商名称。
     *
     * @param provider 供应商
     * @return 展示名称
     */
    public static String displayName(Provider provider) {
        return provider == Provider.DEEPSEEK_OFFICIAL ? "DeepSeek 官方" : "OpenCode Go";
    }

    /**
     * 返回写入数据库的来源标识，用于确认重启能续接未结束 run。
     *
     * @return 不含凭据的来源标识
     */
    String sourceId() {
        return sourceId;
    }

    /**
     * 返回当前来源的模型适配器。
     *
     * @return 模型适配器
     */
    ModelAdapter adapter() {
        return adapter;
    }

    /**
     * 返回新请求使用的基础路由。OpenCode Go 的会话身份由执行配置派生。
     *
     * @return 基础模型选项
     */
    ModelInput.Options baseOptions() {
        return baseOptions;
    }

}
