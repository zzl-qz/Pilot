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
            "eslint", "oxlint", "stylelint", "phpcs", "rubocop", "shellcheck", "markdownlint", "markdownlint-cli2"); // 可直接在末尾追加文件路径参数的只读 linter
    private static final Set<String> BIOME_READONLY_SUBCOMMANDS = Set.of("check", "lint", "ci"); // biome 的只读检查子命令
    private static final Set<String> PRETTIER_READONLY_FLAGS = Set.of("--check", "-c", "--list-different", "-l"); // prettier 的只读校验参数
    private static final Set<String> MUTATING_FLAGS = Set.of(
            "--write", "--fix", "--fix-suggestions", "--fix-dangerously", "--apply", "--apply-unsafe",
            "--unsafe-fixes", "--autocorrect", "--autocorrect-all", "--auto-correct", "--in-place"); // 会自动改写源码的通用参数
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env"); // 命令开头的环境变量包装器
    private static final List<String> WINDOWS_EXTENSIONS = List.of(".cmd", ".exe", ".bat"); // Windows 可执行文件剥离后缀
    private static final Pattern SAFE_FILE_PATH = Pattern.compile("[A-Za-z0-9_./\\\\@+\\-,\\[\\]()]+"); // 允许路由字符并严禁 shell 元字符
    private static final Pattern TRAILING_DOT_FILES = Pattern.compile("\\s+\\./?\\s+\\{files\\}$"); // 前导全仓点号占位
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+"); // 连续空白归一

    private ProjectLintCommand() {
    }

    /**
     * 判断脚本是否可安全追加 {@code {files}} 占位符：必须是单包、只读、直接调用的文件级 linter
     */
    static boolean canAppendFilesPlaceholder(String script) {
        // 含管道/串行操作符或自动改写参数的命令一律不追加 {files}，防止只作用到最后一段或静默改代码
        if (script == null || script.isBlank() || hasShellOperator(script) || isMutatingCommand(script)) {
            return false;
        }
        List<String> tokens = stripEnvPrefix(Texts.splitQuotedWords(script));
        if (tokens.isEmpty()) {
            return false;
        }

        // 先匹配纯单文件检查器，再按工具特性核对 biome/ruff/deno/dart/prettier 的只读子命令或开关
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
        // 把 && / ; / | 串起来的复合命令逐段剥掉 env 前缀检查，只要有一段会写盘就判定为改写型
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

    /** 判定单段命令是否会改写源码：命中显式改写开关，或属于默认改写型格式化器且未传 --check/--diff */
    private static boolean segmentMutates(List<String> tokens) {
        String binary = bareExecutableName(tokens.getFirst());
        boolean hasCheckOrDiff = false;
        // 扫一遍参数：记录只读检查标志，同时一旦碰到 --write / --fix / -w 等立即判定为改写型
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

    /** 判断参数是否为仅检查不写盘的标志（--check / --diff / -c / --list-different） */
    private static boolean isCheckOnlyFlag(String lower) {
        return "--check".equals(lower) || "--diff".equals(lower) || "-c".equals(lower)
                || "--list-different".equals(lower);
    }

    /** 识别通用改写开关以及 prettier/gofmt 的 -w、rubocop 的 -a/-A 等工具专属改写参数 */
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

    /** 识别不加 --check 就会默认原地改写源码的格式化命令（ruff format / black / rustfmt / cargo fmt） */
    private static boolean isDefaultMutatingFormatter(String binary, String sub) {
        return ("ruff".equals(binary) && "format".equals(sub)) || "black".equals(binary) || "rustfmt".equals(binary)
                || ("cargo".equals(binary) && "fmt".equals(sub));
    }

    /** 检测命令是否包含 shell 连接符、管道、重定向或命令替换，避免对复合脚本盲目追加参数 */
    private static boolean hasShellOperator(String script) {
        return script.contains("&&") || script.contains("||") || script.contains(";") || script.contains("|")
                || script.contains("\n") || script.contains("\r") || script.contains("&") || script.contains("`")
                || script.contains("$(") || script.contains(">") || script.contains("<");
    }

    /** 在尊重单双引号的前提下按 shell 分隔符（; / && / || / | / 换行）切分复合命令 */
    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        int start = 0;
        char quote = 0;
        // 引号内的分隔符不当切分点；遇到 || 或 && 跳过第二个相同符号避免切出空段
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (!isShellSeparator(ch)) continue;
            if (i > start) segments.add(command.substring(start, i));
            if ((ch == '|' || ch == '&') && i + 1 < command.length() && command.charAt(i + 1) == ch) i++;
            start = i + 1;
        }
        if (start < command.length()) {
            segments.add(command.substring(start));
        }
        return segments;
    }

    private static boolean isShellSeparator(char ch) {
        return ch == ';' || ch == '\n' || ch == '\r' || ch == '|' || ch == '&';
    }

    /** 剥掉命令前导的 env / cross-env 与 FOO=bar 环境变量赋值，露出真正要执行的工具名 */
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

    /** 校验 token 是否符合合法的 POSIX 环境变量赋值写法（左侧为合法标识符 + 等号） */
    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        // 等号左边首字符只能是字母或下划线，后续允许数字，避免把 --flag=val 误判成环境变量赋值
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

    /** 去掉路径前缀和 Windows 可执行后缀（.cmd/.exe/.bat），归一成小写工具裸名 */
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

    /** 跳过开头的 -/-- 选项，取出命令后的第一个位置子命令（如 biome check 中的 check） */
    private static String firstSubcommand(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) {
                return token.toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    /** 判断参数列表里是否包含指定集合中的任意选项（忽略大小写） */
    private static boolean hasAnyToken(List<String> tokens, Set<String> expected) {
        for (int i = 1; i < tokens.size(); i++) {
            if (expected.contains(tokens.get(i).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 判断模板命令是否以支持按文件收敛的主流 linter 开头（用于安全去掉多余的全仓 `.` 参数） */
    private static boolean isScopedFileLinter(String cmd) {
        String lower = cmd.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("eslint ") || lower.startsWith("biome ") || lower.startsWith("ruff ")
                || lower.startsWith("oxlint ") || lower.startsWith("stylelint ") || lower.startsWith("prettier ");
    }

    /** 过滤并按跨平台 shell 引号规则安全拼接本次改动的相对文件路径，拦截含注入元字符的路径 */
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
