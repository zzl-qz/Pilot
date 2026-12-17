package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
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
    private static final int MAX_ENTRYPOINTS = 8;
    private static final int MAX_ROUTES = 18;
    private static final int MAX_FRONTEND = 10;
    private static final int MAX_CORE_FILES = 14;
    private static final int MAX_HTML_SCAN_DEPTH = 6;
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

        List<String> visible = new ArrayList<>();
        for (String mod : modules) {
            Path resolved = root.resolve(mod).normalize();
            if (resolved.startsWith(root) && Files.isDirectory(resolved) && paths.allowsDirectory(resolved)
                && !guard.isDirectoryBlocked(resolved)) {
                visible.add(mod);
                if (visible.size() >= MAX_MODULES) {
                    break;
                }
            }
        }
        return List.copyOf(visible);
    }

    /** 发现前端入口 HTML（如 static/index.html、public/index.html、frontend/index.html），按路径排序。 */
    static List<String> discoverFrontendHtmlEntries(List<Path> rootsToScan, PathValidator paths,
        SensitiveFileGuard.WorkspaceGuard guard) {
        TreeSet<String> found = new TreeSet<>();
        for (Path base : rootsToScan) {
            if (Files.isDirectory(base) && !guard.isDirectoryBlocked(base)) {
                walkHtmlEntries(base, 0, paths, guard, found);
            }
        }
        return List.copyOf(found);
    }

    private static final Set<String> FRONTEND_SCRIPT_EXTS = Set.of("js", "ts", "tsx", "jsx", "vue", "html");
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

    /** 渲染紧凑型 `<700` token 架构 Repo Map（100% 确定性有序，用于快速理解多模块仓库与路由布局）。 */
    static String renderCompactMap(ArchSnapshot snapshot, List<RepoMapBuilder.RankedFile> ranked, int totalScanned,
        int budget) {
        StringBuilder out = new StringBuilder(Math.min(budget, 2_400));
        out.append("# Repo Map (").append(totalScanned).append(" files)");

        if (!snapshot.modules().isEmpty()) {
            appendWithinBudget(out, "\nModules: " + String.join(", ", snapshot.modules()), budget);
        }
        appendSection(out, "\nEntrypoints:", formatEntrypoints(snapshot.entrypoints()), budget);
        appendSection(out, "\nRoutes:", formatRoutes(snapshot.routes()), budget);
        appendSection(out, "\nFrontend:", formatFrontend(snapshot.frontendEntries()), budget);

        List<String> coreLines = formatCoreFiles(ranked, MAX_CORE_FILES);
        appendSection(out, "\nCore Symbols:", coreLines, budget);
        return out.toString();
    }

    /** 渲染嵌入 `code_symbol mode=map` 顶部的紧凑架构概览段（严格不超过分配的子预算）。 */
    static String renderEmbeddedHeader(ArchSnapshot snapshot, int sectionBudget) {
        if (!snapshot.hasSignals() || sectionBudget < 160) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(sectionBudget, 900));
        if (!snapshot.modules().isEmpty()) {
            appendWithinBudget(out, "\n[模块] " + String.join(", ", snapshot.modules()), sectionBudget);
        }
        if (!snapshot.entrypoints().isEmpty()) {
            appendInlineList(out, "\n[入口] ", snapshot.entrypoints(), 4, sectionBudget);
        }
        if (!snapshot.routes().isEmpty()) {
            List<String> routeLines = formatRoutes(snapshot.routes());
            appendCompactLines(out, "\n[路由]", routeLines, 8, sectionBudget);
        }
        if (!snapshot.frontendEntries().isEmpty()) {
            List<String> frontItems = new ArrayList<>();
            for (FrontendEntry entry : snapshot.frontendEntries()) {
                frontItems.add(entry.displayPath());
            }
            appendInlineList(out, "\n[前端] ", frontItems, 6, sectionBudget);
        }
        return out.toString();
    }

    private static List<String> formatEntrypoints(List<String> entrypoints) {
        List<String> lines = new ArrayList<>(Math.min(entrypoints.size(), MAX_ENTRYPOINTS));
        int limit = Math.min(entrypoints.size(), MAX_ENTRYPOINTS);
        for (int i = 0; i < limit; i++) {
            lines.add("  " + entrypoints.get(i));
        }
        return lines;
    }

    private static List<String> formatRoutes(List<RouteRecord> routes) {
        List<RouteRecord> sorted = new ArrayList<>(routes);
        sorted.sort(Comparator.comparing(RouteRecord::path).thenComparing(RouteRecord::httpMethod)
            .thenComparing(RouteRecord::displayPath).thenComparingInt(RouteRecord::line));
        List<String> lines = new ArrayList<>(Math.min(sorted.size(), MAX_ROUTES));
        int limit = Math.min(sorted.size(), MAX_ROUTES);
        for (int i = 0; i < limit; i++) {
            RouteRecord r = sorted.get(i);
            String handler = r.handlerName().isEmpty() ? "" : " -> " + r.handlerName();
            lines
                .add("  " + r.httpMethod() + " " + r.path() + handler + " (" + r.displayPath() + ":L" + r.line() + ")");
        }
        if (sorted.size() > limit) {
            lines.add("  ... +" + (sorted.size() - limit) + " routes");
        }
        return lines;
    }

    private static List<String> formatFrontend(List<FrontendEntry> entries) {
        List<String> lines = new ArrayList<>(Math.min(entries.size(), MAX_FRONTEND));
        int limit = Math.min(entries.size(), MAX_FRONTEND);
        for (int i = 0; i < limit; i++) {
            FrontendEntry entry = entries.get(i);
            String syms = entry.topSymbols().isEmpty() ? "" : " (" + String.join(", ", entry.topSymbols()) + ")";
            lines.add("  " + entry.displayPath() + syms);
        }
        return lines;
    }

    private static List<String> formatCoreFiles(List<RepoMapBuilder.RankedFile> ranked, int limit) {
        List<String> lines = new ArrayList<>();
        int shown = 0;
        for (RepoMapBuilder.RankedFile file : ranked) {
            if (shown >= limit) {
                break;
            }
            if (RepoMapBuilder.isTestPath(file.displayPath())) {
                continue;
            }
            List<FileOutline.Symbol> picked = RepoMapBuilder.selectSymbols(file.symbols(), file.symbolRefs(), 4);
            List<String> names = new ArrayList<>(picked.size());
            for (FileOutline.Symbol sym : picked) {
                if (sym.name() != null && !sym.name().isBlank()) {
                    names.add(sym.name());
                }
            }
            if (names.isEmpty()) {
                continue;
            }
            lines.add("  " + file.displayPath() + ": " + String.join(", ", names));
            shown++;
        }
        return lines;
    }

    private static void appendSection(StringBuilder out, String title, List<String> lines, int budget) {
        if (lines.isEmpty() || out.length() + title.length() + 16 > budget) {
            return;
        }
        int added = 0;
        StringBuilder section = new StringBuilder(title);
        for (String line : lines) {
            if (out.length() + section.length() + 1 + line.length() > budget) {
                break;
            }
            section.append('\n').append(line);
            added++;
        }
        if (added > 0) {
            out.append(section);
        }
    }

    private static void appendCompactLines(StringBuilder out, String title, List<String> lines, int maxItems,
        int budget) {
        int limit = Math.min(lines.size(), maxItems);
        List<String> slice = lines.subList(0, limit);
        appendSection(out, title, slice, budget);
    }

    private static void appendInlineList(StringBuilder out, String prefix, List<String> items, int maxItems,
        int budget) {
        if (items.isEmpty()) {
            return;
        }
        int limit = Math.min(items.size(), maxItems);
        String suffix = items.size() > limit ? " (+" + (items.size() - limit) + ")" : "";
        String line = prefix + String.join(", ", items.subList(0, limit)) + suffix;
        appendWithinBudget(out, line, budget);
    }

    private static void appendWithinBudget(StringBuilder out, String text, int budget) {
        if (out.length() + text.length() <= budget) {
            out.append(text);
        }
    }

    private static void walkHtmlEntries(Path dir, int depth, PathValidator paths,
        SensitiveFileGuard.WorkspaceGuard guard, Set<String> found) {
        if (depth > MAX_HTML_SCAN_DEPTH || found.size() >= MAX_FRONTEND * 2) {
            return;
        }
        List<Path> children = listSortedChildren(dir);
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (Files.isSymbolicLink(child) || name.startsWith(".")) {
                continue;
            }
            if (Files.isDirectory(child)) {
                if (!SearchTool.SKIPPED_DIRECTORIES.contains(name) && paths.allowsDirectory(child)
                    && !guard.isDirectoryBlocked(child)) {
                    walkHtmlEntries(child, depth + 1, paths, guard, found);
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
        String pkg = readSmallFile(root.resolve("package.json"));
        if (!pkg.isEmpty()) {
            int wsIdx = pkg.indexOf("\"workspaces\"");
            if (wsIdx >= 0) {
                int open = pkg.indexOf('[', wsIdx);
                int close = open >= 0 ? pkg.indexOf(']', open) : -1;
                if (open >= 0 && close > open) {
                    for (String pattern : extractAllQuotedLiterals(pkg.substring(open + 1, close))) {
                        expandWorkspaceGlob(root, pattern, modules);
                    }
                }
            }
        }
        // 也探测直接子目录中的 Node 子项目（例如多栈仓库中的 frontend/ 或 pilot-web/frontend）
        for (Path child : listSortedChildren(root)) {
            String name = child.getFileName().toString();
            if (!Files.isDirectory(child) || name.startsWith(".") || SearchTool.SKIPPED_DIRECTORIES.contains(name)) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("package.json"))) {
                modules.add(name);
            } else if (Files.isRegularFile(child.resolve("frontend/package.json"))) {
                modules.add(name + "/frontend");
            }
        }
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
        String clean = normalizeModulePath(pattern);
        if (clean.isEmpty()) {
            return;
        }
        if (clean.endsWith("/*")) {
            String parentRel = clean.substring(0, clean.length() - 2);
            Path parent = root.resolve(parentRel).normalize();
            if (parent.startsWith(root) && Files.isDirectory(parent)) {
                for (Path child : listSortedChildren(parent)) {
                    String name = child.getFileName().toString();
                    if (Files.isDirectory(child) && !name.startsWith(".")
                        && !SearchTool.SKIPPED_DIRECTORIES.contains(name)) {
                        modules.add(parentRel + "/" + name);
                    }
                }
            }
            return;
        }
        if (!clean.contains("*")) {
            modules.add(clean);
        }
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
            if (Files.size(file) > MAX_MANIFEST_BYTES) {
                return "";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    static List<String> topSymbolNames(List<FileOutline.Symbol> symbols, int limit) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (FileOutline.Symbol sym : symbols) {
            if (sym.name() != null && !sym.name().isBlank()) {
                names.add(sym.name());
                if (names.size() >= limit) {
                    break;
                }
            }
        }
        return List.copyOf(names);
    }
}
