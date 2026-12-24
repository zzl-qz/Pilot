package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PATH 增量更新、cd 目录定位与文本表达式掩码规则：
 * 校验受信任工具链与工作区内 PATH 条目、提取 cd 目标位置，并标记 grep/rg/jq/sed/awk 非路径表达式参数
 */
final class CommandPolicyPathExprRules {

    private static final Set<String> SAFE_PATH_ENTRIES = Set.of(
            "$java_home/bin", "${java_home}/bin", "$home/.cargo/bin", "~/.cargo/bin", "$home/.local/bin",
            "~/.local/bin", "$home/go/bin", "$gopath/bin", "$nvm_bin", "$pwd/node_modules/.bin",
            "${pwd}/node_modules/.bin", "./node_modules/.bin", "node_modules/.bin", "$pwd/.venv/bin",
            "${pwd}/.venv/bin", ".venv/bin", "./.venv/bin", ".venv/scripts", "./.venv/scripts", "venv/bin",
            "./venv/bin", "$pwd/bin", "${pwd}/bin", "./bin", "$home/.pyenv/shims", "~/.pyenv/shims",
            "$home/.mise/shims", "~/.mise/shims", "$home/.asdf/shims", "~/.asdf/shims", "$home/.volta/bin",
            "~/.volta/bin", "$home/.fnm/current/bin", "~/.fnm/current/bin", "$home/.bun/bin", "~/.bun/bin",
            "$home/.deno/bin", "~/.deno/bin", "$home/.pnpm", "~/.pnpm", "$home/.local/share/pnpm",
            "~/.local/share/pnpm", "/opt/homebrew/bin", "/opt/homebrew/sbin", "/usr/local/bin",
            "/usr/local/sbin", "/usr/bin", "/bin");
    private static final Set<String> PRESERVING_PATH_REFS = Set.of("$path", "${path}", "$env:path");
    private static final Pattern SAFE_TOOLCHAIN_PATH_PATTERN = Pattern.compile(
            "^(?:/opt/homebrew/opt/[a-z0-9@._+-]+/s?bin|/usr/local/opt/[a-z0-9@._+-]+/s?bin|"
                    + "(?:~|\\$home|\\$\\{home\\})/\\.nvm/versions/node/[a-z0-9._-]+/bin|"
                    + "(?:~|\\$home|\\$\\{home\\})/\\.sdkman/candidates/[a-z0-9._-]+/[a-z0-9._-]+/bin|"
                    + "(?:~|\\$home|\\$\\{home\\})/\\.local/share/mise/installs/[a-z0-9._/-]+/bin|"
                    + "(?:~|\\$home|\\$\\{home\\})/\\.pyenv/versions/[a-z0-9._-]+/bin|"
                    + "(?:~|\\$home|\\$\\{home\\})/\\.rustup/toolchains/[a-z0-9._-]+/bin)$");
    private static final Set<String> SEARCH_VALUE_FLAGS = Set.of(
            "-A", "-B", "-C", "-m", "--max-count", "--after-context", "--before-context", "--context", "-g",
            "--glob", "--iglob", "-t", "--type", "-T", "--type-not");
    private static final Set<String> SEARCH_TOOLS = Set.of("grep", "egrep", "fgrep", "rg");
    private static final Set<String> CD_FLAGS = Set.of("-L", "-P", "-e", "-@");

    private CommandPolicyPathExprRules() {
    }

    /**
     * 校验 PATH 增量更新值是否仅包含受信任工具链或工作区内目录，且保留原有 PATH
     */
    static boolean isSafePathUpdate(String rawValue, Path workdir, PathValidator paths) {
        if (rawValue == null || rawValue.isBlank() || rawValue.contains("$(") || rawValue.contains("`")) {
            return false;
        }

        // 按平台分隔符切开逐段检查：必须出现 $PATH 保留原路径，其余每段都只能是白名单工具链或工作区内目录
        String sep = rawValue.contains(";") && !rawValue.contains(":") ? ";" : ":";
        boolean preservesPath = false;
        for (String part : rawValue.split(Pattern.quote(sep), -1)) {
            String rawEntry = CommandRiskGuard.stripQuotes(part);
            String cleaned = stripTrailingSlashes(rawEntry.replace('\\', '/').toLowerCase(Locale.ROOT));
            if (PRESERVING_PATH_REFS.contains(cleaned)) {
                preservesPath = true;
            } else if (cleaned.isEmpty() || (!SAFE_PATH_ENTRIES.contains(cleaned)
                    && !isSafeToolchainOrWorkspacePathEntry(rawEntry, cleaned, workdir, paths))) {
                return false;
            }
        }
        return preservesPath;
    }

    /**
     * 提取 {@code cd [--|-L|-P] <dir>} 中目标目录的参数索引；非法形态返回 -1
     */
    static int extractCdTargetIndex(List<String> argv) {
        if (argv == null || argv.size() < 2) {
            return -1;
        }
        // 跳过 -L/-P 等标准 cd 选项和 "--"，要求后面恰好只剩 1 个目标目录参数
        int i = 1;
        while (i < argv.size()) {
            String tok = argv.get(i);
            if ("--".equals(tok)) {
                i++;
                break;
            }
            if (!CD_FLAGS.contains(tok)) {
                break;
            }
            i++;
        }
        return i == argv.size() - 1 ? i : -1;
    }

    /**
     * 标记 grep/rg/jq/sed/awk 中属于正则、过滤表达式或内联变量值的非路径参数索引，避免误拦
     */
    static boolean[] nonPathExpressionMask(String leaf, List<String> tokens) {
        boolean[] mask = new boolean[tokens.size()];
        if (SEARCH_TOOLS.contains(leaf)) {
            markSearchExpressionArgs(tokens, mask);
        } else if ("jq".equals(leaf)) {
            markJqExpressionArgs(tokens, mask);
        } else if ("sed".equals(leaf)) {
            markSedExpressionArgs(tokens, mask);
        } else if ("awk".equals(leaf)) {
            markAwkExpressionArgs(tokens, mask);
        }
        return mask;
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // 校验单个 PATH 条目是否命中本机常见工具链目录（Homebrew/nvm/sdkman/pyenv 等）或工作区内子目录
    private static boolean isSafeToolchainOrWorkspacePathEntry(String rawEntry, String lowerNormalized, Path workdir,
                                                               PathValidator paths) {
        if (lowerNormalized.contains("..")) {
            return false;
        }
        if (SAFE_TOOLCHAIN_PATH_PATTERN.matcher(lowerNormalized).matches()) {
            return true;
        }
        if (workdir == null || paths == null) {
            return false;
        }

        // 支持 $PWD/xxx 相对当前目录的写法，剥掉前缀后交给 PathValidator 确认仍在工作区内
        String candidate = stripPwdPrefix(rawEntry);
        if (candidate == null) {
            return false;
        }
        try {
            paths.resolve(workdir.resolve(candidate).toString());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // 剥离 $PWD/ 或 ${PWD}/ 前缀；含其他未展开变量或 ~ 主目录时直接返回 null 拒绝
    private static String stripPwdPrefix(String rawEntry) {
        if (rawEntry.startsWith("$PWD/")) {
            return rawEntry.substring("$PWD/".length());
        }
        if (rawEntry.startsWith("${PWD}/")) {
            return rawEntry.substring("${PWD}/".length());
        }
        return rawEntry.indexOf('$') >= 0 || rawEntry.startsWith("~") ? null : rawEntry;
    }

    // 标记 grep/rg 的正则和上下文数值参数位置
    private static void markSearchExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = markValuedFlags(tokens, mask, Set.of("-e", "--regexp"), SEARCH_VALUE_FLAGS, Set.of());
        explicit |= tokens.stream().anyMatch(
                t -> t.startsWith("--regexp=") || "-f".equals(t) || t.startsWith("--file") || "--files".equals(t));
        markFirstPositionalIf(!explicit, tokens, mask, SEARCH_VALUE_FLAGS, Set.of());
    }

    // 标记 jq 的 --arg/--argjson 变量对和首个过滤表达式位置
    private static void markJqExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = tokens.stream().anyMatch(
                t -> "-f".equals(t) || "--from-file".equals(t) || t.startsWith("--from-file="));
        markValuedFlags(tokens, mask, Set.of(), Set.of("--indent"), Set.of("--arg", "--argjson"));
        markFirstPositionalIf(!explicit, tokens, mask, Set.of("--indent", "-L"), Set.of("--arg", "--argjson"));
    }

    // 标记 sed 的 -e 表达式以及未传 -e/-f 时的首个脚本位置参数
    private static void markSedExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = markValuedFlags(tokens, mask, Set.of("-e", "--expression"), Set.of(), Set.of());
        explicit |= tokens.stream().anyMatch(
                t -> t.startsWith("--expression=") || "-f".equals(t) || t.startsWith("--file"));
        markFirstPositionalIf(!explicit, tokens, mask, Set.of(), Set.of());
    }

    // 标记 awk 的 -v/-F 选项值以及未传 -f 时的首个程序体参数
    private static void markAwkExpressionArgs(List<String> tokens, boolean[] mask) {
        boolean explicit = tokens.stream().anyMatch(t -> "-f".equals(t) || t.startsWith("--file"));
        markValuedFlags(tokens, mask, Set.of(), Set.of("-v", "-F"), Set.of());
        markFirstPositionalIf(!explicit, tokens, mask, Set.of("-v", "-F"), Set.of());
    }

    // 扫描单值/双值选项并将其后续参数位打上掩码，返回是否出现过显式表达式选项（如 -e）
    private static boolean markValuedFlags(List<String> tokens, boolean[] mask, Set<String> exprOneFlags,
                                           Set<String> otherOneFlags, Set<String> twoFlags) {
        boolean sawExprFlag = false;
        int skip = 0;

        // skip 记录当前选项还要吃掉后面几个值参数，吃掉的位置全标为非路径
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (skip > 0) {
                mask[i] = true;
                skip--;
                continue;
            }
            if (exprOneFlags.contains(tok)) {
                sawExprFlag = true;
                skip = 1;
            } else if (twoFlags.contains(tok)) {
                skip = 2;
            } else if (otherOneFlags.contains(tok)) {
                skip = 1;
            }
        }
        return sawExprFlag;
    }

    // 当未通过 -e/-f 显式指定脚本时，找到第一个真正的位置参数并标为表达式（跳过带值选项和 --）
    private static void markFirstPositionalIf(boolean condition, List<String> tokens, boolean[] mask,
                                              Set<String> skipOne, Set<String> skipTwo) {
        if (!condition) {
            return;
        }
        int skip = 0;

        // 遇到 "--" 后紧跟的那个词就是表达式，否则第一个不以 '-' 开头的位置参数是表达式
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (skip > 0) {
                skip--;
                continue;
            }
            if ("--".equals(tok) && i + 1 < tokens.size()) {
                mask[i + 1] = true;
                return;
            }
            if ("--".equals(tok)) return;
            if (skipTwo.contains(tok)) {
                skip = 2;
            } else if (skipOne.contains(tok)) {
                skip = 1;
            } else if (!tok.startsWith("-")) {
                mask[i] = true;
                return;
            }
        }
    }
}
