package com.pilot.core.tool.code;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;

/**
 * {@link LspClient} 的底层 URI 归一化与流排空/关闭辅助。
 */
final class LspClientIo {
    private static final Logger LOGGER = LoggerFactory.getLogger(LspClientIo.class);

    private LspClientIo() {
    }

    static void drainQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try (stream) {
            byte[] buf = new byte[2048];
            while (stream.read(buf) != -1) {
                // 丢弃语言服务器调试 stderr，避免阻塞管道
            }
        } catch (IOException error) {
            LOGGER.debug("LSP stderr 排空流结束: {}", error.getMessage());
        }
    }

    /** 统一 URI 索引键：解决 macOS /var 与 /private/var 符号链接及 Windows 盘符大小写差异。 */
    static String canonicalUriKey(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "";
        }
        try {
            Path path = Path.of(URI.create(rawUri));
            Path normalized = Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
            String canonical = normalized.toUri().toString();
            return HostOs.isWindows() ? canonical.toLowerCase(Locale.ROOT) : canonical;
        } catch (IOException | RuntimeException e) {
            return rawUri;
        }
    }

    /**
     * 只做词法归一（不解析符号链接）：文件被删除或移动后，打开时的路径仍能与之匹配，
     * 否则 macOS {@code /var}↔{@code /private/var} 会让「已打开」判定在删除后失效。
     */
    static String lexicalUriKey(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "";
        }
        try {
            String key = Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri().toString();
            return HostOs.isWindows() ? key.toLowerCase(Locale.ROOT) : key;
        } catch (RuntimeException e) {
            return rawUri;
        }
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException error) {
            LOGGER.debug("关闭 LSP 通信流时出现异常: {}", error.getMessage());
        }
    }
}
