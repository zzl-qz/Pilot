package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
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

    /** 纯本地跨平台构造器：不依赖本机外部编译器，直接经 {@link PathValidator} 安全提取大纲、搜索定义与构建 Repo Map。 */
    public CodeSymbolTool(PathValidator paths) {
        this(paths, RepoMapCache.shared(), null);
    }

    /** 带可选 LSP 管理器构造器：LSP 已热启动时无缝优先使用语义结果，未启动或预热中零阻塞回退本地结构索引。 */
    public CodeSymbolTool(PathValidator paths, LspManager lspManager) {
        this(paths, RepoMapCache.shared(), lspManager);
    }

    /** 包级构造器：供单测注入独立增量缓存实例。 */
    CodeSymbolTool(PathValidator paths, RepoMapCache cache) {
        this(paths, cache, null);
    }

    /** 包级构造器：供单测同时注入缓存与 LSP 管理器。 */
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

    /** 兼容构造器：供外部自定义可用性与提取逻辑（如单元测试）。 */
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
            return extractor == null ? "ERROR: 当前符号提取器不支持跨文件引用影响面分析，请传入 path" : extractor.references(query, path, glob);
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
        String langId = LspManager.languageIdForExtension(com.pilot.core.util.FileNames.extension(file));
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
        if (lspManager == null || paths == null || query.isEmpty() || !path.isEmpty() || !glob.isEmpty()
            || !kind.isEmpty() || query.startsWith("/")) {
            return null;
        }
        LspClient client = lspManager.anyRunningClient();
        if (client == null || !client.supportsCapability("workspaceSymbolProvider")) {
            return null;
        }
        try {
            JsonNode result = client.workspaceSymbols(query);
            if (result != null && result.isArray() && !result.isEmpty()) {
                return LspTool.formatWorkspaceSymbols(paths, query, result);
            }
        } catch (IOException error) {
            LOGGER.debug("LSP workspaceSymbols 回退本地结构索引 {}: {}", query, error.getMessage());
        }
        return null;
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
