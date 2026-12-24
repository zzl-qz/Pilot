package com.pilot.core.nativebridge;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内 Rust tree-sitter-bash / tree-sitter-powershell 真 Shell AST 静态安全分析桥接
 */
public final class PilotNativeShell {

    public static final String SHELL_BASH = "bash";
    public static final String SHELL_POWERSHELL = "powershell";

    public record ShellAstAnalysis(String shell, boolean parsed, boolean depthExceeded, boolean hasSyntaxError,
                                   boolean hasCommandSubstitution, boolean hasProcessSubstitution, boolean hasSubshell,
                                   boolean hasAnsiCString, boolean hasBackground, boolean hasEvalOrSource,
                                   boolean hasRedirection, boolean hasVariableAssignment, boolean hasInvokeOrCall,
                                   boolean hasWriteOrElevation, boolean safeMultilineReadonly,
                                   List<String> commandNames) {
    }

    public record EnvAssignment(String name, String value, boolean dynamicValue, String scope) {
    }

    public record ExtractedCommand(String name, boolean dynamicName, List<String> argv, List<String> rawArgv,
                                   List<Boolean> argHasExpansion, boolean hasExpansion, String evalKind,
                                   List<Integer> subshellScope, List<EnvAssignment> envAssignments, String heredocBody,
                                   boolean heredocQuoted, boolean inSubstitution) {
    }

    public record ExtractedRedirect(String operator, String target, boolean dynamicTarget, String kind,
                                    boolean quotedHeredoc) {
    }

    public record LoopBinding(String varName, List<String> items, boolean hasDynamicItem) {
    }

    public record ShellInspection(String shell, boolean parsed, boolean depthExceeded, boolean hasSyntaxError,
                                  boolean hasShellFeatures, boolean hasDynamicCommandName, boolean hasEvalOrSource,
                                  boolean hasBackground, boolean hasCommandSubstitution, boolean hasProcessSubstitution,
                                  boolean hasSubshell, boolean hasControlFlow, boolean hasAnsiCString,
                                  boolean hasUnsafeAnsiCString, boolean hasUnsafeDotnetCall,
                                  boolean safeMultilineReadonly, List<ExtractedCommand> commands,
                                  List<ExtractedRedirect> redirects, List<EnvAssignment> assignments,
                                  List<LoopBinding> loopBindings) {
    }

    private PilotNativeShell() {
    }

    /**
     * 将命令行解析为 Bash AST 并返回危险语法节点标记与提取出的命令名
     */
    public static Optional<ShellAstAnalysis> analyze(String command) {
        return analyze(command, SHELL_BASH);
    }

    /**
     * 按指定 Shell 语法（bash 或 powershell）执行真 AST 静态安全分析
     */
    public static Optional<ShellAstAnalysis> analyze(String command, String shell) {
        if (command == null || command.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        String normalizedShell = normalizeShell(shell);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("command", command);
        req.put("shell", normalizedShell);
        Optional<JsonNode> raw = PilotNativeLibrary.call("shell.analyze", req);
        // 兼容旧版动态库：若统一入口未识别 PowerShell，则回退专用操作名
        if (SHELL_POWERSHELL.equals(normalizedShell)
                && (raw.isEmpty() || !SHELL_POWERSHELL.equalsIgnoreCase(raw.get().path("shell").asString("")))) {
            raw = PilotNativeLibrary.call("shell.analyze_powershell", Map.of("command", command));
        }
        return raw.map(data -> parseAnalysis(data, normalizedShell));
    }

    /**
     * 按指定 Shell 语法（bash 或 powershell）执行结构化真 AST 深度检查（shell.inspect）
     */
    public static Optional<ShellInspection> inspect(String command, String shell) {
        if (command == null || command.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        String normalizedShell = normalizeShell(shell);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("command", command);
        req.put("shell", normalizedShell);
        return PilotNativeLibrary.call("shell.inspect", req).map(data -> parseInspection(data, normalizedShell));
    }

    // 归一化 Shell 别名（pwsh/ps 统一归入 powershell，其余走 bash）
    private static String normalizeShell(String shell) {
        if (shell == null || shell.isBlank()) {
            return SHELL_BASH;
        }
        String lower = shell.strip().toLowerCase(Locale.ROOT);
        if ("powershell".equals(lower) || "pwsh".equals(lower) || "ps".equals(lower)) {
            return SHELL_POWERSHELL;
        }
        return SHELL_BASH;
    }

    // 解包 shell.analyze 返回的危险语法标记与提取命令名列表
    private static ShellAstAnalysis parseAnalysis(JsonNode data, String fallbackShell) {
        // 先收齐 AST 提取出的顶层命令名，再映射所有安全风险布尔位
        List<String> names = new ArrayList<>();
        JsonNode arr = data.path("command_names");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                names.add(n.asString(""));
            }
        }
        String detectedShell = data.path("shell").asString("");
        return new ShellAstAnalysis(
                detectedShell.isBlank() ? fallbackShell : detectedShell,
                data.path("parsed").asBoolean(false),
                data.path("depth_exceeded").asBoolean(false),
                data.path("has_syntax_error").asBoolean(false),
                data.path("has_command_substitution").asBoolean(false),
                data.path("has_process_substitution").asBoolean(false),
                data.path("has_subshell").asBoolean(false),
                data.path("has_ansi_c_string").asBoolean(false),
                data.path("has_background").asBoolean(false),
                data.path("has_eval_or_source").asBoolean(false),
                data.path("has_redirection").asBoolean(false),
                data.path("has_variable_assignment").asBoolean(false),
                data.path("has_invoke_or_call").asBoolean(false),
                data.path("has_write_or_elevation").asBoolean(false),
                data.path("safe_multiline_readonly").asBoolean(false),
                List.copyOf(names));
    }

    // 解包 shell.inspect 返回的深度结构化 AST 检查结果（含命令、重定向、变量赋值和循环绑定）
    private static ShellInspection parseInspection(JsonNode data, String fallbackShell) {
        // 汇总语法特征标志位与四类结构化子表，供安全策略引擎逐条审核
        String detectedShell = data.path("shell").asString("");
        return new ShellInspection(
                detectedShell.isBlank() ? fallbackShell : detectedShell,
                data.path("parsed").asBoolean(false),
                data.path("depth_exceeded").asBoolean(false),
                data.path("has_syntax_error").asBoolean(false),
                data.path("has_shell_features").asBoolean(false),
                data.path("has_dynamic_command_name").asBoolean(false),
                data.path("has_eval_or_source").asBoolean(false),
                data.path("has_background").asBoolean(false),
                data.path("has_command_substitution").asBoolean(false),
                data.path("has_process_substitution").asBoolean(false),
                data.path("has_subshell").asBoolean(false),
                data.path("has_control_flow").asBoolean(false),
                data.path("has_ansi_c_string").asBoolean(false),
                data.path("has_unsafe_ansi_c_string").asBoolean(false),
                data.path("has_unsafe_dotnet_call").asBoolean(false),
                data.path("safe_multiline_readonly").asBoolean(false),
                parseCommands(data.path("commands")),
                parseRedirects(data.path("redirects")),
                parseAssignments(data.path("assignments")),
                parseLoopBindings(data.path("loop_bindings")));
    }

    // 解析 AST 提取出的每条命令及其 argv、变量展开标记、内联环境变量与 heredoc 正文
    private static List<ExtractedCommand> parseCommands(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }

        // heredoc_body 为 null 时保持 Java null（区分“无 heredoc”与“空 heredoc”）
        List<ExtractedCommand> out = new ArrayList<>();
        for (JsonNode n : arr) {
            JsonNode hdNode = n.get("heredoc_body");
            String hdBody = hdNode == null || hdNode.isNull() ? null : hdNode.asString(null);
            out.add(new ExtractedCommand(
                    n.path("name").asString(""),
                    n.path("dynamic_name").asBoolean(false),
                    readStringList(n.path("argv")),
                    readStringList(n.path("raw_argv")),
                    readBooleanList(n.path("arg_has_expansion")),
                    n.path("has_expansion").asBoolean(false),
                    n.path("eval_kind").asString(""),
                    readIntList(n.path("subshell_scope")),
                    parseAssignments(n.path("env_assignments")),
                    hdBody,
                    n.path("heredoc_quoted").asBoolean(false),
                    n.path("in_substitution").asBoolean(false)));
        }
        return List.copyOf(out);
    }

    // 解析命令行里的全部重定向节点（操作符、目标路径与是否含动态展开）
    private static List<ExtractedRedirect> parseRedirects(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }

        // 逐条映射重定向详情，便于策略层拦截向敏感文件写输出
        List<ExtractedRedirect> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(new ExtractedRedirect(
                    n.path("operator").asString(""),
                    n.path("target").asString(""),
                    n.path("dynamic_target").asBoolean(false),
                    n.path("kind").asString(""),
                    n.path("quoted_heredoc").asBoolean(false)));
        }
        return List.copyOf(out);
    }

    // 解析命令行里的环境变量赋值列表
    private static List<EnvAssignment> parseAssignments(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<EnvAssignment> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(new EnvAssignment(
                    n.path("name").asString(""),
                    n.path("value").asString(""),
                    n.path("dynamic_value").asBoolean(false),
                    n.path("scope").asString("")));
        }
        return List.copyOf(out);
    }

    // 解析 for/foreach 循环变量及其静态/动态遍历项
    private static List<LoopBinding> parseLoopBindings(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<LoopBinding> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(new LoopBinding(
                    n.path("var_name").asString(""),
                    readStringList(n.path("items")),
                    n.path("has_dynamic_item").asBoolean(false)));
        }
        return List.copyOf(out);
    }

    private static List<String> readStringList(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(n.asString(""));
        }
        return List.copyOf(out);
    }

    private static List<Boolean> readBooleanList(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<Boolean> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(n.asBoolean(false));
        }
        return List.copyOf(out);
    }

    private static List<Integer> readIntList(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>();
        for (JsonNode n : arr) {
            out.add(n.asInt(0));
        }
        return List.copyOf(out);
    }
}
