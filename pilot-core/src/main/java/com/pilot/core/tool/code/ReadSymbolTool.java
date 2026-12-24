package com.pilot.core.tool.code;

import com.pilot.core.edit.LineFingerprint;
import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.file.FastSyntaxDiagnostics;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 并行只读工具：按符号名精准读取类/函数/方法定义，支持批量 symbols、同名多定义候选提示、
 * 多编码自适应解码（UTF-8/GB18030/UTF-16）与行指纹锚点
 */
@Slf4j
@ToolMeta(name = ToolNames.READ_SYMBOL, parallelSafe = true,
        description = "按符号名（symbol）或符号列表（symbols，最多 8 个）精准读取类/函数/方法源码并附带行指纹锚点（line:xx）；同名多定义时列出其余候选位置。")
public class ReadSymbolTool extends BoundTool.ParallelReadOnly<ReadSymbolTool.Args> {

    public static final String NAME = ToolNames.READ_SYMBOL; // 工具注册名称
    private static final int DEFAULT_CONTEXT_LINES = 2; // 定义前后默认上下文行数
    private static final int MAX_BATCH_SYMBOLS = 8; // 单次批量读取的最大符号数
    private static final int MAX_CANDIDATE_LIST = 8; // 同名多定义最多列出的其他候选数
    private static final Duration REFRESH_COOLDOWN = Duration.ofSeconds(2); // 全仓增量扫描冷却窗口

    public record Args(
            @Param(required = false, desc = "要读取的符号名称（类名、接口名、函数名或方法名）；与 symbols 二选一") String symbol,
            @Param(required = false, desc = "可选：优先匹配的工作区相对路径或路径后缀") String path,
            @Param(required = false, name = "context_lines", desc = "可选：前后额外附带的上下文行数（0-30，默认 2）",
                    min = 0, max = 30, clamp = true) Integer contextLines,
            @Param(required = false, desc = "可选：批量读取多个符号名（最多 8 个），一次返回多个定义") List<String> symbols) {

        public Args(String symbol, String path, Integer contextLines) {
            this(symbol, path, contextLines, null);
        }
    }

    private final PathValidator pathValidator; // 工作区路径校验器
    private final CodeIndex codeIndex; // 本地代码符号索引
    private final CodeGraph codeGraph; // 符号定义定位图
    private final ReadGuard readGuard; // 读取覆盖与新鲜度追踪器

    public ReadSymbolTool(PathValidator pathValidator, ReadGuard readGuard) {
        this(pathValidator, new CodeIndex(Checks.isNotNull(pathValidator, "路径校验器不能为空").root()), readGuard);
    }

    public ReadSymbolTool(PathValidator pathValidator, CodeIndex codeIndex, ReadGuard readGuard) {
        super(Args.class);
        this.pathValidator = Checks.isNotNull(pathValidator, "路径校验器不能为空");
        this.codeIndex = Checks.isNotNull(codeIndex, "代码索引不能为空");
        this.codeGraph = new CodeGraph(this.codeIndex);
        this.readGuard = readGuard == null ? ReadGuard.allowAll() : readGuard;
    }

    /** 执行符号读取：合并去重 symbol 与 symbols 参数，按单查或批量模式返回带行指纹锚点的源码片段 */
    @Override
    public String execute(Args args) {
        // 先汇总去重后的待查符号列表，最多收 8 个
        List<String> requested = collectRequestedSymbols(args);
        if (requested.isEmpty()) {
            return "ERROR: read_symbol 需要提供 symbol 或 symbols 参数";
        }

        // 单个走快路径（优先只刷目标文件），多个统一刷一次工作区索引后逐个输出
        try {
            if (requested.size() == 1) {
                return readSingle(requested.getFirst(), args.path(), args.contextLines());
            }
            return readBatch(requested, args.path(), args.contextLines());
        } catch (IOException | RuntimeException failure) {
            String label = String.join(", ", requested);
            log.warn("read_symbol 查询符号 {} 失败", label, failure);
            return "ERROR: read_symbol failed for \"" + label + "\": " + failure.getMessage();
        }
    }

    /** 合并单个 symbol 与批量 symbols，去重保序并封顶 MAX_BATCH_SYMBOLS */
    private List<String> collectRequestedSymbols(Args args) {
        if (args == null) return List.of();
        Set<String> names = new LinkedHashSet<>();
        if (!Texts.isBlank(args.symbol())) names.add(args.symbol().strip());
        if (args.symbols() == null) return List.copyOf(names);
        for (String item : args.symbols()) {
            if (Texts.isBlank(item)) continue;
            names.add(item.strip());
            if (names.size() >= MAX_BATCH_SYMBOLS) break;
        }
        return List.copyOf(names);
    }

    /** 读取单个符号定义；同名存在多个候选且没传精确 path 时，把其余候选位置附在末尾提醒消歧 */
    private String readSingle(String symbol, String preferredPath, Integer contextLines) throws IOException {
        List<SymbolEntry> matches = locateAll(symbol, preferredPath);
        if (matches.isEmpty()) {
            return "ERROR: Symbol \"" + symbol + "\" not found in visible workspace: expected an indexed symbol";
        }
        String rendered = renderMatchedSymbol(matches.getFirst(), contextLines);
        if (matches.size() > 1 && !exactPathMatchesFirst(preferredPath, matches.getFirst())) {
            return rendered + formatOtherCandidates(matches);
        }
        return rendered;
    }

    /** 批量读取多个符号：整批只刷新一次索引，单个符号缺失时不中断整批其余结果 */
    private String readBatch(List<String> symbols, String preferredPath, Integer contextLines) throws IOException {
        // 先按需刷新提示文件和工作区索引，整批共用同一份索引状态避免重复扫盘
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(pathValidator.root());
        if (!Texts.isBlank(preferredPath)) {
            refreshSingleFile(preferredPath);
        }
        codeIndex.refreshWorkspace(REFRESH_COOLDOWN);

        // 逐个定位并渲染源码段，同名多定义且未精确命中 path 时附带其他候选列表
        List<String> sections = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            List<SymbolEntry> matches = codeGraph.locateDefinitions(
                    symbol, preferredPath, rel -> isVisible(rel, sensitiveGuard));
            if (matches.isEmpty()) {
                sections.add("Symbol \"" + symbol + "\": (not found in visible workspace)");
                continue;
            }
            String block = renderMatchedSymbol(matches.getFirst(), contextLines);
            if (matches.size() > 1 && !exactPathMatchesFirst(preferredPath, matches.getFirst())) {
                block += formatOtherCandidates(matches);
            }
            sections.add(block);
        }
        return String.join("\n---\n", sections);
    }

    /** 定位符号定义：传了具体 path 时先只刷该文件秒级命中，查不到再做工作区冷却刷新 */
    private List<SymbolEntry> locateAll(String symbol, String preferredPath) throws IOException {
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(pathValidator.root());
        List<SymbolEntry> fast = tryFastLocate(symbol, preferredPath, sensitiveGuard);
        if (!fast.isEmpty()) return fast;
        codeIndex.refreshWorkspace(REFRESH_COOLDOWN);
        return codeGraph.locateDefinitions(symbol, preferredPath, rel -> isVisible(rel, sensitiveGuard));
    }

    private List<SymbolEntry> tryFastLocate(String symbol, String preferredPath,
                                            SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (Texts.isBlank(preferredPath) || !refreshSingleFile(preferredPath)) return List.of();
        return codeGraph.locateDefinitions(symbol, preferredPath, rel -> isVisible(rel, sensitiveGuard));
    }

    /** 尝试按路径提示只刷新单个文件的符号索引，路径模糊或不存在时返回 false 交给全仓刷新 */
    private boolean refreshSingleFile(String preferredPath) {
        try {
            Path resolved = pathValidator.resolve(preferredPath);
            boolean regular = Files.isRegularFile(resolved);
            codeIndex.refreshFile(resolved);
            return regular;
        } catch (RuntimeException error) {
            log.debug("read_symbol 路径提示无法直接解析，回退全仓扫描: {}", preferredPath, error);
            return false;
        }
    }

    private boolean isVisible(String relativePath, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Path candidate = pathValidator.root().resolve(relativePath).normalize();
        return pathValidator.allows(candidate) && !sensitiveGuard.checkFile(relativePath, candidate).blocked();
    }

    /** 渲染命中的符号源码窗口并附带行指纹锚点，同时向 ReadGuard 登记读取新鲜度防并发脏读 */
    private String renderMatchedSymbol(SymbolEntry entry, Integer rawContextLines) throws IOException {
        Path resolvedFile = pathValidator.resolve(entry.relativePath());
        String stamp = readGuard.observationStamp(resolvedFile);
        List<String> lines = readNormalizedLines(resolvedFile);
        int padding = rawContextLines == null ? DEFAULT_CONTEXT_LINES : rawContextLines;
        int startLine = Math.max(1, entry.startLine() - padding);
        int endLine = Math.min(lines.size(), entry.endLine() + padding);
        String header = entry.kind() + " " + entry.name() + " (" + entry.formatLocation() + ")";
        String anchoredCode = LineFingerprint.formatWindow(lines, startLine, endLine);
        if (startLine > endLine || !readGuard.observedRead(resolvedFile, stamp, startLine, endLine, lines.size())) {
            return "ERROR: 读取期间文件已变化，请重新 read_symbol 核对原文: " + entry.relativePath();
        }
        return header + "\n" + anchoredCode;
    }

    private static boolean exactPathMatchesFirst(String preferredPath, SymbolEntry first) {
        if (Texts.isBlank(preferredPath)) {
            return false;
        }
        String normalized = preferredPath.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return first.relativePath().equals(normalized);
    }

    private static String formatOtherCandidates(List<SymbolEntry> matches) {
        int others = matches.size() - 1;
        int shown = Math.min(others, MAX_CANDIDATE_LIST);
        StringBuilder out = new StringBuilder("\nOther definitions (").append(others).append("):");
        for (int i = 1; i <= shown; i++) {
            SymbolEntry entry = matches.get(i);
            out.append("\n  - ").append(entry.kind()).append(' ').append(entry.formatLocation());
        }
        if (others > shown) {
            out.append("\n  … and ").append(others - shown).append(" more (specify path to disambiguate)");
        }
        return out.toString();
    }

    private static List<String> readNormalizedLines(Path resolvedFile) throws IOException {
        String content = FastSyntaxDiagnostics.decodeText(Files.readAllBytes(resolvedFile));
        return content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
    }
}
