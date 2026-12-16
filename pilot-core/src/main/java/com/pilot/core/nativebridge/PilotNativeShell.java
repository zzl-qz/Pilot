package com.pilot.core.nativebridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.JsonNode;

/**
 * 进程内 Rust {@code tree-sitter-bash} / {@code tree-sitter-powershell} 真 Shell AST 静态安全分析桥接。
 */
public final class PilotNativeShell {
    public static final String SHELL_BASH = "bash";
    public static final String SHELL_POWERSHELL = "powershell";

    public record ShellAstAnalysis(String shell, boolean parsed, boolean depthExceeded, boolean hasSyntaxError,
        boolean hasCommandSubstitution, boolean hasProcessSubstitution, boolean hasSubshell, boolean hasAnsiCString,
        boolean hasBackground, boolean hasEvalOrSource, boolean hasRedirection, boolean hasVariableAssignment,
        boolean hasInvokeOrCall, boolean hasWriteOrElevation, boolean safeMultilineReadonly,
        List<String> commandNames) {
    }

    private PilotNativeShell() {
    }

    /** 将命令行解析为 Bash AST 并返回危险语法节点标记与提取出的命令名。 */
    public static Optional<ShellAstAnalysis> analyze(String command) {
        return analyze(command, SHELL_BASH);
    }

    /** 按指定 Shell 语法（{@code bash} 或 {@code powershell}）执行真 AST 静态安全分析。 */
    public static Optional<ShellAstAnalysis> analyze(String command, String shell) {
        if (command == null || command.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        String normalizedShell = normalizeShell(shell);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("command", command);
        req.put("shell", normalizedShell);
        Optional<JsonNode> raw = PilotNativeLibrary.call("shell.analyze", req);
        if (SHELL_POWERSHELL.equals(normalizedShell)
            && (raw.isEmpty() || !SHELL_POWERSHELL.equalsIgnoreCase(raw.get().path("shell").asString("")))) {
            raw = PilotNativeLibrary.call("shell.analyze_powershell", Map.of("command", command));
        }
        return raw.map(data -> parseAnalysis(data, normalizedShell));
    }

    private static String normalizeShell(String shell) {
        if (shell == null || shell.isBlank()) {
            return SHELL_BASH;
        }
        String lower = shell.trim().toLowerCase(Locale.ROOT);
        if ("powershell".equals(lower) || "pwsh".equals(lower) || "ps".equals(lower)) {
            return SHELL_POWERSHELL;
        }
        return SHELL_BASH;
    }

    private static ShellAstAnalysis parseAnalysis(JsonNode data, String fallbackShell) {
        List<String> names = new ArrayList<>();
        JsonNode arr = data.path("command_names");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                names.add(n.asString(""));
            }
        }
        String detectedShell = data.path("shell").asString("");
        return new ShellAstAnalysis(detectedShell.isBlank() ? fallbackShell : detectedShell,
            data.path("parsed").asBoolean(false), data.path("depth_exceeded").asBoolean(false),
            data.path("has_syntax_error").asBoolean(false), data.path("has_command_substitution").asBoolean(false),
            data.path("has_process_substitution").asBoolean(false), data.path("has_subshell").asBoolean(false),
            data.path("has_ansi_c_string").asBoolean(false), data.path("has_background").asBoolean(false),
            data.path("has_eval_or_source").asBoolean(false), data.path("has_redirection").asBoolean(false),
            data.path("has_variable_assignment").asBoolean(false), data.path("has_invoke_or_call").asBoolean(false),
            data.path("has_write_or_elevation").asBoolean(false), data.path("safe_multiline_readonly").asBoolean(false),
            List.copyOf(names));
    }
}
