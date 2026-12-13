package com.jadecode.harness.model;

import java.util.Objects;
import java.util.Optional;

/**
 * 根据一个角色的模型选项模板和持久执行身份生成新请求选项。待回复请求直接使用已保存的输入。
 *
 * @param base 当前角色的模型路由、输出上限和思考档位
 * @param databaseId SQLite 持久身份，用于区分不同数据库里的同名 Session 和验收
 */
public record ExecutionModelOptions(ModelInput.Options base, String databaseId) {

    /**
     * 保存一个角色的新请求模板和数据库身份。
     *
     * @param base 当前角色的模型选项模板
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
     * 生成当前执行的新请求选项。OpenCode Go 的 Executor 会话按数据库和 Session 区分，
     * Verifier 会话按数据库和正式验收区分。其他供应商沿用模板的选项。
     *
     * @param sessionId 原 Session ID
     * @param verificationId Verifier 使用的正式验收 ID，Executor 时为空
     * @return 当前角色的新请求选项
     */
    public ModelInput.Options forRole(String sessionId, Optional<String> verificationId) {
        if (!base.provider().equals("opencode-go")) {
            return base;
        }
        String conversation = verificationId.map(id -> "verification-" + id).orElseGet(() -> "session-" + sessionId);
        return new ModelInput.Options(base.provider(), base.model(),
                Optional.of("jadecodeii-" + databaseId + "-" + conversation), base.maxOutputTokens(),
                base.reasoningEffort());
    }
}
