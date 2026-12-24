package com.pilot.core.util;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 小写十六进制摘要工具（文本固定使用 UTF-8；供启动引导复用，须保持仅依赖 JDK）
 */
public final class Sha256 {

    private Sha256() {
    }

    public static String hex(String text) {
        return hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(newDigest().digest(bytes));
    }

    /**
     * 流式计算单个文件的 SHA-256 小写十六进制摘要，大文件不占整块堆内存
     */
    public static String hex(Path file, OpenOption... options) throws IOException {
        MessageDigest hash = newDigest();
        update(hash, file, options);
        return finishHex(hash);
    }

    /**
     * 将文件原始字节追加到现有摘要，适用于按顺序组合文件与元数据的指纹计算
     */
    public static void update(MessageDigest hash, Path file, OpenOption... options) throws IOException {
        try (DigestInputStream input = new DigestInputStream(Files.newInputStream(file, options), hash)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
    }

    public static String finishHex(MessageDigest hash) {
        return HexFormat.of().formatHex(hash.digest());
    }

    /**
     * 创建新的 SHA-256 摘要实例（JDK 标准必带算法，把受检异常转成运行时异常简化调用）
     */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
