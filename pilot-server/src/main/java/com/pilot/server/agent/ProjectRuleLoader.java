package com.pilot.server.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.workspace.ProjectRulesFile;

/**
 * 项目约定只认工作区根目录的 AGENTS.md。上层目录、用户目录和其他文件名读到也不算。
 * 记忆仍沿祖先目录和 ~/.pilot 加载，和约定不是一条通道。
 */
final class ProjectRuleLoader {
    /** 记忆与约定是两种内容：记忆是沉淀事实，预算独立，避免互相挤占。 */
    private static final List<String> MEMORY_NAMES = List.of("MEMORY.md");
    private static final int MAX_MEMORY_CHARS = 4_000;
    private static final int MAX_CACHED_RULES = 256;
    private static final int MAX_IMPORT_DEPTH = 3;
    private static final Pattern IMPORT_DIRECTIVE =
        Pattern.compile("^@import\\s+([^\\s]+)$|^@([A-Za-z0-9._/-]+\\.(?:md|txt))$");
    private static final ConcurrentHashMap<Path, CachedRule> RULE_CACHE = new ConcurrentHashMap<>();

    private record CachedRule(FileTime modified, long size, String content, List<String> globs) {
    }

    private ProjectRuleLoader() {
    }

    static String load(Path workspace, PromptLibrary prompts) {
        return load(workspace, prompts, List.of());
    }

    static String load(Path workspace, PromptLibrary prompts, List<Path> extraRuleFiles) {
        if (workspace == null) {
            return "";
        }
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Path file = ProjectRulesFile.path(normalizedWorkspace);
        ProjectRulesFile.Preview preview;
        try {
            preview = ProjectRulesFile.read(file);
        } catch (IOException ignored) {
            // 不可读的约定不阻断对话。
            return "";
        }
        String text = preview.text().strip();
        String base = "";
        if (!text.isEmpty()) {
            Set<Path> visited = new LinkedHashSet<>();
            visited.add(file.toAbsolutePath().normalize());
            text = expandImports(normalizedWorkspace, file.getParent(), text, ProjectRulesFile.MAX_CHARS, 0, visited);
            if (preview.truncated()) {
                text += "\n…（约定文件过长，已截断）";
            }
            base = prompts.render("system/project-rules", Map.of("source", file.toString(), "rules", text)).strip();
        }
        return join(base, scoped(normalizedWorkspace, List.of(), prompts, false, extraRuleFiles));
    }

    /** 有 globs 的规则及触及路径对应的 Monorepo 子目录 AGENTS.md 只在本次碰到匹配路径时返回。无 globs 的规则由 {@link #load} 放入基础约定。 */
    static String scoped(Path workspace, List<String> touched, PromptLibrary prompts) {
        return scoped(workspace, touched, prompts, true, List.of());
    }

    static String scoped(Path workspace, List<String> touched, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return scoped(workspace, touched, prompts, true, extraRuleFiles);
    }

    private static String scoped(Path workspace, List<String> touched, PromptLibrary prompts, boolean matchedOnly,
        List<Path> extraRuleFiles) {
        if (workspace == null) {
            return "";
        }
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        StringBuilder out = new StringBuilder();
        int total = 0;
        for (Path file : collectRuleFiles(normalizedWorkspace, extraRuleFiles)) {
            CachedRule rule = loadScopedRule(file);
            if (rule == null || rule.content().isEmpty()) {
                continue;
            }
            boolean matched = rule.globs().isEmpty() ? !matchedOnly : matches(rule.globs(), touched);
            if (!matched) {
                continue;
            }
            total = appendRuleBody(out, normalizedWorkspace, file, rule.content(), total);
            if (total >= 12_000) {
                break;
            }
        }
        if (matchedOnly && total < 12_000 && touched != null && !touched.isEmpty()) {
            for (Path subAgents : discoverSubdirAgents(normalizedWorkspace, touched)) {
                CachedRule rule = loadScopedRule(subAgents);
                if (rule == null || rule.content().isEmpty()) {
                    continue;
                }
                String rel = normalizedWorkspace.relativize(subAgents).toString().replace('\\', '/');
                String labeled = "<!-- " + rel + " -->\n" + rule.content();
                total = appendRuleBody(out, normalizedWorkspace, subAgents, labeled, total);
                if (total >= 12_000) {
                    break;
                }
            }
        }
        return out.toString().strip();
    }

    private static List<Path> collectRuleFiles(Path normalizedWorkspace, List<Path> extraRuleFiles) {
        LinkedHashSet<Path> candidates = new LinkedHashSet<>();
        Path dir = normalizedWorkspace.resolve(".pilot").resolve("rules");
        if (Files.isDirectory(dir)) {
            try (var files = Files.list(dir)) {
                files.filter(path -> path.getFileName().toString().endsWith(".md")).sorted()
                    .map(path -> path.toAbsolutePath().normalize()).forEach(candidates::add);
            } catch (IOException e) {
                // 目录不可读时不阻断工作区插件规则与子目录 AGENTS.md 加载
                return List.copyOf(candidates);
            }
        }
        Path workspacePlugins = normalizedWorkspace.resolve(".pilot").resolve("plugins");
        new PluginBundleRegistry(null, workspacePlugins).activeRuleFiles().forEach(candidates::add);
        if (extraRuleFiles != null) {
            for (Path extra : extraRuleFiles) {
                if (extra != null && extra.getFileName().toString().endsWith(".md")) {
                    candidates.add(extra.toAbsolutePath().normalize());
                }
            }
        }
        return List.copyOf(candidates);
    }

    private static int appendRuleBody(StringBuilder out, Path workspace, Path file, String rawContent, int total) {
        if (total >= 12_000) {
            out.append("\n…（规则总长度已截断）");
            return total;
        }
        int room = Math.min(4_000, 12_000 - total);
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(file.toAbsolutePath().normalize());
        String expanded = expandImports(workspace, file.getParent(), rawContent, room, 0, visited);
        String body = expanded.length() > room ? expanded.substring(0, room) + "\n…（规则文件过长，已截断）" : expanded;
        out.append("\n\n").append(body);
        return total + body.length();
    }

    /** 按触及路径收集严格位于工作区子目录下的 AGENTS.md（自上而下，不含已全局加载的根目录 AGENTS.md）。 */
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
            List<Path> chain = new ArrayList<>();
            while (dir != null && dir.startsWith(workspace) && !dir.equals(workspace)) {
                Path agents = dir.resolve("AGENTS.md");
                if (!Files.isSymbolicLink(agents) && Files.isRegularFile(agents, LinkOption.NOFOLLOW_LINKS)) {
                    chain.add(agents);
                }
                dir = dir.getParent();
            }
            Collections.reverse(chain);
            candidates.addAll(chain);
        }
        return List.copyOf(candidates);
    }

    /** 展开规则中的 {@code @import rel/path.md} 或独立行 {@code @rel/path.md}，严格限域在工作区内并防环与限深。 */
    private static String expandImports(Path workspace, Path baseDir, String content, int maxChars, int depth,
        Set<Path> visited) {
        if (content == null || content.isEmpty() || depth >= MAX_IMPORT_DEPTH || baseDir == null) {
            return content == null ? "" : content;
        }
        Path realWorkspace;
        try {
            realWorkspace = workspace.toRealPath();
        } catch (IOException ignored) {
            realWorkspace = workspace.toAbsolutePath().normalize();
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
            if (!target.startsWith(workspace) || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path realTarget;
            try {
                realTarget = target.toRealPath();
            } catch (IOException ignored) {
                continue;
            }
            if (!realTarget.startsWith(realWorkspace) || !visited.add(realTarget)) {
                continue;
            }
            int remaining = maxChars - out.length();
            if (remaining <= 64) {
                out.append("…（引用约定超出长度上限，已省略）");
                break;
            }
            String imported = readLimited(realTarget, Math.min(remaining, 4_000));
            if (!imported.isEmpty()) {
                out.append(expandImports(workspace, realTarget.getParent(), imported, remaining, depth + 1, visited));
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
        String content = readLimited(normalized, 4_000);
        CachedRule fresh = new CachedRule(attrs.lastModifiedTime(), attrs.size(), content, parseGlobs(content));
        if (RULE_CACHE.size() >= MAX_CACHED_RULES) {
            RULE_CACHE.clear();
        }
        RULE_CACHE.put(normalized, fresh);
        return fresh;
    }

    private static String join(String base, String extra) {
        if (extra == null || extra.isBlank()) {
            return base;
        }
        if (base == null || base.isBlank()) {
            return extra;
        }
        return base + "\n\n" + extra;
    }

    /**
     * 解析规则文件的路径作用域：支持标准 YAML frontmatter（{@code --- ... ---} 内的 {@code globs:} / {@code paths:}，
     * 含引号、逗号分隔、行内数组 {@code [...]} 与多行列表 {@code - "..."}）以及兼容旧版顶行 {@code globs: ...}。
     */
    static List<String> parseGlobs(String content) {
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
            ProjectRulesFile.Preview preview = ProjectRulesFile.read(file, limit);
            String content = preview.text().strip();
            return preview.truncated() ? content + "\n…（规则文件过长，已截断）" : content;
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 记忆注入：与约定分开的独立通道——优先加载数据目录下经过人工审阅的 {@link MemoryStore} 索引
     * （同一 Git 仓库的 worktree 共享），再向下兼容加载手写 {@code MEMORY.md}；
     * 候选区均不注入提示词。总预算独立（4,000 字符 / 200 行）。
     */
    static String loadMemory(Path workspace, PromptLibrary prompts) {
        return loadMemory(workspace, null, prompts);
    }

    static String loadMemory(Path workspace, Path dataMemoryRoot, PromptLibrary prompts) {
        if (workspace == null) {
            return "";
        }
        int[] remaining = {MAX_MEMORY_CHARS, MemoryStore.MAX_INDEX_LINES};
        List<String> rendered = new ArrayList<>();
        MemoryStore store = dataMemoryRoot == null ? null : new MemoryStore(dataMemoryRoot);

        if (store != null) {
            MemoryStore.IndexView projectIndex = store.loadIndex(workspace, MemoryStore.SCOPE_PROJECT);
            appendBoundedMemory(rendered, store.projectDir(workspace).resolve(MemoryStore.INDEX_FILE),
                projectIndex.text(), prompts, remaining);
        }
        if (remaining[0] > 0 && remaining[1] > 0) {
            for (Rule rule : collectAncestors(workspace, MEMORY_NAMES, remaining[0], "记忆文件过长，已截断")) {
                appendBoundedMemory(rendered, rule.path(), rule.content(), prompts, remaining);
            }
        }
        if (store != null) {
            MemoryStore.IndexView userIndex = store.loadIndex(workspace, MemoryStore.SCOPE_USER);
            appendBoundedMemory(rendered, store.userDir().resolve(MemoryStore.INDEX_FILE), userIndex.text(), prompts,
                remaining);
        }
        if (remaining[0] > 0 && remaining[1] > 0) {
            Rule user = firstRule(userHome(), MEMORY_NAMES, remaining[0], "记忆文件过长，已截断");
            if (user != null) {
                appendBoundedMemory(rendered, user.path(), user.content(), prompts, remaining);
            }
        }
        return String.join("\n\n", rendered);
    }

    private static void appendBoundedMemory(List<String> rendered, Path source, String rawText, PromptLibrary prompts,
        int[] remaining) {
        if (remaining[0] <= 0 || remaining[1] <= 0 || rawText == null || rawText.isBlank()) {
            return;
        }
        String bounded = fitMemoryBudget(rawText, remaining[0], remaining[1]);
        if (bounded.isEmpty()) {
            return;
        }
        rendered.add(renderMemory(prompts, source.toString(), bounded));
        remaining[0] -= bounded.length();
        remaining[1] -= countLines(bounded);
    }

    private static List<Rule> collectAncestors(Path workspace, List<String> names, int totalLimit, String truncated) {
        List<Rule> nearestFirst = new ArrayList<>();
        int remaining = totalLimit;
        for (Path dir = workspace.toAbsolutePath().normalize(); dir != null && remaining > 0; dir = dir.getParent()) {
            Rule rule = firstRule(dir, names, remaining, truncated);
            if (rule != null) {
                nearestFirst.add(rule);
                remaining -= rule.content().length();
            }
        }
        Collections.reverse(nearestFirst);
        return nearestFirst;
    }

    private static String renderMemory(PromptLibrary prompts, String source, String content) {
        return prompts.render("system/memory", Map.of("source", source, "memory", content)).strip();
    }

    private static String fitMemoryBudget(String raw, int maxChars, int maxLines) {
        if (raw == null || raw.isBlank() || maxChars <= 0 || maxLines <= 0) {
            return "";
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        boolean truncated = false;
        String[] lines = text.split("\n", -1);
        if (lines.length > maxLines) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < maxLines; i++) {
                if (i > 0) {
                    out.append('\n');
                }
                out.append(lines[i]);
            }
            text = out.toString();
            truncated = true;
        }
        if (text.length() > maxChars && !text.endsWith("已截断）")) {
            int end = maxChars;
            if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            text = text.substring(0, end);
            truncated = true;
        }
        if (truncated && !text.endsWith("已截断）")) {
            text = text.stripTrailing() + "\n…（记忆文件过长，已截断）";
        }
        return text;
    }

    private static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return text.split("\n", -1).length;
    }

    private static Path userHome() {
        return Path.of(System.getProperty("user.home", "."), ".pilot");
    }

    private static Rule firstRule(Path dir, List<String> names, int limit, String truncated) {
        for (String name : names) {
            Path file = dir.resolve(name);
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            ProjectRulesFile.Preview preview;
            try {
                preview = ProjectRulesFile.read(file, limit);
            } catch (IOException ignored) {
                // 一份文件不可读时继续尝试当前目录的下一个候选及上层目录。
                continue;
            }
            String content = preview.text().strip();
            if (content.isEmpty()) {
                continue;
            }
            if (preview.truncated()) {
                content += "\n…（" + truncated + "）";
            }
            return new Rule(file, content);
        }
        return null;
    }

    private record Rule(Path path, String content) {
    }
}
