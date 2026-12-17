package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

/**
 * 轻量本地 Repo Map 构建器：直接复用 {@link FileOutline} 多语言大纲抽取与 {@link RouteExtractor} 路由/架构识别能力，
 * 结合单文件 {@code (mtime, size, hash)} 增量缓存、严格字典序目录遍历与 O(N) 跨文件符号引用热度排序，
 * 在显式字符预算内输出 100% 确定性、缓存稳定的多模块仓库代码骨架图。
 */
public final class RepoMapBuilder {
    public static final int DEFAULT_MAX_CHARS = 3_600;
    public static final int COMPACT_MAX_CHARS = 2_200;
    public static final int MIN_MAX_CHARS = 500;
    public static final int MAX_MAX_CHARS = 16_000;

    private static final int MAX_SCAN_FILES = 2_000;
    private static final int MAX_WALK_DEPTH = 16;
    private static final long MAX_FILE_BYTES = 256 * 1024;
    private static final int MAX_IDENTIFIERS_PER_FILE = 1_500;
    private static final int MAX_DEF_FILES_FOR_REF = 5;
    private static final int MAX_SIGNATURE_CHARS = 80;
    private static final int TOP_RANK_CUTOFF = 12;
    private static final int TOP_FILE_MAX_SYMBOLS = 8;
    private static final int REGULAR_FILE_MAX_SYMBOLS = 4;
    private static final int HEADER_AND_FOOTER_RESERVE = 180;
    private static final int EMBEDDED_ARCH_MIN_BUDGET = 900;

    private static final Set<String> STOP_IDENTIFIERS =
        Set.of("abstract", "and", "any", "args", "array", "assert", "async", "await", "bool", "boolean", "break",
            "builder", "byte", "case", "catch", "char", "class", "config", "const", "continue", "count", "data", "def",
            "default", "defer", "delete", "dict", "double", "elif", "else", "end", "enum", "equals", "err", "error",
            "export", "extends", "extern", "false", "file", "final", "finally", "float", "for", "from", "func",
            "function", "get", "global", "goto", "hashcode", "impl", "implements", "import", "index", "info", "init",
            "int", "integer", "interface", "internal", "item", "items", "key", "keys", "length", "let", "line", "lines",
            "list", "long", "main", "map", "match", "mod", "module", "mut", "name", "namespace", "new", "nil", "none",
            "not", "null", "number", "object", "open", "operator", "optional", "out", "override", "package", "pass",
            "path", "private", "protected", "pub", "public", "raise", "readonly", "record", "ref", "result", "return",
            "run", "sealed", "self", "set", "short", "size", "start", "state", "static", "status", "str", "stream",
            "string", "struct", "super", "switch", "synchronized", "test", "text", "this", "throw", "throws",
            "tostring", "trait", "true", "try", "type", "typedef", "typeof", "undefined", "union", "unsafe", "use",
            "using", "val", "value", "values", "var", "virtual", "void", "volatile", "where", "while", "with", "yield");

    private final PathValidator paths;
    private final RepoMapCache cache;

    public RepoMapBuilder(PathValidator paths) {
        this(paths, RepoMapCache.shared());
    }

    RepoMapBuilder(PathValidator paths, RepoMapCache cache) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
    }

    /** 生成 100% 确定性、缓存稳定的紧凑多模块架构 Repo Map（默认 2200 字符，约 <700 tokens）。 */
    public String buildCompactMap() {
        return buildCompactMap(COMPACT_MAX_CHARS);
    }

    /** 生成指定字符预算内的紧凑多模块架构 Repo Map，输出按路径/路由严格排序以稳定 Prompt Cache 前缀。 */
    public String buildCompactMap(int maxChars) {
        int budget = maxChars <= 0 ? COMPACT_MAX_CHARS : Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, maxChars));
        ScanOutcome outcome = scanWorkspace("", "");
        if (outcome.error() != null) {
            return outcome.error();
        }
        if (outcome.scanned().isEmpty() && !outcome.architecture().hasSignals()) {
            return "";
        }
        List<RankedFile> ranked = rankFiles(outcome.scanned());
        return RepoArchitectureScanner.renderCompactMap(outcome.architecture(), ranked, outcome.scanned().size(),
            budget);
    }

    public String build(String scopePath, String glob, int maxChars) {
        int budget = maxChars <= 0 ? DEFAULT_MAX_CHARS : Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, maxChars));
        ScanOutcome outcome = scanWorkspace(scopePath, glob);
        if (outcome.error() != null) {
            return outcome.error();
        }
        if (outcome.scanned().isEmpty()) {
            return "未在目标范围内发现可提取骨架的源码文件" + (outcome.capped() ? "（已达扫描上限，请传 path 或 glob 缩小范围）" : "。");
        }

        List<RankedFile> ranked = rankFiles(outcome.scanned());
        if (ranked.isEmpty()) {
            return "已扫描 " + outcome.scanned().size() + " 个源码文件，但未提取到结构符号，请直接用 search_text 或 read_file。";
        }
        return renderMap(ranked, outcome.architecture(), outcome.scanned().size(), budget, outcome.capped());
    }

    private ScanOutcome scanWorkspace(String scopePath, String glob) {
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

        RepoArchitectureScanner.WalkOptions walkOpts = new RepoArchitectureScanner.WalkOptions(paths, sensitiveGuard,
            MAX_SCAN_FILES, MAX_WALK_DEPTH, 0L, scannedCount, capped);
        for (Path base : rootsToScan) {
            if (capped.get()) {
                break;
            }
            if (Files.isRegularFile(base)) {
                if (sensitiveGuard.isFileBlocked(base)) {
                    continue;
                }
                try {
                    BasicFileAttributes attrs =
                        Files.readAttributes(base, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    scanFile(base, attrs, globFilter, sensitiveGuard, scanned, scannedCount);
                } catch (IOException ignored) {
                    // 跳过无法读取的文件
                }
                continue;
            }
            if (sensitiveGuard.isDirectoryBlocked(base)) {
                continue;
            }
            RepoArchitectureScanner.walkSortedDirectory(base, base, 0, walkOpts,
                (child, attrs) -> scanFile(child, attrs, globFilter, sensitiveGuard, scanned, scannedCount));
        }

        RepoArchitectureScanner.ArchSnapshot arch =
            buildArchitectureSnapshot(rootsToScan, scanned, scopePath, globFilter, sensitiveGuard);
        return new ScanOutcome(null, scanned, arch, capped.get());
    }

    private RepoArchitectureScanner.ArchSnapshot buildArchitectureSnapshot(List<Path> rootsToScan,
        List<ScannedFile> scanned, String scopePath, FileOutline.GlobFilter globFilter,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Path moduleRoot = (scopePath == null || scopePath.isBlank()) ? paths.root()
            : (rootsToScan.size() == 1 && Files.isDirectory(rootsToScan.getFirst()) ? rootsToScan.getFirst() : null);
        List<String> modules =
            moduleRoot == null ? List.of() : RepoArchitectureScanner.discoverModules(moduleRoot, paths, sensitiveGuard);

        TreeSet<String> entrypoints = new TreeSet<>();
        List<RepoArchitectureScanner.RouteRecord> routes = new ArrayList<>();
        TreeMap<String, List<String>> frontend = new TreeMap<>();

        if (globFilter == null) {
            for (String html : RepoArchitectureScanner.discoverFrontendHtmlEntries(rootsToScan, paths,
                sensitiveGuard)) {
                frontend.putIfAbsent(html, List.of());
            }
        }
        for (ScannedFile file : scanned) {
            if (isTestPath(file.displayPath())) {
                continue;
            }
            if (file.roles().contains(RouteExtractor.ArchRole.ENTRYPOINT)) {
                entrypoints.add(file.displayPath());
            }
            for (RouteExtractor.RouteEndpoint route : file.routes()) {
                routes.add(new RepoArchitectureScanner.RouteRecord(file.displayPath(), route.line(), route.httpMethod(),
                    route.path(), route.handlerName()));
            }
            if (RepoArchitectureScanner.isFrontendScriptPath(file.displayPath())) {
                frontend.put(file.displayPath(), RepoArchitectureScanner.topSymbolNames(file.symbols(), 4));
            }
        }
        List<RepoArchitectureScanner.FrontendEntry> frontendEntries = new ArrayList<>(frontend.size());
        for (Map.Entry<String, List<String>> entry : frontend.entrySet()) {
            frontendEntries.add(new RepoArchitectureScanner.FrontendEntry(entry.getKey(), entry.getValue()));
        }
        return new RepoArchitectureScanner.ArchSnapshot(modules, List.copyOf(entrypoints), List.copyOf(routes),
            List.copyOf(frontendEntries));
    }

    private void scanFile(Path file, BasicFileAttributes attrs, FileOutline.GlobFilter globFilter,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<ScannedFile> scanned, AtomicInteger scannedCount) {
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() > MAX_FILE_BYTES
            || !paths.allows(file)) {
            return;
        }
        String fileName = file.getFileName().toString();
        if (fileName.startsWith(".") || isMinifiedArtifact(fileName)) {
            return;
        }
        String display = paths.display(file).replace('\\', '/');
        if (sensitiveGuard.checkFile(display, file).blocked() || isSensitivePath(display)) {
            return;
        }
        String ext = FileNames.extension(fileName);
        if (globFilter != null) {
            if (!globFilter.matches(display, fileName)) {
                return;
            }
        } else if (!FileOutline.CODE_EXTENSIONS.contains(ext) || "md".equals(ext) || "markdown".equals(ext)) {
            return;
        }
        scannedCount.incrementAndGet();
        RepoMapCache.ParsedFile parsed = cache.getOrParse(file, attrs, ext, MAX_FILE_BYTES, RepoMapBuilder::parseFile);
        if (parsed == null) {
            return;
        }
        scanned.add(new ScannedFile(display, directoryDepth(display), parsed.symbols(), parsed.identifiers(),
            parsed.routes(), parsed.roles()));
    }

    static RepoMapCache.ParsedContent parseFile(String ext, byte[] bytes) {
        String content = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = content.split("\\R", -1);
        List<FileOutline.Symbol> symbols = FileOutline.extract(ext, lines);
        Set<String> identifiers = extractIdentifiers(content, ext);
        RouteExtractor.FileArchitecture arch = RouteExtractor.analyze(ext, lines, symbols);
        return new RepoMapCache.ParsedContent(lines.length, symbols, identifiers, arch.routes(), arch.roles());
    }

    /** 基于缓存标识符集合判断是否可零读盘跳过引用扫描；短符号、停用词或达标识符上限时不跳过以保证 100% 召回。 */
    static boolean canSkipReferenceScan(RepoMapCache.ParsedFile parsed, String symbol) {
        if (parsed == null || symbol == null || symbol.length() < 3
            || STOP_IDENTIFIERS.contains(symbol.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (parsed.identifiers().size() >= MAX_IDENTIFIERS_PER_FILE) {
            return false;
        }
        return !parsed.identifiers().contains(symbol);
    }

    /** 单趟字符状态机抽取去重标识符集合，跳过注释与字符串字面量，防止 "\"src/**\"" / "\"https://...\"" 吞掉后续代码。 */
    static Set<String> extractIdentifiers(String content, String ext) {
        Set<String> ids = new HashSet<>();
        boolean hashComment = "py".equals(ext) || "rb".equals(ext);
        boolean rust = "rs".equals(ext);
        boolean go = "go".equals(ext);
        boolean backtickLiteral = go || "js".equals(ext) || "jsx".equals(ext) || "ts".equals(ext) || "tsx".equals(ext)
            || "mjs".equals(ext) || "cjs".equals(ext);
        int len = content.length();
        int i = 0;
        while (i < len && ids.size() < MAX_IDENTIFIERS_PER_FILE) {
            char c = content.charAt(i);
            if (hashComment && c == '#') {
                i = skipToEndOfLine(content, i + 1);
                continue;
            }
            if (!hashComment && c == '/' && i + 1 < len) {
                char next = content.charAt(i + 1);
                if (next == '/') {
                    i = skipToEndOfLine(content, i + 2);
                    continue;
                }
                if (next == '*') {
                    int end = content.indexOf("*/", i + 2);
                    i = end < 0 ? len : end + 2;
                    continue;
                }
            }
            if (c == '"') {
                if (i + 2 < len && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
                    i = skipTripleQuoted(content, i + 3, "\"\"\"");
                } else {
                    i = skipQuotedLine(content, i + 1, '"');
                }
                continue;
            }
            if (c == '\'') {
                if (hashComment && i + 2 < len && content.charAt(i + 1) == '\'' && content.charAt(i + 2) == '\'') {
                    i = skipTripleQuoted(content, i + 3, "'''");
                    continue;
                }
                if (!rust || isRustCharLiteral(content, i)) {
                    i = skipQuotedLine(content, i + 1, '\'');
                    continue;
                }
                i++;
                continue;
            }
            if (backtickLiteral && c == '`') {
                i = skipBacktickLiteral(content, i + 1, !go);
                continue;
            }
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < len && isIdentPart(content.charAt(i))) {
                    i++;
                }
                int tokenLen = i - start;
                if (tokenLen >= 3 && tokenLen <= 64) {
                    String token = content.substring(start, i);
                    if (!STOP_IDENTIFIERS.contains(token.toLowerCase(Locale.ROOT))) {
                        ids.add(token);
                    }
                }
                continue;
            }
            i++;
        }
        return ids;
    }

    private static int skipQuotedLine(String content, int from, char quote) {
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (c == quote) {
                return i + 1;
            }
            if (c == '\n' || c == '\r') {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int skipTripleQuoted(String content, int from, String delimiter) {
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (content.startsWith(delimiter, i)) {
                return i + 3;
            }
            i++;
        }
        return len;
    }

    private static int skipBacktickLiteral(String content, int from, boolean allowEscape) {
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (allowEscape && c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (c == '`') {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static boolean isRustCharLiteral(String content, int quoteIdx) {
        int len = content.length();
        if (quoteIdx + 2 < len && content.charAt(quoteIdx + 1) != '\\' && content.charAt(quoteIdx + 2) == '\'') {
            return true;
        }
        return quoteIdx + 1 < len && content.charAt(quoteIdx + 1) == '\\';
    }

    private static int skipToEndOfLine(String content, int from) {
        int nl = content.indexOf('\n', from);
        return nl < 0 ? content.length() : nl + 1;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static List<RankedFile> rankFiles(List<ScannedFile> files) {
        int n = files.size();
        Map<String, List<DefRef>> defIndex = new HashMap<>();
        int[] typeCounts = new int[n];
        int[][] symbolRefCounts = new int[n][];

        for (int fileIdx = 0; fileIdx < n; fileIdx++) {
            List<FileOutline.Symbol> symbols = files.get(fileIdx).symbols();
            symbolRefCounts[fileIdx] = new int[symbols.size()];
            Map<String, DefRef> perFileDefs = new HashMap<>();
            for (int symIdx = 0; symIdx < symbols.size(); symIdx++) {
                FileOutline.Symbol sym = symbols.get(symIdx);
                boolean isType = FileOutline.isTypeKind(sym.kind());
                if (isType) {
                    typeCounts[fileIdx]++;
                }
                String name = normalizeSymbolName(sym.name());
                if (name.length() < (isType ? 3 : 4)) {
                    continue;
                }
                if (STOP_IDENTIFIERS.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                double weight = isType ? 3.0 : (sym.nested() ? 0.75 : 1.5);
                DefRef existing = perFileDefs.get(name);
                if (existing == null || weight > existing.weight()) {
                    perFileDefs.put(name, new DefRef(fileIdx, symIdx, weight));
                }
            }
            for (Map.Entry<String, DefRef> entry : perFileDefs.entrySet()) {
                defIndex.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>(2)).add(entry.getValue());
            }
        }

        double[] rawRefScores = new double[n];
        int[] distinctReferrers = new int[n];
        int[] lastReferrer = new int[n];
        Arrays.fill(lastReferrer, -1);

        for (int f = 0; f < n; f++) {
            double callerWeight = isTestPath(files.get(f).displayPath()) ? 0.25 : 1.0;
            for (String token : files.get(f).identifiers()) {
                List<DefRef> defs = defIndex.get(token);
                if (defs == null || defs.size() > MAX_DEF_FILES_FOR_REF) {
                    continue;
                }
                for (DefRef def : defs) {
                    int target = def.fileIndex();
                    if (target == f) {
                        continue;
                    }
                    rawRefScores[target] += def.weight() * callerWeight;
                    symbolRefCounts[target][def.symbolIndex()]++;
                    if (lastReferrer[target] != f) {
                        lastReferrer[target] = f;
                        distinctReferrers[target]++;
                    }
                }
            }
        }

        List<RankedFile> ranked = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ScannedFile file = files.get(i);
            if (file.symbols().isEmpty()) {
                continue;
            }
            double archBonus = architectureBonus(file);
            double base = Math.log1p(rawRefScores[i]) * 10.0 + Math.min(distinctReferrers[i], 50) * 0.5
                + Math.min(typeCounts[i], 6) * 0.8 + Math.min(file.symbols().size(), 8) * 0.15 + archBonus;
            double score = base * pathRoleMultiplier(file.displayPath()) / (1.0 + 0.03 * file.depth());
            ranked.add(new RankedFile(file.displayPath(), file.symbols(), symbolRefCounts[i], score));
        }
        ranked.sort(Comparator.comparingDouble(RankedFile::score).reversed().thenComparing(RankedFile::displayPath));
        return ranked;
    }

    private static double architectureBonus(ScannedFile file) {
        if (isTestPath(file.displayPath())) {
            return 0.0;
        }
        double bonus = 0.0;
        if (file.roles().contains(RouteExtractor.ArchRole.CONTROLLER)) {
            bonus += 1.4;
        }
        if (file.roles().contains(RouteExtractor.ArchRole.ENTRYPOINT)) {
            bonus += 1.2;
        }
        if (file.roles().contains(RouteExtractor.ArchRole.SERVICE)) {
            bonus += 0.6;
        }
        return bonus;
    }

    private static String renderMap(List<RankedFile> ranked, RepoArchitectureScanner.ArchSnapshot arch,
        int totalScanned, int budget, boolean capped) {
        String archHeader = budget >= EMBEDDED_ARCH_MIN_BUDGET
            ? RepoArchitectureScanner.renderEmbeddedHeader(arch, Math.min(900, budget / 3)) : "";
        int bodyLimit = Math.max(200, budget - HEADER_AND_FOOTER_RESERVE - archHeader.length());
        StringBuilder body = new StringBuilder();
        int shownFiles = 0;

        for (int rank = 0; rank < ranked.size(); rank++) {
            RankedFile file = ranked.get(rank);
            int maxSyms = rank < TOP_RANK_CUTOFF ? TOP_FILE_MAX_SYMBOLS : REGULAR_FILE_MAX_SYMBOLS;
            String block = formatFileBlock(file, maxSyms);
            if (body.length() + block.length() <= bodyLimit) {
                body.append(block);
                shownFiles++;
                continue;
            }
            String compact = formatCompactLine(file);
            if (body.length() + compact.length() <= bodyLimit) {
                body.append(compact);
                shownFiles++;
                continue;
            }
            if (shownFiles == 0) {
                int avail = Math.max(80, bodyLimit);
                body.append(block, 0, Math.min(block.length(), avail));
                shownFiles = 1;
            }
            break;
        }

        String header = "仓库代码骨架（共扫描 " + totalScanned + " 个源码文件，按跨文件引用热度展示前 " + shownFiles + " 个"
            + (capped ? "，已达扫描上限" : "") + "，预算 " + budget + " 字符）：";
        StringBuilder out =
            new StringBuilder(Math.min(budget, header.length() + archHeader.length() + body.length() + 160));
        out.append(header).append(archHeader).append(body);

        int omitted = ranked.size() - shownFiles;
        if (omitted > 0) {
            String dist = summarizeOmittedDirs(ranked.subList(shownFiles, ranked.size()));
            String footer = "\n… 其余 " + omitted + " 个源码文件已省略" + (dist.isEmpty() ? "" : "（分布：" + dist + "）")
                + "，可传 path/glob 缩小范围或调大 max_chars";
            if (out.length() + footer.length() <= budget) {
                out.append(footer);
            } else {
                String shortFooter = "\n… 其余 " + omitted + " 个文件已省略";
                if (out.length() + shortFooter.length() <= budget) {
                    out.append(shortFooter);
                }
            }
        }
        return out.toString();
    }

    private static String formatFileBlock(RankedFile file, int maxSymbols) {
        List<FileOutline.Symbol> picked = selectSymbols(file.symbols(), file.symbolRefs(), maxSymbols);
        StringBuilder block = new StringBuilder();
        block.append('\n').append(file.displayPath());
        for (FileOutline.Symbol sym : picked) {
            block.append('\n').append(sym.nested() ? "    " : "  ").append('L').append(sym.line()).append(": ")
                .append(Texts.oneLine(sym.label(), MAX_SIGNATURE_CHARS));
        }
        if (file.symbols().size() > picked.size()) {
            block.append("\n  … +").append(file.symbols().size() - picked.size()).append(" 符号");
        }
        return block.toString();
    }

    private static String formatCompactLine(RankedFile file) {
        FileOutline.Symbol primary = selectSymbols(file.symbols(), file.symbolRefs(), 1).getFirst();
        String extra = file.symbols().size() > 1 ? " (+" + (file.symbols().size() - 1) + ")" : "";
        return "\n" + file.displayPath() + ": L" + primary.line() + " " + Texts.oneLine(primary.label(), 48) + extra;
    }

    static List<FileOutline.Symbol> selectSymbols(List<FileOutline.Symbol> symbols, int[] refs, int limit) {
        if (symbols.size() <= limit) {
            return symbols;
        }
        List<Integer> indices = new ArrayList<>(symbols.size());
        for (int i = 0; i < symbols.size(); i++) {
            indices.add(i);
        }
        indices.sort((a, b) -> {
            FileOutline.Symbol sa = symbols.get(a);
            FileOutline.Symbol sb = symbols.get(b);
            boolean ta = FileOutline.isTypeKind(sa.kind()) && !sa.nested();
            boolean tb = FileOutline.isTypeKind(sb.kind()) && !sb.nested();
            if (ta != tb) {
                return ta ? -1 : 1;
            }
            int refCmp = Integer.compare(refs[b], refs[a]);
            if (refCmp != 0) {
                return refCmp;
            }
            if (sa.nested() != sb.nested()) {
                return sa.nested() ? 1 : -1;
            }
            return Integer.compare(sa.line(), sb.line());
        });
        List<Integer> chosen = new ArrayList<>(indices.subList(0, limit));
        chosen.sort(Integer::compareTo);
        List<FileOutline.Symbol> result = new ArrayList<>(chosen.size());
        for (int idx : chosen) {
            result.add(symbols.get(idx));
        }
        return result;
    }

    private static String summarizeOmittedDirs(List<RankedFile> omitted) {
        Map<String, Integer> counts = new HashMap<>();
        for (RankedFile file : omitted) {
            String path = file.displayPath();
            int slash = path.indexOf('/');
            String top = slash > 0 ? path.substring(0, slash) + "/" : ".";
            counts.merge(top, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> topDirs =
            counts.entrySet().stream().sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .reversed().thenComparing(Map.Entry::getKey)).limit(4).toList();
        List<String> parts = new ArrayList<>(topDirs.size());
        for (Map.Entry<String, Integer> entry : topDirs) {
            parts.add(entry.getKey() + " " + entry.getValue());
        }
        return String.join("、", parts);
    }

    private static String normalizeSymbolName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String name = raw.strip();
        int sep = name.lastIndexOf("::");
        if (sep >= 0 && sep + 2 < name.length()) {
            name = name.substring(sep + 2);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < name.length()) {
            name = name.substring(dot + 1);
        }
        int generic = name.indexOf('<');
        if (generic > 0) {
            name = name.substring(0, generic);
        }
        return name;
    }

    private static int directoryDepth(String displayPath) {
        int depth = 0;
        for (int i = 0; i < displayPath.length(); i++) {
            if (displayPath.charAt(i) == '/') {
                depth++;
            }
        }
        return depth;
    }

    private static double pathRoleMultiplier(String displayPath) {
        if (isTestPath(displayPath)) {
            return 0.35;
        }
        String lower = displayPath.toLowerCase(Locale.ROOT);
        if (lower.startsWith("examples/") || lower.startsWith("samples/") || lower.startsWith("scripts/")
            || lower.startsWith("fixtures/") || lower.startsWith("docs/") || lower.contains("/examples/")
            || lower.contains("/fixtures/")) {
            return 0.20;
        }
        if (lower.contains("/src/main/") || lower.startsWith("src/main/") || lower.startsWith("src/")
            || lower.startsWith("core/") || lower.startsWith("pkg/") || lower.startsWith("internal/")
            || lower.startsWith("cmd/") || lower.startsWith("app/") || lower.startsWith("lib/")) {
            return 1.15;
        }
        return 1.0;
    }

    static boolean isTestPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String name = slash < 0 ? lower : lower.substring(slash + 1);
        return lower.contains("/test/") || lower.startsWith("test/") || lower.contains("/tests/")
            || lower.startsWith("tests/") || lower.contains("/__tests__/") || name.endsWith("test.java")
            || name.endsWith("tests.java") || name.endsWith("test.kt") || name.endsWith(".test.ts")
            || name.endsWith(".test.tsx") || name.endsWith(".spec.ts") || name.endsWith(".spec.tsx")
            || name.endsWith(".test.js") || name.endsWith(".spec.js") || name.endsWith("_test.go")
            || name.startsWith("test_");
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

    private record ScanOutcome(String error, List<ScannedFile> scanned,
        RepoArchitectureScanner.ArchSnapshot architecture, boolean capped) {
        static ScanOutcome fail(String error) {
            return new ScanOutcome(error, List.of(),
                new RepoArchitectureScanner.ArchSnapshot(List.of(), List.of(), List.of(), List.of()), false);
        }
    }

    private record ScannedFile(String displayPath, int depth, List<FileOutline.Symbol> symbols, Set<String> identifiers,
        List<RouteExtractor.RouteEndpoint> routes, Set<RouteExtractor.ArchRole> roles) {
    }

    private record DefRef(int fileIndex, int symbolIndex, double weight) {
    }

    record RankedFile(String displayPath, List<FileOutline.Symbol> symbols, int[] symbolRefs, double score) {
    }
}
