// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.edit.LineFingerprint;
import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 并行只读工具：按符号名精准读取类/函数/方法定义，并附带可直接用于 {@code anchored_edit} 的行指纹锚点。
 */
@ToolMeta(name = ToolNames.READ_SYMBOL, parallelSafe = true,
    description = "按符号名精准读取类/函数/方法源码并附带行指纹锚点（line:xx），避免整文件读取浪费上下文。")
public final class ReadSymbolTool extends BoundTool.ParallelReadOnly<ReadSymbolTool.Args> {
    public static final String NAME = ToolNames.READ_SYMBOL;
    private static final Logger LOGGER = LoggerFactory.getLogger(ReadSymbolTool.class);
    private static final int DEFAULT_CONTEXT_LINES = 2;
    /** 未指定文件时全仓增量扫描的冷却窗口，避免并行 read_symbol 反复遍历工作区。 */
    private static final Duration REFRESH_COOLDOWN = Duration.ofSeconds(2);

    /** {@code read_symbol} 工具参数。 */
    public record Args(@Param(desc = "要读取的符号名称（类名、接口名、函数名或方法名）") String symbol,
        @Param(required = false, desc = "可选：优先匹配的工作区相对路径或路径后缀") String path,
        @Param(required = false, name = "context_lines", desc = "可选：前后额外附带的上下文行数（0-30，默认 2）", min = 0, max = 30,
            clamp = true) Integer contextLines) {
    }

    private final PathValidator pathValidator;
    private final CodeIndex codeIndex;
    private final CodeGraph codeGraph;
    private final ReadGuard readGuard;

    /**
     * 使用默认增量索引构造符号读取工具。
     *
     * <p>示例：{@code ReadSymbolTool tool = new ReadSymbolTool(pathValidator, readGuard);}
     */
    public ReadSymbolTool(PathValidator pathValidator, ReadGuard readGuard) {
        this(pathValidator, new CodeIndex(Objects.requireNonNull(pathValidator, "pathValidator").root()), readGuard);
    }

    /**
     * 使用共享增量索引构造符号读取工具，与其他代码图工具共享内存缓存。
     *
     * <p>示例：{@code ReadSymbolTool tool = new ReadSymbolTool(pathValidator, index, readGuard);}
     */
    public ReadSymbolTool(PathValidator pathValidator, CodeIndex codeIndex, ReadGuard readGuard) {
        super(Args.class);
        this.pathValidator = Objects.requireNonNull(pathValidator, "pathValidator must not be null");
        this.codeIndex = Objects.requireNonNull(codeIndex, "codeIndex must not be null");
        this.codeGraph = new CodeGraph(this.codeIndex);
        this.readGuard = readGuard == null ? ReadGuard.allowAll() : readGuard;
    }

    @Override
    public String execute(Args args) {
        try {
            Optional<SymbolEntry> match = locate(args);
            if (match.isEmpty()) {
                return "ERROR: Symbol \"" + args.symbol()
                    + "\" not found in visible workspace: expected an indexed symbol";
            }
            return renderMatchedSymbol(match.get(), args.contextLines());
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("read_symbol 查询符号 {} 失败", args.symbol(), failure);
            return "ERROR: read_symbol failed for \"" + args.symbol() + "\": " + failure.getMessage();
        }
    }

    /**
     * 定位符号：路径确实是现有普通文件时先走单文件快路径；
     * 快路径没命中（后缀式路径、目录、已删文件或冷索引）就回退一次带冷却的全仓增量扫描。
     */
    private Optional<SymbolEntry> locate(Args args) throws IOException {
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(pathValidator.root());
        String preferredPath = args.path();
        if (preferredPath != null && !preferredPath.isBlank() && refreshSingleFile(preferredPath)) {
            Optional<SymbolEntry> fast =
                codeGraph.locateDefinition(args.symbol(), preferredPath, rel -> isVisible(rel, sensitiveGuard));
            if (fast.isPresent()) {
                return fast;
            }
        }
        codeIndex.refreshWorkspace(REFRESH_COOLDOWN);
        return codeGraph.locateDefinition(args.symbol(), preferredPath, rel -> isVisible(rel, sensitiveGuard));
    }

    /** @return 路径是否指向现有普通文件（可以只靠单文件刷新）。 */
    private boolean refreshSingleFile(String preferredPath) {
        try {
            Path resolved = pathValidator.resolve(preferredPath);
            boolean regular = Files.isRegularFile(resolved);
            // 目录/已删除文件也刷新一次：让索引丢掉可能残留的旧快照
            codeIndex.refreshFile(resolved);
            return regular;
        } catch (RuntimeException error) {
            // 后缀式路径提示解析不出文件（或越界），交给全仓扫描
            LOGGER.debug("read_symbol 路径提示无法直接解析，回退全仓扫描: {}", preferredPath, error);
            return false;
        }
    }

    private boolean isVisible(String relativePath, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Path candidate = pathValidator.root().resolve(relativePath).normalize();
        return pathValidator.allows(candidate) && !sensitiveGuard.checkFile(relativePath, candidate).blocked();
    }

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

    private static List<String> readNormalizedLines(Path resolvedFile) throws IOException {
        String content = Files.readString(resolvedFile, StandardCharsets.UTF_8);
        return content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
    }
}
