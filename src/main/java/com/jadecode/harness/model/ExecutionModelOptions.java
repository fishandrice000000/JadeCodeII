package com.jadecode.harness.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 按持久执行身份生成新模型请求的选项。续接已保存的请求时直接使用输入快照。
 *
 * @param base 服务选定的模型路由及主请求输出上限
 * @param databaseId SQLite 持久身份，用于区分不同数据库里的同名 Session 和验收
 */
public record ExecutionModelOptions(ModelInput.Options base, String databaseId) {

    /**
     * 固定服务模型路由与数据库身份。OpenCode Go 的会话身份在准备新请求时派生。
     *
     * @param base 服务选定的模型路由及主请求输出上限
     * @param databaseId SQLite 持久身份
     * @throws IllegalArgumentException 数据库身份为空白
     */
    public ExecutionModelOptions {
        Objects.requireNonNull(base, "base");
        if (Objects.requireNonNull(databaseId, "databaseId").isBlank()) {
            throw new IllegalArgumentException("数据库身份不能为空");
        }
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
                .orElseGet(() -> "session-" + sessionId));
    }

    /**
     * 为交付判定生成按 Session 稳定的独立会话身份。
     *
     * @param sessionId 原 Session ID
     * @return 交付判定的新请求选项
     */
    public ModelInput.Options forDeliveryJudgement(String sessionId) {
        return forConversation("delivery-" + sessionId);
    }

    /**
     * 保留基础路由和输出上限，为 OpenCode Go 附上带数据库身份的会话标识。
     *
     * @param conversation 请求用途及所属持久对象
     * @return 本次模型输入使用的配置
     */
    private ModelInput.Options forConversation(String conversation) {
        if (!base.provider().equals("opencode-go")) {
            return base;
        }
        return new ModelInput.Options(base.provider(), base.model(),
                Optional.of("jadecodeii-" + databaseId + "-" + conversation), base.maxOutputTokens());
    }
}
