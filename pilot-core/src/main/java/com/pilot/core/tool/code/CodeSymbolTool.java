package com.pilot.core.tool.code;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.file.FastSyntaxDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import tools.jackson.databind.JsonNode;

/** 文件结构大纲、跨文件符号与路由定义定位、引用影响面分析与多模块 Repo Map 工具（LSP 就绪时优先复用，未就绪时 30ms 内零配置结构降级）。 */
@ToolMeta(name = CodeSymbolTool.NAME,
    description = "代码结构与符号导航：支持单文件大纲（传 path，附带 HTTP 路由标注）、"
        + "跨文件定义查找与搜索（传 query 或 mode=\"definition\"/\"search\"，支持类/record/接口/方法/函数/导出及 HTTP 路由端点，可配 path/glob/kind）、"
        + "跨文件引用与影响面分析（mode=\"references\" 配 query，秒级查出定义、调用文件/行号与影响面统计），"
        + "或生成多模块确定性代码骨架（mode=\"map\"，含模块/入口/路由/前端入口与引用热度核心符号，可配 path/glob/max_chars）。"
        + "LSP 已热启动时优先复用语义结果，否则毫秒级回退本地结构索引；摸清陌生模块、查路由/定义或评估影响面时优先调用，可与其他只读工具并行。",
    readOnly = true, parallelSafe = true)
public final class CodeSymbolTool extends BoundTool.ParallelReadOnly<CodeSymbolTool.Args> {
    public static final String NAME = "code_symbol";
    private static final Logger LOGGER = LoggerFactory.getLogger(CodeSymbolTool.class);
    private static final Duration INDEX_COOLDOWN = Duration.ofSeconds(2);
    private static final int MAX_REFERENCE_LINES = 60;
    private static final long MAX_REF_FILE_BYTES = 512L * 1024;

    public record Args(
        @Param(desc = "相对路径：单文件时输出结构大纲；目录或配合 query/mode=definition/mode=references/mode=map 时限定扫描范围",
            required = false) String path,
        @Param(desc = "可选，跨文件搜索符号名或 HTTP 路由路径（如 OrderService、/api/runtime-summary），或配合 mode=references 指定符号名",
            required = false) String query,
        @Param(desc = "可选，配合 query、mode=definition、mode=references 或 mode=map 过滤文件，如 *.ts、*.py 或 **/*.tsx",
            required = false) String glob,
        @Param(desc = "可选，按符号类型过滤：class / record / interface / enum / method / function / type / export / route",
            required = false) String kind,
        @Param(
            desc = "可选模式：outline（单文件大纲）/ definition（精确定义定位）/ search（跨文件符号与路由搜索）/ references（跨文件引用与影响面）/ map（多模块仓库代码骨架）；省略时按参数自动推断",
            required = false, enumValues = {
                "outline", "definition", "search", "references", "map"}) String mode,
        @Param(desc = "可选，仅 mode=map 生效，代码骨架字符预算（500–16000，默认 3600）", required = false, min = 500,
            max = 16000) Integer max_chars){
    }

    private final PathValidator paths;
    private final Supplier<Boolean> ready;
    private final Function<String, String> outline;
    private final FileOutline extractor;
    private final RepoMapBuilder repoMap;
    private final LspManager lspManager;
    private final Object indexLock = new Object();
    private volatile CodeIndex codeIndex;

    public CodeSymbolTool(PathValidator paths) {
        this(paths, RepoMapCache.shared(), null);
    }

    public CodeSymbolTool(PathValidator paths, LspManager lspManager) {
        this(paths, RepoMapCache.shared(), lspManager);
    }

    CodeSymbolTool(PathValidator paths, RepoMapCache cache) {
        this(paths, cache, null);
    }

    CodeSymbolTool(PathValidator paths, RepoMapCache cache, LspManager lspManager) {
        super(Args.class);
        PathValidator validated = Objects.requireNonNull(paths, "paths must not be null");
        RepoMapCache effectiveCache = Objects.requireNonNull(cache, "cache must not be null");
        FileOutline local = new FileOutline(validated, effectiveCache);
        this.paths = validated;
        this.ready = () -> true;
        this.outline = local::outline;
        this.extractor = local;
        this.repoMap = new RepoMapBuilder(validated, effectiveCache);
        this.lspManager = lspManager;
    }

    public CodeSymbolTool(Supplier<Boolean> ready, Function<String, String> outline) {
        super(Args.class);
        this.paths = null;
        this.ready = ready == null ? () -> false : ready;
        this.outline = outline == null ? path -> "" : outline;
        this.extractor = null;
        this.repoMap = null;
        this.lspManager = null;
    }

    @Override
    public Availability availability() {
        return Boolean.TRUE.equals(ready.get()) ? Availability.ready() : Availability.unavailable("没有可用的符号大纲提取器");
    }

    @Override
    public String execute(Args args) {
        if (!Boolean.TRUE.equals(ready.get())) {
            return "ERROR: 没有可用的符号大纲提取器";
        }
        String path = args.path() == null ? "" : args.path().strip();
        String query = args.query() == null ? "" : args.query().strip();
        String glob = args.glob() == null ? "" : args.glob();
        String kind = args.kind() == null ? "" : args.kind().strip();
        String mode = args.mode() == null ? "" : args.mode().strip().toLowerCase(Locale.ROOT);
        int maxChars = args.max_chars() == null ? RepoMapBuilder.DEFAULT_MAX_CHARS : args.max_chars();

        if ("map".equals(mode)) {
            return repoMap == null ? "ERROR: 当前符号提取器不支持 repo map，请传入 path" : repoMap.build(path, glob, maxChars);
        }
        if ("references".equals(mode)) {
            return executeReferences(query, path, glob);
        }
        if ("definition".equals(mode)) {
            return executeQuery(query, path, glob, kind, true);
        }
        if ("search".equals(mode) || (mode.isEmpty() && (!query.isEmpty() || "route".equalsIgnoreCase(kind)))) {
            return executeQuery(query, path, glob, kind, false);
        }
        if (!mode.isEmpty() && !"outline".equals(mode)) {
            return "ERROR: 不支持的 mode：" + mode + "（可选 outline / definition / search / references / map）";
        }
        if (path.isEmpty()) {
            return "ERROR: 请传入 path（查看文件大纲或目录骨架）、query（跨文件搜索符号或路由定义）、mode=\"definition\"、mode=\"references\" 或 mode=\"map\"";
        }
        if (mode.isEmpty() && repoMap != null && isExistingDirectory(path)) {
            return repoMap.build(path, glob, maxChars);
        }
        String lspOutline = tryLspOutline(path);
        if (lspOutline != null) {
            return lspOutline;
        }
        String text = outline.apply(path);
        return text == null || text.isBlank() ? "ERROR: 没有找到符号：" + path : text;
    }

    private String executeQuery(String query, String path, String glob, String kind, boolean exactFirst) {
        if (extractor == null) {
            return "ERROR: 当前符号提取器不支持跨文件 query 搜索，请传入 path";
        }
        String lspResult = tryLspWorkspaceSearch(query, path, glob, kind);
        if (lspResult != null) {
            return lspResult;
        }
        return exactFirst ? extractor.findDefinition(query, path, glob, kind)
            : extractor.search(query, path, glob, kind);
    }

    private String executeReferences(String query, String pathScope, String glob) {
        if (extractor == null || paths == null) {
            return "ERROR: 当前符号提取器不支持跨文件引用影响面分析，请传入 path";
        }
        if (query.isEmpty()) {
            return "ERROR: mode=\"references\" 需要提供 query（符号名）";
        }
        CodeIndex index = getRefreshedIndex();
        if (index != null) {
            String lspRefs = tryLspReferences(index, query, pathScope, glob);
            if (lspRefs != null) {
                return lspRefs;
            }
            String indexedRefs = searchIndexReferences(index, query, pathScope, glob);
            if (indexedRefs != null) {
                return indexedRefs;
            }
        }
        return extractor.references(query, pathScope, glob);
    }

    private CodeIndex getRefreshedIndex() {
        if (paths == null) {
            return null;
        }
        try {
            CodeIndex local = codeIndex;
            if (local == null) {
                synchronized (indexLock) {
                    if (codeIndex == null) {
                        codeIndex = new CodeIndex(paths.root());
                    }
                    local = codeIndex;
                }
            }
            local.refreshWorkspace(INDEX_COOLDOWN);
            return local;
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("CodeSymbolTool 刷新 CodeIndex 失败，回退 FileOutline: {}", e.getMessage());
            return null;
        }
    }

    private String tryLspReferences(CodeIndex index, String query, String pathScope, String glob) {
        if (lspManager == null) {
            return null;
        }
        List<SymbolEntry> defs = index.findDefinitions(query);
        if (defs.isEmpty()) {
            return null;
        }
        SymbolEntry def = defs.getFirst();
        Path defFile;
        try {
            defFile = paths.resolve(def.relativePath());
        } catch (RuntimeException e) {
            return null;
        }
        LspClient client = lspManager.runningClientFor(defFile);
        if (client == null || !client.supportsCapability("referencesProvider")) {
            return null;
        }
        String langId = LspManager.languageIdForExtension(FileNames.extension(defFile));
        if (langId.isEmpty()) {
            return null;
        }
        int col = locateColumnZeroBased(defFile, def.startLine(), query);
        try {
            JsonNode result = client.references(defFile, langId, Math.max(0, def.startLine() - 1), col, true);
            return formatFilteredLspReferences(query, result, pathScope, glob);
        } catch (IOException e) {
            LOGGER.debug("LSP references 回退 CodeIndex {}: {}", query, e.getMessage());
            return null;
        }
    }

    private String formatFilteredLspReferences(String query, JsonNode result, String pathScope, String glob) {
        if (result == null || !result.isArray() || result.isEmpty()) {
            return null;
        }
        PathMatcher matcher = compileGlob(glob);
        List<String> lines = new ArrayList<>();
        Set<String> refFiles = new LinkedHashSet<>();
        for (JsonNode item : result) {
            String uri = item.path("uri").asText("");
            if (uri.isEmpty()) {
                continue;
            }
            try {
                Path p = Path.of(URI.create(uri));
                if (!paths.allows(p)) {
                    continue;
                }
                String rel = paths.display(p).replace('\\', '/');
                if (!matchesPathAndGlob(rel, pathScope, matcher)) {
                    continue;
                }
                int line = item.path("range").path("start").path("line").asInt(0) + 1;
                int col = item.path("range").path("start").path("character").asInt(0) + 1;
                refFiles.add(rel);
                lines.add(rel + ":" + line + ":" + col);
                if (lines.size() >= MAX_REFERENCE_LINES) {
                    break;
                }
            } catch (RuntimeException e) {
                LOGGER.debug("忽略非法 LSP 引用 URI {}: {}", uri, e.getMessage());
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        return "引用与影响面（LSP 精确引用，query=\"" + query + "\"，涉及 " + refFiles.size() + " 个文件，" + lines.size() + " 处）：\n"
            + String.join("\n", lines);
    }

    private String searchIndexReferences(CodeIndex index, String query, String pathScope, String glob) {
        List<String> candidateFiles = index.findFilesReferencing(query);
        List<SymbolEntry> defs = index.findDefinitions(query);
        if (candidateFiles.isEmpty() && defs.isEmpty()) {
            return null;
        }
        PathMatcher matcher = compileGlob(glob);
        List<String> defLines = new ArrayList<>();
        for (SymbolEntry def : defs) {
            if (matchesPathAndGlob(def.relativePath(), pathScope, matcher) && isAllowedRel(def.relativePath())) {
                defLines.add(def.relativePath() + ":" + def.startLine() + " [" + def.kind() + "] " + def.name());
            }
        }
        List<String> refLines = new ArrayList<>();
        Set<String> refFiles = new LinkedHashSet<>();
        for (String rel : candidateFiles) {
            if (!matchesPathAndGlob(rel, pathScope, matcher) || !isAllowedRel(rel)) {
                continue;
            }
            collectNonCommentRefLines(rel, query, refFiles, refLines);
            if (refLines.size() >= MAX_REFERENCE_LINES) {
                break;
            }
        }
        if (defLines.isEmpty() && refLines.isEmpty()) {
            return "未找到符号 \"" + query + "\" 的代码引用（已自动忽略注释与字符串字面量）。";
        }
        StringBuilder out = new StringBuilder("引用与影响面（query=\"").append(query).append("\"，定义 ").append(defLines.size())
            .append(" 处，代码引用 ").append(refLines.size()).append(" 处，涉及 ").append(refFiles.size()).append(" 个文件）：");
        for (String d : defLines) {
            out.append("\n[def] ").append(d);
        }
        for (String r : refLines) {
            out.append('\n').append(r);
        }
        return out.toString();
    }

    private void collectNonCommentRefLines(String rel, String query, Set<String> refFiles, List<String> refLines) {
        try {
            Path file = paths.resolve(rel);
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_REF_FILE_BYTES) {
                return;
            }
            String content = FastSyntaxDiagnostics.decodeText(Files.readAllBytes(file));
            List<String> rawLines = content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
            List<String> masked = CodeIndex.stripCommentsAndStrings(rawLines, FileNames.extension(file));
            for (int i = 0; i < masked.size() && refLines.size() < MAX_REFERENCE_LINES; i++) {
                if (ImpactRadiusTool.containsIdentifier(masked.get(i), query)) {
                    refFiles.add(rel);
                    refLines.add(rel + ":" + (i + 1) + ": " + Texts.oneLine(rawLines.get(i).strip(), 120));
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("读取引用文件 {} 失败: {}", rel, e.getMessage());
        }
    }

    private int locateColumnZeroBased(Path file, int oneBasedLine, String symbol) {
        try {
            String content = FastSyntaxDiagnostics.decodeText(Files.readAllBytes(file));
            List<String> lines = content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
            if (oneBasedLine >= 1 && oneBasedLine <= lines.size()) {
                return Math.max(0, lines.get(oneBasedLine - 1).indexOf(symbol));
            }
        } catch (IOException e) {
            LOGGER.debug("定位符号列号失败 {}: {}", file, e.getMessage());
        }
        return 0;
    }

    private String tryLspOutline(String rawPath) {
        if (lspManager == null || paths == null) {
            return null;
        }
        Path file;
        try {
            file = paths.resolve(rawPath);
        } catch (RuntimeException e) {
            return null;
        }
        if (!Files.isRegularFile(file)) {
            return null;
        }
        LspClient client = lspManager.runningClientFor(file);
        if (client == null || !client.supportsCapability("documentSymbolProvider")) {
            return null;
        }
        String langId = LspManager.languageIdForExtension(FileNames.extension(file));
        if (langId.isEmpty()) {
            return null;
        }
        try {
            JsonNode result = client.documentSymbols(file, langId);
            if (result != null && result.isArray() && !result.isEmpty()) {
                return LspTool.formatDocumentSymbols(paths.display(file), result);
            }
        } catch (IOException error) {
            LOGGER.debug("LSP documentSymbols 回退本地结构索引 {}: {}", rawPath, error.getMessage());
        }
        return null;
    }

    private String tryLspWorkspaceSearch(String query, String path, String glob, String kind) {
        if (lspManager == null || paths == null || query.isEmpty() || query.startsWith("/")
            || "route".equalsIgnoreCase(kind)) {
            return null;
        }
        LspClient client = lspManager.anyRunningClient();
        if (client == null || !client.supportsCapability("workspaceSymbolProvider")) {
            return null;
        }
        try {
            JsonNode result = client.workspaceSymbols(query);
            if (result == null || !result.isArray() || result.isEmpty()) {
                return null;
            }
            if (path.isEmpty() && glob.isEmpty() && kind.isEmpty()) {
                return LspTool.formatWorkspaceSymbols(paths, query, result);
            }
            return formatFilteredLspWorkspaceSymbols(query, result, path, glob, kind);
        } catch (IOException error) {
            LOGGER.debug("LSP workspaceSymbols 回退本地结构索引 {}: {}", query, error.getMessage());
            return null;
        }
    }

    private String formatFilteredLspWorkspaceSymbols(String query, JsonNode result, String pathScope, String glob,
        String kind) {
        PathMatcher matcher = compileGlob(glob);
        String wantKind = kind.toLowerCase(Locale.ROOT);
        List<String> lines = new ArrayList<>();
        for (JsonNode sym : result) {
            String uri = sym.path("location").path("uri").asText("");
            String rel = displayUriOrNull(uri);
            if (rel == null || !matchesPathAndGlob(rel, pathScope, matcher)) {
                continue;
            }
            String symKind = mapLspSymbolKind(sym.path("kind").asInt(0));
            if (!wantKind.isEmpty() && !symKind.equals(wantKind)) {
                continue;
            }
            JsonNode start = sym.path("location").path("range").path("start");
            String pos = start.isObject()
                ? ":" + (start.path("line").asInt(0) + 1) + ":" + (start.path("character").asInt(0) + 1) : "";
            lines.add(rel + pos + " [" + symKind + "] " + sym.path("name").asText(""));
            if (lines.size() >= MAX_REFERENCE_LINES) {
                break;
            }
        }
        return lines.isEmpty() ? null
            : "工作区符号（query=\"" + query + "\"，共 " + lines.size() + " 项）：\n" + String.join("\n", lines);
    }

    private String displayUriOrNull(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return null;
        }
        try {
            Path p = Path.of(URI.create(rawUri));
            return paths.allows(p) ? paths.display(p).replace('\\', '/') : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String mapLspSymbolKind(int kind) {
        return switch (kind) {
            case 5 -> "class";
            case 6 -> "method";
            case 10 -> "enum";
            case 11 -> "interface";
            case 12 -> "function";
            case 23 -> "struct";
            default -> "symbol";
        };
    }

    private boolean isAllowedRel(String relPath) {
        try {
            return paths.allows(paths.root().resolve(relPath).normalize());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean matchesPathAndGlob(String relPath, String pathScope, PathMatcher globMatcher) {
        if (!Texts.isBlank(pathScope)) {
            String scope = pathScope.strip().replace('\\', '/');
            while (scope.startsWith("./")) {
                scope = scope.substring(2);
            }
            while (scope.endsWith("/")) {
                scope = scope.substring(0, scope.length() - 1);
            }
            if (!relPath.equals(scope) && !relPath.startsWith(scope + "/")) {
                return false;
            }
        }
        if (globMatcher == null) {
            return true;
        }
        Path p = Path.of(relPath);
        return globMatcher.matches(p) || (p.getFileName() != null && globMatcher.matches(p.getFileName()));
    }

    private static PathMatcher compileGlob(String glob) {
        if (Texts.isBlank(glob)) {
            return null;
        }
        try {
            return FileSystems.getDefault().getPathMatcher("glob:" + glob.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean isExistingDirectory(String rawPath) {
        if (paths == null) {
            return false;
        }
        try {
            return Files.isDirectory(paths.resolve(rawPath));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
