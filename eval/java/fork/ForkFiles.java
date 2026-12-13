package com.jadecode.eval.fork;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 读取、校验和原子发布检查点控制文件。 */
final class ForkFiles {
    /** 控制文件 JSON 编解码器。 */
    static final JsonMapper JSON = new JsonMapper();

    /** 工具类只通过静态方法访问。 */
    private ForkFiles() {
    }

    /**
     * 读取普通文件中的 JSON 对象。
     * @param path 控制文件路径
     * @return 文件里的 JSON 对象
     * @throws IOException 文件无效、不是普通文件或没有 JSON 对象
     */
    static ObjectNode object(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("缺少控制文件: " + path);
        }
        JsonNode document = JSON.readTree(path.toFile());
        if (!(document instanceof ObjectNode object)) {
            throw new IOException("控制文件须为 JSON 对象: " + path);
        }
        return object;
    }

    /**
     * 读取存在且非空白的文本字段。
     * @param node 记录对象
     * @param key 字段名
     * @return 字段正文
     * @throws IOException 字段缺失或不是文本
     */
    static String required(JsonNode node, String key) throws IOException {
        var value = node.path(key);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IOException("控制文件缺少字段: " + key);
        }
        return value.asText();
    }

    /**
     * 原子发布 JSON 回执，同目录旧回执由新状态替代。
     * @param path 目标路径
     * @param document 回执内容
     * @throws IOException 无法保存或发布回执
     */
    static void write(Path path, ObjectNode document) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".fork-", ".json");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), document);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * 计算状态制品的 SHA-256，不把整个镜像读入内存。
     * @param path 普通文件路径
     * @return 小写十六进制摘要
     * @throws IOException 文件缺失、不是普通文件或读取失败
     */
    static String digest(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("缺少状态制品: " + path);
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var data = new DigestInputStream(Files.newInputStream(path), digest)) {
                data.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("缺少 SHA-256", unavailable);
        }
    }
}
