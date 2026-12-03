package com.jadecode.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.jadecode.harness.model.ModelAdapter;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelRequest;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;

/** 在分支所有模型尝试之间共享预算，在发送前预留额度，在收到供应商回执后结算。 */
final class VerificationStudyBudget {
    /** 分支私有数据库，保存实际发送与额度回执。 */
    private final Path database;
    /** 当前分支观察的 Executor Run，终态后的维护不再发往模型。 */
    private final String run;
    /** 普通输入、缓存读取、缓存写入和输出每个 token 的整数权重。 */
    private final long[] rates;
    /** 编码角色的输入窗口。 */
    private final long inputLimit;
    /** 后台整理与压缩预留的输入窗口。 */
    private final long backgroundLimit;
    /** 分支达到此时刻后停止发送。 */
    private final long deadline;
    /** 已扣除在途预留和已结算尝试后，还可使用的额度。 */
    private long remaining;

    /**
     * 读取冻结的价格、窗口和本分支截止时刻，为模型发送建立独立回执表。
     *
     * @param database 刚从候选断点恢复的数据库
     * @param config 本分支试次配置
     * @throws SQLException 数据库不可写或本分支已有发送记录
     */
    VerificationStudyBudget(Path database, JsonNode config) throws SQLException {
        this.database = database;
        run = config.required("run").asText();
        rates = new long[4];
        for (int i = 0; i < rates.length; i++) {
            rates[i] = config.required("rates").required(i).longValue();
        }
        remaining = config.required("budget").longValue();
        inputLimit = config.required("inputLimit").longValue();
        backgroundLimit = config.required("backgroundLimit").longValue();
        deadline = config.required("deadlineMs").longValue();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE quality_sends(attempt_id TEXT PRIMARY KEY,request TEXT,attempt INTEGER,"
                    + "reserved INTEGER DEFAULT 0,charged INTEGER DEFAULT 0,state TEXT DEFAULT 'REGISTERED',decided_at INTEGER)");
            // 辅助调用的审计请求号使用独立 UUID。按持久业务位置还原适配器收到的请求号。
            sql.execute(
                    """
                            CREATE TRIGGER quality_register AFTER INSERT ON model_attempts BEGIN
                              INSERT INTO quality_sends(attempt_id,request,attempt) VALUES (NEW.attempt_id,
                                CASE NEW.purpose WHEN 'ROLLOUT' THEN 'task-' || NEW.rollout_request_id
                                WHEN 'DELIVERY' THEN 'delivery-' || NEW.executor_run_id || '-t' || NEW.candidate_turn_no
                                WHEN 'COMPACTION' THEN 'compact-' || (SELECT session_id FROM executor_runs WHERE id=NEW.executor_run_id)
                                  || '-' || coalesce(NEW.verifier_turn_id,NEW.executor_turn_id) ELSE NEW.request_id END,
                                NEW.attempt_no);
                            END
                            """);
        }
    }

    /**
     * 在每次实际发送前检查剩余额度，完整响应用各类 token 结算，缺失用量时保留整笔预留。
     *
     * @param selected 本次试验实际使用的模型适配器
     * @return 在发送边界记录预算的适配器
     */
    ModelAdapter meter(ModelAdapter selected) {
        return (request, attempt, updates) -> {
            long window = request.id().startsWith("mr-") || request.id().startsWith("vr-") ? inputLimit
                    : backgroundLimit;
            long reserve = Math.addExact(Math.multiplyExact(window, Arrays.stream(rates, 0, 3).max().orElseThrow()),
                    Math.multiplyExact((long) request.input().options().maxOutputTokens(), rates[3]));
            String id = acquire(request, attempt, reserve);
            if (id == null) {
                return new Failure(FailureKind.INVALID_RESPONSE, false, "评测分支已达到预算或时间上限", Optional.empty());
            }
            AttemptResult result = null;
            try {
                result = selected.prepare(request).send(attempt, updates);
                return result;
            } finally {
                settle(id, reserve, result);
            }
        };
    }

    /**
     * 将本次尝试的最大用量从公共额度中预留，防止并发请求同时消耗同一笔剩余额度。
     *
     * @param request 即将发送的请求
     * @param attempt 本次尝试序号
     * @param reserve 按该角色窗口计算的预留额
     * @return 获准发送的持久尝试 ID，未发送时为空
     * @throws IllegalStateException 无法唯一关联已登记的尝试或保存决定
     */
    private synchronized String acquire(ModelRequest request, int attempt, long reserve) {
        long now = System.currentTimeMillis();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
                var update = db.prepareStatement("""
                        UPDATE quality_sends SET decided_at=?, reserved=?, state=CASE
                          WHEN (SELECT status FROM executor_runs WHERE id=?) IN ('COMPLETED','ABORTED') THEN 'AFTER_END'
                          WHEN ? >= ? THEN 'TIME_LIMIT' WHEN ? < ? THEN 'COST_LIMIT' ELSE 'SENT' END
                        WHERE request=? AND attempt=? AND state='REGISTERED' RETURNING attempt_id,state
                        """)) {
            update.setLong(1, now);
            update.setLong(2, reserve);
            update.setString(3, run);
            update.setLong(4, now);
            update.setLong(5, deadline);
            update.setLong(6, remaining);
            update.setLong(7, reserve);
            update.setString(8, request.id());
            update.setInt(9, attempt);
            try (var rows = update.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("没有已登记的尝试 " + request.id());
                }
                String id = rows.getString(1);
                boolean allowed = rows.getString(2).equals("SENT");
                if (rows.next()) {
                    throw new IllegalStateException("发送位置对应多次登记 " + request.id());
                }
                if (allowed) {
                    remaining -= reserve;
                    return id;
                }
                return null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("无法保存发送决定", failure);
        }
    }

    /**
     * 有完整用量时归还预留差额，记录缺失回执和超出预留的异常供离线复核。
     *
     * @param id 已获准发送的持久尝试 ID
     * @param reserve 发送前占用的额度
     * @param result 适配器结果，发送被中断时为空
     * @throws IllegalStateException 无法保存已发送尝试的实际扣额
     */
    private synchronized void settle(String id, long reserve, AttemptResult result) {
        long cost = reserve;
        String state = "MISSING_USAGE";
        if (result instanceof Success success) {
            var u = success.usage();
            if (u.inputTokens().isPresent() && u.cacheReadTokens().isPresent()
                    && u.cacheWriteTokens().isPresent() && u.outputTokens().isPresent()) {
                long[] counts = { u.inputTokens().get(), u.cacheReadTokens().get(), u.cacheWriteTokens().get(),
                        u.outputTokens().get() };
                cost = 0;
                for (int i = 0; i < rates.length; i++) {
                    cost = Math.addExact(cost, Math.multiplyExact(rates[i], counts[i]));
                }
                state = cost <= reserve ? "MEASURED" : "OVER_RESERVATION";
            }
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
                var write = db.prepareStatement(
                        "UPDATE quality_sends SET charged=?,state=? WHERE attempt_id=? AND state='SENT'")) {
            write.setLong(1, cost);
            write.setString(2, state);
            write.setString(3, id);
            if (write.executeUpdate() != 1) {
                throw new IllegalStateException("结算缺少发送回执 " + id);
            }
            remaining += reserve - cost;
        } catch (SQLException failure) {
            throw new IllegalStateException("记录评测预算失败", failure);
        }
    }
}
