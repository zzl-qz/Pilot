package com.pilot.core.tool.code;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.code.FileOutline.GlobFilter;
import com.pilot.core.tool.code.FileOutline.Symbol;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 跨文件符号定义与路由搜索引擎：复用单文件缓存执行有界目录遍历、相关度评分与结果格式化
 */
final class FileOutlineSearchEngine {

    static final int MAX_SCAN_FILES = 4_000; // 单次跨文件扫描最大文件数
    static final long SEARCH_TIME_BUDGET_NANOS = 3_000_000_000L; // 单次扫描时间预算（3 秒）
    private static final int MAX_SEARCH_RESULTS = 50; // 单次返回最多展示的命中条数

    /**
     * 规范化后的跨文件符号/路由查询条件
     */
    @Getter
    private static class QuerySpec {

        private final String needle; // 原始查询关键词
        private final String needleLower; // 小写化查询关键词
        private final String kindFilter; // 符号类型过滤（可为空串）
        private final GlobFilter globFilter; // 可选 glob 过滤器
        private final boolean exactFirst; // 是否按定义定位优先加权生产代码

        private QuerySpec(String needle, String needleLower, String kindFilter, GlobFilter globFilter,
                          boolean exactFirst) {
            this.needle = needle;
            this.needleLower = needleLower;
            this.kindFilter = kindFilter;
            this.globFilter = globFilter;
            this.exactFirst = exactFirst;
        }
    }

    /**
     * 单条带相关度评分的符号或路由命中
     */
    @Getter
    private static class SearchHit {

        private final String path; // 相对文件路径
        private final int line; // 1-based 行号
        private final String kind; // 符号类型或 route
        private final String label; // 展示签名
        private final int score; // 综合匹配分

        private SearchHit(String path, int line, String kind, String label, int score) {
            this.path = path;
            this.line = line;
            this.kind = kind;
            this.label = label;
            this.score = score;
        }
    }

    private FileOutlineSearchEngine() {
    }

    static String runSymbolQuery(PathValidator paths, RepoMapCache cache, String query, String scopePath, String glob,
                                 String kindFilter, boolean exactFirst) {
        String normalizedKind = normalizeKindFilter(kindFilter);
        boolean listAllRoutes = "route".equals(normalizedKind) && (query == null || query.isBlank());
        if (!listAllRoutes && (query == null || query.isBlank())) {
            return "ERROR: 缺少参数 query";
        }
        String needle = query == null ? "" : query.strip();
        String needleLower = needle.toLowerCase(Locale.ROOT);

        List<Path> rootsToScan = new ArrayList<>();
        String rootError = resolveScanRoots(paths, scopePath, rootsToScan);
        if (rootError != null) {
            return rootError;
        }
        GlobFilter globFilter;
        try {
            globFilter = GlobFilter.compile(glob);
        } catch (IllegalArgumentException e) {
            return "ERROR: 无效的 glob 表达式: " + glob;
        }

        List<SearchHit> hits = new ArrayList<>();
        AtomicInteger scannedFiles = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean();
        long deadline = System.nanoTime() + SEARCH_TIME_BUDGET_NANOS;
        QuerySpec spec = new QuerySpec(needle, needleLower, normalizedKind, globFilter, exactFirst);
        walkFiles(paths, rootsToScan, scannedFiles, capped, deadline,
                file -> scanSingleFile(paths, cache, file, spec, hits, scannedFiles));

        if (hits.isEmpty()) {
            return "未找到匹配符号「" + needle + "」（已扫描 " + scannedFiles.get() + " 个文件"
                    + (capped.get() ? "，已达扫描上限，建议指定 path 或 glob 缩小范围" : "") + "）。";
        }
        hits.sort(Comparator.comparingInt(SearchHit::getScore).reversed()
                .thenComparing(SearchHit::getPath)
                .thenComparingInt(SearchHit::getLine));
        return formatSearchHits(needle, hits, scannedFiles.get(), capped.get(), exactFirst);
    }

    static String resolveScanRoots(PathValidator paths, String scopePath, List<Path> rootsOut) {
        if (scopePath != null && !scopePath.isBlank()) {
            Path resolved;
            try {
                resolved = paths.resolve(scopePath);
            } catch (RuntimeException e) {
                return "ERROR: " + e.getMessage();
            }
            if (!Files.exists(resolved)) {
                return "ERROR: 路径不存在: " + scopePath;
            }
            rootsOut.add(resolved);
            return null;
        }
        if (paths.scope() != null) {
            // 带 AgentScope 隔离时仅扫描主工作区根，避免穿透 extraRoots
            rootsOut.add(paths.root());
        } else {
            rootsOut.addAll(paths.roots());
        }
        return null;
    }

    static void walkFiles(PathValidator paths, List<Path> rootsToScan, AtomicInteger scannedFiles,
                          AtomicBoolean capped, long deadline, Consumer<Path> fileConsumer) {
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        rootsToScan.sort(Comparator.comparing(p -> p.toAbsolutePath().normalize().toString().replace('\\', '/')));
        RepoArchitectureScanner.WalkOptions opts = new RepoArchitectureScanner.WalkOptions(
                paths, sensitiveGuard, MAX_SCAN_FILES, Integer.MAX_VALUE, deadline, scannedFiles, capped);
        for (Path base : rootsToScan) {
            if (capped.get()) {
                break;
            }
            if (Files.isRegularFile(base)) {
                acceptAllowedFile(paths, sensitiveGuard, base, fileConsumer);
                continue;
            }
            if (sensitiveGuard.isDirectoryBlocked(base)) continue;
            RepoArchitectureScanner.walkSortedDirectory(base, base, 0, opts, (child, attrs) -> {
                if (attrs.isRegularFile() && attrs.size() <= FileOutline.MAX_SCAN_FILE_BYTES && paths.allows(child)
                        && !sensitiveGuard.isFileBlocked(child)) {
                    fileConsumer.accept(child);
                }
            });
        }
    }

    private static void acceptAllowedFile(PathValidator paths, SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                          Path file, Consumer<Path> fileConsumer) {
        if (paths.allows(file) && !sensitiveGuard.isFileBlocked(file)) fileConsumer.accept(file);
    }

    static RepoMapCache.ParsedFile loadCachedParsed(RepoMapCache cache, Path file, String ext) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() > FileOutline.MAX_SCAN_FILE_BYTES) {
                return null;
            }
            return cache.getOrParse(file, attrs, ext, FileOutline.MAX_SCAN_FILE_BYTES, RepoMapBuilder::parseFile);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void scanSingleFile(PathValidator paths, RepoMapCache cache, Path file, QuerySpec spec,
                                       List<SearchHit> hits, AtomicInteger scannedFiles) {
        String display = paths.display(file).replace('\\', '/');
        String ext = FileNames.extension(display);
        if (spec.getGlobFilter() != null) {
            if (!spec.getGlobFilter().matches(display, file.getFileName().toString())) {
                return;
            }
        } else if (!FileOutline.CODE_EXTENSIONS.contains(ext)) {
            return;
        }
        scannedFiles.incrementAndGet();
        RepoMapCache.ParsedFile parsed = loadCachedParsed(cache, file, ext);
        if (parsed == null) {
            return;
        }
        int prodBonus = spec.isExactFirst() && !RepoMapBuilder.isTestPath(display) ? 12 : 0;
        collectRouteMatches(display, parsed.getRoutes(), spec, prodBonus, hits);
        if ("route".equals(spec.getKindFilter())) return;
        for (Symbol symbol : parsed.getSymbols()) {
            if (!matchesKind(symbol, spec.getKindFilter())) {
                continue;
            }
            int score = scoreMatch(symbol, spec.getNeedle(), spec.getNeedleLower());
            if (score > 0) {
                hits.add(new SearchHit(display, symbol.getLine(), symbol.getKind(), symbol.getLabel(),
                        score + prodBonus));
            }
        }
    }

    private static void collectRouteMatches(String display, List<RouteExtractor.RouteEndpoint> routes, QuerySpec spec,
                                            int prodBonus, List<SearchHit> hits) {
        if (!spec.getKindFilter().isEmpty() && !"route".equals(spec.getKindFilter())) return;
        for (RouteExtractor.RouteEndpoint route : routes) {
            int routeScore = scoreRouteMatch(route, spec.getNeedleLower());
            if (routeScore > 0) {
                hits.add(new SearchHit(display, route.getLine(), "route", route.displayLabel(),
                        routeScore + prodBonus));
            }
        }
    }

    private static String formatSearchHits(String needle, List<SearchHit> hits, int scannedFiles, boolean capped,
                                           boolean exactFirst) {
        boolean truncated = hits.size() > MAX_SEARCH_RESULTS;
        List<SearchHit> shown = truncated ? hits.subList(0, MAX_SEARCH_RESULTS) : hits;
        String title = exactFirst ? "定义查找「" : "符号搜索「";
        StringBuilder out = new StringBuilder();
        out.append(title).append(needle.isEmpty() ? "*" : needle).append("」（共命中 ").append(hits.size())
                .append(" 处，已扫描 ").append(scannedFiles).append(" 个文件");
        if (capped) {
            out.append("，已达扫描上限");
        }
        out.append("）：");
        for (SearchHit hit : shown) {
            out.append('\n').append(hit.getPath()).append(':').append(hit.getLine()).append(": [")
                    .append(hit.getKind()).append("] ").append(hit.getLabel());
        }
        if (truncated) {
            out.append("\n… 仅显示前 ").append(MAX_SEARCH_RESULTS).append(" 处最相关定义（其余 ")
                    .append(hits.size() - MAX_SEARCH_RESULTS).append(" 处已省略，可用 path/glob/kind 进一步过滤）");
        }
        return out.toString();
    }

    private static int scoreMatch(Symbol symbol, String needle, String needleLower) {
        String name = symbol.getName() == null ? "" : symbol.getName();
        String nameLower = name.toLowerCase(Locale.ROOT);
        int typeBonus = FileOutlineParser.isTypeKind(symbol.getKind()) ? 5 : 0;
        if (name.equals(needle)) {
            return 100 + typeBonus;
        }
        if (nameLower.equals(needleLower)) {
            return 90 + typeBonus;
        }
        if (nameLower.startsWith(needleLower)) {
            return 70 + typeBonus;
        }
        if (nameLower.contains(needleLower)) {
            return 50 + typeBonus;
        }
        if (symbol.getLabel().toLowerCase(Locale.ROOT).contains(needleLower)) {
            return 20 + typeBonus;
        }
        return 0;
    }

    private static int scoreRouteMatch(RouteExtractor.RouteEndpoint route, String needleLower) {
        if (needleLower.isEmpty()) {
            return 60;
        }
        String pathLower = route.getPath().toLowerCase(Locale.ROOT);
        String verbAndPath = (route.getHttpMethod() + " " + route.getPath()).toLowerCase(Locale.ROOT);
        String handlerLower = route.getHandlerName() == null ? "" : route.getHandlerName().toLowerCase(Locale.ROOT);
        if (pathLower.equals(needleLower) || verbAndPath.equals(needleLower)) {
            return 115;
        }
        if (pathLower.startsWith(needleLower) || verbAndPath.startsWith(needleLower)) {
            return 95;
        }
        if (pathLower.contains(needleLower) || verbAndPath.contains(needleLower)) {
            return 80;
        }
        if (!handlerLower.isEmpty() && handlerLower.equals(needleLower)) {
            return 85;
        }
        if (!handlerLower.isEmpty() && handlerLower.contains(needleLower)) {
            return 45;
        }
        return 0;
    }

    private static boolean matchesKind(Symbol symbol, String filter) {
        if (filter.isEmpty()) {
            return true;
        }
        String symbolKind = symbol.getKind();
        if (symbolKind.equals(filter)) {
            return true;
        }
        if ("export".equals(filter)) {
            String label = symbol.getLabel() == null ? "" : symbol.getLabel();
            return label.startsWith("export ") || label.startsWith("exports.") || label.startsWith("module.exports.");
        }
        if ("func".equals(filter) || "fn".equals(filter) || "def".equals(filter) || "function".equals(filter)
                || "method".equals(filter)) {
            return "function".equals(symbolKind) || "method".equals(symbolKind);
        }
        if ("type".equals(filter)) {
            return FileOutlineParser.isTypeKind(symbolKind);
        }
        return false;
    }

    private static String normalizeKindFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.strip().toLowerCase(Locale.ROOT);
    }
}
