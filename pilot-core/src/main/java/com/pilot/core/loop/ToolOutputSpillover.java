package com.pilot.core.loop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import com.pilot.core.util.Sha256;

/**
 * 超长工具输出的会话级溢出落盘器：在首次写入对话历史前将完整原文保存到临时目录并返回可恢复句柄，
 * 让模型按需分段查看，避免大段原始输出反复拖累后续每轮请求的上下文体积与前缀缓存。
 */
final class ToolOutputSpillover {
    static final String HANDLE_PREFIX = "[完整输出已溢出保存至: ";
    private static final int MAX_SEGMENT_CHARS = 64;

    private final Path baseDir;

    private ToolOutputSpillover(Path baseDir) {
        this.baseDir = baseDir;
    }

    static ToolOutputSpillover defaultTemp() {
        return new ToolOutputSpillover(Path.of(System.getProperty("java.io.tmpdir"), "pilot-tool-outputs"));
    }

    static ToolOutputSpillover under(Path baseDir) {
        return baseDir == null ? defaultTemp() : new ToolOutputSpillover(baseDir);
    }

    Optional<Path> spill(String runKey, String toolName, String callId, String content) {
        if (content == null || content.isEmpty()) {
            return Optional.empty();
        }
        try {
            String safeRun = sanitizeSegment(runKey, "session");
            String safeTool = sanitizeSegment(toolName, "tool");
            String fallbackId = Sha256.hex(content).substring(0, 12);
            String safeCall = sanitizeSegment(callId, fallbackId);
            Path runDir = baseDir.resolve(safeRun).toAbsolutePath().normalize();
            Files.createDirectories(runDir);
            Path target = runDir.resolve(safeTool + "-" + safeCall + ".txt").normalize();
            if (!target.startsWith(runDir)) {
                return Optional.empty();
            }
            Files.writeString(target, content, StandardCharsets.UTF_8);
            return Optional.of(target);
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    static String formatHandle(Path file) {
        return HANDLE_PREFIX + file.toAbsolutePath().normalize() + "；可用 read_tool_output 分页读取或按该路径查看原文]";
    }

    /** 线性扫描提取已有溢出句柄行，供后续高水位压缩保留恢复线索，避免使用递归回溯正则。 */
    static String extractHandle(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int start = text.lastIndexOf(HANDLE_PREFIX);
        if (start < 0) {
            return "";
        }
        int lineEnd = text.indexOf('\n', start);
        int searchEnd = lineEnd < 0 ? text.length() : lineEnd;
        int close = text.indexOf(']', start + HANDLE_PREFIX.length());
        if (close < 0 || close >= searchEnd) {
            return "";
        }
        return text.substring(start, close + 1);
    }

    static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_SEGMENT_CHARS));
        for (int i = 0; i < raw.length() && out.length() < MAX_SEGMENT_CHARS; i++) {
            char c = raw.charAt(i);
            boolean safe =
                (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (safe) {
                out.append(c);
            } else if (c == '.' && !out.isEmpty() && out.charAt(out.length() - 1) != '.') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        String cleaned = out.toString();
        while (cleaned.startsWith(".") || cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }
}
