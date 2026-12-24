package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * 选择器文件遍历、路径归一化、语言/glob 过滤与候选代码片段截断工具。
 */
@Slf4j
final class SelectorFileFilter {

    private static final int MAX_SCAN_FILES = 6_000; // 单次扫描文件数上限
    private static final long MAX_FILE_BYTES = 1024L * 1024L; // 单文件最大读取字节数
    private static final int MAX_SNIPPET_CHARS = 1_200; // 单候选片段最大字符数
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "build", "dist", ".gradle",
        ".idea", ".vscode", ".pilot", "__pycache__"); // 默认跳过的构建与元数据目录

    private SelectorFileFilter() {
    }

    static List<Path> collectFiles(Path root, List<PathMatcher> includes, List<PathMatcher> excludes, String language) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (found.size() >= MAX_SCAN_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.size() > MAX_FILE_BYTES) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (!matchesFileFilters(rel, includes, excludes, language)) {
                        return FileVisitResult.CONTINUE;
                    }
                    found.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("遍历工作区 {} 收集候选文件失败: {}", root, e.getMessage());
        }
        found.sort(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')));
        return found;
    }

    static String normalizeRelativePath(Path root, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String normalized = rawPath.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (root != null) {
            String rootSlash = root.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (!rootSlash.endsWith("/")) {
                rootSlash = rootSlash + "/";
            }
            if (normalized.regionMatches(HostOs.isWindows(), 0, rootSlash, 0, rootSlash.length())) {
                normalized = normalized.substring(rootSlash.length());
            } else if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:/.*")) {
                return null;
            }
        }
        if (normalized.isEmpty()) {
            return null;
        }
        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return null;
            }
            if (i < segments.length - 1 && SKIPPED_DIRS.contains(seg)) {
                return null;
            }
        }
        return normalized;
    }

    static boolean matchesFileFilters(String rel, List<PathMatcher> includes, List<PathMatcher> excludes,
        String language) {
        if (!matchesLanguage(rel, language)) {
            return false;
        }
        Path relPath;
        try {
            relPath = Path.of(rel);
        } catch (InvalidPathException e) {
            log.debug("忽略非法候选路径 {}: {}", rel, e.getMessage());
            return false;
        }
        if (!includes.isEmpty() && includes.stream().noneMatch(m -> m.matches(relPath))) {
            return false;
        }
        return excludes.stream().noneMatch(m -> m.matches(relPath));
    }

    static List<PathMatcher> compileMatchers(List<String> globs) {
        List<PathMatcher> out = new ArrayList<>();
        for (String glob : globs) {
            if (glob == null || glob.isBlank()) {
                continue;
            }
            String clean = glob.strip().replace('\\', '/');
            while (clean.startsWith("./")) {
                clean = clean.substring(2);
            }
            if (clean.isEmpty()) {
                continue;
            }
            addGlobMatcher(out, clean);
            if (clean.startsWith("**/")) {
                addGlobMatcher(out, clean.substring(3));
            }
            if (clean.contains("/**/")) {
                addGlobMatcher(out, clean.replace("/**/", "/"));
            }
        }
        return out;
    }

    static String clip(String snippet) {
        String clean = snippet == null ? "" : snippet.strip();
        return clean.length() <= MAX_SNIPPET_CHARS ? clean : clean.substring(0, MAX_SNIPPET_CHARS) + "\n…";
    }

    private static boolean matchesLanguage(String rel, String language) {
        if (language == null || language.isBlank()) {
            return true;
        }
        String lower = rel.toLowerCase(Locale.ROOT);
        return switch (language.toLowerCase(Locale.ROOT)) {
            case "java" -> lower.endsWith(".java");
            case "ts", "typescript" -> lower.endsWith(".ts") || lower.endsWith(".tsx");
            case "js", "javascript" -> lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs");
            case "py", "python" -> lower.endsWith(".py");
            case "go" -> lower.endsWith(".go");
            case "rs", "rust" -> lower.endsWith(".rs");
            default -> lower.endsWith("." + language.toLowerCase(Locale.ROOT));
        };
    }

    private static void addGlobMatcher(List<PathMatcher> target, String glob) {
        try {
            target.add(FileSystems.getDefault().getPathMatcher("glob:" + glob));
        } catch (IllegalArgumentException e) {
            log.warn("忽略非法 glob 表达式 `{}`: {}", glob, e.getMessage());
        }
    }
}
