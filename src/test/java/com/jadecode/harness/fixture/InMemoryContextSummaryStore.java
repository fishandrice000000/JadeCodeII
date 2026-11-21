package com.jadecode.harness.fixture;

import com.jadecode.harness.context.ContextSummaryStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 模块验收使用的内存摘要存储替身。按会话与验收作用域保存一份最新摘要，
 * 发布时核对调用方声明的上一份边界。该替身不校验覆盖端点的批次完整性与历史归属，
 * 这些约束由 SQLite 实现负责。
 */
public final class InMemoryContextSummaryStore implements ContextSummaryStore {

    /** 按会话与作用域排列的最新摘要。 */
    private final Map<String, ContextSummary> summaries = new LinkedHashMap<>();

    /**
     * 创建空的摘要存储替身。
     */
    public InMemoryContextSummaryStore() {
    }

    /**
     * 读取指定作用域的最新摘要。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，Executor 时为空
     * @return 已保存的摘要，尚未发布时为空
     */
    @Override
    public Optional<ContextSummary> findLatest(String sessionId, Optional<String> verificationId) {
        return Optional.ofNullable(summaries.get(scope(sessionId, verificationId)));
    }

    /**
     * 核对声明的上一份边界后替换该作用域的摘要。
     *
     * @param summary 待保存的摘要与覆盖端点
     * @param expectedPreviousRequestId 调用方生成摘要时使用的覆盖端点，首次发布时为空
     * @return 声明边界与当前摘要一致并已保存时为 true
     */
    @Override
    public boolean publish(ContextSummary summary, Optional<String> expectedPreviousRequestId) {
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(expectedPreviousRequestId, "expectedPreviousRequestId");
        String scope = scope(summary.sessionId(), summary.verificationId());
        Optional<ContextSummary> current = Optional.ofNullable(summaries.get(scope));
        Optional<String> currentBoundary = current.map(ContextSummary::coveredThroughRequestId);
        if (!currentBoundary.equals(expectedPreviousRequestId)) {
            return false;
        }
        summaries.put(scope, summary);
        return true;
    }

    /**
     * 生成摘要存储的作用域键。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，Executor 时为空
     * @return 会话与作用域组成的键
     */
    private static String scope(String sessionId, Optional<String> verificationId) {
        return sessionId + "|" + verificationId.orElse("");
    }
}
