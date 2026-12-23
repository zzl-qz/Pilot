package com.pilot.core.util;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 文件名与路径辅助工具：提取小写扩展名、主干名以及临时/暂存文件标识
 */
public final class FileNames {

    private static final List<String> SCRATCH_SUFFIXES = List.of(".tmp", ".bak", ".orig", ".rej");

    private FileNames() {
    }

    /**
     * 命中隐藏临时/暂存目录段（如 .tmp、.tmp-*、.scratch-*）或备份后缀（.tmp/.bak/.orig/.rej）时返回对应标识词
     */
    public static String scratchToken(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String normalized = rawPath.strip().replace('\\', '/');
        String[] segments = normalized.split("/");
        if (segments.length == 0) {
            return null;
        }
        for (String segment : segments) {
            String lower = segment.toLowerCase(Locale.ROOT);
            if (isScratchDirSegment(lower)) {
                return lower;
            }
        }
        String lowerLeaf = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        for (String suffix : SCRATCH_SUFFIXES) {
            if (lowerLeaf.endsWith(suffix)) {
                return suffix;
            }
        }
        return null;
    }

    private static boolean isScratchDirSegment(String lower) {
        if (!lower.startsWith(".")) {
            return false;
        }
        return lower.equals(".tmp") || lower.startsWith(".tmp-") || lower.startsWith(".tmp_")
                || lower.endsWith("-tmp") || lower.endsWith("_tmp")
                || lower.equals(".scratch") || lower.startsWith(".scratch-") || lower.startsWith(".scratch_");
    }

    /**
     * 不带点的扩展名（统一小写，忽略目录名中的点；无扩展名返回空串）
     */
    public static String extension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = extensionDot(filename);
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * 提取 Path 文件名不带点的小写扩展名
     */
    public static String extension(Path file) {
        if (file == null || file.getFileName() == null) {
            return "";
        }
        return extension(file.getFileName().toString());
    }

    /**
     * 带点的扩展名（统一小写，忽略目录名中的点；无扩展名返回空串）
     */
    public static String dotExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = extensionDot(filename);
        return dot < 0 ? "" : filename.substring(dot).toLowerCase(Locale.ROOT);
    }

    /**
     * 提取 Path 文件名带点的小写扩展名
     */
    public static String dotExtension(Path file) {
        if (file == null || file.getFileName() == null) {
            return "";
        }
        return dotExtension(file.getFileName().toString());
    }

    /**
     * 去掉目录前缀与最后一段扩展名后的文件名主干
     */
    public static String stem(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        String base = slash < 0 ? path : path.substring(slash + 1);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private static int extensionDot(String filename) {
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        int dot = filename.lastIndexOf('.');
        return dot > slash ? dot : -1;
    }
}
