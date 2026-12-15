package com.pilot.server.ide;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;
import com.pilot.server.ide.WorkspaceSymbolCache.Snapshot;

/**
 * IDE 智能代码引擎：提供 JetBrains 风格 Search Everywhere、文件结构大纲、LSP+符号索引双引擎跳转定义/查找引用，
 * 以及基于 {@link LocalCodeChecker} 的结构化代码诊断。
 */
@Service
public class IdeIntelligenceService implements AutoCloseable {
    private static final int DEFAULT_SEARCH_LIMIT = 40;
    private static final int MAX_SEARCH_LIMIT = 200;
    private static final int MAX_NAV_RESULTS = 200;
    private static final int MAX_REF_SCAN_FILES = 4_000;
    private static final long REF_TIME_BUDGET_NANOS = 3_000_000_000L;
    private static final int MAX_PREVIEW_CHARS = 160;
    private static final Set<String> TYPE_KINDS =
        Set.of("class", "interface", "record", "enum", "struct", "trait", "type");
    private static final List<Pattern> DIAG_CODE_PATTERNS =
        List.of(Pattern.compile("\\b(TS\\d{3,5})\\b"), Pattern.compile("\\[(E\\d{4})]"),
            Pattern.compile("^([A-Z]{1,4}\\d{3,4})\\b"), Pattern.compile("\\((report[A-Za-z0-9_]+)\\)\\s*$"));

    private final MultiLanguageSymbolExtractor symbolExtractor;
    private final WorkspaceSymbolCache symbolCache;
    private final LspNavigationBridge lspBridge;
    private final Function<Path, LocalCodeChecker> checkerFactory;

    @Autowired
    public IdeIntelligenceService(LspPool lspPool) {
        this(new LspNavigationBridge(Objects.requireNonNull(lspPool, "lspPool must not be null"), false),
            LocalCodeChecker::installed);
    }

    public IdeIntelligenceService() {
        this(new LspNavigationBridge(new LspPool(), true), LocalCodeChecker::installed);
    }

    IdeIntelligenceService(LspNavigationBridge lspBridge, Function<Path, LocalCodeChecker> checkerFactory) {
        this(lspBridge, checkerFactory, null);
    }

    IdeIntelligenceService(LspNavigationBridge lspBridge, Function<Path, LocalCodeChecker> checkerFactory,
        WorkspaceSymbolCache customCache) {
        this.symbolExtractor = new MultiLanguageSymbolExtractor();
        this.symbolCache = customCache != null ? customCache : new WorkspaceSymbolCache(symbolExtractor);
        this.lspBridge = Objects.requireNonNull(lspBridge, "lspBridge must not be null");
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

    /** JetBrains 风格 Search Everywhere：联合检索工作区文件与多语言符号，支持驼峰缩写与 {@code path:line} 跳转。 */
    public SearchEverywhereResponse searchEverywhere(Path workspace, String rawQuery, String rawScope, Integer limit) {
        PathValidator validator = new PathValidator(workspace);
        String scope = normalizeScope(rawScope);
        int effectiveLimit = limit == null ? DEFAULT_SEARCH_LIMIT : Math.clamp(limit, 1, MAX_SEARCH_LIMIT);
        FuzzyMatcher.ParsedQuery parsed = FuzzyMatcher.parseQuery(rawQuery);
        boolean includeFiles = "all".equals(scope) || "files".equals(scope);
        boolean includeSymbols = "all".equals(scope) || "symbols".equals(scope);

        Snapshot snapshot = symbolCache.snapshot(validator, includeSymbols);
        List<SearchItem> matches = new ArrayList<>();
        int jumpLine = parsed.line() == null ? 1 : parsed.line();
        int jumpCol = parsed.column() == null ? 1 : parsed.column();

        for (FileEntry file : snapshot.files()) {
            if (includeFiles) {
                int fileScore = FuzzyMatcher.scoreFile(parsed.query(), file.fileName(), file.path());
                if (fileScore > 0) {
                    matches.add(new SearchItem("file", file.fileName(), "file", file.path(), jumpLine, jumpCol,
                        jumpLine, file.parentDir(), "", fileScore));
                }
            }
            if (includeSymbols) {
                for (ExtractedSymbol sym : file.symbols()) {
                    int symScore =
                        FuzzyMatcher.scoreSymbol(parsed.query(), sym.name(), sym.containerName(), sym.kind());
                    if (symScore > 0) {
                        matches.add(new SearchItem("symbol", sym.name(), sym.kind(), sym.path(), sym.startLine(), 1,
                            sym.endLine(), sym.containerName(), sym.signature(), symScore));
                    }
                }
            }
        }

        matches.sort(Comparator.comparingInt(SearchItem::score).reversed()
            .thenComparing(item -> "file".equals(item.type()) ? 0 : 1).thenComparingInt(item -> item.name().length())
            .thenComparing(SearchItem::path, String.CASE_INSENSITIVE_ORDER).thenComparingInt(SearchItem::line));

        int total = matches.size();
        boolean truncated = total > effectiveLimit || snapshot.truncated();
        List<SearchItem> paged =
            total > effectiveLimit ? List.copyOf(matches.subList(0, effectiveLimit)) : List.copyOf(matches);
        return new SearchEverywhereResponse(parsed.query(), scope, parsed.line(), parsed.column(), total, truncated,
            paged);
    }

    /** 提取单个工作区源文件的有序符号大纲（复用按 mtime 失效的内存缓存）。 */
    public OutlineResponse outline(Path workspace, String relativePath) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveReadableFile(validator, relativePath);
        WorkspaceSymbolCache.OutlineResult cached = symbolCache.outlineForFile(validator, file);
        List<OutlineItem> items = cached.symbols().stream().map(sym -> new OutlineItem(sym.name(), sym.kind(),
            sym.startLine(), sym.endLine(), sym.signature(), sym.containerName())).toList();
        return new OutlineResponse(cached.path(), cached.language(), cached.lineCount(), items);
    }

    /** 双引擎跳转到定义：优先尝试工作区 LSP，若未安装或无结果则无缝降级到多语言符号表与局部声明回退。 */
    public NavigationResponse definition(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol) {
        return definition(workspace, relativePath, line, column, explicitSymbol, null);
    }

    /** 双引擎跳转到定义（支持传入未保存草稿 {@code contentOverride}，为 {@code null} 时读取磁盘文件）。 */
    public NavigationResponse definition(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol, String contentOverride) {
        NavTarget nav = prepareNavigation(workspace, relativePath, line, column, explicitSymbol, contentOverride);
        List<NavigationLocation> lspHits =
            lspBridge.definition(nav.validator(), nav.file(), line, nav.column(), contentOverride);
        if (!lspHits.isEmpty()) {
            return new NavigationResponse(nav.symbol(), "lsp", lspHits, lspHits.size() >= MAX_NAV_RESULTS);
        }
        if (nav.symbol().isEmpty()) {
            return new NavigationResponse("", "index", List.of(), false);
        }
        List<NavigationLocation> indexHits =
            findDefinitionsByIndex(nav.validator(), nav.file(), line, nav.symbol(), contentOverride);
        boolean truncated = indexHits.size() > MAX_NAV_RESULTS;
        List<NavigationLocation> limited = truncated ? List.copyOf(indexHits.subList(0, MAX_NAV_RESULTS)) : indexHits;
        return new NavigationResponse(nav.symbol(), "index", limited, truncated);
    }

    /** 双引擎查找全部引用：优先尝试工作区 LSP，若无可用服务器或无结果则无缝降级到精准词边界跨文件扫描。 */
    public NavigationResponse references(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol) {
        return references(workspace, relativePath, line, column, explicitSymbol, null);
    }

    /** 双引擎查找全部引用（支持传入未保存草稿 {@code contentOverride}，为 {@code null} 时读取磁盘文件）。 */
    public NavigationResponse references(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol, String contentOverride) {
        NavTarget nav = prepareNavigation(workspace, relativePath, line, column, explicitSymbol, contentOverride);
        List<NavigationLocation> lspHits =
            lspBridge.references(nav.validator(), nav.file(), line, nav.column(), contentOverride);
        if (!lspHits.isEmpty()) {
            return new NavigationResponse(nav.symbol(), "lsp", lspHits, lspHits.size() >= MAX_NAV_RESULTS);
        }
        if (nav.symbol().length() < 2 || !SourceLexHelper.isValidIdentifier(nav.symbol())) {
            return new NavigationResponse(nav.symbol(), "index", List.of(), false);
        }
        return findReferencesByIndex(nav.validator(), nav.file(), nav.symbol(), contentOverride);
    }

    private NavTarget prepareNavigation(Path workspace, String relativePath, int line, Integer column,
        String explicitSymbol, String contentOverride) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveReadableFile(validator, relativePath);
        Checks.isTrue(line >= 1, () -> new IllegalArgumentException("行号 line 必须是 >= 1 的整数"));
        String content = readContent(file, contentOverride);
        List<String> lines = content == null ? List.of() : SourceLexHelper.splitLines(content);
        String lineText = line <= lines.size() ? lines.get(line - 1) : "";
        if (explicitSymbol != null && !explicitSymbol.isBlank()) {
            String clean = explicitSymbol.strip();
            int col = column != null && column >= 1 ? column : findSymbolColumn(lineText, clean);
            return new NavTarget(validator, file, clean, col);
        }
        SourceLexHelper.IdentifierSpan span = SourceLexHelper.extractIdentifierAt(lineText, column);
        return span == null ? new NavTarget(validator, file, "", column == null ? 1 : Math.max(1, column))
            : new NavTarget(validator, file, span.name(), span.startColumn());
    }

    /** 执行工作区或指定文件的结构化实时诊断，供编辑器波浪线与底部 Problems 面板消费。 */
    public DiagnosticsResponse diagnostics(Path workspace, String relativePath) {
        PathValidator validator = new PathValidator(workspace);
        String normalizedPath = null;
        if (relativePath != null && !relativePath.isBlank()) {
            Path resolved = validator.resolve(normalizeIncomingPath(relativePath));
            rejectProtectedPilotPath(validator.root(), resolved);
            normalizedPath = validator.display(resolved).replace('\\', '/');
            if (".".equals(normalizedPath)) {
                normalizedPath = null;
            }
        }
        LocalCodeChecker checker = checkerFactory.apply(validator.root());
        LocalCodeChecker.StructuredResult result = checker.diagnoseStructured(normalizedPath);
        List<DiagnosticItem> items = new ArrayList<>(result.entries().size());
        int errors = 0;
        int warnings = 0;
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
        return new DiagnosticsResponse(List.copyOf(items), errors, warnings, result.checker(), result.available(),
            result.timedOut(), result.durationMs(), result.rawSummary());
    }

    /** 文件写入/创建/删除/重命名后立即令工作区目录快照失效，避免 Search Everywhere 读到陈旧列表。 */
    public void invalidateWorkspaceCache(Path workspace) {
        symbolCache.invalidate(workspace);
    }

    /** 供同包全文搜索与文件操作复用和失效工作区符号缓存。 */
    WorkspaceSymbolCache symbolCache() {
        return symbolCache;
    }

    LspPool lspPool() {
        return lspBridge.pool();
    }

    /** 供单测断言符号缓存命中与变更失效行为。 */
    long cacheParseCount(Path workspace) {
        return symbolCache.parseCount(workspace);
    }

    /** 供同包组件（如 {@link StackTraceAnalyzer}）复用工作区文件缓存列表。 */
    List<String> listWorkspaceFiles(PathValidator validator) {
        return symbolCache.listWorkspaceFiles(validator);
    }

    private List<NavigationLocation> findDefinitionsByIndex(PathValidator validator, Path sourceFile, int sourceLine,
        String symbol, String contentOverride) {
        String currentPath = validator.display(sourceFile).replace('\\', '/');
        String currentDir = parentDir(currentPath);
        boolean callerIsTest = isTestPath(currentPath);
        String sourceContent = readContent(sourceFile, contentOverride);
        Snapshot snapshot = symbolCache.snapshot(validator, true);

        String qualifiedContainer = "";
        String simpleName = symbol;
        int dot = symbol.lastIndexOf('.');
        if (dot > 0 && dot + 1 < symbol.length()) {
            qualifiedContainer = symbol.substring(0, dot);
            simpleName = symbol.substring(dot + 1);
        }

        List<RankedDefinition> ranked = new ArrayList<>();
        for (FileEntry entry : snapshot.files()) {
            for (ExtractedSymbol sym : entry.symbols()) {
                if (!matchesDefinitionSymbol(sym, simpleName, qualifiedContainer)) {
                    continue;
                }
                int priority = rankDefinition(sym, currentPath, currentDir, callerIsTest, sourceContent);
                ranked.add(new RankedDefinition(sym, priority));
            }
        }
        ranked.sort(Comparator.comparingInt(RankedDefinition::priority).reversed()
            .thenComparing(item -> item.symbol().path(), String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(item -> item.symbol().startLine()));

        if (!ranked.isEmpty()) {
            return buildDefinitionLocations(validator.root(), ranked, simpleName);
        }
        NavigationLocation localDecl = findLocalDeclaration(sourceContent, currentPath, sourceLine, simpleName);
        return localDecl == null ? List.of() : List.of(localDecl);
    }

    private List<NavigationLocation> buildDefinitionLocations(Path root, List<RankedDefinition> ranked,
        String simpleName) {
        Map<String, List<String>> fileLineCache = new LinkedHashMap<>();
        List<NavigationLocation> results = new ArrayList<>();
        for (RankedDefinition item : ranked) {
            ExtractedSymbol sym = item.symbol();
            List<String> lines = fileLineCache.computeIfAbsent(sym.path(), rel -> {
                String content =
                    SourceLexHelper.readUtf8Bounded(root.resolve(rel), WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
                return content == null ? List.of() : SourceLexHelper.splitLines(content);
            });
            String preview = sym.signature();
            int col = 1;
            if (sym.startLine() >= 1 && sym.startLine() <= lines.size()) {
                String rawLine = lines.get(sym.startLine() - 1);
                preview = Texts.oneLine(rawLine, MAX_PREVIEW_CHARS);
                col = findSymbolColumn(rawLine, simpleName);
            }
            results.add(new NavigationLocation(sym.path(), sym.startLine(), col, preview, sym.kind(), "index"));
        }
        return List.copyOf(results);
    }

    private NavigationLocation findLocalDeclaration(String content, String currentPath, int sourceLine, String symbol) {
        if (content == null) {
            return null;
        }
        List<String> lines = SourceLexHelper.splitLines(content);
        List<String> masked = SourceLexHelper.maskForExtension(FileNames.extension(currentPath), lines);
        String quoted = Pattern.quote(symbol);
        Pattern declPattern = Pattern.compile("(?:\\b(?:const|let|var|val|final|auto)\\s+|"
            + "[A-Za-z_][A-Za-z0-9_.<>\\[\\],? ]*\\s+)" + quoted + "\\s*(?:=|:|,|\\)|;)|\\b" + quoted + "\\s*:=");
        int maxLine = Math.min(sourceLine, masked.size());
        for (int i = maxLine - 1; i >= 0; i--) {
            Matcher matcher = declPattern.matcher(masked.get(i));
            if (matcher.find()) {
                int col = findSymbolColumn(lines.get(i), symbol);
                return new NavigationLocation(currentPath, i + 1, col, Texts.oneLine(lines.get(i), MAX_PREVIEW_CHARS),
                    "variable", "index");
            }
        }
        return null;
    }

    private NavigationResponse findReferencesByIndex(PathValidator validator, Path sourceFile, String symbol,
        String contentOverride) {
        String currentPath = validator.display(sourceFile).replace('\\', '/');
        Snapshot snapshot = symbolCache.snapshot(validator, true);
        Pattern wordPattern = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");

        List<NavigationLocation> hits = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        long deadline = System.nanoTime() + REF_TIME_BUDGET_NANOS;

        for (FileEntry entry : snapshot.files()) {
            if (scanned >= MAX_REF_SCAN_FILES || System.nanoTime() >= deadline || hits.size() >= MAX_NAV_RESULTS) {
                truncated = true;
                break;
            }
            if (entry.size() > WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES || isMinifiedAsset(entry.fileName())) {
                continue;
            }
            Path file = validator.root().resolve(entry.path());
            if (!symbolExtractor.supports(file)) {
                continue;
            }
            scanned++;
            boolean useDraft = contentOverride != null && entry.path().equals(currentPath);
            String content = useDraft ? contentOverride
                : SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
            if (content == null || !content.contains(symbol)) {
                continue;
            }
            Set<Integer> defLines = useDraft
                ? definitionLinesFor(symbolExtractor.extract(currentPath, SourceLexHelper.splitLines(content)), symbol)
                : definitionLinesFor(entry.symbols(), symbol);
            truncated |= collectFileReferences(entry.path(), content, wordPattern, defLines, hits);
        }

        hits.sort(Comparator.comparingInt(IdeIntelligenceService::referenceKindOrder)
            .thenComparing(loc -> loc.path().equals(currentPath) ? 0 : 1)
            .thenComparing(NavigationLocation::path, String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(NavigationLocation::line).thenComparingInt(NavigationLocation::column));

        return new NavigationResponse(symbol, "index", List.copyOf(hits), truncated);
    }

    private static boolean collectFileReferences(String path, String content, Pattern wordPattern,
        Set<Integer> defLines, List<NavigationLocation> out) {
        List<String> lines = SourceLexHelper.splitLines(content);
        List<String> masked = SourceLexHelper.maskForExtension(FileNames.extension(path), lines);
        for (int i = 0; i < masked.size(); i++) {
            String maskedLine = masked.get(i);
            if (maskedLine.isBlank()) {
                continue;
            }
            Matcher matcher = wordPattern.matcher(maskedLine);
            while (matcher.find()) {
                if (out.size() >= MAX_NAV_RESULTS) {
                    return true;
                }
                String rawLine = lines.get(i);
                out.add(
                    new NavigationLocation(path, i + 1, matcher.start() + 1, Texts.oneLine(rawLine, MAX_PREVIEW_CHARS),
                        classifyReferenceKind(i + 1, rawLine, defLines), "index"));
            }
        }
        return false;
    }

    private static String readContent(Path file, String contentOverride) {
        return contentOverride != null ? contentOverride
            : SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
    }

    private static Path resolveReadableFile(PathValidator validator, String relativePath) {
        Checks.isNotBlank(relativePath, () -> new IllegalArgumentException("缺少文件路径参数 path"));
        Path resolved = validator.resolve(normalizeIncomingPath(relativePath));
        rejectProtectedPilotPath(validator.root(), resolved);
        Checks.isTrue(Files.exists(resolved) && Files.isRegularFile(resolved),
            () -> new IllegalArgumentException("文件不存在或不是普通文件: " + relativePath));
        return resolved;
    }

    private static String normalizeIncomingPath(String rawPath) {
        return rawPath.strip().replace('\\', '/');
    }

    static void rejectProtectedPilotPath(Path root, Path target) {
        Checks.isTrue(target.startsWith(root), () -> new WorkspaceViolationException("路径超出工作区范围"));
        Path relative = root.relativize(target);
        for (int i = 0; i < relative.getNameCount(); i++) {
            Checks.isTrue(!".pilot".equalsIgnoreCase(relative.getName(i).toString()),
                () -> new WorkspaceViolationException("禁止访问 .pilot 内部数据目录"));
        }
    }

    private static boolean matchesDefinitionSymbol(ExtractedSymbol sym, String simpleName, String qualifiedContainer) {
        return sym.name().equals(simpleName)
            && (qualifiedContainer.isEmpty() || sym.containerName().equals(qualifiedContainer)
                || sym.containerName().endsWith("." + qualifiedContainer));
    }

    private static int rankDefinition(ExtractedSymbol sym, String currentPath, String currentDir, boolean callerIsTest,
        String sourceContent) {
        int score = 0;
        if (sym.path().equals(currentPath)) {
            score += 120;
        } else if (parentDir(sym.path()).equals(currentDir)) {
            score += 45;
        }
        if (sourceContent != null && !sym.path().equals(currentPath) && sourceContent.contains(sym.name())) {
            String stem = FileNames.stem(sym.path());
            if (!stem.isEmpty() && sourceContent.contains(stem)) {
                score += 30;
            }
        }
        boolean startsUpper = !sym.name().isEmpty() && Character.isUpperCase(sym.name().charAt(0));
        boolean isType = TYPE_KINDS.contains(sym.kind());
        if (startsUpper && isType) {
            score += 25;
        } else if (!startsUpper && !isType) {
            score += 20;
        }
        if (!callerIsTest && !isTestPath(sym.path()) && !"test".equals(sym.kind())) {
            score += 15;
        }
        return score;
    }

    private static Set<Integer> definitionLinesFor(List<ExtractedSymbol> symbols, String symbol) {
        return symbols.stream().filter(s -> s.name().equals(symbol)).map(ExtractedSymbol::startLine)
            .collect(Collectors.toSet());
    }

    private static String classifyReferenceKind(int lineNo, String rawLine, Set<Integer> defLines) {
        if (defLines.contains(lineNo)) {
            return "definition";
        }
        String trimmed = rawLine.stripLeading();
        if (trimmed.startsWith("import ") || trimmed.startsWith("from ") || trimmed.startsWith("use ")
            || trimmed.startsWith("#include")) {
            return "import";
        }
        return "reference";
    }

    private static int referenceKindOrder(NavigationLocation loc) {
        return switch (loc.kind()) {
            case "definition" -> 0;
            case "reference" -> 1;
            case "import" -> 2;
            default -> 3;
        };
    }

    private static int findSymbolColumn(String line, String symbol) {
        if (line == null || line.isEmpty() || symbol == null || symbol.isEmpty()) {
            return 1;
        }
        Pattern word = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
        Matcher matcher = word.matcher(line);
        if (matcher.find()) {
            return matcher.start() + 1;
        }
        int idx = line.indexOf(symbol);
        return idx >= 0 ? idx + 1 : 1;
    }

    private static String normalizeScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return "all";
        }
        String lower = rawScope.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("all".equals(lower) || "files".equals(lower) || "symbols".equals(lower),
            () -> new IllegalArgumentException("无效的 scope 参数：" + rawScope + "（仅支持 all / files / symbols）"));
        return lower;
    }

    private static String mapSeverity(LocalCodeChecker.Severity severity) {
        return severity == null ? "error" : severity.name().toLowerCase(Locale.ROOT);
    }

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

    private static String parentDir(String path) {
        int slash = path.lastIndexOf('/');
        return slash > 0 ? path.substring(0, slash) : "";
    }

    private static boolean isTestPath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.contains("/test/") || lower.contains("/__tests__/") || lower.endsWith("test.java")
            || lower.endsWith(".test.ts") || lower.endsWith(".test.tsx") || lower.endsWith(".spec.ts")
            || lower.endsWith("_test.go") || lower.startsWith("test_");
    }

    private static boolean isMinifiedAsset(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".min.js") || lower.endsWith(".min.css");
    }

    @PreDestroy
    @Override
    public void close() {
        symbolCache.close();
        lspBridge.close();
    }

    private record NavTarget(PathValidator validator, Path file, String symbol, int column) {
    }

    private record RankedDefinition(ExtractedSymbol symbol, int priority) {
    }
}
