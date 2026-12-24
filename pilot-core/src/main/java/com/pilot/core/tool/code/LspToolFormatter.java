package com.pilot.core.tool.code;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * LSP 语义查询结果格式化工具：将定义、引用、悬停、文档符号、工作区符号、调用层次与诊断 JSON 节点渲染为面向模型的紧凑文本
 */
final class LspToolFormatter {

    private static final int MAX_RESULTS = 60; // 单次展示结果条目上限
    private static final int MAX_CALL_SITES = 10; // 调用层次单侧最多展示的调用点数量

    /**
     * 调用层次单侧查询结果：单侧失败时保留错误信息，避免吞掉另一侧已成功返回的数据
     */
    @Getter
    private static class CallSide {
        private final JsonNode calls; // 单侧调用数组节点
        private final String error; // 单侧查询失败原因（成功时为 null）

        private CallSide(JsonNode calls, String error) {
            this.calls = calls;
            this.error = error;
        }
    }

    private LspToolFormatter() {
    }

    /** 格式化 Location / LocationLink（单对象或数组），统一转成相对路径:1-based行:列并截断到 MAX_RESULTS */
    static String formatLocations(PathValidator paths, String title, JsonNode result) {
        if (result == null || result.isNull()) {
            return title + "：未找到结果。";
        }

        // 兼容单个 Location 对象和 Location[]/LocationLink[] 数组两种返回形态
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

        // LocationLink 用 targetUri + targetSelectionRange，普通 Location 用 uri + range
        StringBuilder out = new StringBuilder(title).append("（共 ").append(nodes.size()).append(" 处）：");
        int shown = Math.min(nodes.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            JsonNode item = nodes.get(i);
            String uri = item.has("targetUri") ? item.get("targetUri").asText("") : item.path("uri").asText("");
            JsonNode range = item.has("targetSelectionRange") ? item.get("targetSelectionRange")
                : (item.has("targetRange") ? item.get("targetRange") : item.path("range"));
            int line = range.path("start").path("line").asInt(0) + 1;
            int col = range.path("start").path("character").asInt(0) + 1;
            out.append('\n').append(displayUri(paths, uri)).append(':').append(line).append(':').append(col);
        }
        if (nodes.size() > MAX_RESULTS) {
            out.append("\n… 已截断，仅显示前 ").append(MAX_RESULTS).append(" 处");
        }
        return out.toString();
    }

    /** 格式化悬停类型与文档提示 */
    static String formatHover(JsonNode result) {
        if (result == null || result.isNull() || !result.has("contents")) {
            return "未获取到悬停类型或文档信息。";
        }
        String text = extractHoverText(result.get("contents")).strip();
        return text.isEmpty() ? "未获取到悬停类型或文档信息。" : text;
    }

    /** 格式化单文件树形文档符号大纲，超过 MAX_RESULTS 项时截断 */
    static String formatDocumentSymbols(String displayPath, JsonNode result) {
        if (result == null || !result.isArray() || result.isEmpty()) {
            return displayPath + "：LSP 未返回文档符号。";
        }

        // 递归拍平带缩进的树形符号后，按上限拼接展示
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

    /** 格式化工作区全局符号列表，兼容不带 range 的 LSP 3.17 WorkspaceSymbol */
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

    /** 格式化单文件实时诊断：区分“等待超时（Optional.empty）”和“确实 0 报错（空列表）”两种语义 */
    static String formatDiagnostics(String displayPath, Optional<List<JsonNode>> diagnosticsOpt) {
        // Optional.empty 表示在预算内没等到服务端回报，不能误报成“无错误”
        if (diagnosticsOpt == null || diagnosticsOpt.isEmpty()) {
            return displayPath + "：LSP 等待诊断超时（服务器可能仍在后台分析，请稍后重试或改用 code_diagnostics）。";
        }
        List<JsonNode> diagnostics = diagnosticsOpt.get();
        if (diagnostics == null || diagnostics.isEmpty()) {
            return displayPath + "：无 LSP 诊断错误。";
        }

        // 把 0-based 行列转 1-based、映射严重级别，并把多行消息压成单行输出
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

    /** 查调用层次：先 prepareCallHierarchy 拿到锚点条目，再按 direction 分别查被调用（incoming）和调用了谁（outgoing） */
    static String formatCallHierarchy(PathValidator paths, LspClient client, Path file, LspManager.ServerSpec spec,
        int[] pos, String direction) throws IOException {
        // 1. 先定位光标处可分析的函数/方法节点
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

        // 2. 逐项按请求方向拉取 incoming/outgoing；单侧失败单独报错不吞另一侧结果
        StringBuilder out = new StringBuilder("调用层次（").append(paths.display(file)).append("）：");
        boolean wantIncoming = !"outgoing".equals(direction);
        boolean wantOutgoing = !"incoming".equals(direction);
        int shown = Math.min(items.size(), MAX_RESULTS);
        for (int i = 0; i < shown; i++) {
            JsonNode item = items.get(i);
            out.append('\n').append("- ").append(callSite(paths, item));
            if (wantIncoming) {
                appendCalls(paths, out, "被调用（incoming）", fetchCalls(client, item, true), "from");
            }
            if (wantOutgoing) {
                appendCalls(paths, out, "调用了（outgoing）", fetchCalls(client, item, false), "to");
            }
        }
        if (items.size() > shown) {
            out.append("\n… 已截断，仅显示前 ").append(shown).append(" 处");
        }
        return out.toString();
    }

    /** 拉取单侧调用关系，捕获 IOException 包装成 CallSide.error，避免整次查询全挂 */
    private static CallSide fetchCalls(LspClient client, JsonNode item, boolean incoming) {
        try {
            return new CallSide(incoming ? client.incomingCalls(item) : client.outgoingCalls(item), null);
        } catch (IOException e) {
            return new CallSide(null, e.getMessage());
        }
    }

    private static void appendCalls(PathValidator paths, StringBuilder out, String title, CallSide side, String field) {
        if (side.getError() != null) {
            out.append("\n  ").append(title).append("：查询失败（").append(side.getError()).append("）");
            return;
        }
        List<String> sites = collectCallSites(paths, side.getCalls(), field);
        out.append("\n  ").append(title).append("：").append(sites.isEmpty() ? "无" : String.join("；", sites));
    }

    private static List<String> collectCallSites(PathValidator paths, JsonNode calls, String field) {
        if (calls == null || !calls.isArray()) return List.of();
        List<String> sites = new ArrayList<>();
        for (JsonNode call : calls) {
            sites.add(callSite(paths, call.path(field)));
            if (sites.size() >= MAX_CALL_SITES) break;
        }
        return sites;
    }

    private static String callSite(PathValidator paths, JsonNode item) {
        JsonNode range = item.path("selectionRange");
        if (!range.path("start").isObject()) {
            // 部分服务器只给 range 不给 selectionRange
            range = item.path("range");
        }
        JsonNode start = range.path("start");
        String name = item.path("name").asText("");
        String uri = displayUri(paths, item.path("uri").asText(""));
        String position = start.isObject()
            ? ":" + (start.path("line").asInt(0) + 1) + ":" + (start.path("character").asInt(0) + 1) : "";
        String location = uri + position;
        if (location.isEmpty()) {
            return name.isEmpty() ? "未知位置" : name;
        }
        return name.isEmpty() ? location : name + " @ " + location;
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

    private static String extractHoverText(JsonNode contents) {
        if (contents == null || contents.isNull()) return "";
        if (contents.isTextual()) return contents.asText();
        if (contents.isArray()) return extractHoverArray(contents);
        if (contents.isObject() && contents.has("value")) return contents.get("value").asText("");
        return contents.toString();
    }

    private static String extractHoverArray(JsonNode contents) {
        List<String> parts = new ArrayList<>();
        for (JsonNode item : contents) {
            String part = extractHoverText(item).strip();
            if (!part.isEmpty()) parts.add(part);
        }
        return String.join("\n\n", parts);
    }

    /** 递归展开文档符号树，最多缩进 4 级，兼容 DocumentSymbol 与扁平 SymbolInformation 两种协议格式 */
    private static void collectSymbols(JsonNode array, int depth, List<String> lines) {
        // 优先取 selectionRange（符号名精确行），兼容旧服务端给的 range 或 location.range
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

    /** 把 file:// URI 转成工作区相对斜杠路径，非法 URI 原样返回兜底 */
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

    /** 把 LSP 协议的 SymbolKind 枚举编号映射为易读的英文类型名 */
    private static String symbolKindName(int kind) {
        // 仅映射日常阅读高频的符号种类，其余冷门编号统一归为 symbol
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
