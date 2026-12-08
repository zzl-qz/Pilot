package com.pilot.core.tool.code;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 文件结构大纲与跨文件符号定义搜索工具：支持查看单文件大纲或按名称/类型跨文件定位定义行号。 */
@ToolMeta(name = CodeSymbolTool.NAME,
    description = "查看单文件结构大纲（传 path）或跨文件搜索类/接口/方法/函数定义（传 query，可配 path 目录、glob、kind 过滤）。"
        + "读大文件或找符号定义时先用它定位精确行号，可与其它只读工具并行调用。",
    readOnly = true, parallelSafe = true)
public final class CodeSymbolTool extends BoundTool.ParallelReadOnly<CodeSymbolTool.Args> {
    public static final String NAME = "code_symbol";

    public record Args(@Param(desc = "相对路径：单文件时输出结构大纲；与 query 同传时限定搜索目录或文件", required = false) String path,
        @Param(desc = "可选，跨文件搜索符号定义名（支持精确、前缀与子串匹配）", required = false) String query,
        @Param(desc = "可选，与 query 配合过滤文件，如 *.ts、*.py 或 **/*.tsx", required = false) String glob,
        @Param(desc = "可选，与 query 配合按类型过滤：class / interface / method / function / type",
            required = false) String kind) {
    }

    private final Supplier<Boolean> ready;
    private final Function<String, String> outline;
    private final FileOutline extractor;

    /** 纯本地跨平台构造器：不依赖本机外部编译器，直接经 {@link PathValidator} 安全提取大纲与跨文件搜索定义。 */
    public CodeSymbolTool(PathValidator paths) {
        super(Args.class);
        FileOutline local = new FileOutline(Objects.requireNonNull(paths, "paths must not be null"));
        this.ready = () -> true;
        this.outline = local::outline;
        this.extractor = local;
    }

    /** 兼容构造器：供外部自定义可用性与提取逻辑（如单元测试）。 */
    public CodeSymbolTool(Supplier<Boolean> ready, Function<String, String> outline) {
        super(Args.class);
        this.ready = ready == null ? () -> false : ready;
        this.outline = outline == null ? path -> "" : outline;
        this.extractor = null;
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
        String path = args.path() == null ? "" : args.path();
        String query = args.query() == null ? "" : args.query();
        if (!query.isEmpty()) {
            if (extractor == null) {
                return "ERROR: 当前符号提取器不支持跨文件 query 搜索，请传入 path";
            }
            return extractor.search(query, path, args.glob() == null ? "" : args.glob(),
                args.kind() == null ? "" : args.kind());
        }
        if (path.isEmpty()) {
            return "ERROR: 请传入 path（查看文件大纲）或 query（跨文件搜索符号定义）";
        }
        String text = outline.apply(path);
        return text == null || text.isBlank() ? "ERROR: 没有找到符号：" + path : text;
    }
}
