package com.pilot.core.loop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.Sha256;

/**
 * 超长工具输出的会话级溢出落盘器：在无账本模式下首次写入对话历史前将完整原文保存到临时目录并返回可恢复
 * {@code spill_id} 句柄，让模型通过 {@code read_tool_output} 分页或按关键词检索，避免大段原始输出反复拖累上下文与前缀缓存。
 */
final class ToolOutputSpillover {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolOutputSpillover.class);
    static final String HANDLE_PREFIX = "[完整输出已溢出保存至: ";
    private static final int MAX_SEGMENT_CHARS = 64;

    record Spilled(Path file, String spillId) {
    }

    private final Path baseDir;

    private ToolOutputSpillover(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
    }

    static ToolOutputSpillover defaultTemp() {
        return new ToolOutputSpillover(Path.of(System.getProperty("java.io.tmpdir"), "pilot-tool-outputs"));
    }

    static ToolOutputSpillover under(Path baseDir) {
        return baseDir == null ? defaultTemp() : new ToolOutputSpillover(baseDir);
    }

    Path baseDir() {
        return baseDir;
    }

    Optional<Path> spill(String runKey, String toolName, String callId, String content) {
        return spillWithId(runKey, toolName, callId, content).map(Spilled::file);
    }

    Optional<Spilled> spillWithId(String runKey, String toolName, String callId, String content) {
        if (content == null || content.isEmpty()) {
            return Optional.empty();
        }
        try {
            String safeRun = sanitizeSegment(runKey, "session");
            String safeTool = sanitizeSegment(toolName, "tool");
            String fallbackId = Sha256.hex(content).substring(0, 12);
            String safeCall = sanitizeSegment(callId, fallbackId);
            String fileName = safeTool + "-" + safeCall + ".txt";
            Path runDir = baseDir.resolve(safeRun).toAbsolutePath().normalize();
            if (!runDir.startsWith(baseDir)) {
                return Optional.empty();
            }
            Files.createDirectories(runDir);
            Path target = runDir.resolve(fileName).normalize();
            if (!target.startsWith(runDir)) {
                return Optional.empty();
            }
            Files.writeString(target, content, StandardCharsets.UTF_8);
            return Optional.of(new Spilled(target, safeRun + "/" + fileName));
        } catch (IOException | RuntimeException error) {
            LOGGER.debug("工具输出溢出落盘失败（{} / {}）: {}", toolName, callId, error.getMessage());
            return Optional.empty();
        }
    }

    static String formatHandle(Path file) {
        return HANDLE_PREFIX + file.toAbsolutePath().normalize() + "；可用 read_tool_output 分页读取或按该路径查看原文]";
    }

    static String formatHandle(Spilled spilled) {
        return HANDLE_PREFIX + spilled.file().toAbsolutePath().normalize() + "；spill_id=" + spilled.spillId()
            + "；可用 read_tool_output(spill_id=\"" + spilled.spillId() + "\") 分页或按 query 检索原文]";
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
