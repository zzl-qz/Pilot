package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.IdeIntelligenceService.NavigationLocation;
import com.pilot.server.ide.IdeIntelligenceService.NavigationResponse;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;
import com.pilot.server.ide.WorkspaceSymbolCache.Snapshot;

import lombok.Getter;

/**
 * 符号索引导航协作者：在 LSP 不可用或无结果时，基于工作区符号缓存提供定义排序、局部声明回退与词边界跨文件引用扫描。
 */
class IdeIntelligenceIndexNavigator {

    static final int MAX_NAV_RESULTS = 200; // 单次跳转定义/查找引用返回上限

    private static final int MAX_REF_SCAN_FILES = 4_000; // 引用扫描最大文件数
    private static final long REF_TIME_BUDGET_NANOS = 3_000_000_000L; // 引用扫描时间预算（3s）
    private static final int MAX_PREVIEW_CHARS = 160; // 预览行截断长度
    private static final Set<String> TYPE_KINDS =
        Set.of("class", "interface", "record", "enum", "struct", "trait", "type"); // 类型符号集合

    private final MultiLanguageSymbolExtractor symbolExtractor; // 多语言符号提取器
    private final WorkspaceSymbolCache symbolCache; // 工作区符号快照缓存

    IdeIntelligenceIndexNavigator(MultiLanguageSymbolExtractor symbolExtractor, WorkspaceSymbolCache symbolCache) {
        this.symbolExtractor = Checks.isNotNull(symbolExtractor, "symbolExtractor 不能为空");
        this.symbolCache = Checks.isNotNull(symbolCache, "symbolCache 不能为空");
    }

    /** 解析光标处目标符号与 1-based 列号，支持传入未保存草稿内容 */
    NavTarget prepareNavigation(PathValidator validator, Path file, int line, Integer column, String explicitSymbol,
        String contentOverride) {
        Checks.isTrue(line >= 1, "行号 line 必须是 >= 1 的整数");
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

    /** 基于工作区符号表与局部声明回退查找定义位置 */
    List<NavigationLocation> findDefinitions(PathValidator validator, Path sourceFile, int sourceLine, String symbol,
        String contentOverride) {
        String currentPath = validator.display(sourceFile).replace('\\', '/');
        String currentDir = parentDir(currentPath);
        boolean callerIsTest = isTestPath(currentPath);
        String sourceContent = readContent(sourceFile, contentOverride);
        Snapshot snapshot = symbolCache.snapshot(validator, true);

        // 1. 拆分限定容器前缀与简单符号名
        String qualifiedContainer = "";
        String simpleName = symbol;
        int dot = symbol.lastIndexOf('.');
        if (dot > 0 && dot + 1 < symbol.length()) {
            qualifiedContainer = symbol.substring(0, dot);
            simpleName = symbol.substring(dot + 1);
        }

        // 2. 在工作区符号表中匹配候选定义并按相关性排序
        List<RankedDefinition> ranked = new ArrayList<>();
        for (FileEntry entry : snapshot.files()) {
            collectMatchingDefinitions(entry, simpleName, qualifiedContainer, currentPath, currentDir, callerIsTest,
                sourceContent, ranked);
        }
        ranked.sort(Comparator.comparingInt(RankedDefinition::getPriority).reversed()
            .thenComparing(item -> item.getSymbol().path(), String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(item -> item.getSymbol().startLine()));

        if (!ranked.isEmpty()) {
            return buildDefinitionLocations(validator.root(), ranked, simpleName);
        }

        // 3. 工作区符号表未命中时，回退扫描当前文件内的局部变量声明
        NavigationLocation localDecl = findLocalDeclaration(sourceContent, currentPath, sourceLine, simpleName);
        return localDecl == null ? List.of() : List.of(localDecl);
    }

    /** 基于屏蔽注释与字符串后的词边界跨文件扫描查找全部引用 */
    NavigationResponse findReferences(PathValidator validator, Path sourceFile, String symbol, String contentOverride) {
        String currentPath = validator.display(sourceFile).replace('\\', '/');
        Snapshot snapshot = symbolCache.snapshot(validator, true);
        Pattern wordPattern = wordBoundaryPattern(symbol);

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

        hits.sort(Comparator.comparingInt(IdeIntelligenceIndexNavigator::referenceKindOrder)
            .thenComparing(loc -> loc.path().equals(currentPath) ? 0 : 1)
            .thenComparing(NavigationLocation::path, String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(NavigationLocation::line).thenComparingInt(NavigationLocation::column));

        return new NavigationResponse(symbol, "index", List.copyOf(hits), truncated);
    }

    private List<NavigationLocation> buildDefinitionLocations(Path root, List<RankedDefinition> ranked,
        String simpleName) {
        Map<String, List<String>> fileLineCache = new LinkedHashMap<>();
        List<NavigationLocation> results = new ArrayList<>();
        for (RankedDefinition item : ranked) {
            ExtractedSymbol sym = item.getSymbol();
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

    private static void collectMatchingDefinitions(FileEntry entry, String simpleName, String qualifiedContainer,
        String currentPath, String currentDir, boolean callerIsTest, String sourceContent,
        List<RankedDefinition> ranked) {
        for (ExtractedSymbol sym : entry.symbols()) {
            if (!matchesDefinitionSymbol(sym, simpleName, qualifiedContainer)) continue;
            int priority = rankDefinition(sym, currentPath, currentDir, callerIsTest, sourceContent);
            ranked.add(new RankedDefinition(sym, priority));
        }
    }

    private static boolean collectFileReferences(String path, String content, Pattern wordPattern,
        Set<Integer> defLines, List<NavigationLocation> out) {
        List<String> lines = SourceLexHelper.splitLines(content);
        List<String> masked = SourceLexHelper.maskForExtension(FileNames.extension(path), lines);
        for (int i = 0; i < masked.size(); i++) {
            String maskedLine = masked.get(i);
            if (maskedLine.isBlank()) continue;
            if (collectLineReferences(path, i + 1, lines.get(i), maskedLine, wordPattern, defLines, out)) return true;
        }
        return false;
    }

    private static boolean collectLineReferences(String path, int lineNo, String rawLine, String maskedLine,
        Pattern wordPattern, Set<Integer> defLines, List<NavigationLocation> out) {
        Matcher matcher = wordPattern.matcher(maskedLine);
        while (matcher.find()) {
            if (out.size() >= MAX_NAV_RESULTS) return true;
            out.add(new NavigationLocation(path, lineNo, matcher.start() + 1, Texts.oneLine(rawLine, MAX_PREVIEW_CHARS),
                classifyReferenceKind(lineNo, rawLine, defLines), "index"));
        }
        return false;
    }

    private static String readContent(Path file, String contentOverride) {
        return contentOverride != null ? contentOverride
            : SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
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
        score += importedStemBonus(sym, currentPath, sourceContent);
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

    private static int importedStemBonus(ExtractedSymbol sym, String currentPath, String sourceContent) {
        if (sourceContent == null || sym.path().equals(currentPath) || !sourceContent.contains(sym.name())) return 0;
        String stem = FileNames.stem(sym.path());
        return !stem.isEmpty() && sourceContent.contains(stem) ? 30 : 0;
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

    private static Pattern wordBoundaryPattern(String symbol) {
        return Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
    }

    private static int findSymbolColumn(String line, String symbol) {
        if (line == null || line.isEmpty() || symbol == null || symbol.isEmpty()) {
            return 1;
        }
        Matcher matcher = wordBoundaryPattern(symbol).matcher(line);
        if (matcher.find()) {
            return matcher.start() + 1;
        }
        int idx = line.indexOf(symbol);
        return idx >= 0 ? idx + 1 : 1;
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

    @Getter
    static class NavTarget {
        private final PathValidator validator; // 工作区路径校验器
        private final Path file; // 目标源文件路径
        private final String symbol; // 解析出的目标符号名
        private final int column; // 1-based 光标列号

        NavTarget(PathValidator validator, Path file, String symbol, int column) {
            this.validator = validator;
            this.file = file;
            this.symbol = symbol;
            this.column = column;
        }
    }

    @Getter
    private static class RankedDefinition {
        private final ExtractedSymbol symbol; // 候选定义符号
        private final int priority; // 相关性排序权重

        RankedDefinition(ExtractedSymbol symbol, int priority) {
            this.symbol = symbol;
            this.priority = priority;
        }
    }
}
