package com.pilot.core.tool.code;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * 多模块仓库架构扫描器：按确定性字典序发现多生态模块、前端页面入口并提供统一的有序目录遍历能力
 */
final class RepoArchitectureScanner {

    static final int MAX_FRONTEND = 10; // 前端入口最大展示条目数
    private static final int MAX_MODULES = 20; // 最多返回的模块数量
    private static final int MAX_HTML_SCAN_DEPTH = 6; // 前端 index.html 扫描最大深度
    private static final List<String> PRIORITY_MODULE_PREFIXES = List.of("apps/", "services/", "web/");
    private static final Set<String> FRONTEND_ENTRY_NAMES = Set.of(
            "index.html", "app.js", "app.ts", "app.tsx", "app.jsx", "app.vue", "main.js", "main.ts", "main.tsx",
            "main.jsx", "dashboard.js", "dashboard.ts", "dashboard.tsx", "api.js", "api.ts", "router.js", "router.ts",
            "routes.js", "routes.ts", "index.tsx", "index.jsx");
    private static final Set<String> FRONTEND_SCRIPT_EXTS = Set.of(
            "js", "ts", "tsx", "jsx", "mts", "cts", "vue", "html");
    private static final List<String> FRONTEND_DIR_MARKERS = List.of(
            "/static/", "/frontend/src/", "/web/src/", "/src/pages/", "/src/views/", "/templates/");

    /**
     * 汇总到架构快照中的单条 HTTP 路由记录
     */
    @Getter
    static class RouteRecord {

        private final String displayPath; // 所属文件相对路径
        private final int line; // 1-based 行号
        private final String httpMethod; // HTTP 方法
        private final String path; // 路由路径
        private final String handlerName; // 处理方法或函数名

        RouteRecord(String displayPath, int line, String httpMethod, String path, String handlerName) {
            this.displayPath = displayPath;
            this.line = line;
            this.httpMethod = httpMethod;
            this.path = path;
            this.handlerName = handlerName;
        }
    }

    /**
     * 前端入口文件及其核心符号摘要
     */
    @Getter
    static class FrontendEntry {

        private final String displayPath; // 前端文件相对路径
        private final List<String> topSymbols; // 前若干个核心导出/声明符号名

        FrontendEntry(String displayPath, List<String> topSymbols) {
            this.displayPath = displayPath;
            this.topSymbols = topSymbols;
        }
    }

    /**
     * 仓库级多模块架构快照（模块、应用入口、路由与前端入口）
     */
    @Getter
    static class ArchSnapshot {

        private final List<String> modules; // 子模块相对路径列表
        private final List<String> entrypoints; // 应用启动入口文件列表
        private final List<RouteRecord> routes; // HTTP 路由清单
        private final List<FrontendEntry> frontendEntries; // 前端入口清单

        ArchSnapshot(List<String> modules, List<String> entrypoints, List<RouteRecord> routes,
                     List<FrontendEntry> frontendEntries) {
            this.modules = modules;
            this.entrypoints = entrypoints;
            this.routes = routes;
            this.frontendEntries = frontendEntries;
        }

        boolean hasSignals() {
            return !modules.isEmpty() || !entrypoints.isEmpty() || !routes.isEmpty() || !frontendEntries.isEmpty();
        }
    }

    /**
     * 字典序目录遍历的边界、过滤与限流配置
     */
    @Getter
    static class WalkOptions {

        private final PathValidator paths; // 工作区路径权限校验器
        private final SensitiveFileGuard.WorkspaceGuard guard; // 敏感与忽略规则守卫
        private final int maxFiles; // 最多允许扫描的文件数
        private final int maxDepth; // 最大递归目录深度
        private final long deadlineNanos; // 截止时间纳秒（0 表示不限时）
        private final AtomicInteger scannedCount; // 已扫描文件计数器
        private final AtomicBoolean capped; // 是否触发限流或超时标记

        WalkOptions(PathValidator paths, SensitiveFileGuard.WorkspaceGuard guard, int maxFiles, int maxDepth,
                    long deadlineNanos, AtomicInteger scannedCount, AtomicBoolean capped) {
            this.paths = paths;
            this.guard = guard;
            this.maxFiles = maxFiles;
            this.maxDepth = maxDepth;
            this.deadlineNanos = deadlineNanos;
            this.scannedCount = scannedCount;
            this.capped = capped;
        }

        boolean reachedLimit() {
            if (scannedCount.get() >= maxFiles || (deadlineNanos > 0L && System.nanoTime() >= deadlineNanos)) {
                capped.set(true);
                return true;
            }
            return false;
        }
    }

    private RepoArchitectureScanner() {
    }

    /**
     * 按严格字典序发现根目录下可见的多生态子模块定义（受路径权限与敏感守卫约束）
     */
    static List<String> discoverModules(Path root, PathValidator paths, SensitiveFileGuard.WorkspaceGuard guard) {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }

        // 先收集所有构建清单声明的候选模块，再过滤掉不存在、越权或被敏感规则屏蔽的目录
        TreeSet<String> candidates = RepoArchitectureModuleDiscovery.discoverRawModules(root);
        List<String> valid = new ArrayList<>();
        for (String mod : candidates) {
            Path resolved = root.resolve(mod).normalize();
            if (resolved.startsWith(root) && Files.isDirectory(resolved) && paths.allowsDirectory(resolved)
                    && !guard.isDirectoryBlocked(resolved)) {
                valid.add(mod);
            }
        }

        // 模块超过 20 个时优先保留 apps/services/web 等核心业务目录，其余按字典序截断
        if (valid.size() > MAX_MODULES) {
            valid.sort(Comparator.comparingInt(RepoArchitectureScanner::modulePriority)
                    .thenComparing(String::compareTo));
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

    /**
     * 发现前端入口 HTML（如 static/index.html、public/index.html）；多模块场景按模块均衡配额发现
     */
    static List<String> discoverFrontendHtmlEntries(List<Path> rootsToScan, List<String> modules, PathValidator paths,
                                                    SensitiveFileGuard.WorkspaceGuard guard) {
        if (modules != null && modules.size() >= 2 && rootsToScan.size() == 1
                && Files.isDirectory(rootsToScan.getFirst())) {
            return discoverModuleFrontendHtmlEntries(rootsToScan.getFirst(), modules, paths, guard);
        }
        TreeSet<String> found = new TreeSet<>();
        for (Path base : rootsToScan) {
            if (Files.isDirectory(base) && !guard.isDirectoryBlocked(base)) {
                walkHtmlEntries(base, 0, paths, guard, found, MAX_FRONTEND * 2);
            }
        }
        return List.copyOf(found);
    }

    private static List<String> discoverModuleFrontendHtmlEntries(Path root, List<String> modules, PathValidator paths,
                                                                  SensitiveFileGuard.WorkspaceGuard guard) {
        TreeSet<String> found = new TreeSet<>();
        int perModLimit = Math.max(2, (MAX_FRONTEND * 2) / modules.size());
        for (String mod : modules) {
            Path modDir = root.resolve(mod).normalize();
            if (!modDir.startsWith(root) || !Files.isDirectory(modDir) || guard.isDirectoryBlocked(modDir)) continue;
            TreeSet<String> modFound = new TreeSet<>();
            walkHtmlEntries(modDir, 0, paths, guard, modFound, perModLimit);
            found.addAll(modFound);
        }
        return List.copyOf(found);
    }

    /**
     * 按严格文件名字典序递归遍历目录，统一供 RepoMapBuilder 与 FileOutline 复用
     */
    static void walkSortedDirectory(Path base, Path dir, int depth, WalkOptions opts,
                                    BiConsumer<Path, BasicFileAttributes> fileVisitor) {
        if (depth > opts.getMaxDepth() || opts.getCapped().get() || opts.reachedLimit()) return;

        // 逐个子项不跟随软链读取属性：普通文件直接回调，子目录通过跳过规则与权限校验后再递归
        for (Path child : listSortedChildren(dir)) {
            if (opts.reachedLimit()) return;
            BasicFileAttributes attrs = readNoFollowAttributes(child);
            if (attrs == null || attrs.isSymbolicLink() || attrs.isOther()) continue;
            if (!attrs.isDirectory()) {
                fileVisitor.accept(child, attrs);
                continue;
            }
            if (shouldVisitSubdir(base, child, opts)) {
                walkSortedDirectory(base, child, depth + 1, opts, fileVisitor);
            }
        }
    }

    /** 判断路径是不是前端入口脚本（排除测试文件，匹配典型前端目录或 App/main/router 等入口文件名） */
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

    static List<Path> listSortedChildren(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException ignored) {
            return List.of();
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
                && opts.getPaths().allowsDirectory(child) && !opts.getGuard().isDirectoryBlocked(child);
    }

    private static boolean hasFrontendDirectoryMarker(String lowerPath) {
        for (String marker : FRONTEND_DIR_MARKERS) {
            if (lowerPath.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 递归查找不超过 6 层的 index.html 入口页面，跳过软链、隐藏项和构建/依赖目录 */
    private static void walkHtmlEntries(Path dir, int depth, PathValidator paths,
                                        SensitiveFileGuard.WorkspaceGuard guard, Set<String> found, int maxEntries) {
        if (depth > MAX_HTML_SCAN_DEPTH || found.size() >= maxEntries) return;

        // 按字典序遍历子项，目录向下递归，命中允许读取的 index.html 即登记相对路径
        for (Path child : listSortedChildren(dir)) {
            if (found.size() >= maxEntries) return;
            String name = child.getFileName().toString();
            if (Files.isSymbolicLink(child) || name.startsWith(".")) continue;
            if (Files.isDirectory(child)) {
                visitHtmlSubdir(child, name, depth, paths, guard, found, maxEntries);
                continue;
            }
            if (!"index.html".equalsIgnoreCase(name) || !Files.isRegularFile(child) || !paths.allows(child)) continue;
            String display = paths.display(child).replace('\\', '/');
            if (!guard.checkFile(display, child).blocked()) found.add(display);
        }
    }

    private static void visitHtmlSubdir(Path child, String name, int depth, PathValidator paths,
                                        SensitiveFileGuard.WorkspaceGuard guard, Set<String> found, int maxEntries) {
        if (SearchTool.SKIPPED_DIRECTORIES.contains(name) || !paths.allowsDirectory(child)
                || guard.isDirectoryBlocked(child)) {
            return;
        }
        walkHtmlEntries(child, depth + 1, paths, guard, found, maxEntries);
    }
}
