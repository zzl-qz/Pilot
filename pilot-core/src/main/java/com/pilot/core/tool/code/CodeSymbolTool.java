package com.pilot.core.tool.code;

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
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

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
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 代码结构与符号导航工具：支持单文件大纲、跨文件符号与路由定义定位、引用影响面分析与多模块 Repo Map，
 * LSP 已热启动时优先复用语义结果，未就绪时毫秒级回退本地结构索引
 */
@Slf4j
@ToolMeta(name = CodeSymbolTool.NAME,
        description = "代码结构与符号导航：支持单文件大纲（传 path，附带 HTTP 路由标注）、"
                + "跨文件定义查找与搜索（传 query 或 mode=\"definition\"/\"search\"，支持类/record/接口/方法/函数/导出及 HTTP 路由端点，可配 path/glob/kind）、"
                + "跨文件引用与影响面分析（mode=\"references\" 配 query，秒级查出定义、调用文件/行号与影响面统计），"
                + "或生成多模块确定性代码骨架（mode=\"map\"，含模块/入口/路由/前端入口与引用热度核心符号，可配 path/glob/max_chars）。"
                + "LSP 已热启动时优先复用语义结果，否则毫秒级回退本地结构索引；摸清陌生模块、查路由/定义或评估影响面时优先调用，可与其他只读工具并行。",
        readOnly = true, parallelSafe = true)
public class CodeSymbolTool extends BoundTool.ParallelReadOnly<CodeSymbolTool.Args> {

    public static final String NAME = "code_symbol"; // 工具注册名称
    private static final Duration INDEX_COOLDOWN = Duration.ofSeconds(2); // 增量刷新 CodeIndex 的冷却窗口
    private static final int MAX_REFERENCE_LINES = 60; // LSP 过滤结果最多展示条数

    public record Args(
            @Param(desc = "相对路径：单文件时输出结构大纲；目录或配合 query/mode=definition/mode=references/mode=map 时限定扫描范围",
                    required = false) String path,
            @Param(desc = "可选，跨文件搜索符号名或 HTTP 路由路径（如 OrderService、/api/runtime-summary），或配合 mode=references 指定符号名",
                    required = false) String query,
            @Param(desc = "可选，配合 query、mode=definition、mode=references 或 mode=map 过滤文件，如 *.ts、*.py 或 **/*.tsx",
                    required = false) String glob,
            @Param(desc = "可选，按符号类型过滤：class / record / interface / enum / method / function / type / export / route",
                    required = false) String kind,
            @Param(desc = "可选模式：outline（单文件大纲）/ definition（精确定义定位）/ search（跨文件符号与路由搜索）/ references（跨文件引用与影响面）/ map（多模块仓库代码骨架）；省略时按参数自动推断",
                    required = false, enumValues = {"outline", "definition", "search", "references", "map"}) String mode,
            @Param(desc = "可选，仅 mode=map 生效，代码骨架字符预算（500–16000，默认 3600）",
                    required = false, min = 500, max = 16000) Integer max_chars) {
    }

    private final PathValidator paths; // 工作区路径校验器（纯委托模式为 null）
    private final Supplier<Boolean> ready; // 可用性探针
    private final Function<String, String> outline; // 单文件大纲提取函数
    private final FileOutline extractor; // 本地结构索引与导航引擎
    private final RepoMapBuilder repoMap; // 仓库代码骨架构建器
    private final LspManager lspManager; // 可选 LSP 管理器
    private final Object indexLock = new Object(); // 延迟初始化 CodeIndex 互斥锁
    private volatile CodeIndex codeIndex; // 延迟构建的跨文件符号索引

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
        PathValidator validated = Checks.isNotNull(paths, "路径校验器不能为空");
        RepoMapCache effectiveCache = Checks.isNotNull(cache, "解析缓存不能为空");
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

    /** 统一入口：根据 mode 或参数组合分发到骨架、引用、定义查找、搜索或单文件大纲 */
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

        // 按显式模式或参数形态分发执行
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

        // 单文件大纲优先复用已热启动的 LSP，不可用时回退本地结构大纲
        String lspOutline = tryLspOutline(path);
        if (lspOutline != null) {
            return lspOutline;
        }
        String text = outline.apply(path);
        return text == null || text.isBlank() ? "ERROR: 没有找到符号：" + path : text;
    }

    /** 跨文件定义/符号查询：先尝试热启动的 LSP，没结果或不支持再回退本地结构索引 */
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

    /** 跨文件引用分析：先刷新倒排索引并优先走 LSP，不可用时靠索引候选集缩小扫描范围 */
    private String executeReferences(String query, String pathScope, String glob) {
        if (extractor == null || paths == null) {
            return "ERROR: 当前符号提取器不支持跨文件引用影响面分析，请传入 path";
        }
        if (query.isEmpty()) return "ERROR: mode=\"references\" 需要提供 query（符号名）";
        CodeIndex index = getRefreshedIndex();
        if (index == null) return extractor.references(query, pathScope, glob);
        String lspRefs = tryLspReferences(index, query, pathScope, glob);
        if (lspRefs != null) return lspRefs;
        if (!glob.isEmpty()) return extractor.references(query, pathScope, glob);
        Set<String> candidates = collectIndexedCandidates(index, query);
        return candidates.isEmpty() ? extractor.references(query, pathScope, glob)
                : extractor.references(query, pathScope, glob, candidates);
    }

    /** 合并引用文件和定义文件作为候选集，避免漏掉定义所在文件里的同文件调用 */
    private static Set<String> collectIndexedCandidates(CodeIndex index, String query) {
        Set<String> candidates = new LinkedHashSet<>(index.findFilesReferencing(query));
        for (SymbolEntry def : index.findDefinitions(query)) {
            candidates.add(def.relativePath());
        }
        return candidates;
    }

    /** 按冷却窗口增量刷新本地 CodeIndex，失败时直接降级返回 null */
    private CodeIndex getRefreshedIndex() {
        if (paths == null) return null;
        try {
            CodeIndex local = ensureCodeIndex();
            local.refreshWorkspace(INDEX_COOLDOWN);
            return local;
        } catch (IOException | RuntimeException e) {
            log.debug("CodeSymbolTool 刷新 CodeIndex 失败，回退 FileOutline: {}", e.getMessage());
            return null;
        }
    }

    /** 双重检查懒初始化 CodeIndex，避免工具启动阶段就全盘建索引 */
    private CodeIndex ensureCodeIndex() {
        CodeIndex local = codeIndex;
        if (local != null) return local;
        synchronized (indexLock) {
            if (codeIndex == null) codeIndex = new CodeIndex(paths.root());
            return codeIndex;
        }
    }

    /** 优先借用已热启动的 LSP 查精确引用；需先从索引拿到定义行和列号才能发 references 请求 */
    private String tryLspReferences(CodeIndex index, String query, String pathScope, String glob) {
        // 先查出符号定义文件和已就绪的 LSP 客户端，任一缺失就回退本地扫描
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

        // LSP 位置坐标是 0-based，把定义行转成 0-based 并算出符号列号再发请求
        int col = locateColumnZeroBased(defFile, def.startLine(), query);
        try {
            JsonNode result = client.references(defFile, langId, Math.max(0, def.startLine() - 1), col, true);
            return formatFilteredLspReferences(query, result, pathScope, glob);
        } catch (IOException e) {
            log.debug("LSP references 回退 CodeIndex {}: {}", query, e.getMessage());
            return null;
        }
    }

    /** 把 LSP 返回的引用列表按 path/glob 过滤并截断成可读文本，过滤后为空返回 null 以便回退 */
    private String formatFilteredLspReferences(String query, JsonNode result, String pathScope, String glob) {
        if (result == null || !result.isArray() || result.isEmpty()) {
            return null;
        }

        // 逐条转成工作区相对路径并套用目录与 glob 过滤，超过展示上限立即截断
        PathMatcher matcher = compileGlob(glob);
        List<String> lines = new ArrayList<>();
        Set<String> refFiles = new LinkedHashSet<>();
        for (JsonNode item : result) {
            String rel = displayUriOrNull(item.path("uri").asText(""));
            if (rel == null || !matchesPathAndGlob(rel, pathScope, matcher)) continue;
            int line = item.path("range").path("start").path("line").asInt(0) + 1;
            int col = item.path("range").path("start").path("character").asInt(0) + 1;
            refFiles.add(rel);
            lines.add(rel + ":" + line + ":" + col);
            if (lines.size() >= MAX_REFERENCE_LINES) break;
        }
        if (lines.isEmpty()) {
            return null;
        }
        return "引用与影响面（LSP 精确引用，query=\"" + query + "\"，涉及 " + refFiles.size() + " 个文件，" + lines.size() + " 处）：\n"
                + String.join("\n", lines);
    }

    /** 在定义行文本中定位符号名出现的 0-based 列号，找不到时兜底返回 0 */
    private int locateColumnZeroBased(Path file, int oneBasedLine, String symbol) {
        try {
            String content = FastSyntaxDiagnostics.decodeText(Files.readAllBytes(file));
            List<String> lines = content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
            if (oneBasedLine >= 1 && oneBasedLine <= lines.size()) {
                return Math.max(0, lines.get(oneBasedLine - 1).indexOf(symbol));
            }
        } catch (IOException e) {
            log.debug("定位符号列号失败 {}: {}", file, e.getMessage());
        }
        return 0;
    }

    /** 尝试通过已运行的 LSP 拉取单文件文档符号大纲，未就绪或出错返回 null 走本地提取 */
    private String tryLspOutline(String rawPath) {
        // 先校验路径有效且对应语言的 LSP 已在运行并支持 documentSymbol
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

        // 请求 LSP 返回符号树并转成大纲文本，异常时静默降级
        try {
            JsonNode result = client.documentSymbols(file, langId);
            if (result != null && result.isArray() && !result.isEmpty()) {
                return LspTool.formatDocumentSymbols(paths.display(file), result);
            }
        } catch (IOException error) {
            log.debug("LSP documentSymbols 回退本地结构索引 {}: {}", rawPath, error.getMessage());
        }
        return null;
    }

    /** 尝试走 LSP 工作区符号搜索；查 HTTP 路由（/ 开头或 kind=route）直接跳过交给本地路由提取器 */
    private String tryLspWorkspaceSearch(String query, String path, String glob, String kind) {
        // 路由查询不是标准语言符号，LSP 查不到，直接放行给本地路由索引
        if (lspManager == null || paths == null || query.isEmpty() || query.startsWith("/")
                || "route".equalsIgnoreCase(kind)) {
            return null;
        }
        LspClient client = lspManager.anyRunningClient();
        if (client == null || !client.supportsCapability("workspaceSymbolProvider")) {
            return null;
        }

        // 没有任何过滤条件时直接走全量格式化，有过滤条件时再二次筛选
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
            log.debug("LSP workspaceSymbols 回退本地结构索引 {}: {}", query, error.getMessage());
            return null;
        }
    }

    /** 按目录范围、glob 和符号类型二次过滤 LSP 工作区符号结果 */
    private String formatFilteredLspWorkspaceSymbols(String query, JsonNode result, String pathScope, String glob,
                                                     String kind) {
        PathMatcher matcher = compileGlob(glob);
        String wantKind = kind.toLowerCase(Locale.ROOT);
        List<String> lines = new ArrayList<>();

        // 过滤掉工作区外、目录/glob 不匹配或类型不符的条目，超出上限即停止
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
                    ? ":" + (start.path("line").asInt(0) + 1) + ":" + (start.path("character").asInt(0) + 1)
                    : "";
            lines.add(rel + pos + " [" + symKind + "] " + sym.path("name").asText(""));
            if (lines.size() >= MAX_REFERENCE_LINES) {
                break;
            }
        }
        return lines.isEmpty()
                ? null
                : "工作区符号（query=\"" + query + "\"，共 " + lines.size() + " 项）：\n" + String.join("\n", lines);
    }

    /** 把 file:// URI 转成工作区相对路径，越出工作区边界或格式非法时返回 null */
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

    /** 把 LSP 协议里的数字 SymbolKind 映射成统一的简短类型名 */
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

    private static boolean matchesPathAndGlob(String relPath, String pathScope, PathMatcher globMatcher) {
        if (!matchesPathScope(relPath, pathScope)) return false;
        if (globMatcher == null) return true;
        Path p = Path.of(relPath);
        return globMatcher.matches(p) || (p.getFileName() != null && globMatcher.matches(p.getFileName()));
    }

    /** 统一去掉前缀 ./ 和末尾 / 后，判断文件是否落在指定目录或单文件范围内 */
    private static boolean matchesPathScope(String relPath, String pathScope) {
        if (Texts.isBlank(pathScope)) return true;
        String scope = pathScope.strip().replace('\\', '/');
        while (scope.startsWith("./")) {
            scope = scope.substring(2);
        }
        while (scope.endsWith("/")) {
            scope = scope.substring(0, scope.length() - 1);
        }
        return relPath.equals(scope) || relPath.startsWith(scope + "/");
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
