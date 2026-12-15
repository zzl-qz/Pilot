package com.pilot.core.nativebridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.JsonNode;

/**
 * 进程内 Rust {@code tree-sitter-bash} 真 Shell AST 静态安全分析桥接。
 */
public final class PilotNativeShell {
    public record ShellAstAnalysis(boolean parsed, boolean depthExceeded, boolean hasSyntaxError,
        boolean hasCommandSubstitution, boolean hasProcessSubstitution, boolean hasSubshell, boolean hasAnsiCString,
        boolean hasBackground, boolean hasEvalOrSource, List<String> commandNames) {
    }

    private PilotNativeShell() {
    }

    /** 将命令行解析为 Bash AST 并返回危险语法节点标记与提取出的命令名。 */
    public static Optional<ShellAstAnalysis> analyze(String command) {
        if (command == null || command.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        return PilotNativeLibrary.call("shell.analyze", Map.of("command", command)).map(data -> {
            List<String> names = new ArrayList<>();
            JsonNode arr = data.path("command_names");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    names.add(n.asString(""));
                }
            }
            return new ShellAstAnalysis(data.path("parsed").asBoolean(false),
                data.path("depth_exceeded").asBoolean(false), data.path("has_syntax_error").asBoolean(false),
                data.path("has_command_substitution").asBoolean(false),
                data.path("has_process_substitution").asBoolean(false), data.path("has_subshell").asBoolean(false),
                data.path("has_ansi_c_string").asBoolean(false), data.path("has_background").asBoolean(false),
                data.path("has_eval_or_source").asBoolean(false), List.copyOf(names));
        });
    }
}
