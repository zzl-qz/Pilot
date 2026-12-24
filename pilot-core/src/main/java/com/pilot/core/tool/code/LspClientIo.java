package com.pilot.core.tool.code;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * LSP 底层 URI 归一化与通信流排空关闭工具
 */
@Slf4j
final class LspClientIo {

    private LspClientIo() {
    }

    /** 在后台安静读完并丢弃子进程 stderr，防止管道缓冲区写满导致语言服务器死锁 */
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
            log.debug("LSP stderr 排空流结束: {}", error.getMessage());
        }
    }

    /**
     * 统一 URI 索引键：解决 macOS /var 与 /private/var 软链及 Windows 盘符大小写差异
     */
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
     * 仅做词法归一（不解析软链）：文件删除或移动后仍能匹配打开时登记的路径键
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

    /** 静默关闭输入/输出流，异常仅记 debug 不打断清理链路 */
    static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException error) {
            log.debug("关闭 LSP 通信流时出现异常: {}", error.getMessage());
        }
    }
}
