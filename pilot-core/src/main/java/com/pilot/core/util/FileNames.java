package com.pilot.core.util;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 文件名与路径辅助工具：提取小写扩展名、主干名以及临时/暂存文件标识
 */
public final class FileNames {

    private static final List<String> SCRATCH_SUFFIXES = List.of(".tmp", ".bak", ".orig", ".rej"); // 常见临时/备份/冲突文件后缀

    private FileNames() {
    }

    /**
     * 命中隐藏临时/暂存目录段（如 .tmp、.tmp-*、.scratch-*）或备份后缀（.tmp/.bak/.orig/.rej）时返回对应标识词
     */
    public static String scratchToken(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }

        // 先统一成正斜杠并逐段排查隐藏暂存目录（如 .tmp / .scratch-xxx）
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

        // 目录段没命中时再看末段文件名是否带常见临时/备份后缀
        String lowerLeaf = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        for (String suffix : SCRATCH_SUFFIXES) {
            if (lowerLeaf.endsWith(suffix)) {
                return suffix;
            }
        }
        return null;
    }

    /**
     * 判断单个路径段是不是隐藏的临时/暂存目录名
     */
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

    /**
     * 找到文件名里扩展名点的下标；如果最后一个点落在目录名里（斜杠之前）就当没有扩展名
     */
    private static int extensionDot(String filename) {
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        int dot = filename.lastIndexOf('.');
        return dot > slash ? dot : -1;
    }
}
