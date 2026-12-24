package com.pilot.server.ide;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.IdeIntelligenceIndexNavigator.NavTarget;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;
import com.pilot.server.ide.WorkspaceSymbolCache.Snapshot;

/**
 * IDE 智能代码引擎：提供 Search Everywhere、文件结构大纲、LSP+符号索引双引擎跳转定义/查找引用，
 * 以及基于 {@link LocalCodeChecker} 的结构化代码诊断；符号索引回退检索委托给 {@link IdeIntelligenceIndexNavigator}。
 */
@Service
public class IdeIntelligenceService implements AutoCloseable {

    private static final int DEFAULT_SEARCH_LIMIT = 40; // Search Everywhere 默认返回条数
    private static final int MAX_SEARCH_LIMIT = 200; // Search Everywhere 最大返回条数
    private static final List<Pattern> DIAG_CODE_PATTERNS =
        List.of(Pattern.compile("\\b(TS\\d{3,5})\\b"), Pattern.compile("\\[(E\\d{4})]"),
            Pattern.compile("^([A-Z]{1,4}\\d{3,4})\\b"), Pattern.compile("\\((report[A-Za-z0-9_]+)\\)\\s*$")); // 诊断错误码提取模式

    private final WorkspaceSymbolCache symbolCache; // 工作区目录与多语言符号缓存
    private final LspNavigationBridge lspBridge; // LSP 定义/引用查询桥接层
    private final IdeIntelligenceIndexNavigator indexNavigator; // 符号表定义与引用回退检索器
    private final Function<Path, LocalCodeChecker> checkerFactory; // 结构化代码检查器工厂

    @Autowired
    public IdeIntelligenceService(LspPool lspPool) {
        this(new LspNavigationBridge(Checks.isNotNull(lspPool, "lspPool 不能为空"), false), LocalCodeChecker::installed);
    }

    public IdeIntelligenceService() {
        this(new LspNavigationBridge(new LspPool(), true), LocalCodeChecker::installed);
    }

    IdeIntelligenceService(LspNavigationBridge lspBridge, Function<Path, LocalCodeChecker> checkerFactory) {
        this(lspBridge, checkerFactory, null);
    }

    IdeIntelligenceService(LspNavigationBridge lspBridge, Function<Path, LocalCodeChecker> checkerFactory,
        WorkspaceSymbolCache customCache) {
        MultiLanguageSymbolExtractor symbolExtractor = new MultiLanguageSymbolExtractor();
        this.symbolCache = customCache != null ? customCache : new WorkspaceSymbolCache(symbolExtractor);
        this.lspBridge = Checks.isNotNull(lspBridge, "lspBridge 不能为空");
        this.indexNavigator = new IdeIntelligenceIndexNavigator(symbolExtractor, this.symbolCache);
        this.checkerFactory = checkerFactory == null ? LocalCodeChecker::installed : checkerFactory;
    }

    public record SearchItem(String type, String name, String kind, String path, int line, int column, int endLine,
        String containerName, String signature, int score) {
    }

    public record SearchEverywhereResponse(String query, String scope, Integer targetLine, Integer targetColumn,
        int totalMatches, boolean truncated, List<SearchItem> items) {
    }

    public record OutlineItem(String name, String kind, int startLine, int endLine, String signature,
        String containerName) {
    }

    public record OutlineResponse(String path, String language, int lineCount, List<OutlineItem> symbols) {
    }

    public record NavigationLocation(String path, int line, int column, String preview, String kind, String engine) {
    }

    public record NavigationResponse(String symbol, String engine, List<NavigationLocation> locations,
        boolean truncated) {
    }

    public record DiagnosticItem(String path, int line, int column, String severity, String code, String message,
        String source, Integer endLine, Integer endColumn) {
        public DiagnosticItem(String path, int line, int column, String severity, String code, String message,
            String source) {
            this(path, line, column, severity, code, message, source, null, null);
        }
    }

    public record DiagnosticsResponse(List<DiagnosticItem> items, int errors, int warnings, String checker,
        boolean available, boolean timedOut, long durationMs, String rawSummary) {
    }

    /** 联合检索工作区文件与多语言符号，支持驼峰缩写与 path:line 跳转 */
    public SearchEverywhereResponse searchEverywhere(Path workspace, String rawQuery, String rawScope, Integer limit) {
        PathValidator validator = new PathValidator(workspace);
        String scope = normalizeScope(rawScope);
        int effectiveLimit = limit == null ? DEFAULT_SEARCH_LIMIT : Math.clamp(limit, 1, MAX_SEARCH_LIMIT);
        FuzzyMatcher.ParsedQuery parsed = FuzzyMatcher.parseQuery(rawQuery);
        boolean includeFiles = "all".equals(scope) || "files".equals(scope);
        boolean includeSymbols = "all".equals(scope) || "symbols".equals(scope);

        // 1. 拉取工作区快照并对文件与符号分别打分
        Snapshot snapshot = symbolCache.snapshot(validator, includeSymbols);
        List<SearchItem> matches = new ArrayList<>();
        int jumpLine = parsed.line() == null ? 1 : parsed.line();
        int jumpCol = parsed.column() == null ? 1 : parsed.column();

        for (FileEntry file : snapshot.files()) {
            appendFileMatch(includeFiles, parsed.query(), file, jumpLine, jumpCol, matches);
            appendSymbolMatches(includeSymbols, parsed.query(), file, matches);
        }

        // 2. 按分数、类型优先度、名称长度与路径稳定排序并截断分页
        matches.sort(Comparator.comparingInt(SearchItem::score).reversed()
            .thenComparing(item -> "file".equals(item.type()) ? 0 : 1).thenComparingInt(item -> item.name().length())
            .thenComparing(SearchItem::path, String.CASE_INSENSITIVE_ORDER).thenComparingInt(SearchItem::line));

        // 结果页没装下，或者前面的扫描没扫完，都要告诉用户列表不完整。
        int total = matches.size();
        boolean truncated = total > effectiveLimit || snapshot.truncated();
        List<SearchItem> paged =
            total > effectiveLimit ? List.copyOf(matches.subList(0, effectiveLimit)) : List.copyOf(matches);
        return new SearchEverywhereResponse(parsed.query(), scope, parsed.line(), parsed.column(), total, truncated,
            paged);
    }

    /** 提取单个工作区源文件的有序符号大纲（复用按 mtime 失效的内存缓存） */
    public OutlineResponse outline(Path workspace, String relativePath) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveReadableFile(validator, relativePath);
        WorkspaceSymbolCache.OutlineResult cached = symbolCache.outlineForFile(validator, file);
        List<OutlineItem> items = cached.symbols().stream().map(sym -> new OutlineItem(sym.name(), sym.kind(),
            sym.startLine(), sym.endLine(), sym.signature(), sym.containerName())).toList();
        return new OutlineResponse(cached.path(), cached.language(), cached.lineCount(), items);
    }

    /** 双引擎跳转到定义：优先尝试工作区 LSP，无结果时降级到符号表与局部声明回退 */
    public NavigationResponse definition(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol) {
        return definition(workspace, relativePath, line, column, explicitSymbol, null);
    }

    /** 双引擎跳转到定义（支持传入未保存草稿 contentOverride，为 null 时读取磁盘文件） */
    public NavigationResponse definition(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol, String contentOverride) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveReadableFile(validator, relativePath);
        NavTarget nav = indexNavigator.prepareNavigation(validator, file, line, column, explicitSymbol, contentOverride);

        // 1. 优先查询本机 LSP 服务器
        List<NavigationLocation> lspHits =
            lspBridge.definition(nav.getValidator(), nav.getFile(), line, nav.getColumn(), contentOverride);
        if (!lspHits.isEmpty()) {
            return new NavigationResponse(nav.getSymbol(), "lsp", lspHits,
                lspHits.size() >= IdeIntelligenceIndexNavigator.MAX_NAV_RESULTS);
        }
        if (nav.getSymbol().isEmpty()) {
            return new NavigationResponse("", "index", List.of(), false);
        }

        // 2. 降级到工作区多语言符号表与局部声明回退
        List<NavigationLocation> indexHits =
            indexNavigator.findDefinitions(nav.getValidator(), nav.getFile(), line, nav.getSymbol(), contentOverride);
        boolean truncated = indexHits.size() > IdeIntelligenceIndexNavigator.MAX_NAV_RESULTS;
        List<NavigationLocation> limited =
            truncated ? List.copyOf(indexHits.subList(0, IdeIntelligenceIndexNavigator.MAX_NAV_RESULTS)) : indexHits;
        return new NavigationResponse(nav.getSymbol(), "index", limited, truncated);
    }

    /** 双引擎查找全部引用：优先尝试工作区 LSP，无结果时降级到词边界跨文件扫描 */
    public NavigationResponse references(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol) {
        return references(workspace, relativePath, line, column, explicitSymbol, null);
    }

    /** 双引擎查找全部引用（支持传入未保存草稿 contentOverride，为 null 时读取磁盘文件） */
    public NavigationResponse references(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol, String contentOverride) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveReadableFile(validator, relativePath);
        NavTarget nav = indexNavigator.prepareNavigation(validator, file, line, column, explicitSymbol, contentOverride);

        // 1. 优先查询本机 LSP 服务器
        List<NavigationLocation> lspHits =
            lspBridge.references(nav.getValidator(), nav.getFile(), line, nav.getColumn(), contentOverride);
        if (!lspHits.isEmpty()) {
            return new NavigationResponse(nav.getSymbol(), "lsp", lspHits,
                lspHits.size() >= IdeIntelligenceIndexNavigator.MAX_NAV_RESULTS);
        }
        // 退到纯文本查找时，单个字母容易命中过多无关代码。
        if (nav.getSymbol().length() < 2 || !SourceLexHelper.isValidIdentifier(nav.getSymbol())) {
            return new NavigationResponse(nav.getSymbol(), "index", List.of(), false);
        }

        // 2. 降级到跨文件词边界扫描
        return indexNavigator.findReferences(nav.getValidator(), nav.getFile(), nav.getSymbol(), contentOverride);
    }

    /** 执行工作区或指定文件的结构化实时诊断，供编辑器波浪线与底部 Problems 面板消费 */
    public DiagnosticsResponse diagnostics(Path workspace, String relativePath) {
        PathValidator validator = new PathValidator(workspace);
        String normalizedPath = resolveDiagnosticTargetPath(validator, relativePath);
        LocalCodeChecker checker = checkerFactory.apply(validator.root());
        LocalCodeChecker.StructuredResult result = checker.diagnoseStructured(normalizedPath);
        List<DiagnosticItem> items = new ArrayList<>(result.entries().size());
        int errors = 0;
        int warnings = 0;
        // 按界面统一的严重程度计数，避免检查器对同类问题用了不同名字。
        for (LocalCodeChecker.DiagnosticEntry entry : result.entries()) {
            String severity = mapSeverity(entry.severity());
            if ("error".equals(severity)) {
                errors++;
            } else if ("warning".equals(severity)) {
                warnings++;
            }
            items.add(new DiagnosticItem(entry.path().replace('\\', '/'), Math.max(1, entry.line()),
                entry.column() > 0 ? entry.column() : 1, severity, extractDiagnosticCode(entry.message()),
                entry.message(), result.checker()));
        }
        // 没有报错也可能是检查器没装或执行超时，要把这些状态一并返回。
        return new DiagnosticsResponse(List.copyOf(items), errors, warnings, result.checker(), result.available(),
            result.timedOut(), result.durationMs(), result.rawSummary());
    }

    /** 文件写入/创建/删除/重命名后立即令工作区目录快照失效，避免 Search Everywhere 读到陈旧列表 */
    public void invalidateWorkspaceCache(Path workspace) {
        symbolCache.invalidate(workspace);
    }

    /** 供同包全文搜索与文件操作复用和失效工作区符号缓存 */
    WorkspaceSymbolCache symbolCache() {
        return symbolCache;
    }

    LspPool lspPool() {
        return lspBridge.pool();
    }

    /** 供单测断言符号缓存命中与变更失效行为 */
    long cacheParseCount(Path workspace) {
        return symbolCache.parseCount(workspace);
    }

    /** 供同包组件（如 {@link StackTraceAnalyzer}）复用工作区文件缓存列表 */
    List<String> listWorkspaceFiles(PathValidator validator) {
        return symbolCache.listWorkspaceFiles(validator);
    }

    /** 每一层目录都要查，子项目也可能有自己的 .pilot 数据。 */
    static void rejectProtectedPilotPath(Path root, Path target) {
        Checks.isTrue(target.startsWith(root), () -> new WorkspaceViolationException("路径超出工作区范围"));
        Path relative = root.relativize(target);
        for (int i = 0; i < relative.getNameCount(); i++) {
            Checks.isTrue(!".pilot".equalsIgnoreCase(relative.getName(i).toString()),
                () -> new WorkspaceViolationException("禁止访问 .pilot 内部数据目录"));
        }
    }

    /** 各检查器把诊断编号写在消息里的不同位置，提取不到就保留原消息。 */
    static String extractDiagnosticCode(String message) {
        if (message == null || message.isBlank()) {
            return "";
        }
        String trimmed = message.strip();
        for (Pattern pattern : DIAG_CODE_PATTERNS) {
            Matcher matcher = pattern.matcher(trimmed);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return "";
    }

    /** 文件命中后跳到用户在查询里附带的行列。 */
    private static void appendFileMatch(boolean includeFiles, String query, FileEntry file, int jumpLine, int jumpCol,
        List<SearchItem> matches) {
        if (!includeFiles) return;
        int fileScore = FuzzyMatcher.scoreFile(query, file.fileName(), file.path());
        if (fileScore <= 0) return;
        matches.add(new SearchItem("file", file.fileName(), "file", file.path(), jumpLine, jumpCol, jumpLine,
            file.parentDir(), "", fileScore));
    }

    /** 符号有自己的定义位置，不能套用文件搜索指定的跳转行。 */
    private static void appendSymbolMatches(boolean includeSymbols, String query, FileEntry file,
        List<SearchItem> matches) {
        if (!includeSymbols) return;
        for (ExtractedSymbol sym : file.symbols()) {
            int symScore = FuzzyMatcher.scoreSymbol(query, sym.name(), sym.containerName(), sym.kind());
            if (symScore <= 0) continue;
            matches.add(new SearchItem("symbol", sym.name(), sym.kind(), sym.path(), sym.startLine(), 1, sym.endLine(),
                sym.containerName(), sym.signature(), symScore));
        }
    }

    /** 没指定路径或直接选了工作区根目录，都按全项目检查。 */
    private static String resolveDiagnosticTargetPath(PathValidator validator, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return null;
        Path resolved = validator.resolve(normalizeIncomingPath(relativePath));
        rejectProtectedPilotPath(validator.root(), resolved);
        String normalized = validator.display(resolved).replace('\\', '/');
        return ".".equals(normalized) ? null : normalized;
    }

    /** 跳转前确认文件仍然存在，防止沿着已经过期的索引去读目录。 */
    private static Path resolveReadableFile(PathValidator validator, String relativePath) {
        Checks.isNotBlank(relativePath, "缺少文件路径参数 path");
        Path resolved = validator.resolve(normalizeIncomingPath(relativePath));
        rejectProtectedPilotPath(validator.root(), resolved);
        Checks.isTrue(Files.exists(resolved) && Files.isRegularFile(resolved), "文件不存在或不是普通文件: " + relativePath);
        return resolved;
    }

    private static String normalizeIncomingPath(String rawPath) {
        return rawPath.strip().replace('\\', '/');
    }

    private static String normalizeScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return "all";
        }
        String lower = rawScope.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("all".equals(lower) || "files".equals(lower) || "symbols".equals(lower),
            "无效的 scope 参数：" + rawScope + "（仅支持 all / files / symbols）");
        return lower;
    }

    private static String mapSeverity(LocalCodeChecker.Severity severity) {
        return severity == null ? "error" : severity.name().toLowerCase(Locale.ROOT);
    }

    @PreDestroy
    @Override
    public void close() {
        symbolCache.close();
        lspBridge.close();
    }
}
