package com.pilot.core.tool.code;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

/**
 * 真实 LSP（Language Server Protocol）代码语义工具：支持精确跳转定义、查找全仓引用、悬停类型、文档符号与诊断。
 *
 * <p>本机缺少对应语言服务器时给出明确缺失提示并建议回退到 {@code code_symbol} / {@code search_text} / {@code code_diagnostics}，
 * 不会静默失败。
 */
@ToolMeta(name = LspTool.NAME, parallelSafe = true)
public final class LspTool extends BoundTool.ParallelReadOnly<LspTool.Args> {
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
            enumValues = {"incoming", "outgoing", "both"}) String direction){
    }

    public static final String NAME = "lsp";
    private static final int MAX_RESULTS = 60;
    private static final java.time.Duration DIAGNOSTICS_WAIT_BUDGET = java.time.Duration.ofMillis(2500);

    private final PathValidator paths;
    private final LspManager manager;
    private final FileOutline structural;

    public LspTool(PathValidator paths, LspManager manager) {
        super(Args.class);
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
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
        String rawPath = args == null ? null : args.path();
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
        // LSP 正在后台预热时，结构导航动作直接走 <30ms 本地结构索引兜底，绝不阻塞等待重型语言服务器启动
        if (manager.runningClientFor(file) == null && manager.isWarming(file)) {
            String fallback = structuralFallback(normalized, rawPath, file, args);
            if (fallback != null) {
                return "（LSP 正在后台预热，已返回即时结构索引结果）\n" + fallback;
            }
        }

        try {
            LspClient client = manager.clientFor(spec);
            return switch (normalized) {
                case "definition" -> {
                    int[] pos = requirePosition(args);
                    yield formatLocations("定义位置", client.definition(file, spec.languageId(), pos[0], pos[1]));
                }
                case "references" -> {
                    int[] pos = requirePosition(args);
                    boolean includeDecl =
                        args == null || args.includeDeclaration() == null || args.includeDeclaration();
                    yield formatLocations("引用位置",
                        client.references(file, spec.languageId(), pos[0], pos[1], includeDecl));
                }
                case "hover" -> {
                    int[] pos = requirePosition(args);
                    yield formatHover(client.hover(file, spec.languageId(), pos[0], pos[1]));
                }
                case "document_symbols" ->
                    formatDocumentSymbols(paths.display(file), client.documentSymbols(file, spec.languageId()));
                case "implementation" -> {
                    int[] pos = requirePosition(args);
                    String missing = unsupported(client, spec.languageKey(), "implementationProvider",
                        "textDocument/implementation");
                    yield missing != null ? missing
                        : formatLocations("实现位置", client.implementation(file, spec.languageId(), pos[0], pos[1]));
                }
                case "type_definition" -> {
                    int[] pos = requirePosition(args);
                    String missing = unsupported(client, spec.languageKey(), "typeDefinitionProvider",
                        "textDocument/typeDefinition");
                    yield missing != null ? missing
                        : formatLocations("类型定义位置", client.typeDefinition(file, spec.languageId(), pos[0], pos[1]));
                }
                case "call_hierarchy" -> {
                    int[] pos = requirePosition(args);
                    String missing = unsupported(client, spec.languageKey(), "callHierarchyProvider",
                        "textDocument/prepareCallHierarchy");
                    yield missing != null ? missing : formatCallHierarchy(client, file, spec, pos, direction(args));
                }
                case "diagnostics" -> formatDiagnostics(paths.display(file),
                    client.diagnostics(file, spec.languageId(), DIAGNOSTICS_WAIT_BUDGET));
                default -> "ERROR: 未知 action：" + action;
            };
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

    private static int[] requirePosition(Args args) {
        int line = args == null || args.line() == null ? -1 : args.line();
        int character = args == null || args.character() == null ? -1 : args.character();
        Checks.isTrue(line >= 1 && character >= 1,
            () -> new IllegalArgumentException("line 与 character 必须是 >= 1 的整数（1-based）"));
        return new int[] {line - 1, character - 1};
    }

    /** {@code workspace/symbol}：可用 path 指定语言；不给 path 时复用任一已热启动的服务器。 */
    private String workspaceSymbols(Args args) {
        String query = args == null || args.query() == null ? "" : args.query().strip();
        String rawPath = args == null ? null : args.path();
        LspClient client;
        String languageKey;
        if (rawPath != null && !rawPath.isBlank()) {
            Path file;
            try {
                file = paths.resolve(rawPath);
            } catch (RuntimeException e) {
                return "ERROR: " + e.getMessage();
            }
            LspManager.ServerSpec spec = manager.detectForFile(file);
            if (spec.command().isEmpty()) {
                return "ERROR: " + spec.installHint();
            }
            if (manager.runningClientFor(file) == null && manager.isWarming(file) && !query.isEmpty()) {
                return "（LSP 正在后台预热，已返回即时结构索引结果）\n" + structural.search(query, "", "", "");
            }
            try {
                client = manager.clientFor(spec);
            } catch (IOException e) {
                if (!query.isEmpty()) {
                    return "（LSP 启动失败，已自动回退本地结构索引：" + e.getMessage() + "）\n" + structural.search(query, "", "", "");
                }
                return "ERROR: LSP 启动失败（" + spec.languageKey() + "）：" + e.getMessage();
            }
            languageKey = spec.languageKey();
        } else {
            client = manager.anyRunningClient();
            languageKey = "当前已运行的语言服务器";
        }
        if (client == null) {
            return "ERROR: workspace_symbols 需要 path 指定语言，或先对其他文件执行一次 LSP 查询以启动服务器；"
                + "也可改用 code_symbol / search_text。";
        }
        String missing = unsupported(client, languageKey, "workspaceSymbolProvider", "workspace/symbol");
        if (missing != null) {
            return missing;
        }
        try {
            return formatWorkspaceSymbols(paths, query, client.workspaceSymbols(query));
        } catch (IOException e) {
            if (!query.isEmpty()) {
                return "（LSP 查询失败，已自动回退本地结构索引：" + e.getMessage() + "）\n" + structural.search(query, "", "", "");
            }
            return "ERROR: LSP 查询失败（" + languageKey + "）：" + e.getMessage() + "。可改用 code_symbol / search_text。";
        }
    }

    /** 服务器明确声明不支持时给出可执行的替代路径；能力未知（未握手）时返回 {@code null} 继续尝试。 */
    private static String unsupported(LspClient client, String languageKey, String capability, String method) {
        if (client.supportsCapability(capability)) {
            return null;
        }
        return "ERROR: 当前语言服务器（" + languageKey + "）不支持 " + method + "（未声明 " + capability
            + "）；可改用 definition / references / code_symbol / search_text。";
    }

    static String formatWorkspaceSymbols(PathValidator paths, String query, JsonNode result) {
        if (result == null || !result.isArray() || result.isEmpty()) {
            return "工作区符号（query=\"" + query + "\"）：未找到结果。";
        }
        List<String> lines = new ArrayList<>();
        for (JsonNode symbol : result) {
            JsonNode location = symbol.path("location");
            JsonNode range = location.path("range");
            StringBuilder site = new StringBuilder(displayUri(paths, location.path("uri").asText("")));
            // LSP 3.17 允许 WorkspaceSymbol 不带 range；不要伪造 1:1，只显示路径
            if (range.path("start").isObject()) {
                site.append(':').append(range.path("start").path("line").asInt(0) + 1).append(':')
                    .append(range.path("start").path("character").asInt(0) + 1);
            } else if (site.isEmpty()) {
                site.append("未知位置");
            }
            lines.add(
                site + " [" + symbolKindName(symbol.path("kind").asInt(0)) + "] " + symbol.path("name").asText(""));
        }
        return collected("工作区符号（query=\"" + query + "\"，共 " + lines.size() + " 项）：", lines);
    }

    private String formatCallHierarchy(LspClient client, Path file, LspManager.ServerSpec spec, int[] pos,
        String direction) throws IOException {
        JsonNode prepared = client.prepareCallHierarchy(file, spec.languageId(), pos[0], pos[1]);
        List<JsonNode> items = new ArrayList<>();
        if (prepared != null && prepared.isArray()) {
            for (JsonNode item : prepared) {
                items.add(item);
            }
        }
        if (items.isEmpty()) {
            return "调用层次：" + paths.display(file) + " 当前位置没有可分析的函数或方法（服务器未返回调用层次条目）。";
        }
        StringBuilder out = new StringBuilder("调用层次（").append(paths.display(file)).append("）：");
        boolean wantIncoming = !"outgoing".equals(direction);
        boolean wantOutgoing = !"incoming".equals(direction);
        int shown = Math.min(items.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            JsonNode item = items.get(i);
            out.append('\n').append("- ").append(callSite(item));
            if (wantIncoming) {
                appendCalls(out, "被调用（incoming）", calls(client, item, true), "from");
            }
            if (wantOutgoing) {
                appendCalls(out, "调用了（outgoing）", calls(client, item, false), "to");
            }
        }
        if (items.size() > shown) {
            out.append("\n… 已截断，仅显示前 ").append(shown).append(" 处");
        }
        return out.toString();
    }

    /** 单侧查询失败不能丢弃另一侧结果，所以把错误和结果一起带回来。 */
    private record CallSide(JsonNode calls, String error) {
    }

    private CallSide calls(LspClient client, JsonNode item, boolean incoming) {
        try {
            return new CallSide(incoming ? client.incomingCalls(item) : client.outgoingCalls(item), null);
        } catch (IOException e) {
            return new CallSide(null, e.getMessage());
        }
    }

    private void appendCalls(StringBuilder out, String title, CallSide side, String field) {
        if (side.error() != null) {
            out.append("\n  ").append(title).append("：查询失败（").append(side.error()).append("）");
            return;
        }
        List<String> sites = new ArrayList<>();
        if (side.calls() != null && side.calls().isArray()) {
            for (JsonNode call : side.calls()) {
                sites.add(callSite(call.path(field)));
                if (sites.size() >= 10) {
                    break;
                }
            }
        }
        out.append("\n  ").append(title).append("：").append(sites.isEmpty() ? "无" : String.join("；", sites));
    }

    private String callSite(JsonNode item) {
        JsonNode range = item.path("selectionRange");
        if (!range.path("start").isObject()) {
            // 部分服务器只给 range 不给 selectionRange
            range = item.path("range");
        }
        JsonNode start = range.path("start");
        String name = item.path("name").asText("");
        String uri = displayUri(item.path("uri").asText(""));
        String position = start.isObject()
            ? ":" + (start.path("line").asInt(0) + 1) + ":" + (start.path("character").asInt(0) + 1) : "";
        String location = uri + position;
        if (location.isEmpty()) {
            return name.isEmpty() ? "未知位置" : name;
        }
        return name.isEmpty() ? location : name + " @ " + location;
    }

    private static String direction(Args args) {
        String raw = args == null || args.direction() == null ? "" : args.direction().strip().toLowerCase(Locale.ROOT);
        return switch (raw) {
            case "incoming", "outgoing" -> raw;
            default -> "both";
        };
    }

    private static String collected(String title, List<String> lines) {
        StringBuilder out = new StringBuilder(title);
        int shown = Math.min(lines.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            out.append('\n').append(lines.get(i));
        }
        if (lines.size() > shown) {
            out.append("\n… 已截断，仅显示前 ").append(shown).append(" 项");
        }
        return out.toString();
    }

    private String formatLocations(String title, JsonNode result) {
        if (result == null || result.isNull()) {
            return title + "：未找到结果。";
        }
        List<JsonNode> nodes = new ArrayList<>();
        if (result.isArray()) {
            for (JsonNode item : result) {
                nodes.add(item);
            }
        } else if (result.isObject()) {
            nodes.add(result);
        }
        if (nodes.isEmpty()) {
            return title + "：未找到结果。";
        }
        StringBuilder out = new StringBuilder(title).append("（共 ").append(nodes.size()).append(" 处）：");
        int shown = Math.min(nodes.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            JsonNode item = nodes.get(i);
            String uri = item.has("targetUri") ? item.get("targetUri").asText("") : item.path("uri").asText("");
            JsonNode range = item.has("targetSelectionRange") ? item.get("targetSelectionRange")
                : (item.has("targetRange") ? item.get("targetRange") : item.path("range"));
            int line = range.path("start").path("line").asInt(0) + 1;
            int col = range.path("start").path("character").asInt(0) + 1;
            out.append('\n').append(displayUri(uri)).append(':').append(line).append(':').append(col);
        }
        if (nodes.size() > MAX_RESULTS) {
            out.append("\n… 已截断，仅显示前 ").append(MAX_RESULTS).append(" 处");
        }
        return out.toString();
    }

    private static String formatHover(JsonNode result) {
        if (result == null || result.isNull() || !result.has("contents")) {
            return "未获取到悬停类型或文档信息。";
        }
        String text = extractHoverText(result.get("contents")).strip();
        return text.isEmpty() ? "未获取到悬停类型或文档信息。" : text;
    }

    private static String extractHoverText(JsonNode contents) {
        if (contents == null || contents.isNull()) {
            return "";
        }
        if (contents.isTextual()) {
            return contents.asText();
        }
        if (contents.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode item : contents) {
                String part = extractHoverText(item).strip();
                if (!part.isEmpty()) {
                    parts.add(part);
                }
            }
            return String.join("\n\n", parts);
        }
        if (contents.isObject() && contents.has("value")) {
            return contents.get("value").asText("");
        }
        return contents.toString();
    }

    static String formatDocumentSymbols(String displayPath, JsonNode result) {
        if (result == null || !result.isArray() || result.isEmpty()) {
            return displayPath + "：LSP 未返回文档符号。";
        }
        List<String> lines = new ArrayList<>();
        collectSymbols(result, 0, lines);
        StringBuilder out = new StringBuilder(displayPath).append("（LSP 文档符号，共 ").append(lines.size()).append(" 项）：");
        int shown = Math.min(lines.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            out.append('\n').append(lines.get(i));
        }
        if (lines.size() > MAX_RESULTS) {
            out.append("\n… 已截断，仅显示前 ").append(MAX_RESULTS).append(" 项");
        }
        return out.toString();
    }

    private static void collectSymbols(JsonNode array, int depth, List<String> lines) {
        for (JsonNode sym : array) {
            String name = sym.path("name").asText("");
            int kind = sym.path("kind").asInt(0);
            JsonNode range = sym.has("selectionRange") ? sym.get("selectionRange")
                : (sym.has("range") ? sym.get("range") : sym.path("location").path("range"));
            int line = range.path("start").path("line").asInt(0) + 1;
            String indent = "  ".repeat(Math.min(depth, 4));
            lines.add(indent + "L" + line + ": [" + symbolKindName(kind) + "] " + name);
            JsonNode children = sym.get("children");
            if (children != null && children.isArray() && !children.isEmpty()) {
                collectSymbols(children, depth + 1, lines);
            }
        }
    }

    static String formatDiagnostics(String displayPath, java.util.Optional<List<JsonNode>> diagnosticsOpt) {
        if (diagnosticsOpt == null || diagnosticsOpt.isEmpty()) {
            return displayPath + "：LSP 等待诊断超时（服务器可能仍在后台分析，请稍后重试或改用 code_diagnostics）。";
        }
        List<JsonNode> diagnostics = diagnosticsOpt.get();
        if (diagnostics == null || diagnostics.isEmpty()) {
            return displayPath + "：无 LSP 诊断错误。";
        }
        StringBuilder out =
            new StringBuilder(displayPath).append("（LSP 诊断，共 ").append(diagnostics.size()).append(" 条）：");
        int shown = Math.min(diagnostics.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            JsonNode d = diagnostics.get(i);
            int line = d.path("range").path("start").path("line").asInt(0) + 1;
            int col = d.path("range").path("start").path("character").asInt(0) + 1;
            String severity = switch (d.path("severity").asInt(1)) {
                case 1 -> "error";
                case 2 -> "warning";
                case 3 -> "info";
                default -> "hint";
            };
            String msg = d.path("message").asText("").replace('\n', ' ').strip();
            out.append('\n').append(displayPath).append(':').append(line).append(':').append(col).append(": [")
                .append(severity).append("] ").append(msg);
        }
        return out.toString();
    }

    private String displayUri(String rawUri) {
        return displayUri(paths, rawUri);
    }

    private static String displayUri(PathValidator paths, String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "";
        }
        try {
            Path p = Path.of(URI.create(rawUri));
            return paths.display(p).replace('\\', '/');
        } catch (RuntimeException e) {
            return rawUri;
        }
    }

    private static String symbolKindName(int kind) {
        return switch (kind) {
            case 2 -> "module";
            case 3 -> "namespace";
            case 5 -> "class";
            case 6 -> "method";
            case 7 -> "property";
            case 8 -> "field";
            case 9 -> "constructor";
            case 10 -> "enum";
            case 11 -> "interface";
            case 12 -> "function";
            case 13 -> "variable";
            case 14 -> "constant";
            case 23 -> "struct";
            default -> "symbol";
        };
    }
}
