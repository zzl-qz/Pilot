package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.TypeScriptSymbolExtractor;
import com.pilot.core.nativebridge.PilotNativeAst;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

/**
 * 纯本地、跨平台的文件结构大纲与跨文件符号定义搜索器：不依赖外部编译器/LSP，
 * 按扩展名抽取类型级与方法/函数级声明及精确行号。
 */
public final class FileOutline {
    public static final int MAX_SYMBOLS = 120;
    private static final int MAX_SEARCH_RESULTS = 50;
    private static final int MAX_REF_DEFINITIONS = 30;
    private static final int MAX_REF_TOTAL_LINES = 80;
    private static final int MAX_REF_LINES_PER_FILE = 6;
    private static final int MAX_REF_LINE_CHARS = 140;
    private static final int MAX_SCAN_FILES = 4000;
    private static final long SEARCH_TIME_BUDGET_NANOS = 3_000_000_000L;
    private static final long MAX_FILE_BYTES = 1024 * 1024;
    static final long MAX_SCAN_FILE_BYTES = 512 * 1024;
    private static final int MAX_SIGNATURE_CHARS = 120;
    private static final int MAX_REGEX_LINE_LENGTH = 1_024;
    private static final Pattern VALID_SYMBOL_NAME = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]{1,127}$");
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "else", "for", "while", "switch", "case", "catch",
        "try", "finally", "synchronized", "return", "throw", "new", "super", "this", "assert", "yield", "do", "await",
        "typeof", "delete", "void", "constructor", "import", "export", "from", "package");
    static final Set<String> CODE_EXTENSIONS =
        Set.of("java", "kt", "kts", "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs", "vue", "py", "pyi", "go",
            "rs", "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs", "rb", "php", "swift", "scala", "md", "markdown");
    private static final Pattern VUE_SCRIPT_OPEN = Pattern.compile("<script\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern VUE_SCRIPT_CLOSE = Pattern.compile("</script\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_ANNOTATION = Pattern.compile("^@[A-Za-z_][\\w$.]*+(?:\\([^)]*+\\))?\\s++");
    private static final Pattern C_FAMILY_TYPE = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|internal|static|sealed|abstract|partial|readonly|ref|unsafe|extern|typedef|template\\s*+<[^>]*+>)\\s++)*+(class|struct|interface|enum|record|namespace|union)\\s++([A-Za-z_][\\w:]*)");
    private static final Pattern C_FAMILY_FUNC = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|internal|static|virtual|override|abstract|sealed|async|inline|constexpr|extern|friend|explicit|unsafe|const|unsigned|signed|struct|typename)\\s++)*+(?:[A-Za-z_~][\\w:<>*&\\[\\],]*+\\s++)++([A-Za-z_~][\\w:~]*)\\s*+\\(([^;{}]*?)\\)\\s*+(?:const\\s*+)?(?:noexcept\\s*+)?(?:override\\s*+)?(?:final\\s*+)?(?:where\\s++[^{]++)?\\{");
    private static final Pattern JAVA_TYPE = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp)\\s++)*+(@?interface|class|record|enum)\\s++([A-Za-z_][\\w$]*)");
    private static final Pattern JAVA_METHOD = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|static|final|abstract|synchronized|default|native|strictfp)\\s++)*+(?:<[^>{};]++>\\s++)?(?:[\\w$.<>\\[\\],?@]++\\s++(?=[A-Za-z_]))*+([A-Za-z_][\\w$]*)\\s*+\\(([^;{}]*?)\\)\\s*+(?:throws\\s++[\\w$.,\\s]++)?(?:\\{|;)");
    private static final Pattern KT_DECL = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|internal|open|final|abstract|sealed|data|value|enum|inner|override|suspend|inline|operator|infix|tailrec|external|companion)\\s++)*+(class|interface|object|fun|typealias)\\s++(?:<[^>]++>\\s++)?([A-Za-z_][\\w$.<>]*)");
    private static final Pattern TS_TYPE = Pattern.compile(
        "^\\s*(?:export\\s++(?:default\\s++)?)?(?:declare\\s++)?(?:abstract\\s++)?(class|interface|enum|type|namespace)\\s++([A-Za-z_$][\\w$]*)");
    private static final Pattern TS_FUNCTION = Pattern.compile(
        "^\\s*(?:export\\s++(?:default\\s++)?)?(?:declare\\s++)?(?:async\\s++)?function\\s*+\\*?\\s*+([A-Za-z_$][\\w$]*)\\s*+(?:<[^>]++>)?\\s*+\\(");
    private static final Pattern TS_METHOD = Pattern.compile(
        "^\\s{2,}(?:(?:public|protected|private|static|readonly|abstract|override|async|get|set)\\s++)*+([A-Za-z_$#][\\w$]*)\\s*+(?:<[^>]++>)?\\s*+\\([^;]*?\\)\\s*+(?::\\s*+[^{;=]++)?\\{");
    private static final Pattern PYTHON_DECL = Pattern.compile("^(\\s*)(?:async\\s++)?(class|def)\\s++([A-Za-z_]\\w*)");
    private static final Pattern GO_TYPE = Pattern.compile("^\\s*type\\s++([A-Za-z_]\\w*)\\s++(struct|interface|\\S+)");
    private static final Pattern GO_FUNC =
        Pattern.compile("^\\s*func\\s++(?:\\(([^)]++)\\)\\s++)?([A-Za-z_]\\w*)\\s*+(?:\\[[^\\]]*+\\])?\\s*+\\(");
    private static final Pattern RUST_TYPE = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:unsafe\\s++)?(struct|enum|trait|impl|mod|type)\\s++([A-Za-z_][\\w:]*)");
    private static final Pattern RUST_FN = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:async\\s++)?(?:unsafe\\s++)?(?:const\\s++)?fn\\s++([A-Za-z_]\\w*)");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,3})\\s++(.+?)\\s*+#*$");
    private static final Pattern GENERIC_DECL = Pattern.compile(
        "^\\s*(?:public\\s++|private\\s++|protected\\s++|export\\s++)?(class|interface|enum|struct|trait|func|function|def|fn|type)\\s++([A-Za-z_][\\w$]*)");
    private final PathValidator paths;
    private final RepoMapCache cache;

    public FileOutline(PathValidator paths) {
        this(paths, RepoMapCache.shared());
    }

    FileOutline(PathValidator paths, RepoMapCache cache) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
    }

    public String outline(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "ERROR: 缺少参数 path";
        }
        Path file;
        try {
            file = paths.resolve(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        SensitiveFileGuard.Decision guardDecision =
            SensitiveFileGuard.forWorkspace(paths.root()).checkFile(rawPath, file);
        if (guardDecision.blocked()) {
            String display = paths.display(file);
            if (guardDecision.reason() == SensitiveFileGuard.BlockReason.WORKSPACE_IGNORE) {
                return "ERROR: 拒绝提取被忽略规则排除的文件大纲: " + display + "（命中 " + guardDecision.source() + "）";
            }
            return "ERROR: 拒绝提取敏感凭据或密钥文件大纲: " + display + "（受 SensitiveFileGuard 保护）";
        }
        if (!Files.exists(file)) {
            return "ERROR: 文件不存在: " + rawPath;
        }
        if (!Files.isRegularFile(file)) {
            return "ERROR: 不是普通文件: " + rawPath;
        }
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                return "ERROR: 文件超过 1 MB，无法提取大纲，请改用 search_text 或 read_file: " + rawPath;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return "ERROR: 二进制文件，无法提取大纲: " + rawPath;
            }
            String display = paths.display(file);
            String ext = FileNames.extension(display);
            String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\\R", -1);
            List<Symbol> symbols = extract(ext, lines);
            List<RouteExtractor.RouteEndpoint> routes = RouteExtractor.analyze(ext, lines, symbols).routes();
            List<Symbol> merged = mergeRouteAnnotations(symbols, routes);
            if (merged.isEmpty()) {
                return "未在 " + display + " 中提取到结构符号（文件共 " + lines.length + " 行），可直接用 read_file 或 search_text。";
            }
            boolean truncated = merged.size() > MAX_SYMBOLS;
            List<Symbol> shown = truncated ? merged.subList(0, MAX_SYMBOLS) : merged;
            StringBuilder out = new StringBuilder();
            out.append(display).append("（共 ").append(lines.length).append(" 行，提取 ").append(merged.size())
                .append(" 个符号）");
            for (Symbol symbol : shown) {
                out.append('\n');
                if (symbol.nested()) {
                    out.append("  ");
                }
                out.append('L').append(symbol.line()).append(": ").append(symbol.label());
            }
            if (truncated) {
                out.append("\n… 仅显示前 ").append(MAX_SYMBOLS).append(" 个符号（其余 ").append(merged.size() - MAX_SYMBOLS)
                    .append(" 个已省略）");
            }
            return out.toString();
        } catch (IOException e) {
            return "ERROR: 读取失败: " + e.getMessage();
        }
    }

    private static List<Symbol> mergeRouteAnnotations(List<Symbol> symbols, List<RouteExtractor.RouteEndpoint> routes) {
        if (routes.isEmpty()) {
            return symbols;
        }
        Map<Integer, String> routeTagByLine = new HashMap<>();
        for (RouteExtractor.RouteEndpoint route : routes) {
            routeTagByLine.putIfAbsent(route.line(), "[" + route.httpMethod() + " " + route.path() + "] ");
        }
        Set<Integer> symbolLines = new HashSet<>();
        List<Symbol> merged = new ArrayList<>(symbols.size() + routes.size());
        for (Symbol sym : symbols) {
            symbolLines.add(sym.line());
            String tag = routeTagByLine.get(sym.line());
            if (tag != null && !isTypeKind(sym.kind())) {
                merged.add(new Symbol(sym.line(), sym.name(), sym.kind(), tag + sym.label(), sym.nested()));
            } else {
                merged.add(sym);
            }
        }
        for (RouteExtractor.RouteEndpoint route : routes) {
            if (!symbolLines.contains(route.line())) {
                merged.add(new Symbol(route.line(), route.path(), "route", route.displayLabel(), false));
            }
        }
        merged.sort(Comparator.comparingInt(Symbol::line));
        return merged;
    }

    /** 跨文件符号定义精确查找（支持类/接口/record/方法/函数/导出符号及 HTTP 路由端点），优先返回精确命中与生产代码。 */
    public String findDefinition(String query, String scopePath, String glob, String kindFilter) {
        return runSymbolQuery(query, scopePath, glob, kindFilter, true);
    }

    /** 跨文件符号定义搜索：在工作区或指定子目录内按名称/类型/glob 检索类、接口、方法、函数、导出与 HTTP 路由定义。 */
    public String search(String query, String scopePath, String glob, String kindFilter) {
        return runSymbolQuery(query, scopePath, glob, kindFilter, false);
    }

    private String runSymbolQuery(String query, String scopePath, String glob, String kindFilter, boolean exactFirst) {
        String normalizedKind = normalizeKindFilter(kindFilter);
        boolean listAllRoutes = "route".equals(normalizedKind) && (query == null || query.isBlank());
        if (!listAllRoutes && (query == null || query.isBlank())) {
            return "ERROR: 缺少参数 query";
        }
        String needle = query == null ? "" : query.strip();
        String needleLower = needle.toLowerCase(Locale.ROOT);
        List<Path> rootsToScan = new ArrayList<>();
        String rootError = resolveScanRoots(scopePath, rootsToScan);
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
        walkFiles(rootsToScan, scannedFiles, capped, deadline, file -> scanSingleFile(file, spec, hits, scannedFiles));
        if (hits.isEmpty()) {
            return "未找到匹配符号「" + needle + "」（已扫描 " + scannedFiles.get() + " 个文件"
                + (capped.get() ? "，已达扫描上限，建议指定 path 或 glob 缩小范围" : "") + "）。";
        }
        hits.sort(Comparator.comparingInt(SearchHit::score).reversed().thenComparing(SearchHit::path)
            .thenComparingInt(SearchHit::line));
        return formatSearchHits(needle, hits, scannedFiles.get(), capped.get(), exactFirst);
    }

    private static String formatSearchHits(String needle, List<SearchHit> hits, int scannedFiles, boolean capped,
        boolean exactFirst) {
        boolean truncated = hits.size() > MAX_SEARCH_RESULTS;
        List<SearchHit> shown = truncated ? hits.subList(0, MAX_SEARCH_RESULTS) : hits;
        String title = exactFirst ? "定义查找「" : "符号搜索「";
        StringBuilder out = new StringBuilder();
        out.append(title).append(needle.isEmpty() ? "*" : needle).append("」（共命中 ").append(hits.size()).append(" 处，已扫描 ")
            .append(scannedFiles).append(" 个文件");
        if (capped) {
            out.append("，已达扫描上限");
        }
        out.append("）：");
        for (SearchHit hit : shown) {
            out.append('\n').append(hit.path()).append(':').append(hit.line()).append(": [").append(hit.kind())
                .append("] ").append(hit.label());
        }
        if (truncated) {
            out.append("\n… 仅显示前 ").append(MAX_SEARCH_RESULTS).append(" 处最相关定义（其余 ")
                .append(hits.size() - MAX_SEARCH_RESULTS).append(" 处已省略，可用 path/glob/kind 进一步过滤）");
        }
        return out.toString();
    }

    /** 跨文件符号引用与影响面分析：无外部 LSP 时列出符号的精确定义位置、全部引用文件与行号以及影响面统计。 */
    public String references(String symbolName, String scopePath, String glob) {
        return references(symbolName, scopePath, glob, null);
    }

    /** 可选复用 {@link CodeIndex} O(1) 倒排候选集跳过全盘遍历，输出格式与校验规则保持 100% 一致。 */
    String references(String symbolName, String scopePath, String glob, Collection<String> indexedCandidates) {
        if (symbolName == null || symbolName.isBlank()) {
            return "ERROR: 缺少参数 query（请提供要分析引用影响面的符号名）";
        }
        String symbol = symbolName.strip();
        if (symbol.length() < 2) {
            return "ERROR: 符号名至少需要 2 个字符，避免单字符噪声匹配: " + symbol;
        }
        if (!VALID_SYMBOL_NAME.matcher(symbol).matches()) {
            return "ERROR: 非法符号名「" + symbol + "」：请传入不含空格或标点的合法标识符（如 OrderService、createOrder）";
        }
        List<Path> rootsToScan = new ArrayList<>();
        String rootError = resolveScanRoots(scopePath, rootsToScan);
        if (rootError != null) {
            return rootError;
        }
        GlobFilter globFilter;
        try {
            globFilter = GlobFilter.compile(glob);
        } catch (IllegalArgumentException e) {
            return "ERROR: 无效的 glob 表达式: " + glob;
        }
        Pattern wordPattern = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
        List<DefinitionHit> definitions = new ArrayList<>();
        List<FileReferences> refFiles = new ArrayList<>();
        AtomicInteger scannedFiles = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean();
        if (indexedCandidates != null && !indexedCandidates.isEmpty() && globFilter == null
            && paths.roots().size() == 1) {
            scanIndexedCandidates(indexedCandidates, rootsToScan, symbol, wordPattern, definitions, refFiles,
                scannedFiles);
        } else {
            long deadline = System.nanoTime() + SEARCH_TIME_BUDGET_NANOS;
            walkFiles(rootsToScan, scannedFiles, capped, deadline, file -> scanReferencesInFile(file, symbol,
                wordPattern, globFilter, definitions, refFiles, scannedFiles));
        }
        return formatReferences(symbol, definitions, refFiles, scannedFiles.get(), capped.get());
    }

    private void scanIndexedCandidates(Collection<String> indexedCandidates, List<Path> rootsToScan, String symbol,
        Pattern wordPattern, List<DefinitionHit> definitions, List<FileReferences> refFiles,
        AtomicInteger scannedFiles) {
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        List<String> sorted = indexedCandidates.stream().filter(Objects::nonNull).distinct().sorted().toList();
        for (String rel : sorted) {
            Path file;
            try {
                file = paths.resolve(rel);
            } catch (RuntimeException e) {
                continue;
            }
            if (!isUnderAnyRoot(file, rootsToScan) || !paths.allows(file) || sensitiveGuard.isFileBlocked(file)) {
                continue;
            }
            try {
                BasicFileAttributes attrs =
                    Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile() || attrs.size() > MAX_SCAN_FILE_BYTES) {
                    continue;
                }
            } catch (IOException e) {
                continue;
            }
            scanReferencesInFile(file, symbol, wordPattern, null, definitions, refFiles, scannedFiles);
        }
    }

    private static boolean isUnderAnyRoot(Path file, List<Path> roots) {
        Path normalized = file.toAbsolutePath().normalize();
        for (Path root : roots) {
            if (normalized.startsWith(root.toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    private String resolveScanRoots(String scopePath, List<Path> rootsOut) {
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

    private void walkFiles(List<Path> rootsToScan, AtomicInteger scannedFiles, AtomicBoolean capped, long deadline,
        Consumer<Path> fileConsumer) {
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        rootsToScan.sort(Comparator.comparing(p -> p.toAbsolutePath().normalize().toString().replace('\\', '/')));
        RepoArchitectureScanner.WalkOptions opts = new RepoArchitectureScanner.WalkOptions(paths, sensitiveGuard,
            MAX_SCAN_FILES, Integer.MAX_VALUE, deadline, scannedFiles, capped);
        for (Path base : rootsToScan) {
            if (capped.get()) {
                break;
            }
            if (Files.isRegularFile(base)) {
                if (paths.allows(base) && !sensitiveGuard.isFileBlocked(base)) {
                    fileConsumer.accept(base);
                }
                continue;
            }
            if (sensitiveGuard.isDirectoryBlocked(base)) {
                continue;
            }
            RepoArchitectureScanner.walkSortedDirectory(base, base, 0, opts, (child, attrs) -> {
                if (attrs.isRegularFile() && attrs.size() <= MAX_SCAN_FILE_BYTES && paths.allows(child)
                    && !sensitiveGuard.isFileBlocked(child)) {
                    fileConsumer.accept(child);
                }
            });
        }
    }

    private void scanSingleFile(Path file, QuerySpec spec, List<SearchHit> hits, AtomicInteger scannedFiles) {
        String display = paths.display(file).replace('\\', '/');
        String ext = FileNames.extension(display);
        if (spec.globFilter() != null) {
            if (!spec.globFilter().matches(display, file.getFileName().toString())) {
                return;
            }
        } else if (!CODE_EXTENSIONS.contains(ext)) {
            return;
        }
        scannedFiles.incrementAndGet();
        RepoMapCache.ParsedFile parsed = loadCachedParsed(file, ext);
        if (parsed == null) {
            return;
        }
        int prodBonus = spec.exactFirst() && !RepoMapBuilder.isTestPath(display) ? 12 : 0;
        if (spec.kindFilter().isEmpty() || "route".equals(spec.kindFilter())) {
            for (RouteExtractor.RouteEndpoint route : parsed.routes()) {
                int routeScore = scoreRouteMatch(route, spec.needle(), spec.needleLower());
                if (routeScore > 0) {
                    hits.add(
                        new SearchHit(display, route.line(), "route", route.displayLabel(), routeScore + prodBonus));
                }
            }
        }
        if ("route".equals(spec.kindFilter())) {
            return;
        }
        for (Symbol symbol : parsed.symbols()) {
            if (!matchesKind(symbol, spec.kindFilter())) {
                continue;
            }
            int score = scoreMatch(symbol, spec.needle(), spec.needleLower());
            if (score > 0) {
                hits.add(new SearchHit(display, symbol.line(), symbol.kind(), symbol.label(), score + prodBonus));
            }
        }
    }

    private void scanReferencesInFile(Path file, String symbol, Pattern wordPattern, GlobFilter globFilter,
        List<DefinitionHit> definitions, List<FileReferences> refFiles, AtomicInteger scannedFiles) {
        String fileName = file.getFileName().toString();
        if (globFilter == null
            && (fileName.startsWith(".") || fileName.endsWith(".min.js") || fileName.endsWith(".min.css"))) {
            return;
        }
        String display = paths.display(file).replace('\\', '/');
        String ext = FileNames.extension(display);
        if (globFilter != null) {
            if (!globFilter.matches(display, fileName)) {
                return;
            }
        } else if (!CODE_EXTENSIONS.contains(ext) || "md".equals(ext) || "markdown".equals(ext)) {
            return;
        }
        scannedFiles.incrementAndGet();
        RepoMapCache.ParsedFile parsed = loadCachedParsed(file, ext);
        if (parsed == null) {
            return;
        }
        boolean hasExactDef = false;
        Set<Integer> defLines = new HashSet<>();
        for (Symbol extracted : parsed.symbols()) {
            if (matchesExactSymbolName(extracted.name(), symbol)) {
                definitions.add(new DefinitionHit(display, extracted.line(), extracted.kind(), extracted.label()));
                defLines.add(extracted.line());
                hasExactDef = true;
            }
        }
        if (!hasExactDef && RepoMapBuilder.canSkipReferenceScan(parsed, symbol)) {
            return;
        }
        String content = readUtf8TextFile(file);
        if (content == null || !content.contains(symbol)) {
            return;
        }
        String[] lines = content.split("\\R", -1);
        List<ReferenceLine> refs = collectReferenceLines(ext, lines, wordPattern, defLines);
        if (!refs.isEmpty()) {
            refFiles.add(new FileReferences(display, refs));
        }
    }

    private RepoMapCache.ParsedFile loadCachedParsed(Path file, String ext) {
        try {
            BasicFileAttributes attrs =
                Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() > MAX_SCAN_FILE_BYTES) {
                return null;
            }
            return cache.getOrParse(file, attrs, ext, MAX_SCAN_FILE_BYTES, RepoMapBuilder::parseFile);
        } catch (IOException ignored) {
            return null;
        }
    }

    /** 读取文件指定 (1-based line, 1-based char) 处光标所在的标识符，用于 LSP 预热期即时降级定位。 */
    static String identifierAt(Path file, int oneBasedLine, int oneBasedChar) {
        String content = readUtf8TextFile(file);
        if (content == null || oneBasedLine < 1 || oneBasedChar < 1) {
            return "";
        }
        String[] lines = content.split("\\R", -1);
        if (oneBasedLine > lines.length) {
            return "";
        }
        String line = lines[oneBasedLine - 1];
        if (line.isEmpty()) {
            return "";
        }
        int col = Math.min(oneBasedChar - 1, line.length() - 1);
        if (!isSymbolIdentChar(line.charAt(col)) && col > 0 && isSymbolIdentChar(line.charAt(col - 1))) {
            col--;
        }
        if (!isSymbolIdentChar(line.charAt(col))) {
            return "";
        }
        int start = col;
        while (start > 0 && isSymbolIdentChar(line.charAt(start - 1))) {
            start--;
        }
        int end = col + 1;
        while (end < line.length() && isSymbolIdentChar(line.charAt(end))) {
            end++;
        }
        String token = line.substring(start, end);
        return VALID_SYMBOL_NAME.matcher(token).matches() ? token : "";
    }

    private static boolean isSymbolIdentChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '$';
    }

    private static String readUtf8TextFile(Path file) {
        byte[] bytes;
        try {
            if (Files.size(file) > MAX_SCAN_FILE_BYTES) {
                return null;
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            return null;
        }
        if (Texts.isBinary(bytes)) {
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static boolean matchesExactSymbolName(String declName, String target) {
        if (declName == null || declName.isEmpty()) {
            return false;
        }
        if (declName.equals(target)) {
            return true;
        }
        int generic = declName.indexOf('<');
        String bare = generic >= 0 ? declName.substring(0, generic) : declName;
        return bare.equals(target) || bare.endsWith("::" + target) || bare.endsWith("." + target);
    }

    private static List<ReferenceLine> collectReferenceLines(String ext, String[] lines, Pattern wordPattern,
        Set<Integer> defLines) {
        List<ReferenceLine> hits = new ArrayList<>();
        String lang = "pyi".equals(ext) ? "py" : ext;
        List<String> masked = CodeIndex.stripCommentsAndStrings(Arrays.asList(lines), lang);
        for (int i = 0; i < lines.length; i++) {
            int lineNumber = i + 1;
            if (defLines.contains(lineNumber)) {
                continue;
            }
            String candidate = i < masked.size() ? masked.get(i) : "";
            if (!candidate.isBlank() && wordPattern.matcher(candidate).find()) {
                hits.add(new ReferenceLine(lineNumber, Texts.oneLine(lines[i].strip(), MAX_REF_LINE_CHARS)));
            }
        }
        return hits;
    }

    private static String formatReferences(String symbol, List<DefinitionHit> definitions,
        List<FileReferences> refFiles, int scannedFiles, boolean capped) {
        definitions.sort(Comparator.comparing(DefinitionHit::path).thenComparingInt(DefinitionHit::line));
        refFiles.sort(Comparator.comparingInt((FileReferences f) -> f.lines().size()).reversed()
            .thenComparing(FileReferences::path));
        int totalDefs = definitions.size();
        int totalRefs = 0;
        for (FileReferences fileRef : refFiles) {
            totalRefs += fileRef.lines().size();
        }
        int refFileCount = refFiles.size();
        StringBuilder out = new StringBuilder();
        out.append("符号 ").append(symbol).append(" 影响面：发现 ").append(totalDefs).append(" 处定义，").append(totalRefs)
            .append(" 处引用（跨 ").append(refFileCount).append(" 个文件），已扫描 ").append(scannedFiles).append(" 个文件");
        if (capped) {
            out.append("，已达扫描上限");
        }
        if (totalDefs == 0 && totalRefs == 0) {
            out.append(capped ? "，建议指定 path 或 glob 缩小范围。" : "。");
            return out.toString();
        }
        out.append("\n\n定义（").append(totalDefs).append(" 处）：");
        if (definitions.isEmpty()) {
            out.append("\n（未在扫描范围内提取到同名类型或函数定义）");
        } else {
            int defLimit = Math.min(totalDefs, MAX_REF_DEFINITIONS);
            for (int i = 0; i < defLimit; i++) {
                DefinitionHit def = definitions.get(i);
                out.append('\n').append(def.path()).append(':').append(def.line()).append(" [").append(def.kind())
                    .append("] ").append(def.label());
            }
            if (totalDefs > defLimit) {
                out.append("\n… 仅显示前 ").append(defLimit).append(" 处定义（其余 ").append(totalDefs - defLimit)
                    .append(" 处已省略）");
            }
        }
        out.append("\n\n引用分布（").append(totalRefs).append(" 处，跨 ").append(refFileCount).append(" 个文件）：");
        if (refFiles.isEmpty()) {
            out.append("\n（未在扫描范围内发现其他引用）");
            return out.toString();
        }
        int shownLines = 0;
        int omittedFiles = 0;
        int omittedLinesFromSkippedFiles = 0;
        for (FileReferences fileRef : refFiles) {
            int remaining = MAX_REF_TOTAL_LINES - shownLines;
            if (remaining <= 0) {
                omittedFiles++;
                omittedLinesFromSkippedFiles += fileRef.lines().size();
                continue;
            }
            List<ReferenceLine> lines = fileRef.lines();
            int showCount = Math.min(lines.size(), Math.min(MAX_REF_LINES_PER_FILE, remaining));
            out.append('\n').append(fileRef.path()).append("（").append(lines.size()).append(" 处）：");
            for (int i = 0; i < showCount; i++) {
                ReferenceLine ref = lines.get(i);
                out.append("\n  L").append(ref.line()).append(": ").append(ref.text());
            }
            shownLines += showCount;
            if (lines.size() > showCount) {
                out.append("\n  … 本文件其余 ").append(lines.size() - showCount).append(" 处引用已省略");
            }
        }
        if (omittedFiles > 0) {
            out.append("\n… 已达展示上限（").append(MAX_REF_TOTAL_LINES).append(" 条），其余 ").append(omittedFiles)
                .append(" 个文件共 ").append(omittedLinesFromSkippedFiles).append(" 处引用已省略（可传 path 或 glob 缩小范围）");
        }
        return out.toString();
    }

    private static int scoreMatch(Symbol symbol, String needle, String needleLower) {
        String name = symbol.name() == null ? "" : symbol.name();
        String nameLower = name.toLowerCase(Locale.ROOT);
        int typeBonus = isTypeKind(symbol.kind()) ? 5 : 0;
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
        if (symbol.label().toLowerCase(Locale.ROOT).contains(needleLower)) {
            return 20 + typeBonus;
        }
        return 0;
    }

    static boolean isTypeKind(String kind) {
        return "class".equals(kind) || "interface".equals(kind) || "record".equals(kind) || "enum".equals(kind)
            || "struct".equals(kind) || "trait".equals(kind) || "type".equals(kind);
    }

    private static String normalizeKindFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.strip().toLowerCase(Locale.ROOT);
    }

    private static int scoreRouteMatch(RouteExtractor.RouteEndpoint route, String needle, String needleLower) {
        if (needleLower.isEmpty()) {
            return 60;
        }
        String pathLower = route.path().toLowerCase(Locale.ROOT);
        String verbAndPath = (route.httpMethod() + " " + route.path()).toLowerCase(Locale.ROOT);
        String handlerLower = route.handlerName() == null ? "" : route.handlerName().toLowerCase(Locale.ROOT);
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
        String symbolKind = symbol.kind();
        if (symbolKind.equals(filter)) {
            return true;
        }
        if ("export".equals(filter)) {
            String label = symbol.label() == null ? "" : symbol.label();
            return label.startsWith("export ") || label.startsWith("exports.") || label.startsWith("module.exports.");
        }
        if ("func".equals(filter) || "fn".equals(filter) || "def".equals(filter) || "function".equals(filter)
            || "method".equals(filter)) {
            return "function".equals(symbolKind) || "method".equals(symbolKind);
        }
        if ("type".equals(filter)) {
            return isTypeKind(symbolKind);
        }
        return false;
    }

    static List<Symbol> extract(String ext, String[] lines) {
        if (ext == null || ext.isBlank() || lines == null || lines.length == 0) {
            return List.of();
        }
        String parseExt = "vue".equals(ext) ? "ts" : ext;
        String[] parseLines = "vue".equals(ext) ? extractVueScriptLines(lines) : lines;
        if ("vue".equals(ext) && isAllBlank(parseLines)) {
            return List.of();
        }
        var nativeAst = PilotNativeAst.extract(parseExt, String.join("\n", parseLines), false);
        if (nativeAst.isPresent()) {
            return mapNativeSymbols(nativeAst.get().symbols());
        }
        return extractFallback(parseExt, parseLines);
    }

    static List<Symbol> mapNativeSymbols(List<PilotNativeAst.SymbolInfo> infos) {
        List<Symbol> mapped = new ArrayList<>(infos.size());
        for (PilotNativeAst.SymbolInfo info : infos) {
            String kind = mapNativeKind(info.kind());
            String label = info.signature().isBlank() ? info.name() : clipSignature(info.signature());
            mapped.add(new Symbol(info.startLine(), info.name(), kind, label, info.nested()));
        }
        return mapped;
    }

    static List<Symbol> extractFallback(String ext, String[] lines) {
        if (ext == null || lines == null || lines.length == 0) {
            return List.of();
        }
        return switch (ext) {
            case "java" -> extractJava(lines);
            case "kt", "kts" -> extractKotlin(lines);
            case "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs" -> extractTypeScript(lines);
            case "vue" -> extractTypeScript(extractVueScriptLines(lines));
            case "py", "pyi" -> extractPython(lines);
            case "go" -> extractGo(lines);
            case "rs" -> extractRust(lines);
            case "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs" -> extractCFamily(lines);
            case "md", "markdown" -> extractMarkdown(lines);
            default -> extractGeneric(lines);
        };
    }

    /** 仅保留 Vue SFC 的 {@code <script>} 块代码并保留原 1-based 行号，块外位置填充空行。 */
    static String[] extractVueScriptLines(String[] lines) {
        String[] masked = new String[lines.length];
        boolean inScript = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!inScript) {
                Matcher open = VUE_SCRIPT_OPEN.matcher(line);
                if (!open.find() || open.group().endsWith("/>")) {
                    masked[i] = "";
                    continue;
                }
                String tail = line.substring(open.end());
                Matcher close = VUE_SCRIPT_CLOSE.matcher(tail);
                if (close.find()) {
                    masked[i] = tail.substring(0, close.start());
                } else {
                    masked[i] = tail;
                    inScript = true;
                }
            } else {
                Matcher close = VUE_SCRIPT_CLOSE.matcher(line);
                if (close.find()) {
                    masked[i] = line.substring(0, close.start());
                    inScript = false;
                } else {
                    masked[i] = line;
                }
            }
        }
        return masked;
    }

    private static boolean isAllBlank(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String mapNativeKind(String raw) {
        if (raw == null) {
            return "function";
        }
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "CLASS" -> "class";
            case "STRUCT" -> "struct";
            case "INTERFACE" -> "interface";
            case "TRAIT" -> "trait";
            case "MOD" -> "mod";
            case "RECORD" -> "record";
            case "ENUM" -> "enum";
            case "TYPE_ALIAS" -> "type";
            case "METHOD", "CONSTRUCTOR", "TEST" -> "method";
            default -> "function";
        };
    }

    private static List<Symbol> extractJava(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("import ") || trimmed.startsWith("package ")) {
                return;
            }
            String effective = stripLeadingAnnotations(trimmed);
            if (effective.isEmpty()) {
                return;
            }
            String effectiveLine = effective.equals(trimmed) ? raw : " ".repeat(leadingSpaces(raw)) + effective;
            Matcher typeMatch = JAVA_TYPE.matcher(effectiveLine);
            if (typeMatch.find()) {
                String kind = typeMatch.group(1).replace("@", "");
                String name = typeMatch.group(2);
                symbols.add(new Symbol(i + 1, name, kind, clipSignature(trimmed), leadingSpaces(raw) >= 4));
                return;
            }
            Symbol method = matchJavaMethod(lines, i, effectiveLine, effective, trimmed);
            if (method != null) {
                symbols.add(method);
            }
        });
        return symbols;
    }

    /** 剥离行首内联注解（如 {@code @Override public void run()}），纯注解行返回空串。 */
    private static String stripLeadingAnnotations(String trimmed) {
        String current = trimmed;
        while (current.startsWith("@") && !current.startsWith("@interface ")) {
            Matcher matcher = INLINE_ANNOTATION.matcher(current);
            if (!matcher.find()) {
                return "";
            }
            current = current.substring(matcher.end()).stripLeading();
        }
        return current;
    }

    /** 跳过 C 风格块注释、单行注释与空白行，向回调传递非注释代码行的索引与原文（超长压缩行自动跳过防止正则回溯）。 */
    static void scanCStyleLines(String[] lines, BiConsumer<Integer, String> visitor) {
        boolean inBlockComment = false;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > MAX_REGEX_LINE_LENGTH) {
                if (inBlockComment && raw.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }
            String trimmed = raw.strip();
            if (inBlockComment) {
                if (trimmed.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }
            if (trimmed.startsWith("/*")) {
                inBlockComment = !trimmed.contains("*/");
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                continue;
            }
            visitor.accept(i, raw);
        }
    }

    private static Symbol matchJavaMethod(String[] lines, int index, String raw, String trimmed, String displayLine) {
        // 方法签名里不会在 '(' 前出现 '='，排除字段初始化与 lambda 赋值
        int paren = trimmed.indexOf('(');
        int eq = trimmed.indexOf('=');
        if (paren < 0 || (eq >= 0 && eq < paren)) {
            return null;
        }
        String candidate = joinJavaSignature(lines, index, raw, trimmed);
        Matcher methodMatch = JAVA_METHOD.matcher(candidate);
        if (!methodMatch.find()) {
            return null;
        }
        String name = methodMatch.group(1);
        if (CONTROL_KEYWORDS.contains(name)) {
            return null;
        }
        // 排除普通语句调用：方法声明前必须有返回类型、修饰符，或是大写开头的构造器
        String beforeName = trimmed.substring(0, trimmed.indexOf(name)).strip();
        if ((beforeName.isEmpty() && !Character.isUpperCase(name.charAt(0))) || beforeName.endsWith(".")
            || beforeName.endsWith("->")) {
            return null;
        }
        String shown = displayLine.equals(trimmed) ? candidate.strip() : displayLine;
        return new Symbol(index + 1, name, "method", clipSignature(trimTrailingBrace(shown)), true);
    }

    private static String joinJavaSignature(String[] lines, int index, String raw, String trimmed) {
        if (trimmed.endsWith("{") || trimmed.endsWith(";")) {
            return raw;
        }
        // 多行方法签名把后续最多 2 行拼在一起识别 '{' 或 ';'
        StringBuilder joined = new StringBuilder(raw);
        for (int next = index + 1; next < Math.min(lines.length, index + 3); next++) {
            joined.append(' ').append(lines[next].strip());
            if (lines[next].contains("{") || lines[next].contains(";")) {
                break;
            }
        }
        return joined.toString();
    }

    private static List<Symbol> extractKotlin(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            Matcher matcher = KT_DECL.matcher(raw);
            if (matcher.find()) {
                String kw = matcher.group(1);
                String name = matcher.group(2);
                String kind = "fun".equals(kw) ? "function" : ("typealias".equals(kw) ? "type" : kw);
                boolean nested = "fun".equals(kw) && leadingSpaces(raw) >= 2;
                symbols.add(new Symbol(i + 1, name, kind, clipSignature(trimTrailingBrace(raw.strip())), nested));
            }
        });
        return symbols;
    }

    private static List<Symbol> extractTypeScript(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            Matcher typeMatch = TS_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                    clipSignature(trimTrailingBrace(trimmed)), false));
                return;
            }
            Matcher fnMatch = TS_FUNCTION.matcher(raw);
            if (fnMatch.find()) {
                symbols.add(new Symbol(i + 1, fnMatch.group(1), "function", clipSignature(trimTrailingBrace(trimmed)),
                    leadingSpaces(raw) >= 2));
                return;
            }
            String arrowOrExport = TypeScriptSymbolExtractor.matchConstOrCjsFunctionName(raw);
            if (arrowOrExport != null) {
                symbols.add(new Symbol(i + 1, arrowOrExport, "function", clipSignature(trimTrailingBrace(trimmed)),
                    leadingSpaces(raw) >= 2));
                return;
            }
            Matcher method = TS_METHOD.matcher(raw);
            if (method.find()) {
                String name = method.group(1);
                if (!CONTROL_KEYWORDS.contains(name)) {
                    symbols.add(new Symbol(i + 1, name, "method", clipSignature(trimTrailingBrace(trimmed)), true));
                }
            }
        });
        return symbols;
    }

    private static List<Symbol> extractPython(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        String tripleQuote = null;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > MAX_REGEX_LINE_LENGTH) {
                continue;
            }
            String trimmed = raw.strip();
            if (tripleQuote != null) {
                if (countTripleQuotes(trimmed, tripleQuote) % 2 == 1) {
                    tripleQuote = null;
                }
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String opened = openingTripleQuote(trimmed);
            if (opened != null) {
                if (countTripleQuotes(trimmed, opened) % 2 == 1) {
                    tripleQuote = opened;
                }
                continue;
            }
            Matcher matcher = PYTHON_DECL.matcher(raw);
            if (matcher.find()) {
                boolean nested = !matcher.group(1).isEmpty();
                String kind = "class".equals(matcher.group(2)) ? "class" : (nested ? "method" : "function");
                symbols.add(new Symbol(i + 1, matcher.group(3), kind, clipSignature(trimmed), nested));
            }
        }
        return symbols;
    }

    private static String openingTripleQuote(String trimmed) {
        String candidate = trimmed;
        if (candidate.length() >= 4 && "rRuUfFbB".indexOf(candidate.charAt(0)) >= 0) {
            candidate = candidate.substring(1);
        }
        if (candidate.startsWith("\"\"\"")) {
            return "\"\"\"";
        }
        if (candidate.startsWith("'''")) {
            return "'''";
        }
        return null;
    }

    private static int countTripleQuotes(String text, String quote) {
        int count = 0;
        int pos = 0;
        while ((pos = text.indexOf(quote, pos)) >= 0) {
            count++;
            pos += 3;
        }
        return count;
    }

    private static List<Symbol> extractGo(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            Matcher typeMatch = GO_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kind = "struct".equals(typeMatch.group(2)) || "interface".equals(typeMatch.group(2))
                    ? typeMatch.group(2) : "type";
                symbols.add(
                    new Symbol(i + 1, typeMatch.group(1), kind, clipSignature(trimTrailingBrace(raw.strip())), false));
                return;
            }
            Matcher fn = GO_FUNC.matcher(raw);
            if (fn.find()) {
                boolean method = fn.group(1) != null;
                symbols.add(new Symbol(i + 1, fn.group(2), method ? "method" : "function",
                    clipSignature(trimTrailingBrace(raw.strip())), method));
            }
        });
        return symbols;
    }

    private static List<Symbol> extractRust(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            Matcher typeMatch = RUST_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                    clipSignature(trimTrailingBrace(raw.strip())), false));
                return;
            }
            Matcher fnMatch = RUST_FN.matcher(raw);
            if (fnMatch.find()) {
                boolean nested = leadingSpaces(raw) >= 2;
                symbols.add(new Symbol(i + 1, fnMatch.group(1), nested ? "method" : "function",
                    clipSignature(trimTrailingBrace(raw.strip())), nested));
            }
        });
        return symbols;
    }

    private static List<Symbol> extractCFamily(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("#") || trimmed.startsWith("using ")) {
                return;
            }
            Matcher typeMatch = C_FAMILY_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kw = typeMatch.group(1);
                String kind = "union".equals(kw) ? "struct" : kw;
                symbols.add(new Symbol(i + 1, typeMatch.group(2), kind, clipSignature(trimTrailingBrace(trimmed)),
                    leadingSpaces(raw) >= 4));
                return;
            }
            int paren = trimmed.indexOf('(');
            int eq = trimmed.indexOf('=');
            if (paren < 0 || (eq >= 0 && eq < paren)) {
                return;
            }
            Matcher fnMatch = C_FAMILY_FUNC.matcher(raw);
            if (fnMatch.find()) {
                String name = fnMatch.group(1);
                String simple = name.contains("::") ? name.substring(name.lastIndexOf("::") + 2) : name;
                if (!CONTROL_KEYWORDS.contains(simple)) {
                    boolean nested = leadingSpaces(raw) >= 2 || name.contains("::");
                    symbols.add(new Symbol(i + 1, name, nested ? "method" : "function",
                        clipSignature(trimTrailingBrace(trimmed)), nested));
                }
            }
        });
        return symbols;
    }

    private static List<Symbol> extractMarkdown(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher heading = MD_HEADING.matcher(trimmed);
            if (heading.find()) {
                String title = heading.group(2);
                symbols.add(
                    new Symbol(i + 1, title, "heading", heading.group(1) + " " + title, heading.group(1).length() > 1));
            }
        }
        return symbols;
    }

    private static List<Symbol> extractGeneric(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            if (raw.stripLeading().startsWith("#")) {
                return;
            }
            Matcher matcher = GENERIC_DECL.matcher(raw);
            if (matcher.find()) {
                String kw = matcher.group(1);
                String kind = ("func".equals(kw) || "def".equals(kw) || "fn".equals(kw)) ? "function" : kw;
                symbols.add(
                    new Symbol(i + 1, matcher.group(2), kind, kw + " " + matcher.group(2), leadingSpaces(raw) >= 2));
            }
        });
        return symbols;
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length()) {
            char ch = line.charAt(count);
            if (ch == ' ') {
                count++;
            } else if (ch == '\t') {
                count += 4;
            } else {
                break;
            }
        }
        return count;
    }

    private static String trimTrailingBrace(String text) {
        String result = text;
        if (result.endsWith("{")) {
            result = result.substring(0, result.length() - 1).stripTrailing();
        }
        return result;
    }

    private static String clipSignature(String text) {
        return Texts.oneLine(text, MAX_SIGNATURE_CHARS);
    }

    record Symbol(int line, String name, String kind, String label, boolean nested) {
    }

    private record QuerySpec(String needle, String needleLower, String kindFilter, GlobFilter globFilter,
        boolean exactFirst) {
    }

    private record SearchHit(String path, int line, String kind, String label, int score) {
    }

    private record DefinitionHit(String path, int line, String kind, String label) {
    }

    private record ReferenceLine(int line, String text) {
    }

    private record FileReferences(String path, List<ReferenceLine> lines) {
    }

    record GlobFilter(PathMatcher fullMatcher, PathMatcher fileNameMatcher) {
        static GlobFilter compile(String rawGlob) {
            if (rawGlob == null || rawGlob.isBlank()) {
                return null;
            }
            String normalized = rawGlob.strip().replace('\\', '/');
            PathMatcher full = FileSystems.getDefault().getPathMatcher("glob:" + normalized);
            return new GlobFilter(full, normalized.contains("/") ? null : full);
        }

        boolean matches(String relativePath, String fileName) {
            String slashPath = relativePath.replace('\\', '/');
            if (fileNameMatcher != null && fileNameMatcher.matches(Path.of(fileName))) {
                return true;
            }
            return fullMatcher.matches(Path.of(slashPath));
        }
    }
}
