package com.pilot.core.tool.code;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.code.RepoArchitectureScanner.ArchSnapshot;
import com.pilot.core.tool.code.RepoArchitectureScanner.FrontendEntry;
import com.pilot.core.tool.code.RepoArchitectureScanner.RouteRecord;
import com.pilot.core.tool.code.RepoMapRanker.ScannedFile;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.FileNames;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Repo Map 工作区扫描器：按严格字典序收集源码文件、在多模块场景执行均衡配额分桶并汇总架构快照
 */
final class RepoMapWorkspaceScanner {

    private static final int MIN_MODULE_QUOTA = 120; // 多模块均衡扫描的每模块保底配额
    private static final int MAX_WALK_DEPTH = 16; // 最大目录递归深度
    private static final long MAX_FILE_BYTES = 256 * 1024; // 单文件体积上限

    /**
     * 候选待解析源码文件
     */
    @Getter
    private static class EligibleFile {

        private final Path file; // 文件路径
        private final BasicFileAttributes attrs; // 文件基础属性
        private final String display; // 相对展示路径
        private final String ext; // 文件扩展名

        private EligibleFile(Path file, BasicFileAttributes attrs, String display, String ext) {
            this.file = file;
            this.attrs = attrs;
            this.display = display;
            this.ext = ext;
        }
    }

    /**
     * 多模块单桶收集遍历上下文
     */
    @Getter
    private static class EligibleWalkSpec {

        private final Path rootDir; // 当前遍历桶根目录
        private final Set<Path> excludedSubdirs; // 归属其他模块桶而跳过的子目录集合
        private final FileOutline.GlobFilter globFilter; // 可选 glob 过滤器
        private final SensitiveFileGuard.WorkspaceGuard sensitiveGuard; // 敏感与忽略规则守卫
        private final List<EligibleFile> collected; // 当前桶收集结果
        private final AtomicBoolean capped; // 是否触发上限标记

        private EligibleWalkSpec(Path rootDir, Set<Path> excludedSubdirs, FileOutline.GlobFilter globFilter,
                                 SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<EligibleFile> collected,
                                 AtomicBoolean capped) {
            this.rootDir = rootDir;
            this.excludedSubdirs = excludedSubdirs;
            this.globFilter = globFilter;
            this.sensitiveGuard = sensitiveGuard;
            this.collected = collected;
            this.capped = capped;
        }
    }

    /**
     * 单次工作区扫描汇总结果
     */
    @Getter
    static class ScanOutcome {

        private final String error; // 参数或路径校验失败消息（正常为 null）
        private final List<ScannedFile> scanned; // 已解析文件列表
        private final ArchSnapshot architecture; // 多模块架构快照
        private final boolean capped; // 是否触发文件数上限

        private ScanOutcome(String error, List<ScannedFile> scanned, ArchSnapshot architecture, boolean capped) {
            this.error = error;
            this.scanned = scanned;
            this.architecture = architecture;
            this.capped = capped;
        }

        private static ScanOutcome fail(String error) {
            return new ScanOutcome(error, List.of(),
                    new ArchSnapshot(List.of(), List.of(), List.of(), List.of()), false);
        }
    }

    private RepoMapWorkspaceScanner() {
    }

    /** 扫描工作区源码文件并汇总架构快照：多模块全仓走分桶均衡配额，单模块或指定范围走顺序遍历 */
    static ScanOutcome scanWorkspace(PathValidator paths, RepoMapCache cache, int maxScanFiles,
                                     String scopePath, String glob) {
        List<Path> rootsToScan = new ArrayList<>();
        if (scopePath != null && !scopePath.isBlank()) {
            Path resolved;
            try {
                resolved = paths.resolve(scopePath);
            } catch (RuntimeException e) {
                return ScanOutcome.fail("ERROR: " + e.getMessage());
            }
            if (!Files.exists(resolved)) {
                return ScanOutcome.fail("ERROR: 路径不存在: " + scopePath);
            }
            rootsToScan.add(resolved);
        } else if (paths.scope() != null) {
            // 带 AgentScope 隔离时仅扫描主工作区根，杜绝穿透到 extraRoots
            rootsToScan.add(paths.root());
        } else {
            rootsToScan.addAll(paths.roots());
        }
        rootsToScan.sort(Comparator.comparing(p -> p.toAbsolutePath().normalize().toString().replace('\\', '/')));

        FileOutline.GlobFilter globFilter;
        try {
            globFilter = FileOutline.GlobFilter.compile(glob);
        } catch (IllegalArgumentException e) {
            return ScanOutcome.fail("ERROR: 无效的 glob 表达式: " + glob);
        }

        List<ScannedFile> scanned = new ArrayList<>();
        AtomicInteger scannedCount = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean();
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        Path moduleRoot = (scopePath == null || scopePath.isBlank()) ? paths.root()
                : (rootsToScan.size() == 1 && Files.isDirectory(rootsToScan.getFirst()) ? rootsToScan.getFirst() : null);
        List<String> modules = moduleRoot == null
                ? List.of()
                : RepoArchitectureScanner.discoverModules(moduleRoot, paths, sensitiveGuard);

        // 多模块根目录采用分桶均衡配额扫描，避免单个超大模块耗尽文件预算
        if ((scopePath == null || scopePath.isBlank()) && rootsToScan.size() == 1
                && Files.isDirectory(rootsToScan.getFirst()) && modules.size() >= 2) {
            scanBalancedByModules(paths, cache, maxScanFiles, rootsToScan.getFirst(), modules, globFilter,
                    sensitiveGuard, scanned, scannedCount, capped);
        } else {
            scanSequentially(paths, cache, maxScanFiles, rootsToScan, globFilter, sensitiveGuard,
                    scanned, scannedCount, capped);
        }

        ArchSnapshot arch = buildArchitectureSnapshot(paths, rootsToScan, scanned, modules, globFilter, sensitiveGuard);
        return new ScanOutcome(null, scanned, arch, capped.get());
    }

    /** 顺序扫描全部根目录（受最大文件数和 16 层深度限制） */
    private static void scanSequentially(PathValidator paths, RepoMapCache cache, int maxScanFiles,
                                         List<Path> rootsToScan, FileOutline.GlobFilter globFilter,
                                         SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<ScannedFile> scanned,
                                         AtomicInteger scannedCount, AtomicBoolean capped) {
        // 逐个根目录按字典序走完，单文件直接解析、目录跳过被屏蔽路径后递归
        RepoArchitectureScanner.WalkOptions walkOpts = new RepoArchitectureScanner.WalkOptions(
                paths, sensitiveGuard, maxScanFiles, MAX_WALK_DEPTH, 0L, scannedCount, capped);
        for (Path base : rootsToScan) {
            if (capped.get()) break;
            if (Files.isRegularFile(base)) {
                scanSingleRootFile(paths, cache, base, globFilter, sensitiveGuard, scanned, scannedCount);
                continue;
            }
            if (sensitiveGuard.isDirectoryBlocked(base)) continue;
            RepoArchitectureScanner.walkSortedDirectory(base, base, 0, walkOpts,
                    (child, attrs) -> scanFile(paths, cache, child, attrs, globFilter, sensitiveGuard,
                            scanned, scannedCount));
        }
    }

    private static void scanSingleRootFile(PathValidator paths, RepoMapCache cache, Path base,
                                           FileOutline.GlobFilter globFilter,
                                           SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                           List<ScannedFile> scanned, AtomicInteger scannedCount) {
        if (sensitiveGuard.isFileBlocked(base)) return;
        try {
            BasicFileAttributes attrs = Files.readAttributes(base, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            scanFile(paths, cache, base, attrs, globFilter, sensitiveGuard, scanned, scannedCount);
        } catch (IOException ignored) {
            // 跳过无法读取的文件
        }
    }

    /** 多模块均衡配额遍历：每模块先分保底配额，剩余名额按轮询补齐，避免单个超大子应用饿死兄弟应用 */
    private static void scanBalancedByModules(PathValidator paths, RepoMapCache cache, int maxScanFiles, Path root,
                                              List<String> modules, FileOutline.GlobFilter globFilter,
                                              SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                              List<ScannedFile> scanned, AtomicInteger scannedCount,
                                              AtomicBoolean capped) {
        // 1. 先按根目录 + 每个子模块分别收集候选文件桶（通过 allModulePaths 防止父桶重复扫进子模块）
        Map<String, Path> moduleDirs = new LinkedHashMap<>();
        for (String mod : modules) {
            Path dir = root.resolve(mod).normalize();
            if (dir.startsWith(root) && Files.isDirectory(dir) && !sensitiveGuard.isDirectoryBlocked(dir)) {
                moduleDirs.put(mod, dir);
            }
        }
        Set<Path> allModulePaths = new HashSet<>(moduleDirs.values());
        List<List<EligibleFile>> buckets = new ArrayList<>(moduleDirs.size() + 1);
        List<EligibleFile> rootBucket = collectEligibleFiles(
                paths, maxScanFiles, root, allModulePaths, globFilter, sensitiveGuard, capped);
        if (!rootBucket.isEmpty()) {
            buckets.add(rootBucket);
        }
        for (Path modDir : moduleDirs.values()) {
            List<EligibleFile> modBucket = collectEligibleFiles(
                    paths, maxScanFiles, modDir, allModulePaths, globFilter, sensitiveGuard, capped);
            if (!modBucket.isEmpty()) {
                buckets.add(modBucket);
            }
        }
        if (buckets.isEmpty()) {
            return;
        }

        // 2. 按均衡配额从各桶挑出最终文件列表后再统一走缓存解析
        List<EligibleFile> chosen = selectBalancedQuota(buckets, maxScanFiles, capped);
        for (EligibleFile item : chosen) {
            parseEligibleFile(cache, item, scanned, scannedCount);
        }
    }

    private static List<EligibleFile> collectEligibleFiles(PathValidator paths, int maxScanFiles, Path baseDir,
                                                           Set<Path> excludedSubdirs, FileOutline.GlobFilter globFilter,
                                                           SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                                           AtomicBoolean capped) {
        List<EligibleFile> collected = new ArrayList<>();
        walkEligibleDir(paths, maxScanFiles, baseDir, 0,
                new EligibleWalkSpec(baseDir, excludedSubdirs, globFilter, sensitiveGuard, collected, capped));
        return collected;
    }

    /** 字典序递归收集单个桶内的候选源码文件，跳过软链、嵌套子模块目录及超限部分 */
    private static void walkEligibleDir(PathValidator paths, int maxScanFiles, Path dir, int depth,
                                        EligibleWalkSpec spec) {
        if (depth > MAX_WALK_DEPTH || spec.getCollected().size() >= maxScanFiles) {
            if (spec.getCollected().size() >= maxScanFiles) {
                spec.getCapped().set(true);
            }
            return;
        }

        // 逐项读取 NOFOLLOW 属性：子目录交给 visitEligibleSubdir 过滤归属其他桶的模块，普通文件校验后入桶
        for (Path child : RepoArchitectureScanner.listSortedChildren(dir)) {
            if (spec.getCollected().size() >= maxScanFiles) {
                spec.getCapped().set(true);
                return;
            }
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ignored) {
                continue;
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                continue;
            }
            if (attrs.isDirectory()) {
                visitEligibleSubdir(paths, maxScanFiles, child, depth, spec);
                continue;
            }
            EligibleFile eligible = toEligibleFile(paths, child, attrs, spec.getGlobFilter(), spec.getSensitiveGuard());
            if (eligible != null) spec.getCollected().add(eligible);
        }
    }

    private static void visitEligibleSubdir(PathValidator paths, int maxScanFiles, Path child, int depth,
                                            EligibleWalkSpec spec) {
        if (!child.equals(spec.getRootDir()) && spec.getExcludedSubdirs().contains(child.normalize())) return;
        String name = child.getFileName().toString();
        if (SearchTool.SKIPPED_DIRECTORIES.contains(name) || name.startsWith(".")
                || !paths.allowsDirectory(child) || spec.getSensitiveGuard().isDirectoryBlocked(child)) {
            return;
        }
        walkEligibleDir(paths, maxScanFiles, child, depth + 1, spec);
    }

    /** 两阶段配额分配：先给每个桶拨保底名额，再逐轮轮询补齐剩余预算，任何桶未取完即标记 capped */
    private static List<EligibleFile> selectBalancedQuota(List<List<EligibleFile>> buckets, int budget,
                                                          AtomicBoolean capped) {
        // 1. 第一阶段：每个模块桶先拿 guaranteed 保底配额
        int count = buckets.size();
        int guaranteed = Math.max(1, Math.min(budget / count, Math.max(MIN_MODULE_QUOTA, budget / count)));
        int[] cursors = new int[count];
        List<EligibleFile> chosen = new ArrayList<>(Math.min(budget, count * guaranteed));
        for (int b = 0; b < count && chosen.size() < budget; b++) {
            List<EligibleFile> bucket = buckets.get(b);
            int take = Math.min(bucket.size(), Math.min(guaranteed, budget - chosen.size()));
            for (int i = 0; i < take; i++) {
                chosen.add(bucket.get(i));
            }
            cursors[b] = take;
        }

        // 2. 第二阶段：把小模块用剩的预算轮询分给大模块，最后检查是否有桶被截断
        boolean progressed = true;
        while (chosen.size() < budget && progressed) {
            progressed = takeRoundRobinStep(buckets, cursors, chosen, budget);
        }
        for (int b = 0; b < count; b++) {
            if (cursors[b] < buckets.get(b).size()) {
                capped.set(true);
                break;
            }
        }
        return chosen;
    }

    private static boolean takeRoundRobinStep(List<List<EligibleFile>> buckets, int[] cursors,
                                              List<EligibleFile> chosen, int budget) {
        boolean progressed = false;
        for (int b = 0; b < buckets.size() && chosen.size() < budget; b++) {
            List<EligibleFile> bucket = buckets.get(b);
            if (cursors[b] >= bucket.size()) continue;
            chosen.add(bucket.get(cursors[b]++));
            progressed = true;
        }
        return progressed;
    }

    /** 从全部已扫描的非测试源码里汇总应用入口、HTTP 路由和前端入口（HTML + 前端脚本） */
    private static ArchSnapshot buildArchitectureSnapshot(PathValidator paths, List<Path> rootsToScan,
                                                          List<ScannedFile> scanned, List<String> modules,
                                                          FileOutline.GlobFilter globFilter,
                                                          SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        // 先填 index.html 前端入口，再遍历非测试源码收集 ENTRYPOINT、路由与前端脚本核心符号
        TreeSet<String> entrypoints = new TreeSet<>();
        List<RouteRecord> routes = new ArrayList<>();
        TreeMap<String, List<String>> frontend = new TreeMap<>();
        seedFrontendHtmlEntries(paths, rootsToScan, modules, globFilter, sensitiveGuard, frontend);
        for (ScannedFile file : scanned) {
            if (RepoMapRanker.isTestPath(file.getDisplayPath())) {
                continue;
            }
            if (file.getRoles().contains(RouteExtractor.ArchRole.ENTRYPOINT)) {
                entrypoints.add(file.getDisplayPath());
            }
            for (RouteExtractor.RouteEndpoint route : file.getRoutes()) {
                routes.add(new RouteRecord(file.getDisplayPath(), route.getLine(), route.getHttpMethod(),
                        route.getPath(), route.getHandlerName()));
            }
            if (RepoArchitectureScanner.isFrontendScriptPath(file.getDisplayPath())) {
                frontend.put(file.getDisplayPath(), RepoMapRenderer.topSymbolNames(file.getSymbols(), 4));
            }
        }
        List<FrontendEntry> frontendEntries = new ArrayList<>(frontend.size());
        for (Map.Entry<String, List<String>> entry : frontend.entrySet()) {
            frontendEntries.add(new FrontendEntry(entry.getKey(), entry.getValue()));
        }
        return new ArchSnapshot(modules, List.copyOf(entrypoints), List.copyOf(routes), List.copyOf(frontendEntries));
    }

    private static void seedFrontendHtmlEntries(PathValidator paths, List<Path> rootsToScan, List<String> modules,
                                                FileOutline.GlobFilter globFilter,
                                                SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                                Map<String, List<String>> frontend) {
        if (globFilter != null) return;
        for (String html : RepoArchitectureScanner.discoverFrontendHtmlEntries(
                rootsToScan, modules, paths, sensitiveGuard)) {
            frontend.putIfAbsent(html, List.of());
        }
    }

    private static void scanFile(PathValidator paths, RepoMapCache cache, Path file, BasicFileAttributes attrs,
                                 FileOutline.GlobFilter globFilter, SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                 List<ScannedFile> scanned, AtomicInteger scannedCount) {
        EligibleFile eligible = toEligibleFile(paths, file, attrs, globFilter, sensitiveGuard);
        if (eligible != null) {
            parseEligibleFile(cache, eligible, scanned, scannedCount);
        }
    }

    /** 校验单个候选文件：拦截软链、超 256KB 文件、隐藏/压缩产物、敏感凭据及非代码扩展名 */
    private static EligibleFile toEligibleFile(PathValidator paths, Path file, BasicFileAttributes attrs,
                                               FileOutline.GlobFilter globFilter,
                                               SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        // 先过基础属性、路径权限、压缩产物与敏感文件守卫
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() > MAX_FILE_BYTES
                || !paths.allows(file)) {
            return null;
        }
        String fileName = file.getFileName().toString();
        if (fileName.startsWith(".") || isMinifiedArtifact(fileName)) {
            return null;
        }
        String display = paths.display(file).replace('\\', '/');
        if (sensitiveGuard.checkFile(display, file).blocked() || isSensitivePath(display)) {
            return null;
        }

        // 有 glob 就按 glob 筛，否则只收源码扩展名（排除 Markdown 文档）
        String ext = FileNames.extension(fileName);
        if (globFilter != null) {
            if (!globFilter.matches(display, fileName)) {
                return null;
            }
        } else if (!FileOutline.CODE_EXTENSIONS.contains(ext) || "md".equals(ext) || "markdown".equals(ext)) {
            return null;
        }
        return new EligibleFile(file, attrs, display, ext);
    }

    private static void parseEligibleFile(RepoMapCache cache, EligibleFile item, List<ScannedFile> scanned,
                                          AtomicInteger scannedCount) {
        scannedCount.incrementAndGet();
        RepoMapCache.ParsedFile parsed = cache.getOrParse(
                item.getFile(), item.getAttrs(), item.getExt(), MAX_FILE_BYTES, RepoMapIdentifierScanner::parseFile);
        if (parsed == null) {
            return;
        }
        scanned.add(new ScannedFile(item.getDisplay(), RepoMapRanker.directoryDepth(item.getDisplay()),
                parsed.getSymbols(), parsed.getIdentifiers(), parsed.getRoutes(), parsed.getRoles()));
    }

    private static boolean isMinifiedArtifact(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".min.js") || lower.endsWith(".min.css") || lower.endsWith(".map");
    }

    private static boolean isSensitivePath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String name = slash < 0 ? lower : lower.substring(slash + 1);
        return name.equals(".env") || name.startsWith(".env.") || name.endsWith(".pem") || name.endsWith(".key")
                || name.endsWith(".p12") || name.endsWith(".pfx") || name.endsWith(".jks") || name.equals("id_rsa")
                || name.equals("id_ed25519") || name.contains("credential") || name.contains("secret");
    }
}
