package com.pilot.server.ide;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.pilot.core.util.HostOs;
import com.pilot.server.ide.IdeIntelligenceService.DiagnosticItem;
import com.pilot.server.ide.IdeLspService.CodeActionItem;
import com.pilot.server.ide.IdeLspService.TextEditItem;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * LSP 协议编解码与安装指引协作者：负责 Hover Markdown 抽取、CodeAction 编辑解析、实时诊断映射及跨平台安装提示。
 */
final class IdeLspProtocolCodec {

    private static final int MAX_CODE_ACTIONS = 24; // 单次返回的快速修复上限
    private static final int MAX_LIVE_DIAGS = 120; // 单次返回的实时诊断条数上限

    private IdeLspProtocolCodec() {
    }

    /** 将 LSP Hover 响应中的 MarkupContent 或 MarkedString 数组归一化为 Markdown 文本 */
    static String extractHoverMarkdown(JsonNode result) {
        if (result == null || result.isNull() || !result.has("contents")) return "";
        JsonNode contents = result.get("contents");
        if (contents == null || contents.isNull()) return "";
        if (contents.isString() || contents.isObject()) return extractSingleMarkedString(contents);
        if (!contents.isArray()) return "";
        List<String> parts = new ArrayList<>();
        for (JsonNode entry : contents) {
            String piece = extractSingleMarkedString(entry);
            if (piece.isBlank()) continue;
            parts.add(piece);
        }
        return String.join("\n\n", parts);
    }

    /** 解析 LSP CodeAction 响应并仅保留命中当前目标文件的文本编辑项 */
    static List<CodeActionItem> parseCodeActions(JsonNode result, Path targetFile) {
        if (result == null || !result.isArray()) {
            return List.of();
        }
        String targetUri = canonicalUri(targetFile);
        List<CodeActionItem> out = new ArrayList<>();
        for (JsonNode item : result) {
            if (out.size() >= MAX_CODE_ACTIONS || item == null || !item.isObject()) {
                continue;
            }
            String title = item.path("title").asString("").strip();
            if (title.isEmpty()) {
                continue;
            }
            // 一个建议可能会改好几个文件，这里的编辑器只接收当前文件的替换内容。
            List<TextEditItem> edits = extractTargetEdits(item.path("edit"), targetUri);
            if (edits.isEmpty()) {
                continue;
            }
            String kind = item.path("kind").asString("").strip();
            boolean preferred = item.path("isPreferred").asBoolean(false);
            out.add(new CodeActionItem(title, kind, preferred, edits));
        }
        return List.copyOf(out);
    }

    /** 将 LSP publishDiagnostics 原始列表转换为 IDE 诊断项（1-based 行列号） */
    static List<DiagnosticItem> parseDiagnostics(String relPath, List<JsonNode> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<DiagnosticItem> out = new ArrayList<>();
        for (JsonNode diag : raw) {
            if (out.size() >= MAX_LIVE_DIAGS || diag == null || !diag.isObject()) {
                continue;
            }
            String message = diag.path("message").asString("").strip();
            if (message.isEmpty()) {
                continue;
            }
            // 语言服务从 0 开始数行列，交给编辑器时统一从 1 开始。
            JsonNode range = diag.path("range");
            JsonNode start = range.path("start");
            int line = Math.max(1, start.path("line").asInt(0) + 1);
            int col = Math.max(1, start.path("character").asInt(0) + 1);
            DiagnosticEnd end = parseDiagnosticEnd(range.path("end"), line, col);
            // 界面把提示和一般信息放在一类，警告和错误分别显示。
            int sevCode = diag.path("severity").asInt(1);
            String severity = switch (sevCode) {
                case 2 -> "warning";
                case 3, 4 -> "info";
                default -> "error";
            };
            String code = diag.has("code") && !diag.get("code").isNull() ? diag.get("code").asString("") : "";
            String source = diag.path("source").asString("lsp").strip();
            out.add(new DiagnosticItem(relPath, line, col, severity, code, message, source.isEmpty() ? "lsp" : source,
                end.getLine(), end.getColumn()));
        }
        return List.copyOf(out);
    }

    /** 按当前操作系统返回语言服务器的安装提示命令 */
    static String friendlyInstallCommand(String lang) {
        return friendlyInstallCommand(lang, HostOs.name());
    }

    /** 按指定操作系统名称返回语言服务器的跨平台安装提示命令 */
    static String friendlyInstallCommand(String lang, String osName) {
        if (lang == null) {
            return "";
        }
        return switch (lang) {
            case "java" -> javaInstallCommand(osName);
            case "cpp" -> cppInstallCommand(osName);
            case "typescript" -> "npm i -g typescript typescript-language-server";
            case "python" -> "pip install basedpyright";
            case "go" -> "go install golang.org/x/tools/gopls@latest";
            case "rust" -> "rustup component add rust-analyzer";
            default -> "";
        };
    }

    /** 悬浮说明可能是普通文本，也可能带语言名。后者要保留代码高亮。 */
    private static String extractSingleMarkedString(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isString()) {
            return node.asString("").strip();
        }
        if (node.isObject() && node.has("value")) {
            String lang = node.path("language").asString("").strip();
            String val = node.path("value").asString("").strip();
            return !lang.isEmpty() && !val.startsWith("```") ? "```" + lang + "\n" + val + "\n```" : val;
        }
        return "";
    }

    /** 有的服务按文件地址分组返回，有的逐个文档列出修改，两种都要读。 */
    private static List<TextEditItem> extractTargetEdits(JsonNode editNode, String targetUri) {
        if (editNode == null || !editNode.isObject()) return List.of();
        List<TextEditItem> out = new ArrayList<>();
        appendChangesMapEdits(editNode.get("changes"), targetUri, out);
        appendDocumentChangesEdits(editNode.get("documentChanges"), targetUri, out);
        return List.copyOf(out);
    }

    /** 每个键是一份文件的地址，同一文件写法不同时先统一路径再比较。 */
    private static void appendChangesMapEdits(JsonNode changes, String targetUri, List<TextEditItem> out) {
        if (changes == null || !changes.isObject()) return;
        for (String uri : changes.propertyNames()) {
            if (!canonicalUri(uri).equals(targetUri)) continue;
            appendEdits(changes.get(uri), out);
        }
    }

    /** 跳过创建、删除等文件操作，只接收当前文档中的文字替换。 */
    private static void appendDocumentChangesEdits(JsonNode docChanges, String targetUri, List<TextEditItem> out) {
        if (docChanges == null || !docChanges.isArray()) return;
        for (JsonNode dc : docChanges) {
            String uri = dc.path("textDocument").path("uri").asString("");
            if (uri.isEmpty() || !canonicalUri(uri).equals(targetUri)) continue;
            appendEdits(dc.get("edits"), out);
        }
    }

    /** 起点和终点都换成编辑器行列，替换文本为空表示删掉原选区。 */
    private static void appendEdits(JsonNode arr, List<TextEditItem> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode edit : arr) {
            JsonNode start = edit.path("range").path("start");
            JsonNode end = edit.path("range").path("end");
            int sLine = Math.max(1, start.path("line").asInt(0) + 1);
            int sCol = Math.max(1, start.path("character").asInt(0) + 1);
            int eLine = Math.max(sLine, end.path("line").asInt(0) + 1);
            int eCol = Math.max(1, end.path("character").asInt(0) + 1);
            out.add(new TextEditItem(sLine, sCol, eLine, eCol, edit.path("newText").asString("")));
        }
    }

    /** 服务可能只给了起点。给出结束位置时，同一行的终点不能跑到起点之前。 */
    private static DiagnosticEnd parseDiagnosticEnd(JsonNode endNode, int startLine, int startCol) {
        if (endNode == null || !endNode.isObject() || !endNode.hasNonNull("line")) {
            return DiagnosticEnd.EMPTY;
        }
        int endLine = Math.max(startLine, endNode.path("line").asInt(0) + 1);
        Integer endCol = null;
        if (endNode.hasNonNull("character")) {
            int parsed = Math.max(1, endNode.path("character").asInt(0) + 1);
            endCol = endLine == startLine ? Math.max(startCol, parsed) : parsed;
        }
        return new DiagnosticEnd(endLine, endCol);
    }

    private static String canonicalUri(Path path) {
        return canonicalUri(path.toAbsolutePath().normalize().toUri().toString());
    }

    /** 地址先转成本机路径再比较，Windows 上还要忽略盘符等大小写差异。 */
    private static String canonicalUri(String rawUri) {
        try {
            String normalized = Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri().toString();
            return HostOs.isWindows() ? normalized.toLowerCase(Locale.ROOT) : normalized;
        } catch (RuntimeException ignored) {
            return rawUri;
        }
    }

    private static String javaInstallCommand(String osName) {
        if (HostOs.isMac(osName)) {
            return "brew install jdtls（或下载 Eclipse JDT Language Server 并加入 PATH）";
        }
        if (HostOs.isWindows(osName)) {
            return "scoop install jdtls（或下载 Eclipse JDT Language Server 并将 bin 目录加入 PATH）";
        }
        if (HostOs.isLinux(osName)) {
            return "使用发行版包管理器安装 jdtls（如 pacman -S jdtls / 下载 Eclipse JDT Language Server 并加入 PATH）";
        }
        return "下载 Eclipse JDT Language Server（jdtls）并将可执行目录加入 PATH";
    }

    private static String cppInstallCommand(String osName) {
        if (HostOs.isMac(osName)) {
            return "brew install llvm（或安装 Xcode Command Line Tools 获取 clangd）";
        }
        if (HostOs.isWindows(osName)) {
            return "winget install LLVM.LLVM（或 scoop install llvm 获取 clangd）";
        }
        if (HostOs.isLinux(osName)) {
            return "sudo apt install clangd（或 sudo dnf install clang-tools-extra / pacman -S clang）";
        }
        return "安装 LLVM/clangd 并加入 PATH";
    }

    @Getter
    private static class DiagnosticEnd {
        private static final DiagnosticEnd EMPTY = new DiagnosticEnd(null, null);

        private final Integer line; // 诊断结束行（1-based，可为空）
        private final Integer column; // 诊断结束列（1-based，可为空）

        DiagnosticEnd(Integer line, Integer column) {
            this.line = line;
            this.column = column;
        }
    }
}
