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

import com.pilot.core.permission.PermissionRules;
import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.core.prompt.PromptLibrary;

/**
 * 项目约定文件读取与分层规则加载共享契约（供 Server、CLI 与项目编辑接口共用）。
 *
 * <p>分层优先级（由通用到具体，后者可补充或覆盖前者）：
 * <ol>
 *   <li>用户全局 {@code ~/.pilot/AGENTS.override.md > AGENTS.md > CLAUDE.md} + {@code ~/.pilot/rules/**\/*.md} + 用户插件规则</li>
 *   <li>祖先 {@code .git} 根至工作区父目录链上的 {@code AGENTS.override.md > AGENTS.md > CLAUDE.md}</li>
 *   <li>工作区根 {@code AGENTS.override.md > AGENTS.md > CLAUDE.md} + {@code AGENTS.local.md}</li>
 *   <li>工作区递归 {@code .pilot/rules/**\/*.md} + 工作区插件规则 + 额外规则文件</li>
 * </ol>
 */
public final class ProjectRulesFile {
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
            while (length < buffer.length) {
                int count = reader.read(buffer, length, buffer.length - length);
                if (count < 0) {
                    break;
                }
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
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Path normalizedUserDir = normalizeUserPilotDir(userPilotDir);
        Set<Path> seenFiles = new LinkedHashSet<>();
        List<LoadedSection> sections = new ArrayList<>();
        int[] totalChars = {0};

        // 1. 用户全局约定（~/.pilot/AGENTS.override.md > AGENTS.md > CLAUDE.md）
        if (normalizedUserDir != null) {
            appendInstructionFile(sections, seenFiles, normalizedUserDir, findPrimaryInstruction(normalizedUserDir),
                totalChars);
        }

        // 2. 用户全局 ~/.pilot/rules/**/*.md（无 globs）+ 用户插件规则（无 globs）
        List<Path> userRuleFiles = collectUserRuleFiles(normalizedUserDir, normalizedWorkspace);
        appendRuleList(sections, seenFiles, normalizedUserDir != null ? normalizedUserDir : normalizedWorkspace,
            userRuleFiles, List.of(), false, totalChars);

        // 3. 祖先 .git 根至工作区父目录链上的项目约定（自顶向下，不含工作区自身）
        for (Path ancestorDir : findGitAncestorChain(normalizedWorkspace)) {
            appendInstructionFile(sections, seenFiles, ancestorDir, findPrimaryInstruction(ancestorDir), totalChars);
        }

        // 4. 工作区根约定（AGENTS.override.md > AGENTS.md > CLAUDE.md）+ AGENTS.local.md
        appendInstructionFile(sections, seenFiles, normalizedWorkspace, findPrimaryInstruction(normalizedWorkspace),
            totalChars);
        Path localAgents = normalizedWorkspace.resolve(LOCAL_INSTRUCTION_NAME);
        if (isRegularNonSymlink(localAgents)) {
            appendInstructionFile(sections, seenFiles, normalizedWorkspace, localAgents, totalChars);
        }

        // 5. 工作区递归 .pilot/rules/**/*.md（无 globs）+ 工作区插件规则 + 额外规则
        List<Path> workspaceRuleFiles =
            collectWorkspaceRuleFiles(normalizedUserDir, normalizedWorkspace, extraRuleFiles);
        appendRuleList(sections, seenFiles, normalizedWorkspace, workspaceRuleFiles, List.of(), false, totalChars);

        if (sections.isEmpty()) {
            return "";
        }

        List<LoadedSection> primarySections = sections.stream().filter(LoadedSection::primaryInstruction).toList();
        if (primarySections.isEmpty()) {
            StringBuilder out = new StringBuilder();
            for (LoadedSection section : sections) {
                if (!out.isEmpty()) {
                    out.append("\n\n");
                }
                out.append(section.content());
            }
            return out.toString().strip();
        }

        String primarySource = primarySections.size() == 1 ? primarySections.getFirst().source().toString()
            : primarySections.stream().map(s -> s.source().toString()).reduce((a, b) -> a + ", " + b).orElse("");
        StringBuilder merged = new StringBuilder();
        boolean multi = sections.size() > 1;
        for (LoadedSection section : sections) {
            if (!merged.isEmpty()) {
                merged.append("\n\n");
            }
            if (multi && section.primaryInstruction()) {
                merged.append("<!-- ").append(section.source()).append(" -->\n");
            }
            merged.append(section.content());
        }
        return prompts.render("system/project-rules", Map.of("source", primarySource, "rules", merged.toString()))
            .strip();
    }

    /**
     * 有 globs 的规则及触及路径对应的 Monorepo 子目录约定只在本次碰到匹配路径时返回；
     * 无 globs 的规则由 {@link #loadLayered} 放入基础约定。
     */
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
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Path normalizedUserDir = normalizeUserPilotDir(userPilotDir);
        StringBuilder out = new StringBuilder();
        Set<Path> seen = new LinkedHashSet<>();
        int total = 0;

        List<Path> candidates = new ArrayList<>();
        candidates.addAll(collectUserRuleFiles(normalizedUserDir, normalizedWorkspace));
        candidates.addAll(collectWorkspaceRuleFiles(normalizedUserDir, normalizedWorkspace, extraRuleFiles));

        for (Path file : candidates) {
            Path normalizedFile = file.toAbsolutePath().normalize();
            if (!seen.add(normalizedFile)) {
                continue;
            }
            CachedRule rule = loadScopedRule(normalizedFile);
            if (rule == null || rule.content().isEmpty() || rule.globs().isEmpty() || !matches(rule.globs(), touched)) {
                continue;
            }
            Path boundary = normalizedUserDir != null && normalizedFile.startsWith(normalizedUserDir)
                ? normalizedUserDir : normalizedWorkspace;
            total = appendRuleBody(out, boundary, normalizedFile, rule.content(), total, MAX_TOTAL_SCOPED_CHARS);
            if (total >= MAX_TOTAL_SCOPED_CHARS) {
                break;
            }
        }

        if (total < MAX_TOTAL_SCOPED_CHARS) {
            for (Path subAgents : discoverSubdirAgents(normalizedWorkspace, touched)) {
                Path normalizedFile = subAgents.toAbsolutePath().normalize();
                if (!seen.add(normalizedFile)) {
                    continue;
                }
                CachedRule rule = loadScopedRule(normalizedFile);
                if (rule == null || rule.content().isEmpty()) {
                    continue;
                }
                String rel = normalizedWorkspace.relativize(normalizedFile).toString().replace('\\', '/');
                String labeled = "<!-- " + rel + " -->\n" + rule.content();
                total =
                    appendRuleBody(out, normalizedWorkspace, normalizedFile, labeled, total, MAX_TOTAL_SCOPED_CHARS);
                if (total >= MAX_TOTAL_SCOPED_CHARS) {
                    break;
                }
            }
        }
        return out.toString().strip();
    }

    /**
     * 解析规则文件的路径作用域：支持标准 YAML frontmatter（{@code --- ... ---} 内的 {@code globs:} / {@code paths:}，
     * 含引号、逗号分隔、行内数组 {@code [...]} 与多行列表 {@code - "..."}）以及兼容旧版顶行 {@code globs: ...}。
     */
    public static List<String> parseGlobs(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        String[] lines = normalized.split("\n", -1);
        int start = 0;
        int end = Math.min(lines.length, 6);
        if (lines.length >= 2 && "---".equals(lines[0].strip())) {
            int closing = -1;
            for (int i = 1; i < lines.length; i++) {
                String s = lines[i].strip();
                if ("---".equals(s) || "...".equals(s)) {
                    closing = i;
                    break;
                }
            }
            if (closing > 1) {
                start = 1;
                end = closing;
            }
        }
        List<String> patterns = new ArrayList<>();
        boolean readingList = false;
        for (int i = start; i < end; i++) {
            String rawLine = lines[i];
            String stripped = rawLine.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (readingList) {
                if (stripped.startsWith("-")) {
                    String item = stripQuotes(stripped.substring(1).strip());
                    if (!item.isEmpty()) {
                        patterns.add(item);
                    }
                    continue;
                }
                if (rawLine.startsWith(" ") || rawLine.startsWith("\t")) {
                    continue;
                }
                readingList = false;
            }
            String lower = stripped.toLowerCase(Locale.ROOT);
            String value = null;
            if (lower.startsWith("globs:")) {
                value = stripped.substring("globs:".length()).strip();
            } else if (lower.startsWith("paths:")) {
                value = stripped.substring("paths:".length()).strip();
            }
            if (value == null) {
                continue;
            }
            if (value.isEmpty()) {
                readingList = true;
                continue;
            }
            if (value.startsWith("[") && value.endsWith("]")) {
                value = value.substring(1, value.length() - 1).strip();
            }
            for (String part : value.split(",")) {
                String cleaned = stripQuotes(part.strip());
                if (!cleaned.isEmpty()) {
                    patterns.add(cleaned);
                }
            }
        }
        return List.copyOf(patterns);
    }

    private static Path defaultUserPilotDir() {
        return Path.of(System.getProperty("user.home", "."), ".pilot").toAbsolutePath().normalize();
    }

    private static Path normalizeUserPilotDir(Path userPilotDir) {
        return userPilotDir == null ? null : userPilotDir.toAbsolutePath().normalize();
    }

    private static Path findPrimaryInstruction(Path dir) {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        for (String name : INSTRUCTION_NAMES) {
            Path candidate = dir.resolve(name);
            if (isRegularNonSymlink(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static boolean isRegularNonSymlink(Path file) {
        return file != null && !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }

    /** 若工作区位于 Git 仓库子目录，返回从 {@code .git} 根到工作区父目录的祖先链（自顶向下，不含工作区本身）。 */
    private static List<Path> findGitAncestorChain(Path normalizedWorkspace) {
        List<Path> chain = new ArrayList<>();
        Path dir = normalizedWorkspace.getParent();
        boolean foundGitRoot = false;
        while (dir != null) {
            chain.add(dir);
            if (Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                foundGitRoot = true;
                break;
            }
            dir = dir.getParent();
        }
        if (!foundGitRoot) {
            return List.of();
        }
        Collections.reverse(chain);
        return chain;
    }

    private static void appendInstructionFile(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        Path file, int[] totalChars) {
        if (file == null || totalChars[0] >= MAX_BASE_COMBINED_CHARS) {
            return;
        }
        Path normalized = file.toAbsolutePath().normalize();
        if (!isRegularNonSymlink(normalized) || !seenFiles.add(normalized)) {
            return;
        }
        int allowed = Math.min(MAX_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
        if (allowed <= 0) {
            return;
        }
        Preview preview;
        try {
            preview = read(normalized, allowed);
        } catch (IOException ignored) {
            return;
        }
        String text = preview.text().strip();
        if (text.isEmpty()) {
            return;
        }
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(normalized);
        text = expandImports(boundaryRoot, normalized.getParent(), text, allowed, 0, visited);
        if (preview.truncated()) {
            text += "\n…（约定文件过长，已截断）";
        }
        sections.add(new LoadedSection(normalized, text, true));
        totalChars[0] += text.length();
    }

    private static void appendRuleList(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        List<Path> files, List<String> touched, boolean matchedOnly, int[] totalChars) {
        for (Path file : files) {
            if (totalChars[0] >= MAX_BASE_COMBINED_CHARS) {
                break;
            }
            Path normalized = file.toAbsolutePath().normalize();
            if (!seenFiles.add(normalized)) {
                continue;
            }
            CachedRule rule = loadScopedRule(normalized);
            if (rule == null || rule.content().isEmpty()) {
                continue;
            }
            boolean matched = rule.globs().isEmpty() ? !matchedOnly : matches(rule.globs(), touched);
            if (!matched) {
                continue;
            }
            int room = Math.min(MAX_SCOPED_RULE_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
            if (room <= 0) {
                break;
            }
            Set<Path> visited = new LinkedHashSet<>();
            visited.add(normalized);
            String expanded = expandImports(boundaryRoot, normalized.getParent(), rule.content(), room, 0, visited);
            String body = expanded.length() > room ? expanded.substring(0, room) + "\n…（规则文件过长，已截断）" : expanded;
            sections.add(new LoadedSection(normalized, body, false));
            totalChars[0] += body.length();
        }
    }

    private static List<Path> collectUserRuleFiles(Path normalizedUserDir, Path normalizedWorkspace) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        if (normalizedUserDir != null) {
            collectMarkdownRecursively(normalizedUserDir.resolve("rules"), candidates);
            PluginBundleRegistry registry = pluginRegistry(normalizedUserDir, normalizedWorkspace);
            for (PluginBundle bundle : registry.activeBundles()) {
                if (PluginBundle.SCOPE_USER.equals(bundle.scope())) {
                    bundle.components().ruleFiles().stream().map(path -> path.toAbsolutePath().normalize())
                        .forEach(candidates::add);
                }
            }
        }
        return List.copyOf(candidates);
    }

    private static List<Path> collectWorkspaceRuleFiles(Path normalizedUserDir, Path normalizedWorkspace,
        List<Path> extraRuleFiles) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        collectMarkdownRecursively(normalizedWorkspace.resolve(".pilot").resolve("rules"), candidates);
        PluginBundleRegistry registry = pluginRegistry(normalizedUserDir, normalizedWorkspace);
        for (PluginBundle bundle : registry.activeBundles()) {
            if (PluginBundle.SCOPE_WORKSPACE.equals(bundle.scope())) {
                bundle.components().ruleFiles().stream().map(path -> path.toAbsolutePath().normalize())
                    .forEach(candidates::add);
            }
        }
        if (extraRuleFiles != null) {
            for (Path extra : extraRuleFiles) {
                if (extra != null && extra.getFileName() != null && extra.getFileName().toString().endsWith(".md")) {
                    candidates.add(extra.toAbsolutePath().normalize());
                }
            }
        }
        return List.copyOf(candidates);
    }

    private static PluginBundleRegistry pluginRegistry(Path normalizedUserDir, Path normalizedWorkspace) {
        Path userPlugins = normalizedUserDir == null ? null : normalizedUserDir.resolve("plugins");
        Path workspacePlugins = normalizedWorkspace.resolve(".pilot").resolve("plugins");
        return new PluginBundleRegistry(userPlugins, workspacePlugins);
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
                    if (attrs.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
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
        } catch (IOException ignored) {
            // 目录不可读时不阻断其它规则层加载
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
        int room = Math.min(MAX_SCOPED_RULE_CHARS, maxTotal - total);
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(file.toAbsolutePath().normalize());
        String expanded = expandImports(boundaryRoot, file.getParent(), rawContent, room, 0, visited);
        String body = expanded.length() > room ? expanded.substring(0, room) + "\n…（规则文件过长，已截断）" : expanded;
        out.append("\n\n").append(body);
        return total + body.length();
    }

    /** 按触及路径收集严格位于工作区子目录下的约定（按 AGENTS.override.md > AGENTS.md > CLAUDE.md + AGENTS.local.md）。 */
    private static List<Path> discoverSubdirAgents(Path workspace, List<String> touched) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        for (String raw : touched) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String clean = raw.strip().replace('\\', '/');
            while (clean.startsWith("./")) {
                clean = clean.substring(2);
            }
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
        Path realBoundary;
        try {
            realBoundary = normalizedBoundary.toRealPath();
        } catch (IOException ignored) {
            realBoundary = normalizedBoundary;
        }
        StringBuilder out = new StringBuilder();
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = lines[i];
            Matcher matcher = IMPORT_DIRECTIVE.matcher(line.strip());
            if (!matcher.matches()) {
                out.append(line);
                continue;
            }
            String rawRef = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            String ref = stripQuotes(rawRef).replace('\\', '/');
            if (ref.isEmpty() || ref.startsWith("/") || ref.contains(":")) {
                out.append(line);
                continue;
            }
            Path target = baseDir.resolve(ref).normalize();
            if (!target.startsWith(normalizedBoundary) || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path realTarget;
            try {
                realTarget = target.toRealPath();
            } catch (IOException ignored) {
                continue;
            }
            if (!realTarget.startsWith(realBoundary) || !visited.add(realTarget)) {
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

    private static CachedRule loadScopedRule(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ignored) {
            RULE_CACHE.remove(normalized);
            return null;
        }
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
    }

    private static String stripQuotes(String value) {
        if (value == null || value.length() < 2) {
            return value == null ? "" : value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    private static boolean matches(List<String> globs, List<String> touched) {
        if (touched == null || touched.isEmpty()) {
            return false;
        }
        for (String glob : globs) {
            String pattern = glob.strip().replace('\\', '/');
            if (pattern.isEmpty()) {
                continue;
            }
            while (pattern.startsWith("./")) {
                pattern = pattern.substring(2);
            }
            boolean basenameOnly = !pattern.contains("/");
            for (String path : touched) {
                if (path == null || path.isBlank()) {
                    continue;
                }
                String value = path.strip().replace('\\', '/');
                while (value.startsWith("./")) {
                    value = value.substring(2);
                }
                if (PermissionRules.globMatches(pattern, value)) {
                    return true;
                }
                if (basenameOnly) {
                    int slash = value.lastIndexOf('/');
                    String basename = slash >= 0 ? value.substring(slash + 1) : value;
                    if (PermissionRules.globMatches(pattern, basename)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String readLimited(Path file, int limit) {
        try {
            Preview preview = read(file, limit);
            String content = preview.text().strip();
            return preview.truncated() ? content + "\n…（规则文件过长，已截断）" : content;
        } catch (IOException e) {
            return "";
        }
    }

    public record Preview(String text, boolean truncated) {
    }
}
