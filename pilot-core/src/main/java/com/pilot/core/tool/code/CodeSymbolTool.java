package com.pilot.core.tool.code;

import java.nio.file.Files;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 文件结构大纲、跨文件符号定义搜索、引用影响面分析与轻量全仓代码骨架（Repo Map）工具。 */
@ToolMeta(name = CodeSymbolTool.NAME, description = "代码结构与符号导航：支持单文件大纲（传 path）、跨文件定义搜索（传 query，可配 path/glob/kind）、"
    + "跨文件引用与影响面分析（mode=\"references\" 配 query，可在缺少外部 LSP 时秒级查出全仓/指定目录中某符号的定义位置、所有调用/引用文件与行号以及影响面统计），"
    + "或生成按跨文件引用热度排序的轻量全仓/目录代码骨架（mode=\"map\"，可配 path/glob/max_chars）。" + "读大文件、摸清陌生模块、找符号定义或评估改动影响面时优先调用，可与其它只读工具并行。",
    readOnly = true, parallelSafe = true)
public final class CodeSymbolTool extends BoundTool.ParallelReadOnly<CodeSymbolTool.Args> {
    public static final String NAME = "code_symbol";

    public record Args(
        @Param(desc = "相对路径：单文件时输出结构大纲；目录或配合 query/mode=references/mode=map 时限定扫描范围", required = false) String path,
        @Param(desc = "可选，跨文件搜索符号定义名（支持精确、前缀与子串匹配），或配合 mode=references 指定要分析影响面的符号名", required = false) String query,
        @Param(desc = "可选，配合 query、mode=references 或 mode=map 过滤文件，如 *.ts、*.py 或 **/*.tsx",
            required = false) String glob,
        @Param(desc = "可选，与 query 定义搜索配合按类型过滤：class / interface / method / function / type",
            required = false) String kind,
        @Param(desc = "可选模式：outline（单文件大纲）/ search（跨文件定义搜索）/ references（跨文件引用与影响面分析）/ map（全仓或目录代码骨架）；省略时按参数自动推断",
            required = false, enumValues = {
                "outline", "search", "references", "map"}) String mode,
        @Param(desc = "可选，仅 mode=map 生效，代码骨架字符预算（500–16000，默认 3600）", required = false, min = 500,
            max = 16000) Integer max_chars){
    }

    private final PathValidator paths;
    private final Supplier<Boolean> ready;
    private final Function<String, String> outline;
    private final FileOutline extractor;
    private final RepoMapBuilder repoMap;

    /** 纯本地跨平台构造器：不依赖本机外部编译器，直接经 {@link PathValidator} 安全提取大纲、搜索定义与构建 Repo Map。 */
    public CodeSymbolTool(PathValidator paths) {
        this(paths, RepoMapCache.shared());
    }

    /** 包级构造器：供单测注入独立增量缓存实例。 */
    CodeSymbolTool(PathValidator paths, RepoMapCache cache) {
        super(Args.class);
        PathValidator validated = Objects.requireNonNull(paths, "paths must not be null");
        FileOutline local = new FileOutline(validated);
        this.paths = validated;
        this.ready = () -> true;
        this.outline = local::outline;
        this.extractor = local;
        this.repoMap = new RepoMapBuilder(validated, cache);
    }

    /** 兼容构造器：供外部自定义可用性与提取逻辑（如单元测试）。 */
    public CodeSymbolTool(Supplier<Boolean> ready, Function<String, String> outline) {
        super(Args.class);
        this.paths = null;
        this.ready = ready == null ? () -> false : ready;
        this.outline = outline == null ? path -> "" : outline;
        this.extractor = null;
        this.repoMap = null;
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
        String kind = args.kind() == null ? "" : args.kind();
        String mode = args.mode() == null ? "" : args.mode().strip().toLowerCase(Locale.ROOT);
        int maxChars = args.max_chars() == null ? RepoMapBuilder.DEFAULT_MAX_CHARS : args.max_chars();

        if ("map".equals(mode)) {
            if (repoMap == null) {
                return "ERROR: 当前符号提取器不支持 repo map，请传入 path";
            }
            return repoMap.build(path, glob, maxChars);
        }
        if ("references".equals(mode)) {
            if (extractor == null) {
                return "ERROR: 当前符号提取器不支持跨文件引用影响面分析，请传入 path";
            }
            return extractor.references(query, path, glob);
        }
        if ("search".equals(mode) || (mode.isEmpty() && !query.isEmpty())) {
            if (extractor == null) {
                return "ERROR: 当前符号提取器不支持跨文件 query 搜索，请传入 path";
            }
            return extractor.search(query, path, glob, kind);
        }
        if (!mode.isEmpty() && !"outline".equals(mode)) {
            return "ERROR: 不支持的 mode：" + mode + "（可选 outline / search / references / map）";
        }
        if (path.isEmpty()) {
            return "ERROR: 请传入 path（查看文件大纲或目录骨架）、query（跨文件搜索符号定义）、mode=\"references\"（跨文件引用影响面分析）或 mode=\"map\"（生成仓库代码骨架）";
        }
        if (mode.isEmpty() && repoMap != null && isExistingDirectory(path)) {
            return repoMap.build(path, glob, maxChars);
        }
        String text = outline.apply(path);
        return text == null || text.isBlank() ? "ERROR: 没有找到符号：" + path : text;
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
