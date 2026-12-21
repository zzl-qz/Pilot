package com.pilot.server.workspace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.permission.PermissionRules;
import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.core.prompt.PromptLibrary;

/** 项目约定文件读取与分层规则加载共享契约（用户全局 → 祖先 .git 根 → 工作区根 → 递归 rules 与插件规则）。 */
public final class ProjectRulesFile {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectRulesFile.class);
    public static final int MAX_CHARS = 16_000;
    private static final String NAME = "AGENTS.md";
    private static final List<String> INSTRUCTION_NAMES = List.of("AGENTS.override.md", "AGENTS.md", "CLAUDE.md");
    private static final String LOCAL_INSTRUCTION_NAME = "AGENTS.local.md";
    private static final int MAX_SCOPED_RULE_CHARS = 8_000;
    private static final int MAX_TOTAL_SCOPED_CHARS = 24_000;
    private static final int MAX_BASE_COMBINED_CHARS = 36_000;
    private static final int MAX_CACHED_RULES = 256;
    private static final int MAX_IMPORT_DEPTH = 3;
    private static final int MAX_RULE_DIR_DEPTH = 8;
    private static final Pattern IMPORT_DIRECTIVE =
        Pattern.compile("^@import\\s+([^\\s]+)$|^@([A-Za-z0-9._/-]+\\.(?:md|txt))$");
    private static final ConcurrentHashMap<Path, CachedRule> RULE_CACHE = new ConcurrentHashMap<>();

    private record CachedRule(FileTime modified, long size, String content, List<String> globs) {
    }

    private record LoadedSection(Path source, String content, boolean primaryInstruction) {
    }

    private ProjectRulesFile() {
    }

    public static Path path(Path workspace) {
        return workspace.toAbsolutePath().normalize().resolve(NAME);
    }

    public static Preview read(Path file) throws IOException {
        return read(file, MAX_CHARS);
    }

    /** 读取约定文件，最多返回 {@code maxChars} 个字符；调用方决定截断提示的措辞。 */
    public static Preview read(Path file, int maxChars) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Preview("", false);
        }
        try (
            var reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
                StandardCharsets.UTF_8.newDecoder()))) {
            reader.mark(1);
            if (reader.read() != '\uFEFF') {
                reader.reset();
            }
            char[] buffer = new char[maxChars + 1];
            int length = 0;
            int count;
            while (length < buffer.length && (count = reader.read(buffer, length, buffer.length - length)) >= 0) {
                length += count;
            }
            int end = Math.min(length, maxChars);
            if (length > end && Character.isSurrogatePair(buffer[end - 1], buffer[end])) {
                end--;
            }
            return new Preview(new String(buffer, 0, end), length > maxChars);
        }
    }

    public static String loadLayered(Path workspace, PromptLibrary prompts) {
        return loadLayered(workspace, defaultUserPilotDir(), prompts, List.of());
    }

    public static String loadLayered(Path workspace, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return loadLayered(workspace, defaultUserPilotDir(), prompts, extraRuleFiles);
    }

    public static String loadLayered(Path workspace, Path userPilotDir, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        if (workspace == null) {
            return "";
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path userDir = userPilotDir == null ? null : userPilotDir.toAbsolutePath().normalize();
        Set<Path> seen = new LinkedHashSet<>();
        List<LoadedSection> sections = new ArrayList<>();
        int[] totalChars = {0};
        if (userDir != null) {
            appendInstructionFile(sections, seen, userDir, findPrimaryInstruction(userDir), totalChars);
            appendRuleList(sections, seen, userDir, collectRuleFiles(userDir, ws, PluginBundle.SCOPE_USER, List.of()),
                totalChars);
        }
        for (Path ancestor : findGitAncestorChain(ws)) {
            appendInstructionFile(sections, seen, ancestor, findPrimaryInstruction(ancestor), totalChars);
        }
        appendInstructionFile(sections, seen, ws, findPrimaryInstruction(ws), totalChars);
        appendInstructionFile(sections, seen, ws, ws.resolve(LOCAL_INSTRUCTION_NAME), totalChars);
        appendRuleList(sections, seen, ws, collectRuleFiles(userDir, ws, PluginBundle.SCOPE_WORKSPACE, extraRuleFiles),
            totalChars);
        if (sections.isEmpty()) {
            return "";
        }
        List<LoadedSection> primaries = sections.stream().filter(LoadedSection::primaryInstruction).toList();
        if (primaries.isEmpty()) {
            return sections.stream().map(LoadedSection::content).reduce((a, b) -> a + "\n\n" + b).orElse("").strip();
        }
        String source = primaries.stream().map(s -> s.source().toString()).reduce((a, b) -> a + ", " + b).orElse("");
        boolean multi = sections.size() > 1;
        String merged = sections.stream()
            .map(s -> (multi && s.primaryInstruction() ? "<!-- " + s.source() + " -->\n" : "") + s.content())
            .reduce((a, b) -> a + "\n\n" + b).orElse("");
        return prompts.render("system/project-rules", Map.of("source", source, "rules", merged)).strip();
    }

    /** 有 globs 的规则及触及路径对应的 Monorepo 子目录约定只在本次碰到匹配路径时返回。 */
    public static String scoped(Path workspace, List<String> touched, PromptLibrary prompts) {
        return scoped(workspace, defaultUserPilotDir(), touched, prompts, List.of());
    }

    public static String scoped(Path workspace, List<String> touched, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        return scoped(workspace, defaultUserPilotDir(), touched, prompts, extraRuleFiles);
    }

    public static String scoped(Path workspace, Path userPilotDir, List<String> touched, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        if (workspace == null || touched == null || touched.isEmpty()) {
            return "";
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path userDir = userPilotDir == null ? null : userPilotDir.toAbsolutePath().normalize();
        StringBuilder out = new StringBuilder();
        Set<Path> seen = new LinkedHashSet<>();
        int total = appendScopedRules(out, seen, ws, userDir, touched, extraRuleFiles);
        appendSubdirAgents(out, seen, ws, touched, total);
        return out.toString().strip();
    }

    private static int appendScopedRules(StringBuilder out, Set<Path> seen, Path ws, Path userDir, List<String> touched,
        List<Path> extraRuleFiles) {
        List<Path> candidates = new ArrayList<>();
        if (userDir != null) {
            candidates.addAll(collectRuleFiles(userDir, ws, PluginBundle.SCOPE_USER, List.of()));
        }
        candidates.addAll(collectRuleFiles(userDir, ws, PluginBundle.SCOPE_WORKSPACE, extraRuleFiles));
        int total = 0;
        for (Path file : candidates) {
            Path norm = file.toAbsolutePath().normalize();
            CachedRule rule = seen.add(norm) ? loadScopedRule(norm) : null;
            if (rule == null || rule.content().isEmpty() || rule.globs().isEmpty() || !matches(rule.globs(), touched)) {
                continue;
            }
            Path boundary = userDir != null && norm.startsWith(userDir) ? userDir : ws;
            total = appendRuleBody(out, boundary, norm, rule.content(), total, MAX_TOTAL_SCOPED_CHARS);
            if (total >= MAX_TOTAL_SCOPED_CHARS) {
                break;
            }
        }
        return total;
    }

    private static void appendSubdirAgents(StringBuilder out, Set<Path> seen, Path ws, List<String> touched,
        int startTotal) {
        int total = startTotal;
        for (Path subAgents : total < MAX_TOTAL_SCOPED_CHARS ? discoverSubdirAgents(ws, touched) : List.<Path>of()) {
            Path norm = subAgents.toAbsolutePath().normalize();
            CachedRule rule = seen.add(norm) ? loadScopedRule(norm) : null;
            if (rule != null && !rule.content().isEmpty()) {
                String rel = ws.relativize(norm).toString().replace('\\', '/');
                total = appendRuleBody(out, ws, norm, "<!-- " + rel + " -->\n" + rule.content(), total,
                    MAX_TOTAL_SCOPED_CHARS);
                if (total >= MAX_TOTAL_SCOPED_CHARS) {
                    break;
                }
            }
        }
    }

    /** 解析规则文件的路径作用域：支持 YAML frontmatter {@code globs:}/{@code paths:} 与顶行 {@code globs: ...}。 */
    public static List<String> parseGlobs(String content) {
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
            if (readingList) {
                if (stripped.startsWith("-")) {
                    addIfNonEmpty(patterns, stripQuotes(stripped.substring(1).strip()));
                    continue;
                }
                if (rawLine.startsWith(" ") || rawLine.startsWith("\t")) {
                    continue;
                }
                readingList = false;
            }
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

    private static int[] frontmatterRange(String[] lines) {
        if (lines.length >= 2 && "---".equals(lines[0].strip())) {
            for (int i = 1; i < lines.length; i++) {
                String s = lines[i].strip();
                if ("---".equals(s) || "...".equals(s)) {
                    return i > 1 ? new int[] {1, i} : new int[] {0, Math.min(lines.length, 6)};
                }
            }
        }
        return new int[] {0, Math.min(lines.length, 6)};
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

    private static Path defaultUserPilotDir() {
        return Path.of(System.getProperty("user.home", "."), ".pilot").toAbsolutePath().normalize();
    }

    private static Path findPrimaryInstruction(Path dir) {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return INSTRUCTION_NAMES.stream().map(dir::resolve).filter(ProjectRulesFile::isRegularNonSymlink)
            .map(p -> p.toAbsolutePath().normalize()).findFirst().orElse(null);
    }

    private static boolean isRegularNonSymlink(Path file) {
        return file != null && !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    /** 若工作区位于 Git 仓库子目录，返回从 {@code .git} 根到工作区父目录的祖先链（自顶向下，不含工作区本身）。 */
    private static List<Path> findGitAncestorChain(Path normalizedWorkspace) {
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

    private static void appendInstructionFile(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        Path file, int[] totalChars) {
        int allowed = Math.min(MAX_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
        Path norm = file == null || allowed <= 0 ? null : file.toAbsolutePath().normalize();
        if (norm == null || !isRegularNonSymlink(norm) || !seenFiles.add(norm)) {
            return;
        }
        try {
            Preview preview = read(norm, allowed);
            String text = preview.text().strip();
            if (text.isEmpty()) {
                return;
            }
            Set<Path> visited = new LinkedHashSet<>();
            visited.add(norm);
            text = expandImports(boundaryRoot, norm.getParent(), text, allowed, 0, visited)
                + (preview.truncated() ? "\n…（约定文件过长，已截断）" : "");
            sections.add(new LoadedSection(norm, text, true));
            totalChars[0] += text.length();
        } catch (IOException e) {
            LOG.debug("读取项目约定文件 {} 失败：{}", norm, e.getMessage());
        }
    }

    private static void appendRuleList(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        List<Path> files, int[] totalChars) {
        for (Path file : files) {
            int room = Math.min(MAX_SCOPED_RULE_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
            if (room <= 0) {
                break;
            }
            Path norm = file.toAbsolutePath().normalize();
            CachedRule rule = seenFiles.add(norm) ? loadScopedRule(norm) : null;
            if (rule == null || rule.content().isEmpty() || !rule.globs().isEmpty()) {
                continue;
            }
            String body = expandBounded(boundaryRoot, norm, rule.content(), room);
            sections.add(new LoadedSection(norm, body, false));
            totalChars[0] += body.length();
        }
    }

    private static String expandBounded(Path boundaryRoot, Path file, String rawContent, int room) {
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(file.toAbsolutePath().normalize());
        String expanded = expandImports(boundaryRoot, file.getParent(), rawContent, room, 0, visited);
        return expanded.length() > room ? expanded.substring(0, room) + "\n…（规则文件过长，已截断）" : expanded;
    }

    private static List<Path> collectRuleFiles(Path userDir, Path ws, String scope, List<Path> extraRuleFiles) {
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
            LOG.debug("递归扫描规则目录 {} 失败：{}", dir, e.getMessage());
        }
        found.sort(Comparator.comparing(path -> path.toString().replace('\\', '/')));
        out.addAll(found);
    }

    private static int appendRuleBody(StringBuilder out, Path boundaryRoot, Path file, String rawContent, int total,
        int maxTotal) {
        if (total >= maxTotal) {
            out.append("\n…（规则总长度已截断）");
            return total;
        }
        String body = expandBounded(boundaryRoot, file, rawContent, Math.min(MAX_SCOPED_RULE_CHARS, maxTotal - total));
        out.append("\n\n").append(body);
        return total + body.length();
    }

    /** 按触及路径收集严格位于工作区子目录下的约定（AGENTS.override.md > AGENTS.md > CLAUDE.md + AGENTS.local.md）。 */
    private static List<Path> discoverSubdirAgents(Path workspace, List<String> touched) {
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
                Path primary = findPrimaryInstruction(subDir);
                if (primary != null) {
                    candidates.add(primary);
                }
                Path local = subDir.resolve(LOCAL_INSTRUCTION_NAME);
                if (isRegularNonSymlink(local)) {
                    candidates.add(local.toAbsolutePath().normalize());
                }
            }
        }
        return List.copyOf(candidates);
    }

    /** 展开规则中的 {@code @import rel/path.md} 或独立行 {@code @rel/path.md}，严格限域在边界目录内并防环与限深。 */
    private static String expandImports(Path boundaryRoot, Path baseDir, String content, int maxChars, int depth,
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

    private static CachedRule loadScopedRule(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs =
                Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) {
                return null;
            }
            CachedRule cached = RULE_CACHE.get(normalized);
            if (cached != null && cached.size() == attrs.size() && cached.modified().equals(attrs.lastModifiedTime())) {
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

    private static String stripQuotes(String value) {
        if (value == null || value.length() < 2) {
            return value == null ? "" : value;
        }
        char f = value.charAt(0);
        char l = value.charAt(value.length() - 1);
        return (f == '"' && l == '"') || (f == '\'' && l == '\'') ? value.substring(1, value.length() - 1).strip()
            : value;
    }

    private static String normalizeRelPath(String raw) {
        String value = raw == null ? "" : raw.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }

    private static boolean matches(List<String> globs, List<String> touched) {
        for (String glob : touched == null || touched.isEmpty() ? List.<String>of() : globs) {
            String pattern = normalizeRelPath(glob);
            boolean basenameOnly = !pattern.contains("/");
            for (String path : pattern.isEmpty() ? List.<String>of() : touched) {
                String value = normalizeRelPath(path);
                int slash = basenameOnly ? value.lastIndexOf('/') : -1;
                if (!value.isEmpty() && (PermissionRules.globMatches(pattern, value) || (basenameOnly
                    && PermissionRules.globMatches(pattern, slash >= 0 ? value.substring(slash + 1) : value)))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String readLimited(Path file, int limit) {
        try {
            Preview p = read(file, limit);
            return p.truncated() ? p.text().strip() + "\n…（规则文件过长，已截断）" : p.text().strip();
        } catch (IOException e) {
            return "";
        }
    }

    public record Preview(String text, boolean truncated) {
    }
}
