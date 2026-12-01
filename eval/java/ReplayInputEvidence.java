package com.jadecode.harness.storage;

import com.jadecode.harness.context.ReplayToolEvidence;
import com.jadecode.harness.model.ModelRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Optional;

/** 在评测适配器的发送边界按生产序列化格式记录每次 Verifier 输入摘要。 */
public final class ReplayInputEvidence {

    /** 工具类仅提供发送回执记录操作。 */
    private ReplayInputEvidence() {
    }

    /**
     * 保存本次真正交给适配器的请求摘要，与角色配置处取得的系统指令摘要。
     *
     * @param database 批次 SQLite
     * @param request 即将发出的请求
     * @param attempt 当前请求尝试序号
     * @param instructions 生产角色指令原文
     * @param excerptChars 生产采用的工具回执展示长度
     * @throws IllegalStateException 无法保存输入凭据
     */
    public static void record(Path database, ModelRequest request, int attempt, String instructions, int excerptChars) {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var insert = connection.prepareStatement("INSERT INTO benchmark_verifier_inputs VALUES (?,?,?,?)")) {
            connection.setAutoCommit(false);
            ReplayToolEvidence.record(connection, request.verificationId().orElseThrow(), excerptChars);
            insert.setString(1, request.id());
            insert.setInt(2, attempt);
            insert.setString(3, digest(ModelJson.writeInput(request.input(), Optional.empty())));
            insert.setString(4, digest(instructions));
            insert.executeUpdate();
            connection.commit();
        } catch (SQLException failure) {
            throw new IllegalStateException("无法保存本次实际发送的输入摘要", failure);
        }
    }

    /**
     * 计算原文的 UTF-8 SHA-256，与归档复核采用同一编码。
     *
     * @param value 原始文本
     * @return 小写十六进制 SHA-256
     * @throws IllegalStateException 当前 JDK 无法提供 SHA-256
     */
    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("JDK 缺少 SHA-256", failure);
        }
    }
}
