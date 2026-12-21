package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.workspace.PathValidator;

/**
 * 多模块仓库架构扫描器：零外部工具、100% 确定性排序地识别 Maven/Gradle/Node/Cargo/Go/Python 模块布局、
 * 应用入口、HTTP 路由与前端页面入口，并渲染紧凑的架构摘要（严格控制字符/token 预算以稳定 Prompt Cache）。
 */
final class RepoArchitectureScanner {
    private static final long MAX_MANIFEST_BYTES = 128 * 1024;
    private static final int MAX_MODULES = 20;
    static final int MAX_FRONTEND = 10;
    private static final int MAX_HTML_SCAN_DEPTH = 6;
    private static final Set<String> NODE_CONTAINER_DIRS =
        Set.of("apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");
    private static final List<String> PRIORITY_MODULE_PREFIXES = List.of("apps/", "services/", "web/");
    private static final Set<String> FRONTEND_ENTRY_NAMES =
        Set.of("index.html", "app.js", "app.ts", "app.tsx", "app.jsx", "app.vue", "main.js", "main.ts", "main.tsx",
            "main.jsx", "dashboard.js", "dashboard.ts", "dashboard.tsx", "api.js", "api.ts", "router.js", "router.ts",
            "routes.js", "routes.ts", "index.tsx", "index.jsx");

    record RouteRecord(String displayPath, int line, String httpMethod, String path, String handlerName) {
    }

    record FrontendEntry(String displayPath, List<String> topSymbols) {
    }

    record ArchSnapshot(List<String> modules, List<String> entrypoints, List<RouteRecord> routes,
        List<FrontendEntry> frontendEntries) {
        boolean hasSignals() {
            return !modules.isEmpty() || !entrypoints.isEmpty() || !routes.isEmpty() || !frontendEntries.isEmpty();
        }
    }

    private RepoArchitectureScanner() {
    }

    /** 按严格字典序发现根目录下多模块定义（Maven/Gradle/Node/Cargo/Go/Python）。 */
    static List<String> discoverModules(Path root, PathValidator paths, SensitiveFileGuard.WorkspaceGuard guard) {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        TreeSet<String> modules = new TreeSet<>();
        discoverMavenModules(root, modules);
        discoverGradleModules(root, modules);
        discoverNodeWorkspaces(root, modules);
        discoverCargoModules(root, modules);
        discoverGoModules(root, modules);
        discoverPythonModules(root, modules);

        List<String> valid = new ArrayList<>();
        for (String mod : modules) {
            Path resolved = root.resolve(mod).normalize();
            if (resolved.startsWith(root) && Files.isDirectory(resolved) && paths.allowsDirectory(resolved)
                && !guard.isDirectoryBlocked(resolved)) {
                valid.add(mod);
            }
        }
        if (valid.size() > MAX_MODULES) {
            valid.sort(
                Comparator.comparingInt(RepoArchitectureScanner::modulePriority).thenComparing(String::compareTo));
            valid = valid.subList(0, MAX_MODULES);
        }
        return List.copyOf(valid);
    }

    private static int modulePriority(String mod) {
        String lower = mod.toLowerCase(Locale.ROOT);
        for (String prefix : PRIORITY_MODULE_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return 0;
            }
        }
        return 1;
    }

    /** 发现前端入口 HTML（如 static/index.html、public/index.html、frontend/index.html），多模块时按模块均衡配额发现。 */
    static List<String> discoverFrontendHtmlEntries(List<Path> rootsToScan, List<String> modules, PathValidator paths,
        SensitiveFileGuard.WorkspaceGuard guard) {
        TreeSet<String> found = new TreeSet<>();
        if (modules != null && modules.size() >= 2 && rootsToScan.size() == 1
            && Files.isDirectory(rootsToScan.getFirst())) {
            Path root = rootsToScan.getFirst();
            int perModLimit = Math.max(2, (MAX_FRONTEND * 2) / modules.size());
            for (String mod : modules) {
                Path modDir = root.resolve(mod).normalize();
                if (modDir.startsWith(root) && Files.isDirectory(modDir) && !guard.isDirectoryBlocked(modDir)) {
                    TreeSet<String> modFound = new TreeSet<>();
                    walkHtmlEntries(modDir, 0, paths, guard, modFound, perModLimit);
                    found.addAll(modFound);
                }
            }
            return List.copyOf(found);
        }
        for (Path base : rootsToScan) {
            if (Files.isDirectory(base) && !guard.isDirectoryBlocked(base)) {
                walkHtmlEntries(base, 0, paths, guard, found, MAX_FRONTEND * 2);
            }
        }
        return List.copyOf(found);
    }

    private static final Set<String> FRONTEND_SCRIPT_EXTS =
        Set.of("js", "ts", "tsx", "jsx", "mts", "cts", "vue", "html");
    private static final List<String> FRONTEND_DIR_MARKERS =
        List.of("/static/", "/frontend/src/", "/web/src/", "/src/pages/", "/src/views/", "/templates/");

    record WalkOptions(PathValidator paths, SensitiveFileGuard.WorkspaceGuard guard, int maxFiles, int maxDepth,
        long deadlineNanos, AtomicInteger scannedCount, AtomicBoolean capped) {
        boolean reachedLimit() {
            if (scannedCount.get() >= maxFiles || (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos)) {
                capped.set(true);
                return true;
            }
            return false;
        }
    }

    /** 按严格文件名字典序递归遍历目录，统一供 RepoMapBuilder 与 FileOutline 复用。 */
    static void walkSortedDirectory(Path base, Path dir, int depth, WalkOptions opts,
        BiConsumer<Path, BasicFileAttributes> fileVisitor) {
        if (depth > opts.maxDepth() || opts.capped().get() || opts.reachedLimit()) {
            return;
        }
        for (Path child : listSortedChildren(dir)) {
            if (opts.reachedLimit()) {
                return;
            }
            BasicFileAttributes attrs = readNoFollowAttributes(child);
            if (attrs == null || attrs.isSymbolicLink() || attrs.isOther()) {
                continue;
            }
            if (attrs.isDirectory()) {
                if (shouldVisitSubdir(base, child, opts)) {
                    walkSortedDirectory(base, child, depth + 1, opts, fileVisitor);
                }
                continue;
            }
            fileVisitor.accept(child, attrs);
        }
    }

    private static BasicFileAttributes readNoFollowAttributes(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean shouldVisitSubdir(Path base, Path child, WalkOptions opts) {
        if (child.equals(base)) {
            return true;
        }
        String name = child.getFileName().toString();
        return !SearchTool.SKIPPED_DIRECTORIES.contains(name) && !name.startsWith(".")
            && opts.paths().allowsDirectory(child) && !opts.guard().isDirectoryBlocked(child);
    }

    static boolean isFrontendScriptPath(String displayPath) {
        if (displayPath == null || displayPath.isBlank() || RepoMapBuilder.isTestPath(displayPath)) {
            return false;
        }
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String fileName = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (hasFrontendDirectoryMarker(lower)) {
            int dot = fileName.lastIndexOf('.');
            return dot > 0 && FRONTEND_SCRIPT_EXTS.contains(fileName.substring(dot + 1));
        }
        return FRONTEND_ENTRY_NAMES.contains(fileName);
    }

    private static boolean hasFrontendDirectoryMarker(String lowerPath) {
        for (String marker : FRONTEND_DIR_MARKERS) {
            if (lowerPath.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static void walkHtmlEntries(Path dir, int depth, PathValidator paths,
        SensitiveFileGuard.WorkspaceGuard guard, Set<String> found, int maxEntries) {
        if (depth > MAX_HTML_SCAN_DEPTH || found.size() >= maxEntries) {
            return;
        }
        for (Path child : listSortedChildren(dir)) {
            if (found.size() >= maxEntries) {
                return;
            }
            String name = child.getFileName().toString();
            if (Files.isSymbolicLink(child) || name.startsWith(".")) {
                continue;
            }
            if (Files.isDirectory(child)) {
                if (!SearchTool.SKIPPED_DIRECTORIES.contains(name) && paths.allowsDirectory(child)
                    && !guard.isDirectoryBlocked(child)) {
                    walkHtmlEntries(child, depth + 1, paths, guard, found, maxEntries);
                }
                continue;
            }
            if ("index.html".equalsIgnoreCase(name) && Files.isRegularFile(child) && paths.allows(child)) {
                String display = paths.display(child).replace('\\', '/');
                if (!guard.checkFile(display, child).blocked()) {
                    found.add(display);
                }
            }
        }
    }

    static List<Path> listSortedChildren(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException ignored) {
            return List.of();
        }
    }

    private static void discoverMavenModules(Path root, Set<String> modules) {
        String pom = readSmallFile(root.resolve("pom.xml"));
        if (pom.isEmpty()) {
            return;
        }
        int pos = 0;
        while ((pos = pom.indexOf("<module>", pos)) >= 0) {
            int end = pom.indexOf("</module>", pos + 8);
            if (end < 0) {
                break;
            }
            String mod = normalizeModulePath(pom.substring(pos + 8, end));
            if (!mod.isEmpty()) {
                modules.add(mod);
            }
            pos = end + 9;
        }
    }

    private static void discoverGradleModules(Path root, Set<String> modules) {
        String settings = readSmallFile(root.resolve("settings.gradle.kts"));
        if (settings.isEmpty()) {
            settings = readSmallFile(root.resolve("settings.gradle"));
        }
        if (settings.isEmpty()) {
            return;
        }
        for (String line : settings.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("include")) {
                continue;
            }
            for (String lit : extractAllQuotedLiterals(trimmed)) {
                String normalized = normalizeModulePath(lit.replace(':', '/'));
                if (!normalized.isEmpty()) {
                    modules.add(normalized);
                }
            }
        }
    }

    private static void discoverNodeWorkspaces(Path root, Set<String> modules) {
        List<String> includes = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        collectPnpmWorkspacePatterns(readSmallFile(root.resolve("pnpm-workspace.yaml")), includes, excludes);
        String pkg = readSmallFile(root.resolve("package.json"));
        int wsIdx = pkg.indexOf("\"workspaces\"");
        if (wsIdx >= 0) {
            int open = pkg.indexOf('[', wsIdx);
            int close = open >= 0 ? pkg.indexOf(']', open) : -1;
            if (open >= 0 && close > open) {
                for (String pattern : extractAllQuotedLiterals(pkg.substring(open + 1, close))) {
                    classifyWorkspacePattern(pattern, includes, excludes);
                }
            }
        }
        Set<String> candidates = new TreeSet<>();
        for (String inc : includes) {
            expandWorkspaceGlob(root, inc, true, candidates);
        }
        for (Path child : listSortedChildren(root)) {
            String name = child.getFileName().toString();
            if (!Files.isDirectory(child) || name.startsWith(".") || SearchTool.SKIPPED_DIRECTORIES.contains(name)) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("package.json"))) {
                candidates.add(name);
            } else if (Files.isRegularFile(child.resolve("frontend/package.json"))) {
                candidates.add(name + "/frontend");
            }
            if (NODE_CONTAINER_DIRS.contains(name.toLowerCase(Locale.ROOT))) {
                for (Path sub : listSortedChildren(child)) {
                    String subName = sub.getFileName().toString();
                    if (Files.isDirectory(sub) && !subName.startsWith(".")
                        && !SearchTool.SKIPPED_DIRECTORIES.contains(subName)
                        && Files.isRegularFile(sub.resolve("package.json"))) {
                        candidates.add(name + "/" + subName);
                    }
                }
            }
        }
        for (String candidate : candidates) {
            if (!isExcludedByNegation(candidate, excludes)) {
                modules.add(candidate);
            }
        }
    }

    private static void collectPnpmWorkspacePatterns(String yaml, List<String> includes, List<String> excludes) {
        if (yaml.isEmpty()) {
            return;
        }
        boolean inPackages = false;
        for (String raw : yaml.split("\\R")) {
            String stripped = raw.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (!Character.isWhitespace(raw.charAt(0))) {
                inPackages = stripped.startsWith("packages:");
                continue;
            }
            if (inPackages && stripped.startsWith("-")) {
                classifyWorkspacePattern(stripYamlItem(stripped.substring(1)), includes, excludes);
            }
        }
    }

    private static void classifyWorkspacePattern(String raw, List<String> includes, List<String> excludes) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty()) {
            return;
        }
        if (s.startsWith("!")) {
            String negated = normalizeModulePath(s.substring(1));
            if (!negated.isEmpty()) {
                excludes.add(negated);
            }
        } else {
            includes.add(s);
        }
    }

    private static String stripYamlItem(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        char q = s.charAt(0);
        if (q == '\'' || q == '"') {
            int end = s.indexOf(q, 1);
            return end > 0 ? s.substring(1, end).strip() : s.substring(1).strip();
        }
        int hash = s.indexOf(" #");
        return (hash >= 0 ? s.substring(0, hash) : s).strip();
    }

    private static boolean isExcludedByNegation(String relPath, List<String> excludes) {
        for (String pattern : excludes) {
            if (!pattern.contains("*")) {
                if (relPath.equals(pattern) || relPath.startsWith(pattern + "/")) {
                    return true;
                }
            } else if (matchesGlob(relPath, pattern)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesGlob(String path, String glob) {
        StringBuilder rx = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '/' && i + 2 < glob.length() && glob.charAt(i + 1) == '*' && glob.charAt(i + 2) == '*') {
                rx.append("(?:/.*)?");
                i += 2;
            } else if (c == '*' && i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                boolean slashAfter = i + 2 < glob.length() && glob.charAt(i + 2) == '/';
                rx.append(slashAfter ? "(?:.*/)?" : ".*");
                i += slashAfter ? 2 : 1;
            } else if (c == '*') {
                rx.append("[^/]*");
            } else if (c == '?') {
                rx.append("[^/]");
            } else {
                if ("\\.+[]{}()^$|".indexOf(c) >= 0) {
                    rx.append('\\');
                }
                rx.append(c);
            }
        }
        return Pattern.compile(rx.append("$").toString()).matcher(path).matches();
    }

    private static void discoverCargoModules(Path root, Set<String> modules) {
        String toml = readSmallFile(root.resolve("Cargo.toml"));
        if (toml.isEmpty() || !toml.contains("[workspace]")) {
            return;
        }
        int membersIdx = toml.indexOf("members");
        if (membersIdx < 0) {
            return;
        }
        int open = toml.indexOf('[', membersIdx);
        int close = open >= 0 ? toml.indexOf(']', open) : -1;
        if (open >= 0 && close > open) {
            for (String pattern : extractAllQuotedLiterals(toml.substring(open + 1, close))) {
                expandWorkspaceGlob(root, pattern, modules);
            }
        }
    }

    private static void discoverGoModules(Path root, Set<String> modules) {
        String goWork = readSmallFile(root.resolve("go.work"));
        if (!goWork.isEmpty()) {
            for (String line : goWork.split("\\R")) {
                String trimmed = line.strip();
                if (trimmed.startsWith("./")) {
                    String mod = normalizeModulePath(trimmed);
                    if (!mod.isEmpty()) {
                        modules.add(mod);
                    }
                }
            }
        }
        if (Files.isRegularFile(root.resolve("go.mod")) && Files.isDirectory(root.resolve("cmd"))) {
            for (Path child : listSortedChildren(root.resolve("cmd"))) {
                if (Files.isDirectory(child) && !child.getFileName().toString().startsWith(".")) {
                    modules.add("cmd/" + child.getFileName());
                }
            }
        }
    }

    private static void discoverPythonModules(Path root, Set<String> modules) {
        if (!Files.isRegularFile(root.resolve("pyproject.toml"))
            && !Files.isRegularFile(root.resolve("requirements.txt"))) {
            return;
        }
        for (Path child : listSortedChildren(root)) {
            String name = child.getFileName().toString();
            if (!Files.isDirectory(child) || name.startsWith(".") || SearchTool.SKIPPED_DIRECTORIES.contains(name)
                || "tests".equals(name) || "test".equals(name) || "docs".equals(name)) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("__init__.py"))
                || Files.isRegularFile(child.resolve("pyproject.toml"))) {
                modules.add(name);
            }
        }
    }

    private static void expandWorkspaceGlob(Path root, String pattern, Set<String> modules) {
        expandWorkspaceGlob(root, pattern, false, modules);
    }

    private static void expandWorkspaceGlob(Path root, String pattern, boolean requirePkgJson, Set<String> modules) {
        String clean = normalizeModulePath(pattern);
        if (clean.isEmpty()) {
            return;
        }
        if (clean.endsWith("/**") || clean.endsWith("/*")) {
            boolean deep = clean.endsWith("/**");
            String parentRel = clean.substring(0, clean.length() - (deep ? 3 : 2));
            Path parent = parentRel.isEmpty() ? root : root.resolve(parentRel).normalize();
            if (parent.startsWith(root) && Files.isDirectory(parent)) {
                expandChildDirs(parent, parentRel, deep, requirePkgJson, modules);
            }
            return;
        }
        if (!clean.contains("*")
            && (!requirePkgJson || Files.isRegularFile(root.resolve(clean).resolve("package.json")))) {
            modules.add(clean);
        }
    }

    private static void expandChildDirs(Path parent, String parentRel, boolean deep, boolean requirePkgJson,
        Set<String> modules) {
        String prefix = parentRel.isEmpty() ? "" : parentRel + "/";
        for (Path child : listSortedChildren(parent)) {
            if (!isValidSubdir(child)) {
                continue;
            }
            String rel1 = prefix + child.getFileName();
            if (hasRequiredManifest(child, requirePkgJson)) {
                modules.add(rel1);
            }
            if (deep) {
                for (Path grand : listSortedChildren(child)) {
                    if (isValidSubdir(grand) && hasRequiredManifest(grand, requirePkgJson)) {
                        modules.add(rel1 + "/" + grand.getFileName());
                    }
                }
            }
        }
    }

    private static boolean hasRequiredManifest(Path dir, boolean requirePkgJson) {
        return !requirePkgJson || Files.isRegularFile(dir.resolve("package.json"));
    }

    private static boolean isValidSubdir(Path dir) {
        String name = dir.getFileName().toString();
        return Files.isDirectory(dir) && !name.startsWith(".") && !SearchTool.SKIPPED_DIRECTORIES.contains(name);
    }

    private static String normalizeModulePath(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.strip().replace('\\', '/');
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || s.contains("..")) {
            return "";
        }
        return s;
    }

    private static List<String> extractAllQuotedLiterals(String text) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int len = text.length();
        while (i < len) {
            char quote = text.charAt(i);
            if (quote != '"' && quote != '\'') {
                i++;
                continue;
            }
            StringBuilder sb = new StringBuilder();
            int j = i + 1;
            while (j < len) {
                char c = text.charAt(j);
                if (c == '\\' && j + 1 < len) {
                    sb.append(text.charAt(j + 1));
                    j += 2;
                    continue;
                }
                if (c == quote) {
                    out.add(sb.toString());
                    j++;
                    break;
                }
                sb.append(c);
                j++;
            }
            i = j;
        }
        return out;
    }

    private static String readSmallFile(Path file) {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            return Files.size(file) > MAX_MANIFEST_BYTES ? "" : Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }
}
