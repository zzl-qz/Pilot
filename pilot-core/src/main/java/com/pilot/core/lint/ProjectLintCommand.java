package com.pilot.core.lint;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 项目 lint 命令行分析与安全渲染工具：判定脚本是否可安全追加 {@code {files}}、
 * 是否含自动改写源码参数，以及按跨平台 shell 规则展开改动文件列表
 */
final class ProjectLintCommand {

    private static final Set<String> DIRECT_FILE_LINTERS = Set.of(
            "eslint", "oxlint", "stylelint", "phpcs", "rubocop", "shellcheck", "markdownlint", "markdownlint-cli2");
    private static final Set<String> BIOME_READONLY_SUBCOMMANDS = Set.of("check", "lint", "ci");
    private static final Set<String> PRETTIER_READONLY_FLAGS = Set.of("--check", "-c", "--list-different", "-l");
    private static final Set<String> MUTATING_FLAGS = Set.of(
            "--write", "--fix", "--fix-suggestions", "--fix-dangerously", "--apply", "--apply-unsafe",
            "--unsafe-fixes", "--autocorrect", "--autocorrect-all", "--auto-correct", "--in-place");
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env");
    private static final List<String> WINDOWS_EXTENSIONS = List.of(".cmd", ".exe", ".bat");
    private static final Pattern SAFE_FILE_PATH = Pattern.compile("[A-Za-z0-9_./\\\\@+\\-,\\[\\]()]+"); // 允许路由字符并严禁 shell 元字符
    private static final Pattern TRAILING_DOT_FILES = Pattern.compile("\\s+\\./?\\s+\\{files\\}$"); // 前导全仓点号占位
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+"); // 连续空白归一

    private ProjectLintCommand() {
    }

    /**
     * 判断脚本是否可安全追加 {@code {files}} 占位符：必须是单包、只读、直接调用的文件级 linter
     */
    static boolean canAppendFilesPlaceholder(String script) {
        if (script == null || script.isBlank() || hasShellOperator(script) || isMutatingCommand(script)) {
            return false;
        }
        List<String> tokens = stripEnvPrefix(Texts.splitQuotedWords(script));
        if (tokens.isEmpty()) {
            return false;
        }
        String binary = bareExecutableName(tokens.getFirst());
        if (DIRECT_FILE_LINTERS.contains(binary)) {
            return true;
        }
        String sub = firstSubcommand(tokens);
        return switch (binary) {
            case "biome" -> BIOME_READONLY_SUBCOMMANDS.contains(sub);
            case "ruff" -> "check".equals(sub);
            case "deno" -> "lint".equals(sub);
            case "dart" -> "analyze".equals(sub);
            case "prettier" -> hasAnyToken(tokens, PRETTIER_READONLY_FLAGS);
            default -> false;
        };
    }

    /**
     * 判断命令（含复合段）是否会主动改写源码文件（如 biome --write / eslint --fix / prettier -w / ruff format）
     */
    static boolean isMutatingCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        for (String segment : splitShellSegments(command)) {
            List<String> tokens = stripEnvPrefix(Texts.splitQuotedWords(segment));
            if (tokens.isEmpty()) {
                continue;
            }
            if (segmentMutates(tokens)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 仅在命令包含 {@code {files}} 时展开本次改动的安全相对路径；否则原样返回由输出过滤收敛范围
     */
    static String render(String command, List<String> relativeFiles) {
        if (!command.contains("{files}")) {
            return command;
        }
        String joined = joinSafe(relativeFiles);
        String template = command;
        // 避免把 `eslint .` / `biome check .` 展开成 `eslint . src/a.ts` 导致每次编辑后扫描整个仓库
        if (!joined.isBlank() && isScopedFileLinter(template)) {
            template = TRAILING_DOT_FILES.matcher(template).replaceFirst(" {files}");
        }
        return WHITESPACE_RUN.matcher(template.replace("{files}", joined)).replaceAll(" ").strip();
    }

    private static boolean segmentMutates(List<String> tokens) {
        String binary = bareExecutableName(tokens.getFirst());
        boolean hasCheckOrDiff = false;
        for (int i = 1; i < tokens.size(); i++) {
            String raw = tokens.get(i);
            String lower = raw.toLowerCase(Locale.ROOT);
            if (isCheckOnlyFlag(lower)) {
                hasCheckOrDiff = true;
            }
            if (isMutatingFlag(binary, raw, lower)) {
                return true;
            }
        }
        return isDefaultMutatingFormatter(binary, firstSubcommand(tokens)) && !hasCheckOrDiff;
    }

    private static boolean isCheckOnlyFlag(String lower) {
        return "--check".equals(lower) || "--diff".equals(lower) || "-c".equals(lower)
                || "--list-different".equals(lower);
    }

    private static boolean isMutatingFlag(String binary, String raw, String lower) {
        if (MUTATING_FLAGS.contains(lower) || lower.startsWith("--write=")
                || (lower.startsWith("--fix=") && !"--fix=false".equals(lower))) {
            return true;
        }
        if ("-w".equals(lower) && ("prettier".equals(binary) || "gofmt".equals(binary) || "goimports".equals(binary))) {
            return true;
        }
        return "rubocop".equals(binary) && ("-a".equals(raw) || "-A".equals(raw));
    }

    private static boolean isDefaultMutatingFormatter(String binary, String sub) {
        return ("ruff".equals(binary) && "format".equals(sub)) || "black".equals(binary) || "rustfmt".equals(binary)
                || ("cargo".equals(binary) && "fmt".equals(sub));
    }

    private static boolean hasShellOperator(String script) {
        return script.contains("&&") || script.contains("||") || script.contains(";") || script.contains("|")
                || script.contains("\n") || script.contains("\r") || script.contains("&") || script.contains("`")
                || script.contains("$(") || script.contains(">") || script.contains("<");
    }

    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        int start = 0;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == ';' || ch == '\n' || ch == '\r' || ch == '|' || ch == '&') {
                if (i > start) {
                    segments.add(command.substring(start, i));
                }
                if ((ch == '|' || ch == '&') && i + 1 < command.length() && command.charAt(i + 1) == ch) {
                    i++;
                }
                start = i + 1;
            }
        }
        if (start < command.length()) {
            segments.add(command.substring(start));
        }
        return segments;
    }

    private static List<String> stripEnvPrefix(List<String> tokens) {
        int i = 0;
        if (i < tokens.size() && ENV_WRAPPERS.contains(bareExecutableName(tokens.get(i)))) {
            i++;
        }
        while (i < tokens.size() && isEnvAssignment(tokens.get(i))) {
            i++;
        }
        return i >= tokens.size() ? List.of() : tokens.subList(i, tokens.size());
    }

    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        for (int i = 0; i < eq; i++) {
            char ch = token.charAt(i);
            boolean valid = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_'
                    || (i > 0 && ch >= '0' && ch <= '9');
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    private static String bareExecutableName(String token) {
        String normalized = token.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String name = (slash >= 0 ? normalized.substring(slash + 1) : normalized).toLowerCase(Locale.ROOT);
        for (String ext : WINDOWS_EXTENSIONS) {
            if (name.endsWith(ext) && name.length() > ext.length()) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        return name;
    }

    private static String firstSubcommand(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) {
                return token.toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static boolean hasAnyToken(List<String> tokens, Set<String> expected) {
        for (int i = 1; i < tokens.size(); i++) {
            if (expected.contains(tokens.get(i).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isScopedFileLinter(String cmd) {
        String lower = cmd.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("eslint ") || lower.startsWith("biome ") || lower.startsWith("ruff ")
                || lower.startsWith("oxlint ") || lower.startsWith("stylelint ") || lower.startsWith("prettier ");
    }

    private static String joinSafe(List<String> relativeFiles) {
        if (relativeFiles == null || relativeFiles.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String file : relativeFiles) {
            // 允许 Next.js / SvelteKit 路由目录中的 [id]、(group)、@slot 等字符，同时继续严禁所有 shell 注入元字符
            if (file == null || !SAFE_FILE_PATH.matcher(file).matches()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            String normalized = file.replace('\\', '/');
            if (needsShellQuoting(normalized)) {
                out.append(HostOs.isWindows() ? "\"" + normalized + "\"" : "'" + normalized + "'");
            } else {
                out.append(normalized);
            }
        }
        return out.toString();
    }

    private static boolean needsShellQuoting(String path) {
        return path.indexOf('[') >= 0 || path.indexOf(']') >= 0 || path.indexOf('(') >= 0 || path.indexOf(')') >= 0;
    }
}
