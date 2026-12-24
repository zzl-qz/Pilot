package com.pilot.core.loop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import com.pilot.core.util.Sha256;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 超长工具输出的会话级溢出落盘器：在无账本模式下将完整原文写入临时目录并返回可恢复的 spill_id 句柄，
 * 供 read_tool_output 分页或按关键词检索，避免大段原始输出持续占用上下文
 */
@Slf4j
class ToolOutputSpillover {

    static final String HANDLE_PREFIX = "[完整输出已溢出保存至: "; // 溢出句柄固定前缀，供压缩阶段线性扫描保留

    private static final int MAX_SEGMENT_CHARS = 64; // 溢出文件名安全段的最大字符数

    /**
     * 已落盘的溢出输出定位信息
     */
    @Getter
    static class Spilled {

        private final Path file; // 落盘后的完整绝对路径
        private final String spillId; // 供 read_tool_output 检索的相对句柄标识

        Spilled(Path file, String spillId) {
            this.file = file;
            this.spillId = spillId;
        }
    }

    private final Path baseDir; // 溢出落盘根目录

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
        return spillWithId(runKey, toolName, callId, content).map(Spilled::getFile);
    }

    /**
     * 把超长输出按「运行目录/工具名-callId.txt」落盘并返回定位句柄；带路径越界校验，写失败静默返回空
     */
    Optional<Spilled> spillWithId(String runKey, String toolName, String callId, String content) {
        if (content == null || content.isEmpty()) {
            return Optional.empty();
        }
        try {
            // 先把目录名、工具名和 callId 全洗成安全文件名片段（callId 缺失时用正文 SHA-256 前 12 位兜底）
            String safeRun = sanitizeSegment(runKey, "session");
            String safeTool = sanitizeSegment(toolName, "tool");
            String fallbackId = Sha256.hex(content).substring(0, 12);
            String safeCall = sanitizeSegment(callId, fallbackId);
            String fileName = safeTool + "-" + safeCall + ".txt";

            // 双重校验解析后的目录和文件路径都没逃出 baseDir，防路径穿越后再落盘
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
            log.debug("工具输出溢出落盘失败（{} / {}）: {}", toolName, callId, error.getMessage());
            return Optional.empty();
        }
    }

    static String formatHandle(Path file) {
        return HANDLE_PREFIX + file.toAbsolutePath().normalize() + "；可用 read_tool_output 分页读取或按该路径查看原文]";
    }

    static String formatHandle(Spilled spilled) {
        return HANDLE_PREFIX + spilled.getFile().toAbsolutePath().normalize() + "；spill_id=" + spilled.getSpillId()
            + "；可用 read_tool_output(spill_id=\"" + spilled.getSpillId() + "\") 分页或按 query 检索原文]";
    }

    /**
     * 线性扫描提取已有溢出句柄行，供高水位压缩保留恢复线索，避免回溯正则风险
     */
    static String extractHandle(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        // 从后往前找最后一条句柄前缀，确保只在同一行内配对闭括号 ']'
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

    /**
     * 把外部标识清洗成安全路径段：只留字母数字和 -_，禁止连续 ".." 以及前导点/下划线
     */
    static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        // 逐字符白名单过滤并限制长度；单个小数点只允许出现在非开头且前一位不是点时，避免拼出 ".."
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
        // 剥掉开头残留的点和下划线（避免隐藏文件或纯下划线名），剥空了就退回 fallback
        String cleaned = out.toString();
        while (cleaned.startsWith(".") || cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }
}
