package com.pilot.core.tool.code;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * 真实 LSP（Language Server Protocol）代码语义工具：支持精确跳转定义、查找全仓引用、悬停类型、文档符号与诊断。
 *
 * <p>本机缺少对应语言服务器时给出明确缺失提示并建议回退到 {@code code_symbol} / {@code search_text} / {@code code_diagnostics}，
 * 不会静默失败。
 */
public final class LspTool implements Tool.ParallelReadOnly {
    public static final String NAME = "lsp";
    private static final int MAX_RESULTS = 60;

    private final PathValidator paths;
    private final LspManager manager;

    public LspTool(PathValidator paths, LspManager manager) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "通过本机已安装的 LSP 语言服务器（TypeScript/Python/Go/Rust/C++/Java）执行精确代码语义查询："
            + "definition（跳转定义）、references（查找所有引用）、hover（类型与文档）、document_symbols（结构符号）、"
            + "diagnostics（实时诊断）及 status（查看本机可用语言服务器）。行号与列号均为 1-based。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("action",
            Map.of("type", "string", "enum",
                List.of("definition", "references", "hover", "document_symbols", "diagnostics", "status"),
                "description", "要执行的 LSP 语义动作"));
        props.put("path", ToolSchemas.string("工作区内目标源文件的相对路径（除 status 外必填）"));
        props.put("line",
            Map.of("type", "integer", "minimum", 1, "description", "目标位置行号（1-based；definition/references/hover 必填）"));
        props.put("character",
            Map.of("type", "integer", "minimum", 1, "description", "目标位置列号（1-based；definition/references/hover 必填）"));
        props.put("includeDeclaration",
            Map.of("type", "boolean", "default", true, "description", "references 是否包含符号声明本身，默认 true"));
        return ToolSchemas.object(props, List.of("action"));
    }

    @Override
    public String execute(Map<String, Object> args) {
        String action = ToolSupport.stringArg(args, "action");
        if (action == null || action.isBlank()) {
            return "ERROR: 缺少参数 action（支持 definition / references / hover / document_symbols / diagnostics / status）";
        }
        String normalized = action.strip().toLowerCase(Locale.ROOT);
        if ("status".equals(normalized)) {
            return formatStatus();
        }
        String rawPath = ToolSupport.stringArg(args, "path");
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

        try {
            LspClient client = manager.clientFor(spec);
            return switch (normalized) {
                case "definition" -> {
                    int[] pos = requirePosition(args);
                    yield formatLocations("定义位置", client.definition(file, spec.languageId(), pos[0], pos[1]));
                }
                case "references" -> {
                    int[] pos = requirePosition(args);
                    boolean includeDecl = !Boolean.FALSE.equals(args == null ? null : args.get("includeDeclaration"));
                    yield formatLocations("引用位置",
                        client.references(file, spec.languageId(), pos[0], pos[1], includeDecl));
                }
                case "hover" -> {
                    int[] pos = requirePosition(args);
                    yield formatHover(client.hover(file, spec.languageId(), pos[0], pos[1]));
                }
                case "document_symbols" ->
                    formatSymbols(paths.display(file), client.documentSymbols(file, spec.languageId()));
                case "diagnostics" ->
                    formatDiagnostics(paths.display(file), client.diagnostics(file, spec.languageId()));
                default -> "ERROR: 未知 action：" + action;
            };
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        } catch (IOException e) {
            return "ERROR: LSP 查询失败（" + spec.languageKey() + "）：" + e.getMessage()
                + "。可改用 code_symbol / search_text / code_diagnostics。";
        }
    }

    private String formatStatus() {
        StringBuilder out = new StringBuilder("本机 LSP 语言服务器状态：");
        for (Map.Entry<String, String> entry : manager.statusSummary().entrySet()) {
            out.append('\n').append("- ").append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return out.toString();
    }

    private static int[] requirePosition(Map<String, Object> args) {
        int line = intArg(args, "line");
        int character = intArg(args, "character");
        if (line < 1 || character < 1) {
            throw new IllegalArgumentException("line 与 character 必须为 >= 1 的整数（1-based）");
        }
        return new int[] {line - 1, character - 1};
    }

    private static int intArg(Map<String, Object> args, String key) {
        if (args == null || args.get(key) == null) {
            return -1;
        }
        Object raw = args.get(key);
        if (raw instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().strip());
        } catch (NumberFormatException e) {
            return -1;
        }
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

    private String formatSymbols(String displayPath, JsonNode result) {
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

    private static String formatDiagnostics(String displayPath, List<JsonNode> diagnostics) {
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
        if (rawUri == null || rawUri.isBlank()) {
            return "";
        }
        try {
            Path p = Path.of(URI.create(rawUri));
            return paths.display(p);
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
