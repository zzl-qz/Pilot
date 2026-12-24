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
        // 先去掉不同编辑器带来的换行差异和文件头标记，再找规则范围。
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
            // 多行列表读到下一项配置就结束，这一行仍要按新字段继续看。
            if (readingList && consumeGlobListLine(rawLine, stripped, patterns)) continue;
            readingList = false;
            String value = extractGlobFieldValue(stripped);
            if (value == null) {
                continue;
            }
            // 冒号后面没写内容时往下读列表，否则直接拆这一行。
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

    /** 同一目录放了多种约定文件时，按约定好的优先顺序选第一个。 */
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

    /** 把规则目录、已启用的插件和额外指定的文件合成一份有顺序的清单。 */
    static List<Path> collectRuleFiles(Path userDir, Path ws, String scope, List<Path> extraRuleFiles) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        Path rulesDir = PluginBundle.SCOPE_USER.equals(scope) ? userDir.resolve("rules") : ws.resolve(".pilot/rules");
        collectMarkdownRecursively(rulesDir, candidates);
        PluginBundleRegistry registry =
            new PluginBundleRegistry(userDir == null ? null : userDir.resolve("plugins"), ws.resolve(".pilot/plugins"));
        // 用户插件和项目插件分开读，不能在两层重复加入同一批规则。
        for (PluginBundle bundle : registry.activeBundles()) {
            if (scope.equals(bundle.scope())) {
                bundle.components().ruleFiles().stream().map(p -> p.toAbsolutePath().normalize())
                    .forEach(candidates::add);
            }
        }
        if (extraRuleFiles != null) {
            // 外部传进来的路径也要先筛选，只把 Markdown 文件列为候选。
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
            // 从实际涉及的文件往上找，工作区根目录已有的约定不再重复加。
            Path dir = Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS) ? resolved : resolved.getParent();
            List<Path> dirsTopDown = new ArrayList<>();
            while (dir != null && dir.startsWith(workspace) && !dir.equals(workspace)) {
                dirsTopDown.add(dir);
                dir = dir.getParent();
            }
            // 查找时由近到远，交给模型时反过来，先讲上层约定再讲局部约定。
            Collections.reverse(dirsTopDown);
            for (Path subDir : dirsTopDown) {
                collectSubdirAgentFiles(subDir, candidates);
            }
        }
        return List.copyOf(candidates);
    }

    /** 子目录里的主约定和本地补充可以同时存在。 */
    private static void collectSubdirAgentFiles(Path subDir, Set<Path> candidates) {
        Path primary = findPrimaryInstruction(subDir);
        if (primary != null) candidates.add(primary);
        Path local = subDir.resolve(LOCAL_INSTRUCTION_NAME);
        if (isRegularNonSymlink(local)) candidates.add(local.toAbsolutePath().normalize());
    }

    /** 展开引用也要算在这份规则剩余的字数里。 */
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
            // 普通正文照原样保留，只有单独的引用行才尝试读别的文件。
            String ref = extractImportRef(line);
            if (ref == null) {
                out.append(line);
                continue;
            }
            // 逐层检查引用有没有越界或重复，防止几个文件互相引用。
            Path realTarget = resolveImportedFile(normalizedBoundary, realBoundary, baseDir, ref, visited);
            if (realTarget == null) {
                continue;
            }
            // 剩余篇幅太少时留一句省略提示，不再展开下一份文件。
            int remaining = maxChars - out.length();
            if (remaining <= 64) {
                out.append("…（引用约定超出长度上限，已省略）");
                break;
            }
            String imported = readLimited(realTarget, Math.min(remaining, MAX_SCOPED_RULE_CHARS));
            if (!imported.isEmpty()) {
                // 下一级相对路径从被引用文件所在的目录算起。
                out.append(
                    expandImports(normalizedBoundary, realTarget.getParent(), imported, remaining, depth + 1, visited));
            }
        }
        return out.toString();
    }

    /** 规则没变化就复用上次读到的正文和匹配条件。 */
    static CachedRule loadScopedRule(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs =
                Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) {
                return null;
            }
            // 修改时间和大小都没变才复用，路径相同不代表内容还一样。
            CachedRule cached = RULE_CACHE.get(normalized);
            if (cached != null && cached.getSize() == attrs.size()
                && cached.getModified().equals(attrs.lastModifiedTime())) {
                return cached;
            }
            String content = readLimited(normalized, MAX_SCOPED_RULE_CHARS);
            CachedRule fresh = new CachedRule(attrs.lastModifiedTime(), attrs.size(), content, parseGlobs(content));
            // 规则太多时清一遍缓存，后续遇到的文件可以再读回来。
            if (RULE_CACHE.size() >= MAX_CACHED_RULES) {
                RULE_CACHE.clear();
            }
            RULE_CACHE.put(normalized, fresh);
            return fresh;
        } catch (IOException ignored) {
            // 文件可能被删除，再访问时不能拿旧内容当成仍然有效的规则。
            RULE_CACHE.remove(normalized);
            return null;
        }
    }

    /** 这次改到的任意一个文件命中，就需要带上这条规则。 */
    static boolean matches(List<String> globs, List<String> touched) {
        if (touched == null || touched.isEmpty()) return false;
        for (String glob : globs) {
            if (matchesAnyPath(normalizeRelPath(glob), touched)) return true;
        }
        return false;
    }

    /** 没有目录的模式也可以只拿文件名来比，比如各层目录里的 Java 文件。 */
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

    /** 在限定深度内收集规则文件，不能沿着软链接翻到其他目录。 */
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
                    // 只收真正的 Markdown 文件，个别路径读不到就跳过。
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
        // 各系统遍历目录的顺序可能不同，统一斜杠后再排一次。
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

    /** 没找到完整的文件头时只看开头几行，避免把正文里的示例当成条件。 */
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

    /** 兼容 globs 和 paths 两种写法。 */
    private static String extractGlobFieldValue(String stripped) {
        String lower = stripped.toLowerCase(Locale.ROOT);
        if (lower.startsWith("globs:")) {
            return stripped.substring("globs:".length()).strip();
        }
        return lower.startsWith("paths:") ? stripped.substring("paths:".length()).strip() : null;
    }

    /** 一行里可以写多个模式，方括号和每项外面的引号都不参与匹配。 */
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

    /** 只认单独一行的相对文件引用，不把绝对路径或网址当作规则文件。 */
    private static String extractImportRef(String line) {
        Matcher matcher = IMPORT_DIRECTIVE.matcher(line.strip());
        if (!matcher.matches()) {
            return null;
        }
        String raw = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        String ref = stripQuotes(raw).replace('\\', '/');
        return ref.isEmpty() || ref.startsWith("/") || ref.contains(":") ? null : ref;
    }

    /** 拼接路径和找到实际文件后各查一次范围，再用真实路径排除重复。 */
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

    /** 只去掉首尾成对的引号，保留路径中间的引号。 */
    private static String normalizeRelPath(String raw) {
        String value = raw == null ? "" : raw.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }

    /** 读取失败时略过该规则，超长时保留前半段并标明已截断。 */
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
