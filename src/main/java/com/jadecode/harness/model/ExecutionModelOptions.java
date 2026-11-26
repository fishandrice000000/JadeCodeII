package com.jadecode.harness.model;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 按持久执行身份生成新模型请求的选项。续接已保存的请求时直接使用输入快照。
 *
 * @param base 服务选定的模型路由及 Executor 输出上限
 * @param databaseId SQLite 持久身份，用于区分不同数据库里的同名 Session 和验收
 * @param maxOutputTokens 按请求用途保存的单请求输出上限
 */
public record ExecutionModelOptions(ModelInput.Options base, String databaseId,
        Map<RequestRole, Integer> maxOutputTokens) {

    /** 执行链路中独立配置模型输出上限的请求用途。 */
    public enum RequestRole {

        /** 在 Session 中执行用户任务。 */
        EXECUTOR,

        /** 对提交的工作区副本进行验收。 */
        VERIFIER,

        /** 判断本次用户请求是否需要交付验收。 */
        DELIVERY
    }

    /**
     * 固定服务模型路由与数据库身份。OpenCode Go 的会话身份在准备新请求时派生。
     *
     * @param base 服务选定的模型路由及 Executor 输出上限
     * @param databaseId SQLite 持久身份
     * @param maxOutputTokens 按请求用途保存的单请求输出上限
     * @throws IllegalArgumentException 数据库身份为空白，或缺少某种用途的正数上限
     */
    public ExecutionModelOptions {
        Objects.requireNonNull(base, "base");
        if (Objects.requireNonNull(databaseId, "databaseId").isBlank()) {
            throw new IllegalArgumentException("数据库身份不能为空");
        }
        maxOutputTokens = validatedOutputLimits(maxOutputTokens);
    }

    /**
     * 为各类执行请求填入相同的默认上限。
     *
     * @param tokens 各类请求的默认输出上限
     * @return 按请求用途索引的默认上限
     */
    public static Map<RequestRole, Integer> uniformOutputLimits(int tokens) {
        return Map.of(RequestRole.EXECUTOR, tokens, RequestRole.VERIFIER, tokens, RequestRole.DELIVERY, tokens);
    }

    /**
     * 校验每种请求用途均有正数上限，并保存为不可变映射。
     *
     * @param limits 按请求用途配置的上限
     * @return 包含所有请求用途的不可变映射
     * @throws IllegalArgumentException 缺少某种用途的正数上限
     */
    public static Map<RequestRole, Integer> validatedOutputLimits(Map<RequestRole, Integer> limits) {
        Map<RequestRole, Integer> result = Map.copyOf(limits);
        for (RequestRole role : RequestRole.values()) {
            if (result.getOrDefault(role, 0) < 1) {
                throw new IllegalArgumentException("请求 " + role + " 的输出上限必须为正数");
            }
        }
        return result;
    }

    /**
     * 获取当前角色的主请求路由。Executor 按 Session 区分，Verifier 按每次正式验收区分。
     *
     * @param sessionId 原 Session ID
     * @param verificationId Verifier 使用的正式验收 ID，Executor 时为空
     * @return 当前角色的新请求选项
     */
    public ModelInput.Options forRole(String sessionId, Optional<String> verificationId) {
        return forConversation(verificationId.map(id -> "verification-" + id)
                .orElseGet(() -> "session-" + sessionId),
                verificationId.isPresent() ? RequestRole.VERIFIER : RequestRole.EXECUTOR);
    }

    /**
     * 为交付判定生成按 Session 稳定的独立会话身份。
     *
     * @param sessionId 原 Session ID
     * @return 交付判定的新请求选项
     */
    public ModelInput.Options forDeliveryJudgement(String sessionId) {
        return forConversation("delivery-" + sessionId, RequestRole.DELIVERY);
    }

    /**
     * 沿用基础路由，使用当前请求的输出上限，并为 OpenCode Go 附上带数据库身份的会话标识。
     *
     * @param conversation 请求用途及所属持久对象
     * @param role 用于查找当前请求的输出上限
     * @return 本次模型输入使用的配置
     */
    private ModelInput.Options forConversation(String conversation, RequestRole role) {
        Optional<String> providerSessionId = base.provider().equals("opencode-go")
                ? Optional.of("jadecodeii-" + databaseId + "-" + conversation)
                : base.providerSessionId();
        return new ModelInput.Options(base.provider(), base.model(), providerSessionId, maxOutputTokens.get(role),
                base.reasoningEffort());
    }
}
