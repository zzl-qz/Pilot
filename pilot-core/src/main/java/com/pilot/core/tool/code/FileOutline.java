package com.pilot.core.tool.code;

import com.pilot.core.nativebridge.PilotNativeAst;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * 纯本地、跨平台的文件结构大纲与跨文件符号查找入口：不依赖外部编译器/LSP，
 * 提供单文件大纲（含 HTTP 路由标签）、跨文件定义定位/搜索与引用影响面分析
 */
public class FileOutline {

    public static final int MAX_SYMBOLS = 120; // 单文件大纲最多展示的符号数量
    static final long MAX_SCAN_FILE_BYTES = 512 * 1024; // 跨文件扫描单文件体积上限
    private static final long MAX_FILE_BYTES = 1024 * 1024; // 单文件大纲体积上限
    static final Set<String> CODE_EXTENSIONS = Set.of(
            "java", "kt", "kts", "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs", "vue", "py", "pyi", "go",
            "rs", "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs", "rb", "php", "swift", "scala", "md", "markdown");

    /**
     * 文件内提取到的结构符号
     */
    @Getter
    static class Symbol {

        private final int line; // 1-based 行号
        private final String name; // 符号名称
        private final String kind; // 符号类型（class/method/function/route 等）
        private final String label; // 展示用紧凑签名
        private final boolean nested; // 是否为缩进嵌套成员

        Symbol(int line, String name, String kind, String label, boolean nested) {
            this.line = line;
            this.name = name;
            this.kind = kind;
            this.label = label;
            this.nested = nested;
        }
    }

    /**
     * 编译后的相对路径/文件名 glob 过滤器
     */
    @Getter
    static class GlobFilter {

        private final PathMatcher fullMatcher; // 相对路径匹配器
        private final PathMatcher fileNameMatcher; // 单纯文件名匹配器（无斜杠模式启用）

        GlobFilter(PathMatcher fullMatcher, PathMatcher fileNameMatcher) {
            this.fullMatcher = fullMatcher;
            this.fileNameMatcher = fileNameMatcher;
        }

        /** 编译 glob 表达式；如果不含斜杠（如 *.ts），额外保留纯文件名匹配器方便跨目录命中 */
        static GlobFilter compile(String rawGlob) {
            if (rawGlob == null || rawGlob.isBlank()) {
                return null;
            }
            String normalized = rawGlob.strip().replace('\\', '/');
            PathMatcher full = FileSystems.getDefault().getPathMatcher("glob:" + normalized);
            return new GlobFilter(full, normalized.contains("/") ? null : full);
        }

        /** 先尝试匹配纯文件名，再匹配完整相对路径 */
        boolean matches(String relativePath, String fileName) {
            String slashPath = relativePath.replace('\\', '/');
            if (fileNameMatcher != null && fileNameMatcher.matches(Path.of(fileName))) {
                return true;
            }
            return fullMatcher.matches(Path.of(slashPath));
        }
    }

    private final PathValidator paths; // 工作区路径校验器
    private final RepoMapCache cache; // 单文件增量解析缓存

    public FileOutline(PathValidator paths) {
        this(paths, RepoMapCache.shared());
    }

    FileOutline(PathValidator paths, RepoMapCache cache) {
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.cache = Checks.isNotNull(cache, "解析缓存不能为空");
    }

    /**
     * 提取单个文件的结构符号大纲并合并 HTTP 路由标注
     */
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

        // 校验敏感文件、忽略规则与普通文件边界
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

        // 读取文件字节，拦住超过 1 MB 的大文件和二进制文件，避免大纲提取拖慢或吐乱码
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                return "ERROR: 文件超过 1 MB，无法提取大纲，请改用 search_text 或 read_file: " + rawPath;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return "ERROR: 二进制文件，无法提取大纲: " + rawPath;
            }
            return formatFileOutline(paths.display(file), bytes);
        } catch (IOException e) {
            return "ERROR: 读取失败: " + e.getMessage();
        }
    }

    /**
     * 跨文件符号定义精确查找（支持类/接口/record/方法/函数/导出符号及 HTTP 路由端点），优先返回精确命中与生产代码
     */
    public String findDefinition(String query, String scopePath, String glob, String kindFilter) {
        return FileOutlineSearchEngine.runSymbolQuery(paths, cache, query, scopePath, glob, kindFilter, true);
    }

    /**
     * 跨文件符号定义搜索：在工作区或指定子目录内按名称/类型/glob 检索类、接口、方法、函数、导出与 HTTP 路由定义
     */
    public String search(String query, String scopePath, String glob, String kindFilter) {
        return FileOutlineSearchEngine.runSymbolQuery(paths, cache, query, scopePath, glob, kindFilter, false);
    }

    /**
     * 跨文件符号引用与影响面分析：列出符号的精确定义位置、全部引用文件与行号以及影响面统计
     */
    public String references(String symbolName, String scopePath, String glob) {
        return FileOutlineReferenceAnalyzer.references(paths, cache, symbolName, scopePath, glob, null);
    }

    /**
     * 可选复用 CodeIndex 倒排候选集跳过全盘遍历，输出格式与校验规则保持完全一致
     */
    String references(String symbolName, String scopePath, String glob, Collection<String> indexedCandidates) {
        return FileOutlineReferenceAnalyzer.references(paths, cache, symbolName, scopePath, glob, indexedCandidates);
    }

    /**
     * 读取文件指定 (1-based line, 1-based char) 处光标所在的标识符，用于 LSP 预热期即时降级定位
     */
    static String identifierAt(Path file, int oneBasedLine, int oneBasedChar) {
        return FileOutlineReferenceAnalyzer.identifierAt(file, oneBasedLine, oneBasedChar);
    }

    static boolean isTypeKind(String kind) {
        return FileOutlineParser.isTypeKind(kind);
    }

    static List<Symbol> extract(String ext, String[] lines) {
        return FileOutlineParser.extract(ext, lines);
    }

    static List<Symbol> mapNativeSymbols(List<PilotNativeAst.SymbolInfo> infos) {
        return FileOutlineParser.mapNativeSymbols(infos);
    }

    static List<Symbol> extractFallback(String ext, String[] lines) {
        return FileOutlineParser.extractFallback(ext, lines);
    }

    static String[] extractVueScriptLines(String[] lines) {
        return FileOutlineParser.extractVueScriptLines(lines);
    }

    static void scanCStyleLines(String[] lines, BiConsumer<Integer, String> visitor) {
        FileOutlineParser.scanCStyleLines(lines, visitor);
    }

    /** 提取文件符号并叠加 HTTP 路由标签，最后拼成带行号的大纲文本（超上限截断） */
    private static String formatFileOutline(String display, byte[] bytes) {
        // 先抽代码符号，再把同文件里的 HTTP 路由贴到对应行上
        String ext = FileNames.extension(display);
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\\R", -1);
        List<Symbol> symbols = extract(ext, lines);
        List<RouteExtractor.RouteEndpoint> routes = RouteExtractor.analyze(ext, lines, symbols).getRoutes();
        List<Symbol> merged = mergeRouteAnnotations(symbols, routes);
        if (merged.isEmpty()) {
            return "未在 " + display + " 中提取到结构符号（文件共 " + lines.length + " 行），可直接用 read_file 或 search_text。";
        }

        // 按上限截取要展示的符号，按行号和缩进层级拼接输出
        boolean truncated = merged.size() > MAX_SYMBOLS;
        List<Symbol> shown = truncated ? merged.subList(0, MAX_SYMBOLS) : merged;
        StringBuilder out = new StringBuilder();
        out.append(display).append("（共 ").append(lines.length).append(" 行，提取 ").append(merged.size())
                .append(" 个符号）");
        for (Symbol symbol : shown) {
            out.append('\n');
            if (symbol.isNested()) {
                out.append("  ");
            }
            out.append('L').append(symbol.getLine()).append(": ").append(symbol.getLabel());
        }
        if (truncated) {
            out.append("\n… 仅显示前 ").append(MAX_SYMBOLS).append(" 个符号（其余 ").append(merged.size() - MAX_SYMBOLS)
                    .append(" 个已省略）");
        }
        return out.toString();
    }

    /** 把提取到的 HTTP 路由合并进符号表：和方法在同一行就贴标签，独立声明的路由单起一行并按行号排好 */
    private static List<Symbol> mergeRouteAnnotations(List<Symbol> symbols, List<RouteExtractor.RouteEndpoint> routes) {
        if (routes.isEmpty()) {
            return symbols;
        }

        // 先按行号建路由前缀索引，同一行有多条路由时保留第一条避免标签过长
        Map<Integer, String> routeTagByLine = new HashMap<>();
        for (RouteExtractor.RouteEndpoint route : routes) {
            routeTagByLine.putIfAbsent(route.getLine(), "[" + route.getHttpMethod() + " " + route.getPath() + "] ");
        }

        // 给同行的非类型符号（如 Controller 方法）贴上 [GET /xxx] 前缀，类/接口声明不贴避免混淆
        Set<Integer> symbolLines = new HashSet<>();
        List<Symbol> merged = new ArrayList<>(symbols.size() + routes.size());
        for (Symbol sym : symbols) {
            symbolLines.add(sym.getLine());
            String tag = routeTagByLine.get(sym.getLine());
            if (tag != null && !isTypeKind(sym.getKind())) {
                merged.add(new Symbol(sym.getLine(), sym.getName(), sym.getKind(), tag + sym.getLabel(), sym.isNested()));
            } else {
                merged.add(sym);
            }
        }

        // 没有对应方法符号的路由（例如 Express app.get(...)）单独补成 route 条目，最后按行号升序
        for (RouteExtractor.RouteEndpoint route : routes) {
            if (!symbolLines.contains(route.getLine())) {
                merged.add(new Symbol(route.getLine(), route.getPath(), "route", route.displayLabel(), false));
            }
        }
        merged.sort(Comparator.comparingInt(Symbol::getLine));
        return merged;
    }
}
