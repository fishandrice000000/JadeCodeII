package com.jadecode.harness.context;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;

/** 保存各执行历史的压缩摘要与累计覆盖位置。 */
public interface ContextSummaryStore {

    /**
     * 读取指定历史最近一次提交的正文、累计文件清单与覆盖端点。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，读取 Executor 的 Session History 摘要时为空
     * @return 同一次发布的完整记录，首次发布前为空
     */
    Optional<ContextSummary> findLatest(String sessionId, Optional<String> verificationId);

    /**
     * 在同一事务核对旧端点，提交新正文、累计文件清单和新端点。
     * 新端点须落在同一历史的完整工具批次末尾，且位于原端点之后。生成摘要的模型调用在事务之前完成。
     * 基线竞争失败时，调用方用 {@link #findLatest} 读取胜出的一整份摘要。
     *
     * @param summary 待发布的摘要和新边界
     * @param expectedPreviousRequestId 增量压缩所用摘要的边界，首次发布时为空
     * @return 已原子发布时为 true，基线已被其他摘要推进时为 false
     * @throws IllegalArgumentException 正文为空白、新端点不存在、属于其他历史、位置未推进或批次尚未齐备
     */
    boolean publish(ContextSummary summary, Optional<String> expectedPreviousRequestId);

    /**
     * 表示一个执行历史的累计摘要。覆盖范围从该历史起点至指定模型 turn 末尾，
     * 按消息实际进入模型请求的位置和工具批次边界确定。
     *
     * @param sessionId 原 Session ID
     * @param verificationId 独立验收 ID，Executor 时为空
     * @param coveredThroughRequestId 已覆盖的最后一个模型请求 ID，包含该请求的完整回复和整批工具结果
     * @param body 模型为下一轮 Executor 或 Verifier 写的正文
     * @param appendix Harness 从同一作用域的已覆盖历史累计的文件清单
     */
    record ContextSummary(String sessionId, Optional<String> verificationId, String coveredThroughRequestId,
            String body, SummaryAppendix appendix) {

        /**
         * 绑定同一作用域和端点下的正文与文件清单。
         *
         * @param sessionId 原 Session ID
         * @param verificationId 独立验收 ID，Executor 时为空
         * @param coveredThroughRequestId 已覆盖的最后一个完整批次的模型请求 ID
         * @param body 用于交接和下一次增量更新的正文
         * @param appendix 用于展示和下一次累计的文件清单
         * @throws NullPointerException 任一参数为 null
         */
        public ContextSummary {
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(verificationId, "verificationId");
            Objects.requireNonNull(coveredThroughRequestId, "coveredThroughRequestId");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(appendix, "appendix");
        }
    }

    /**
     * 同一历史截至摘要端点的累计文件清单。路径取自成功的结构化文件调用，按字符串自然顺序排列。
     *
     * @param readFiles 仅读取过的路径
     * @param writtenFiles 写入过的路径
     */
    record SummaryAppendix(List<String> readFiles, List<String> writtenFiles) {

        /** 覆盖范围内尚无已收录文件时使用的清单。 */
        public static final SummaryAppendix EMPTY = new SummaryAppendix(List.of(), List.of());

        /**
         * 固定两组路径的顺序，去掉重复项。已写入的路径只保留在写入组。
         *
         * @param readFiles 读取操作涉及的路径
         * @param writtenFiles 写入操作涉及的路径
         * @throws NullPointerException 列表或路径为 null
         */
        public SummaryAppendix {
            var written = new TreeSet<>(writtenFiles);
            var readOnly = new TreeSet<>(readFiles);
            readOnly.removeAll(written);
            readFiles = List.copyOf(readOnly);
            writtenFiles = List.copyOf(written);
        }
    }
}
