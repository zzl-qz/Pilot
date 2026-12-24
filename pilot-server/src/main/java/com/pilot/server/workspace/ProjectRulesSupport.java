package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.permission.PermissionRules;
import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.plugin.PluginBundleRegistry;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 项目约定与规则文件底层协作工具：负责规则发现、YAML globs 解析与路径匹配、安全 @import 展开及文件级缓存。
 */
@Slf4j
final class ProjectRulesSupport {

    static final int MAX_SCOPED_RULE_CHARS = 8_000; // 单条作用域规则字符上限
    static final String LOCAL_INSTRUCTION_NAME = "AGENTS.local.md"; // 本机私有补充约定文件名

    private static final List<String> INSTRUCTION_NAMES = List.of("AGENTS.override.md", "AGENTS.md", "CLAUDE.md");
    private static final int MAX_CACHED_RULES = 256; // 规则文件内容缓存上限
    private static final int MAX_IMPORT_DEPTH = 3; // @import 最大嵌套展开深度
    private static final int MAX_RULE_DIR_DEPTH = 8; // 递归扫描 rules 目录的最大层级
    private static final Pattern IMPORT_DIRECTIVE =
        Pattern.compile("^@import\\s+([^\\s]+)$|^@([A-Za-z0-9._/-]+\\.(?:md|txt))$");
    private static final ConcurrentHashMap<Path, CachedRule> RULE_CACHE = new ConcurrentHashMap<>();

    private ProjectRulesSupport() {
    }

    /** 解析规则文件的路径作用域：支持 YAML frontmatter globs/paths 与顶行 globs: ...。 */
    static List<String> parseGlobs(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        String[] lines = normalized.split("\n", -1);
        int[] range = frontmatterRange(lines);
        List<String> patterns = new ArrayList<>();
        boolean readingList = false;
        for (int i = range[0]; i < range[1]; i++) {
            String rawLine = lines[i];
            String stripped = rawLine.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (readingList && consumeGlobListLine(rawLine, stripped, patterns)) continue;
            readingList = false;
            String value = extractGlobFieldValue(stripped);
            if (value == null) {
                continue;
            }
            if (value.isEmpty()) {
                readingList = true;
            } else {
                addInlineGlobPatterns(patterns, value);
            }
        }
        return List.copyOf(patterns);
    }

    static Path defaultUserPilotDir() {
        return Path.of(System.getProperty("user.home", "."), ".pilot").toAbsolutePath().normalize();
    }

    static Path findPrimaryInstruction(Path dir) {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return INSTRUCTION_NAMES.stream().map(dir::resolve).filter(ProjectRulesSupport::isRegularNonSymlink)
            .map(p -> p.toAbsolutePath().normalize()).findFirst().orElse(null);
    }

    static boolean isRegularNonSymlink(Path file) {
        return file != null && !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    /** 若工作区位于 Git 仓库子目录，返回从 .git 根到工作区父目录的祖先链（自顶向下，不含工作区本身）。 */
    static List<Path> findGitAncestorChain(Path normalizedWorkspace) {
        List<Path> chain = new ArrayList<>();
        for (Path dir = normalizedWorkspace.getParent(); dir != null; dir = dir.getParent()) {
            chain.add(dir);
            if (Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                Collections.reverse(chain);
                return chain;
            }
        }
        return List.of();
    }

    static List<Path> collectRuleFiles(Path userDir, Path ws, String scope, List<Path> extraRuleFiles) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        Path rulesDir = PluginBundle.SCOPE_USER.equals(scope) ? userDir.resolve("rules") : ws.resolve(".pilot/rules");
        collectMarkdownRecursively(rulesDir, candidates);
        PluginBundleRegistry registry =
            new PluginBundleRegistry(userDir == null ? null : userDir.resolve("plugins"), ws.resolve(".pilot/plugins"));
        for (PluginBundle bundle : registry.activeBundles()) {
            if (scope.equals(bundle.scope())) {
                bundle.components().ruleFiles().stream().map(p -> p.toAbsolutePath().normalize())
                    .forEach(candidates::add);
            }
        }
        if (extraRuleFiles != null) {
            extraRuleFiles.stream()
                .filter(p -> p != null && p.getFileName() != null && p.getFileName().toString().endsWith(".md"))
                .map(p -> p.toAbsolutePath().normalize()).forEach(candidates::add);
        }
        return List.copyOf(candidates);
    }

    /** 按触及路径收集严格位于工作区子目录下的约定（主约定 + AGENTS.local.md）。 */
    static List<Path> discoverSubdirAgents(Path workspace, List<String> touched) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        for (String raw : touched) {
            String clean = normalizeRelPath(raw);
            if (clean.isEmpty() || clean.startsWith("/") || clean.contains("..")) {
                continue;
            }
            Path resolved = workspace.resolve(clean).normalize();
            if (!resolved.startsWith(workspace) || resolved.equals(workspace)) {
                continue;
            }
            Path dir = Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS) ? resolved : resolved.getParent();
            List<Path> dirsTopDown = new ArrayList<>();
            while (dir != null && dir.startsWith(workspace) && !dir.equals(workspace)) {
                dirsTopDown.add(dir);
                dir = dir.getParent();
            }
            Collections.reverse(dirsTopDown);
            for (Path subDir : dirsTopDown) {
                collectSubdirAgentFiles(subDir, candidates);
            }
        }
        return List.copyOf(candidates);
    }

    private static void collectSubdirAgentFiles(Path subDir, Set<Path> candidates) {
        Path primary = findPrimaryInstruction(subDir);
        if (primary != null) candidates.add(primary);
        Path local = subDir.resolve(LOCAL_INSTRUCTION_NAME);
        if (isRegularNonSymlink(local)) candidates.add(local.toAbsolutePath().normalize());
    }

    static String expandBounded(Path boundaryRoot, Path file, String rawContent, int room) {
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(file.toAbsolutePath().normalize());
        String expanded = expandImports(boundaryRoot, file.getParent(), rawContent, room, 0, visited);
        return expanded.length() > room ? expanded.substring(0, room) + "\n…（规则文件过长，已截断）" : expanded;
    }

    /** 展开规则中的 @import rel/path.md 或独立行 @rel/path.md，严格限域在边界目录内并防环与限深。 */
    static String expandImports(Path boundaryRoot, Path baseDir, String content, int maxChars, int depth,
        Set<Path> visited) {
        if (content == null || content.isEmpty() || depth >= MAX_IMPORT_DEPTH || baseDir == null
            || boundaryRoot == null) {
            return content == null ? "" : content;
        }
        Path normalizedBoundary = boundaryRoot.toAbsolutePath().normalize();
        Path realBoundary = toRealOrSelf(normalizedBoundary);
        StringBuilder out = new StringBuilder();
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = lines[i];
            String ref = extractImportRef(line);
            if (ref == null) {
                out.append(line);
                continue;
            }
            Path realTarget = resolveImportedFile(normalizedBoundary, realBoundary, baseDir, ref, visited);
            if (realTarget == null) {
                continue;
            }
            int remaining = maxChars - out.length();
            if (remaining <= 64) {
                out.append("…（引用约定超出长度上限，已省略）");
                break;
            }
            String imported = readLimited(realTarget, Math.min(remaining, MAX_SCOPED_RULE_CHARS));
            if (!imported.isEmpty()) {
                out.append(
                    expandImports(normalizedBoundary, realTarget.getParent(), imported, remaining, depth + 1, visited));
            }
        }
        return out.toString();
    }

    static CachedRule loadScopedRule(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs =
                Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) {
                return null;
            }
            CachedRule cached = RULE_CACHE.get(normalized);
            if (cached != null && cached.getSize() == attrs.size()
                && cached.getModified().equals(attrs.lastModifiedTime())) {
                return cached;
            }
            String content = readLimited(normalized, MAX_SCOPED_RULE_CHARS);
            CachedRule fresh = new CachedRule(attrs.lastModifiedTime(), attrs.size(), content, parseGlobs(content));
            if (RULE_CACHE.size() >= MAX_CACHED_RULES) {
                RULE_CACHE.clear();
            }
            RULE_CACHE.put(normalized, fresh);
            return fresh;
        } catch (IOException ignored) {
            RULE_CACHE.remove(normalized);
            return null;
        }
    }

    static boolean matches(List<String> globs, List<String> touched) {
        if (touched == null || touched.isEmpty()) return false;
        for (String glob : globs) {
            if (matchesAnyPath(normalizeRelPath(glob), touched)) return true;
        }
        return false;
    }

    private static boolean matchesAnyPath(String pattern, List<String> touched) {
        if (pattern.isEmpty()) return false;
        boolean basenameOnly = !pattern.contains("/");
        for (String path : touched) {
            String value = normalizeRelPath(path);
            int slash = basenameOnly ? value.lastIndexOf('/') : -1;
            if (!value.isEmpty() && (PermissionRules.globMatches(pattern, value) || (basenameOnly
                && PermissionRules.globMatches(pattern, slash >= 0 ? value.substring(slash + 1) : value)))) {
                return true;
            }
        }
        return false;
    }

    private static void collectMarkdownRecursively(Path dir, Set<Path> out) {
        if (dir == null || Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(dir, Set.<FileVisitOption>of(), MAX_RULE_DIR_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path current, BasicFileAttributes attrs) {
                    return attrs.isSymbolicLink() ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !attrs.isSymbolicLink() && file.getFileName() != null
                        && file.getFileName().toString().endsWith(".md")) {
                        found.add(file.toAbsolutePath().normalize());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("递归扫描规则目录 {} 失败：{}", dir, e.getMessage());
        }
        found.sort(Comparator.comparing(path -> path.toString().replace('\\', '/')));
        out.addAll(found);
    }

    private static boolean consumeGlobListLine(String rawLine, String stripped, List<String> patterns) {
        if (stripped.startsWith("-")) {
            addIfNonEmpty(patterns, stripQuotes(stripped.substring(1).strip()));
            return true;
        }
        return rawLine.startsWith(" ") || rawLine.startsWith("\t");
    }

    private static int[] frontmatterRange(String[] lines) {
        int[] fallback = new int[] {0, Math.min(lines.length, 6)};
        if (lines.length < 2 || !"---".equals(lines[0].strip())) return fallback;
        for (int i = 1; i < lines.length; i++) {
            String s = lines[i].strip();
            if (!"---".equals(s) && !"...".equals(s)) continue;
            return i > 1 ? new int[] {1, i} : fallback;
        }
        return fallback;
    }

    private static String extractGlobFieldValue(String stripped) {
        String lower = stripped.toLowerCase(Locale.ROOT);
        if (lower.startsWith("globs:")) {
            return stripped.substring("globs:".length()).strip();
        }
        return lower.startsWith("paths:") ? stripped.substring("paths:".length()).strip() : null;
    }

    private static void addInlineGlobPatterns(List<String> patterns, String rawValue) {
        String value = rawValue.startsWith("[") && rawValue.endsWith("]")
            ? rawValue.substring(1, rawValue.length() - 1).strip() : rawValue;
        for (String part : value.split(",")) {
            addIfNonEmpty(patterns, stripQuotes(part.strip()));
        }
    }

    private static void addIfNonEmpty(List<String> patterns, String item) {
        if (!item.isEmpty()) {
            patterns.add(item);
        }
    }

    private static Path toRealOrSelf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path;
        }
    }

    private static String extractImportRef(String line) {
        Matcher matcher = IMPORT_DIRECTIVE.matcher(line.strip());
        if (!matcher.matches()) {
            return null;
        }
        String raw = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        String ref = stripQuotes(raw).replace('\\', '/');
        return ref.isEmpty() || ref.startsWith("/") || ref.contains(":") ? null : ref;
    }

    private static Path resolveImportedFile(Path normalizedBoundary, Path realBoundary, Path baseDir, String ref,
        Set<Path> visited) {
        Path target = baseDir.resolve(ref).normalize();
        if (!target.startsWith(normalizedBoundary) || !isRegularNonSymlink(target)) {
            return null;
        }
        try {
            Path realTarget = target.toRealPath();
            return realTarget.startsWith(realBoundary) && visited.add(realTarget) ? realTarget : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String stripQuotes(String value) {
        if (value == null || value.length() < 2) {
            return value == null ? "" : value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        return (first == '"' && last == '"') || (first == '\'' && last == '\'')
            ? value.substring(1, value.length() - 1).strip() : value;
    }

    private static String normalizeRelPath(String raw) {
        String value = raw == null ? "" : raw.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }

    private static String readLimited(Path file, int limit) {
        try {
            ProjectRulesFile.Preview preview = ProjectRulesFile.read(file, limit);
            return preview.truncated() ? preview.text().strip() + "\n…（规则文件过长，已截断）" : preview.text().strip();
        } catch (IOException e) {
            return "";
        }
    }

    @Getter
    static class CachedRule {
        private final FileTime modified; // 文件最后修改时间
        private final long size; // 文件字节数
        private final String content; // 截断后的文本正文
        private final List<String> globs; // 解析出的路径匹配表达式

        CachedRule(FileTime modified, long size, String content, List<String> globs) {
            this.modified = modified;
            this.size = size;
            this.content = content;
            this.globs = globs;
        }
    }
}
