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

    /** 新请求使用的供应商标识。 */
    private final String provider;

    /** 新请求使用的供应商模型 ID。 */
    private final String model;

    /** 服务为新请求配置的可选思考档位。 */
    private final Optional<String> reasoningEffort;

    /**
     * 保存模型来源、适配器和用于构造新请求选项的模型身份。
     *
     * @param sourceId 不含凭据的来源标识
     * @param adapter 模型适配器
     * @param provider 供应商的请求标识
     * @param model 供应商的模型 ID
     * @param reasoningEffort 显式配置的思考档位，缺省时为空
     */
    private ServiceModel(String sourceId, ModelAdapter adapter, String provider, String model,
            Optional<String> reasoningEffort) {
        this.sourceId = Objects.requireNonNull(sourceId, "sourceId");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.model = Objects.requireNonNull(model, "model");
        this.reasoningEffort = Objects.requireNonNull(reasoningEffort, "reasoningEffort");
    }

    /**
     * 按服务设置读取固定脚本或创建匹配所选供应商端点的客户端。真实来源优先使用本机配置中的凭据，其次读取供应商环境变量。
     *
     * @param source 服务选择的模型来源
     * @return 可用于新请求和重启来源核对的模型来源
     * @throws IOException 脚本文件无法读取或解析
     * @throws IllegalArgumentException 请求的模型来源或凭据配置无效
     */
    static ServiceModel create(ModelSource source) throws IOException {
        Objects.requireNonNull(source, "source");
        if (source instanceof ScriptedModel scripted) {
            ScriptedModelScript script = ScriptedModelScript.load(scripted.scriptFile());
            return new ServiceModel(SCRIPT_SOURCE_PREFIX + script.digest(), script, "scripted", "scripted-model",
                    Optional.empty());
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
                new Endpoint(providerId, baseUrl, apiKey, auth));
        return new ServiceModel("deepseek:" + providerId + ":" + modelId, adapter, providerId, modelId,
                deepSeek.reasoningEffort());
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
     * 将指定用途的输出上限与模型身份组合成选项模板，实际会话身份由各用途在新建请求时派生。
     *
     * @param maxOutputTokens 该用途的单请求输出上限
     * @return 未绑定具体会话的模型选项
     * @throws IllegalArgumentException 输出上限小于一
     */
    ModelInput.Options options(int maxOutputTokens) {
        return new ModelInput.Options(provider, model, Optional.empty(), maxOutputTokens, reasoningEffort);
    }

}
