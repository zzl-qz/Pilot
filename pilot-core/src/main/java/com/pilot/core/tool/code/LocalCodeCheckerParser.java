package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.tool.code.LocalCodeChecker.DiagnosticEntry;
import com.pilot.core.tool.code.LocalCodeChecker.Kind;
import com.pilot.core.tool.code.LocalCodeChecker.Severity;
import com.pilot.core.util.HostOs;
import lombok.Getter;

/**
 * 跨语言诊断输出解析与路径规范化器：解析 Maven/tsc/pyright/ruff/node/py_compile/cargo 输出并统一映射到工作区相对路径
 */
class LocalCodeCheckerParser {

    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    private static final Pattern STANDARD_LINE = Pattern.compile("^(.+?):(\\d+)(?::(\\d+))?:\\s*(.+)$"); // 通用 file:line[:col]: msg 行
    private static final Pattern TSC_PAREN_LINE = Pattern.compile("^(.+?)\\((\\d+),(\\d+)\\):\\s*(.+)$"); // tsc 括号行列格式
    private static final Pattern MAVEN_ERROR_LINE = Pattern.compile("^\\[ERROR]\\s+(.+?):\\[(\\d+),(\\d+)]\\s*(.+)$"); // Maven javac 错误行
    private static final Pattern PYRIGHT_LINE = Pattern.compile(
            "^(.+?):(\\d+):(\\d+)\\s+-\\s+(error|warning|information):\\s*(.+)$"); // Pyright / Basedpyright 诊断行
    private static final Pattern NODE_CHECK_LOCATION = Pattern.compile("^(.+?):(\\d+)$"); // node --check 位置行
    private static final Pattern NODE_CHECK_ERROR = Pattern.compile(
            "^((?:Syntax|Reference|Type|Range|URI|Eval)?Error:\\s*.+)$"); // node --check 错误消息行
    private static final Pattern RUFF_CODE = Pattern.compile("^([A-Z]{1,4}\\d{3,4})\\b.*"); // Ruff 规则编码前缀
    private static final Pattern PYTHON_COMPILE_FILE_LINE = Pattern.compile("^File\\s+\"(.+?)\",\\s*line\\s+(\\d+)"); // py_compile Traceback 文件行
    private static final Pattern PYTHON_COMPILE_SORRY = Pattern.compile(
            "^Sorry:\\s*(.+?)\\s*\\(([^(),]+),\\s*line\\s+(\\d+)\\)$"); // py_compile Sorry 单行摘要

    @Getter
    private static class NodeErrorDetail {
        private final int column; // 错误列号（1-based，无则 0）
        private final String message; // 错误消息文本（未匹配为空串）

        private NodeErrorDetail(int column, String message) {
            this.column = column;
            this.message = message;
        }
    }

    private final Path workspace; // 工作区根目录
    private final Path realWorkspace; // 解析符号链接后的工作区真实目录

    LocalCodeCheckerParser(Path workspace, Path realWorkspace) {
        this.workspace = workspace;
        this.realWorkspace = realWorkspace;
    }

    List<DiagnosticEntry> parseDiagnostics(String output, Path workingDir, Kind kind) {
        List<DiagnosticEntry> jsEntries = kind == Kind.JAVASCRIPT
                ? parseNodeCheckDiagnostics(output, workingDir) : List.of();
        if (!jsEntries.isEmpty()) return jsEntries;
        List<DiagnosticEntry> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> rawLines = output.lines().toList();
        for (int i = 0; i < rawLines.size(); i++) {
            String stripped = rawLines.get(i).strip();
            if (stripped.isEmpty()) {
                continue;
            }
            DiagnosticEntry entry = parseSingleLine(stripped, workingDir, kind);
            if (entry == null) {
                continue;
            }
            // Maven javac 常在后续 1-2 行附带 symbol: 与 location: 说明，合并后更易精准定位
            List<String> details = collectJavacContinuationDetails(rawLines, i + 1);
            if (!details.isEmpty()) {
                entry = new DiagnosticEntry(entry.path(), entry.line(), entry.column(), entry.severity(),
                        entry.message() + " (" + String.join("; ", details) + ")");
            }
            String key = entry.formatWithColumn();
            if (seen.add(key)) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty() && kind == Kind.PYTHON) {
            return parsePythonCompileDiagnostics(rawLines, workingDir);
        }
        return entries;
    }

    String extractMavenSummaryError(String output) {
        List<String> errors = output.lines().map(String::strip).filter(line -> line.startsWith("[ERROR]"))
                .map(line -> line.substring("[ERROR]".length()).strip())
                .filter(line -> !line.isEmpty() && !line.startsWith("->") && !line.startsWith("To see")
                        && !line.startsWith("Re-run") && !line.startsWith("For more") && !line.startsWith("[Help"))
                .limit(8).toList();
        if (errors.isEmpty()) {
            return "";
        }
        return "ERROR: Maven 检查失败：\n" + String.join("\n", errors);
    }

    String summarizeFailureOutput(String output) {
        List<String> lines = output.lines().map(String::strip).filter(line -> !line.isEmpty()).limit(8).toList();
        return String.join("\n", lines);
    }

    Path resolveWithinWorkspace(String relative) {
        try {
            Path resolved = workspace.resolve(relative).normalize();
            return mapToWorkspacePath(resolved);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 同时兼容原始工作区路径与 macOS /var -> /private/var 等符号链接展开后的真实路径前缀
     */
    Path mapToWorkspacePath(Path candidate) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (normalized.startsWith(workspace)) {
            return normalized;
        }
        if (!realWorkspace.equals(workspace) && normalized.startsWith(realWorkspace)) {
            return workspace.resolve(realWorkspace.relativize(normalized)).normalize();
        }
        return null;
    }

    String toRelativeSlash(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.startsWith(workspace)) {
            return workspace.relativize(normalized).toString().replace('\\', '/');
        }
        if (!realWorkspace.equals(workspace) && normalized.startsWith(realWorkspace)) {
            return realWorkspace.relativize(normalized).toString().replace('\\', '/');
        }
        return normalized.toString().replace('\\', '/');
    }

    static boolean samePath(String a, String b) {
        String normA = a.replace('\\', '/');
        String normB = b.replace('\\', '/');
        return WINDOWS ? normA.equalsIgnoreCase(normB) : normA.equals(normB);
    }

    static String formatEntries(List<DiagnosticEntry> entries) {
        return String.join("\n", entries.stream().map(DiagnosticEntry::format).toList());
    }

    private static List<String> collectJavacContinuationDetails(List<String> rawLines, int startIdx) {
        List<String> details = new ArrayList<>(2);
        int end = Math.min(rawLines.size(), startIdx + 2);
        for (int j = startIdx; j < end; j++) {
            String candidate = rawLines.get(j).strip();
            if (candidate.startsWith("[ERROR]")) {
                candidate = candidate.substring("[ERROR]".length()).strip();
            }
            if (candidate.startsWith("symbol:") || candidate.startsWith("符号:") || candidate.startsWith("location:")
                    || candidate.startsWith("位置:")) {
                details.add(candidate);
            } else {
                break;
            }
        }
        return details;
    }

    private List<DiagnosticEntry> parsePythonCompileDiagnostics(List<String> rawLines, Path workingDir) {
        List<DiagnosticEntry> entries = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            String line = rawLines.get(i).strip();
            Matcher sorry = PYTHON_COMPILE_SORRY.matcher(line);
            if (sorry.matches()) {
                entries.add(new DiagnosticEntry(normalizeDiagnosticPath(sorry.group(2), workingDir, Kind.PYTHON),
                        parsePositiveInt(sorry.group(3)), 0, Severity.ERROR, sorry.group(1).strip()));
                continue;
            }
            Matcher fileLoc = PYTHON_COMPILE_FILE_LINE.matcher(line);
            if (!fileLoc.matches()) continue;
            String message = findPythonErrorMessage(rawLines, i);
            entries.add(new DiagnosticEntry(normalizeDiagnosticPath(fileLoc.group(1), workingDir, Kind.PYTHON),
                    parsePositiveInt(fileLoc.group(2)), 0, Severity.ERROR, message));
        }
        return entries;
    }

    private static String findPythonErrorMessage(List<String> rawLines, int fileLineIndex) {
        int lookahead = Math.min(rawLines.size(), fileLineIndex + 6);
        for (int j = fileLineIndex + 1; j < lookahead; j++) {
            String next = rawLines.get(j).strip();
            if (next.contains("Error:") || next.contains("SyntaxError") || next.contains("IndentationError")) {
                return next;
            }
        }
        return "SyntaxError";
    }

    private List<DiagnosticEntry> parseNodeCheckDiagnostics(String output, Path workingDir) {
        List<String> rawLines = output.lines().toList();
        List<DiagnosticEntry> entries = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            Matcher loc = NODE_CHECK_LOCATION.matcher(rawLines.get(i).strip());
            if (!loc.matches()) continue;
            String rawPath = loc.group(1).strip();
            if (rawPath.startsWith("node:") || rawPath.startsWith("http://") || rawPath.startsWith("https://")) {
                continue;
            }
            int line = parsePositiveInt(loc.group(2));
            NodeErrorDetail detail = findNodeErrorDetail(rawLines, i);
            if (!detail.getMessage().isEmpty()) {
                entries.add(new DiagnosticEntry(normalizeDiagnosticPath(rawPath, workingDir, Kind.JAVASCRIPT), line,
                        detail.getColumn(), Severity.ERROR, detail.getMessage()));
                break;
            }
        }
        return entries;
    }

    private static NodeErrorDetail findNodeErrorDetail(List<String> rawLines, int locIndex) {
        int col = 0;
        int lookaheadEnd = Math.min(rawLines.size(), locIndex + 8);
        for (int j = locIndex + 1; j < lookaheadEnd; j++) {
            String candidate = rawLines.get(j);
            String trimmed = candidate.strip();
            if (col == 0 && !trimmed.isEmpty() && trimmed.chars().allMatch(c -> c == '^')) {
                col = candidate.indexOf('^') + 1;
                continue;
            }
            Matcher err = NODE_CHECK_ERROR.matcher(trimmed);
            if (err.matches()) return new NodeErrorDetail(col, err.group(1).strip());
        }
        return new NodeErrorDetail(col, "");
    }

    private DiagnosticEntry parseSingleLine(String line, Path workingDir, Kind kind) {
        Matcher maven = MAVEN_ERROR_LINE.matcher(line);
        if (maven.matches()) {
            String path = normalizeDiagnosticPath(maven.group(1), workingDir, kind);
            return new DiagnosticEntry(path, parsePositiveInt(maven.group(2)), parsePositiveInt(maven.group(3)),
                    Severity.ERROR, maven.group(4).strip());
        }
        Matcher tsc = TSC_PAREN_LINE.matcher(line);
        if (tsc.matches()) {
            String path = normalizeDiagnosticPath(tsc.group(1), workingDir, kind);
            String message = tsc.group(4).strip();
            return new DiagnosticEntry(path, parsePositiveInt(tsc.group(2)), parsePositiveInt(tsc.group(3)),
                    classifySeverity(Kind.TYPESCRIPT, message), message);
        }
        Matcher pyright = PYRIGHT_LINE.matcher(line);
        if (pyright.matches()) {
            String path = normalizeDiagnosticPath(pyright.group(1), workingDir, kind);
            String level = pyright.group(4);
            Severity severity = "error".equals(level) ? Severity.ERROR
                    : ("warning".equals(level) ? Severity.WARNING : Severity.INFO);
            return new DiagnosticEntry(path, parsePositiveInt(pyright.group(2)), parsePositiveInt(pyright.group(3)),
                    severity, level + ": " + pyright.group(5).strip());
        }
        Matcher std = STANDARD_LINE.matcher(line);
        if (!std.matches()) return null;
        String rawPath = std.group(1).strip();
        if (rawPath.startsWith("http://") || rawPath.startsWith("https://") || rawPath.startsWith("[")) return null;
        String path = normalizeDiagnosticPath(rawPath, workingDir, kind);
        String message = std.group(4).strip();
        return new DiagnosticEntry(path, parsePositiveInt(std.group(2)), parsePositiveInt(std.group(3)),
                classifySeverity(kind, message), message);
    }

    private static int parsePositiveInt(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(text.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Severity classifySeverity(Kind kind, String message) {
        String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (lower.startsWith("warning:") || lower.startsWith("warning[") || lower.startsWith("warning ")) {
            return Severity.WARNING;
        }
        if (lower.startsWith("info:") || lower.startsWith("information:") || lower.startsWith("note:")
                || lower.startsWith("help:")) {
            return Severity.INFO;
        }
        if (kind != Kind.PYTHON) return Severity.ERROR;
        if (lower.contains("syntaxerror") || lower.startsWith("error:")) return Severity.ERROR;
        Matcher ruff = RUFF_CODE.matcher(message);
        if (!ruff.matches()) return Severity.ERROR;
        String code = ruff.group(1);
        boolean blocking = code.startsWith("E9") || code.equals("F821") || code.equals("F822")
                || code.equals("F823") || code.equals("F831") || code.startsWith("F63")
                || code.startsWith("F70") || code.startsWith("PLE");
        return blocking ? Severity.ERROR : Severity.WARNING;
    }

    private String normalizeDiagnosticPath(String rawPath, Path workingDir, Kind kind) {
        String cleaned = rawPath.strip();
        // Windows Maven 偶尔输出 /C:/path/Foo.java，剥离前导斜杠后再交给 Path.of 解析
        if (cleaned.length() >= 3 && cleaned.charAt(0) == '/' && cleaned.charAt(2) == ':') {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.startsWith("./") || cleaned.startsWith(".\\")) {
            cleaned = cleaned.substring(2);
        }
        try {
            Path parsed = Path.of(cleaned);
            Path resolved = parsed.isAbsolute() ? parsed.normalize() : workingDir.resolve(parsed).normalize();
            // Cargo workspace 成员 crate 输出相对 workspace 根路径，若 workingDir 下不存在则回退按 Cargo workspace root 解析
            resolved = resolveCargoFallback(parsed, resolved, workingDir, kind);
            Path mapped = mapToWorkspacePath(resolved);
            if (mapped != null) return toRelativeSlash(mapped);
        } catch (RuntimeException ignored) {
            // 保持原始规范化文本
        }
        return cleaned.replace('\\', '/');
    }

    private Path resolveCargoFallback(Path parsed, Path resolved, Path workingDir, Kind kind) {
        if (parsed.isAbsolute() || kind != Kind.RUST || Files.exists(resolved)) return resolved;
        Path cargoRoot = findCargoWorkspaceRoot(workingDir);
        if (cargoRoot == null) return resolved;
        Path fromCargoRoot = cargoRoot.resolve(parsed).normalize();
        return (Files.exists(fromCargoRoot) || mapToWorkspacePath(fromCargoRoot) != null) ? fromCargoRoot : resolved;
    }

    private Path findCargoWorkspaceRoot(Path startDir) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            Path cargoToml = cursor.resolve("Cargo.toml");
            if (Files.isRegularFile(cargoToml) && fileContainsText(cargoToml, "[workspace]")) {
                return cursor;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static boolean fileContainsText(Path file, String needle) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > LocalCodeCheckerJvmSupport.MAX_BUILD_CONFIG_BYTES) {
                return false;
            }
            return Files.readString(file).contains(needle);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }
}
