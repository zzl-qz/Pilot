package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

/**
 * 真实 LSP（Language Server Protocol）代码语义工具：支持精确跳转定义、查找全仓引用、悬停类型、文档符号与实时诊断；
 * 本机缺少语言服务器或后台预热中时给出明确提示或即时本地结构索引兜底
 */
@ToolMeta(name = LspTool.NAME, parallelSafe = true)
public class LspTool extends BoundTool.ParallelReadOnly<LspTool.Args> {

    public record Args(@Param(desc = "要执行的 LSP 语义动作", enumValues = {
        "definition", "references", "hover", "document_symbols", "diagnostics", "workspace_symbols", "implementation",
        "type_definition", "call_hierarchy", "status"}) String action,
        @Param(desc = "工作区内目标源文件的相对路径（除 status 外必填；workspace_symbols 可省略以复用已启动服务器）", required = false) String path,
        @Param(desc = "目标位置行号（1-based；definition/references/hover/implementation/type_definition/call_hierarchy 必填）",
            required = false, min = 1) Integer line,
        @Param(desc = "目标位置列号（1-based；definition/references/hover/implementation/type_definition/call_hierarchy 必填）",
            required = false, min = 1) Integer character,
        @Param(desc = "references 是否包含符号声明本身，默认 true", required = false) Boolean includeDeclaration,
        @Param(desc = "workspace_symbols 的符号查询串，可为空串表示列出工作区符号", required = false) String query,
        @Param(desc = "call_hierarchy 查询方向：incoming / outgoing / both（默认 both）", required = false,
            enumValues = {"incoming", "outgoing", "both"}) String direction) {
    }

    public static final String NAME = "lsp";
    private static final Duration DIAGNOSTICS_WAIT_BUDGET = Duration.ofMillis(2500); // 单次诊断动作的最长等待预算

    private final PathValidator paths; // 工作区路径校验器
    private final LspManager manager; // 工作区语言服务器管理器
    private final FileOutline structural; // LSP 预热或失败时的本地结构索引兜底器

    public LspTool(PathValidator paths, LspManager manager) {
        super(Args.class);
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.manager = Checks.isNotNull(manager, "LSP 管理器不能为空");
        this.structural = new FileOutline(this.paths, RepoMapCache.shared());
    }

    @Override
    public String description() {
        return "通过本机已安装的 LSP 语言服务器（TypeScript/Python/Go/Rust/C++/Java）执行精确代码语义查询："
            + "definition（跳转定义）、references（查找所有引用）、hover（类型与文档）、document_symbols（结构符号）、"
            + "implementation（实现位置）、type_definition（类型定义）、workspace_symbols（全工作区符号）、"
            + "call_hierarchy（调用层次）、diagnostics（实时诊断）及 status（查看本机可用语言服务器）。行号与列号均为 1-based。";
    }

    @Override
    public String execute(Args args) {
        String action = args == null ? null : args.action();
        if (action == null || action.isBlank()) {
            return "ERROR: 缺少参数 action（支持 definition / references / hover / document_symbols / diagnostics / "
                + "workspace_symbols / implementation / type_definition / call_hierarchy / status）";
        }
        String normalized = action.strip().toLowerCase(Locale.ROOT);
        if ("status".equals(normalized)) {
            return formatStatus();
        }
        if ("workspace_symbols".equals(normalized)) {
            return workspaceSymbols(args);
        }

        // 1. 解析并校验目标文件与对应语言服务器规格
        String rawPath = args.path();
        if (rawPath == null || rawPath.isBlank()) {
            return "ERROR: " + normalized + " 需要提供工作区内的文件 path";
        }
        Path file;
        try {
            file = paths.resolve(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (!Files.isRegularFile(file)) {
            return "ERROR: 文件不存在或不是普通文件：" + rawPath;
        }
        LspManager.ServerSpec spec = manager.detectForFile(file);
        if (spec.command().isEmpty()) {
            return "ERROR: " + spec.installHint();
        }

        // 2. 后台预热期间优先返回 <30ms 本地结构索引兜底，不阻塞等待重型语言服务器冷启动
        String warmingFallback = tryWarmingFallback(normalized, rawPath, file, args);
        if (warmingFallback != null) return warmingFallback;

        // 3. 按动作派发真实 LSP 语义查询，并在 IO 异常时降级到本地结构索引
        try {
            LspClient client = manager.clientFor(spec);
            return dispatchAction(normalized, action, args, client, file, spec);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        } catch (IOException e) {
            String fallback = structuralFallback(normalized, rawPath, file, args);
            if (fallback != null) {
                return "（LSP 查询失败，已自动回退本地结构索引：" + e.getMessage() + "）\n" + fallback;
            }
            return "ERROR: LSP 查询失败（" + spec.languageKey() + "）：" + e.getMessage()
                + "。可改用 code_symbol / search_text / code_diagnostics。";
        }
    }

    static String formatWorkspaceSymbols(PathValidator paths, String query, JsonNode result) {
        return LspToolFormatter.formatWorkspaceSymbols(paths, query, result);
    }

    static String formatDocumentSymbols(String displayPath, JsonNode result) {
        return LspToolFormatter.formatDocumentSymbols(displayPath, result);
    }

    static String formatDiagnostics(String displayPath, Optional<List<JsonNode>> diagnosticsOpt) {
        return LspToolFormatter.formatDiagnostics(displayPath, diagnosticsOpt);
    }

    private String dispatchAction(String normalized, String rawAction, Args args, LspClient client, Path file,
        LspManager.ServerSpec spec) throws IOException {
        return switch (normalized) {
            case "definition" -> {
                int[] pos = requirePosition(args);
                yield LspToolFormatter.formatLocations(paths, "定义位置",
                    client.definition(file, spec.languageId(), pos[0], pos[1]));
            }
            case "references" -> {
                int[] pos = requirePosition(args);
                boolean includeDecl = args == null || args.includeDeclaration() == null || args.includeDeclaration();
                yield LspToolFormatter.formatLocations(paths, "引用位置",
                    client.references(file, spec.languageId(), pos[0], pos[1], includeDecl));
            }
            case "hover" -> {
                int[] pos = requirePosition(args);
                yield LspToolFormatter.formatHover(client.hover(file, spec.languageId(), pos[0], pos[1]));
            }
            case "document_symbols" ->
                LspToolFormatter.formatDocumentSymbols(paths.display(file), client.documentSymbols(file, spec.languageId()));
            case "implementation" -> {
                int[] pos = requirePosition(args);
                String missing = unsupported(client, spec.languageKey(), "implementationProvider",
                    "textDocument/implementation");
                yield missing != null ? missing : LspToolFormatter.formatLocations(paths, "实现位置",
                    client.implementation(file, spec.languageId(), pos[0], pos[1]));
            }
            case "type_definition" -> {
                int[] pos = requirePosition(args);
                String missing = unsupported(client, spec.languageKey(), "typeDefinitionProvider",
                    "textDocument/typeDefinition");
                yield missing != null ? missing : LspToolFormatter.formatLocations(paths, "类型定义位置",
                    client.typeDefinition(file, spec.languageId(), pos[0], pos[1]));
            }
            case "call_hierarchy" -> {
                int[] pos = requirePosition(args);
                String missing = unsupported(client, spec.languageKey(), "callHierarchyProvider",
                    "textDocument/prepareCallHierarchy");
                yield missing != null ? missing
                    : LspToolFormatter.formatCallHierarchy(paths, client, file, spec, pos, direction(args));
            }
            case "diagnostics" -> LspToolFormatter.formatDiagnostics(paths.display(file),
                client.diagnostics(file, spec.languageId(), DIAGNOSTICS_WAIT_BUDGET));
            default -> "ERROR: 未知 action：" + rawAction;
        };
    }

    private String structuralFallback(String action, String rawPath, Path file, Args args) {
        return switch (action) {
            case "document_symbols" -> {
                String out = structural.outline(rawPath);
                yield out.startsWith("ERROR:") ? null : out;
            }
            case "definition" -> {
                if (args == null || args.line() == null || args.character() == null) {
                    yield null;
                }
                String ident = FileOutline.identifierAt(file, args.line(), args.character());
                if (ident.isEmpty()) {
                    yield null;
                }
                String out = structural.findDefinition(ident, "", "", "");
                yield out.startsWith("ERROR:") ? null : out;
            }
            case "references" -> {
                if (args == null || args.line() == null || args.character() == null) {
                    yield null;
                }
                String ident = FileOutline.identifierAt(file, args.line(), args.character());
                if (ident.isEmpty()) {
                    yield null;
                }
                String out = structural.references(ident, "", "");
                yield out.startsWith("ERROR:") ? null : out;
            }
            default -> null;
        };
    }

    private String formatStatus() {
        StringBuilder out = new StringBuilder("本机 LSP 语言服务器状态：");
        for (Map.Entry<String, String> entry : manager.statusSummary().entrySet()) {
            out.append('\n').append("- ").append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return out.toString();
    }

    private String tryWarmingFallback(String normalized, String rawPath, Path file, Args args) {
        if (manager.runningClientFor(file) != null || !manager.isWarming(file)) return null;
        String fallback = structuralFallback(normalized, rawPath, file, args);
        return fallback == null ? null : "（LSP 正在后台预热，已返回即时结构索引结果）\n" + fallback;
    }

    /**
     * workspace/symbol 查询：可用 path 指定语言；不给 path 时复用任一已热启动的服务器
     */
    private String workspaceSymbols(Args args) {
        String query = args == null || args.query() == null ? "" : args.query().strip();
        String rawPath = args == null ? null : args.path();
        if (rawPath != null && !rawPath.isBlank()) return workspaceSymbolsForPath(rawPath, query);
        return queryWorkspaceSymbols(manager.anyRunningClient(), "当前已运行的语言服务器", query);
    }

    private String workspaceSymbolsForPath(String rawPath, String query) {
        Path file;
        try {
            file = paths.resolve(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        LspManager.ServerSpec spec = manager.detectForFile(file);
        if (spec.command().isEmpty()) return "ERROR: " + spec.installHint();
        if (manager.runningClientFor(file) == null && manager.isWarming(file) && !query.isEmpty()) {
            return "（LSP 正在后台预热，已返回即时结构索引结果）\n" + structural.search(query, "", "", "");
        }
        LspClient client;
        try {
            client = manager.clientFor(spec);
        } catch (IOException e) {
            if (!query.isEmpty()) {
                return "（LSP 启动失败，已自动回退本地结构索引：" + e.getMessage() + "）\n" + structural.search(query, "", "", "");
            }
            return "ERROR: LSP 启动失败（" + spec.languageKey() + "）：" + e.getMessage();
        }
        return queryWorkspaceSymbols(client, spec.languageKey(), query);
    }

    private String queryWorkspaceSymbols(LspClient client, String languageKey, String query) {
        if (client == null) {
            return "ERROR: workspace_symbols 需要 path 指定语言，或先对其他文件执行一次 LSP 查询以启动服务器；"
                + "也可改用 code_symbol / search_text。";
        }
        String missing = unsupported(client, languageKey, "workspaceSymbolProvider", "workspace/symbol");
        if (missing != null) return missing;
        try {
            return formatWorkspaceSymbols(paths, query, client.workspaceSymbols(query));
        } catch (IOException e) {
            if (!query.isEmpty()) {
                return "（LSP 查询失败，已自动回退本地结构索引：" + e.getMessage() + "）\n" + structural.search(query, "", "", "");
            }
            return "ERROR: LSP 查询失败（" + languageKey + "）：" + e.getMessage() + "。可改用 code_symbol / search_text。";
        }
    }

    private static int[] requirePosition(Args args) {
        int line = args == null || args.line() == null ? -1 : args.line();
        int character = args == null || args.character() == null ? -1 : args.character();
        Checks.isTrue(line >= 1 && character >= 1, "line 与 character 必须是 >= 1 的整数（1-based）");
        return new int[] {line - 1, character - 1};
    }

    /**
     * 服务器明确声明不支持时给出可执行替代路径；能力未知（未握手）时返回 null 继续尝试
     */
    private static String unsupported(LspClient client, String languageKey, String capability, String method) {
        if (client.supportsCapability(capability)) {
            return null;
        }
        return "ERROR: 当前语言服务器（" + languageKey + "）不支持 " + method + "（未声明 " + capability
            + "）；可改用 definition / references / code_symbol / search_text。";
    }

    private static String direction(Args args) {
        String raw = args == null || args.direction() == null ? "" : args.direction().strip().toLowerCase(Locale.ROOT);
        return switch (raw) {
            case "incoming", "outgoing" -> raw;
            default -> "both";
        };
    }
}
