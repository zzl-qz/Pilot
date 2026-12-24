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
 * 内置扫描和外部工具共用这里的路径和语言规则，免得换了查找方式就把排除过的文件带回来。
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

    /** 遍历时就排除大文件和无关目录，留下的文件排好序后再交给匹配逻辑。 */
    static List<Path> collectFiles(Path root, List<PathMatcher> includes, List<PathMatcher> excludes, String language) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    // 依赖和构建产物往往比源文件多得多，进目录前直接跳过整棵子树。
                    if (!dir.equals(root) && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    // 上限按真正入选的文件计，经过多少个被排除的文件不影响它。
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
        // 文件系统给出的顺序不固定，统一按项目内路径排序。
        found.sort(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')));
        return found;
    }

    /** 把外部程序给出的文件名转为项目相对路径，过滤掉不在扫描范围内的结果。 */
    static String normalizeRelativePath(Path root, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        String normalized = rawPath.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        // 有的工具返回绝对路径，先确认它确实以项目目录开头。
        normalized = stripRootPrefix(root, normalized);
        if (normalized == null || normalized.isEmpty()) return null;
        // 再逐段检查，避免路径中间夹着上级目录或原本要跳过的目录。
        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return null;
            if (i < segments.length - 1 && SKIPPED_DIRS.contains(seg)) return null;
        }
        return normalized;
    }

    /** 比较根目录时带上末尾斜杠，避免把同名前缀的邻居目录算进来。 */
    private static String stripRootPrefix(Path root, String normalized) {
        if (root == null) return normalized;
        String rootSlash = root.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!rootSlash.endsWith("/")) rootSlash = rootSlash + "/";
        if (normalized.regionMatches(HostOs.isWindows(), 0, rootSlash, 0, rootSlash.length())) {
            return normalized.substring(rootSlash.length());
        }
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:/.*")) return null;
        return normalized;
    }

    /** 文件先满足语言和包含范围，最后仍要服从排除规则。 */
    static boolean matchesFileFilters(String rel, List<PathMatcher> includes, List<PathMatcher> excludes,
        String language) {
        if (!matchesLanguage(rel, language)) {
            return false;
        }
        Path relPath;
        try {
            // 路径在本机不合法就放弃这一项，其他匹配结果仍能用。
            relPath = Path.of(rel);
        } catch (InvalidPathException e) {
            log.debug("忽略非法候选路径 {}: {}", rel, e.getMessage());
            return false;
        }
        // 没写包含范围默认都可选，写了就至少要命中一条。
        if (!includes.isEmpty() && includes.stream().noneMatch(m -> m.matches(relPath))) {
            return false;
        }
        return excludes.stream().noneMatch(m -> m.matches(relPath));
    }

    /** 路径通配符里的多层目录也可以是零层，额外补上对应写法。 */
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
            // 例如查所有子目录里的 Java 文件时，根目录下的 Java 文件也该命中。
            if (clean.startsWith("**/")) {
                addGlobMatcher(out, clean.substring(3));
            }
            // 同理，搜索目录下面可以隔多层，也可以直接就是目标文件。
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

    /** 只检查文件后缀，不必为了筛语言先读文件正文。 */
    private static boolean matchesLanguage(String rel, String language) {
        if (language == null || language.isBlank()) {
            return true;
        }
        String lower = rel.toLowerCase(Locale.ROOT);
        // 常见语言把别名和相关扩展名一起考虑，其余语言直接用名称当后缀。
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
