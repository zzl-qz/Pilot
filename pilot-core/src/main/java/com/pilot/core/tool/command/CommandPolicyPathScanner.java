package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * 文件类命令工作区路径扫描器：解析各工具专属带值选项、跳过正则/过滤表达式位置参数，
 * 并对所有候选路径及 glob 模式执行工作区边界校验
 */
final class CommandPolicyPathScanner {

    private static final Set<String> SEARCH_NON_PATH_VALUED_FLAGS = Set.of(
            "-A", "-B", "-C", "-m", "--max-count", "--after-context", "--before-context", "--context", "-g", "--glob",
            "--iglob", "-t", "--type", "-T", "--type-not", "--color", "--colors", "-j", "--threads", "-d",
            "--directories", "-D", "--devices", "--include", "--exclude", "--exclude-dir", "--label", "-M",
            "--max-columns", "--max-depth", "--max-filesize", "--encoding", "-E", "--engine", "--sort", "--sortr",
            "--type-add", "--type-clear", "--field-match-separator", "--field-context-separator",
            "--context-separator", "--path-separator", "--binary-files");
    private static final Set<String> RG_ONLY_NON_PATH_VALUED_FLAGS = Set.of("-r", "--replace");
    private static final Set<String> SORT_NON_PATH_VALUED_FLAGS = Set.of(
            "-t", "--field-separator", "-k", "--key", "-S", "--buffer-size");
    private static final Set<String> HEAD_TAIL_VALUED_FLAGS = Set.of(
            "-n", "--lines", "-c", "--bytes", "-s", "--sleep-interval", "--pid");
    private static final Set<String> TREE_NON_PATH_VALUED_FLAGS = Set.of(
            "-L", "-P", "-I", "--charset", "--timefmt", "--sort", "--filelimit");
    private static final Set<String> STAT_NON_PATH_VALUED_FLAGS = Set.of("-c", "--format", "--printf", "-f", "-t");
    private static final Set<String> DU_NON_PATH_VALUED_FLAGS = Set.of(
            "-d", "--max-depth", "-B", "--block-size", "-t", "--threshold", "-I", "--exclude", "--time-style");
    private static final Set<String> DIFF_NON_PATH_VALUED_FLAGS = Set.of(
            "-U", "--unified", "-C", "--context", "-I", "--ignore-matching-lines", "-x", "--exclude", "-S",
            "--starting-file", "-W", "--width", "--label", "-L", "--tabsize", "--horizon-lines", "--color",
            "--palette");
    private static final Set<String> LS_NON_PATH_VALUED_FLAGS = Set.of(
            "-I", "--ignore", "--hide", "-w", "--width", "-T", "--tabsize", "--block-size", "--time-style", "--sort",
            "--time", "--format", "--color", "--quoting-style", "--indicator-style");
    private static final Set<String> COPY_MOVE_NON_PATH_VALUED_FLAGS = Set.of("-S", "--suffix", "--backup");
    private static final Set<String> PATH_VALUED_LONG_OPTIONS = Set.of(
            "--target-directory", "--file", "--from-file", "--ignore-file", "--files-from", "--exclude-from",
            "--temporary-directory", "--output", "--reference", "--magic-file"); // --flag=value 形态下接收文件路径的长选项

    private static class PathScanState {

        private final String executable; // 当前命令文件名
        private final boolean searchTool; // 是否为 grep / rg
        private final boolean jqTool; // 是否为 jq
        private final boolean sortTool; // 是否为 sort
        private final boolean uniqTool; // 是否为 uniq
        private boolean patternPending; // 下一个位置参数是否为正则或过滤表达式
        private boolean pathValuePending; // 下一个词是否为显式路径选项值
        private boolean afterDoubleDash; // 是否已越过 -- 选项终止符
        private int skipValues; // 后续需跳过的非路径选项值数量
        private boolean expression; // find 是否已进入表达式区间
        private boolean findSeenPath; // find 是否已扫描到至少一个路径参数

        private PathScanState(List<String> tokens) {
            this.executable = CommandPolicy.leaf(tokens.getFirst());
            this.searchTool = "grep".equals(executable) || "rg".equals(executable);
            this.jqTool = "jq".equals(executable);
            this.sortTool = "sort".equals(executable);
            this.uniqTool = "uniq".equals(executable);
            boolean explicitPattern = searchTool && tokens.stream().anyMatch(token -> "-e".equals(token)
                    || "-f".equals(token) || token.startsWith("--regexp") || token.startsWith("--file")
                    || "--files".equals(token));
            boolean jqExplicitFilter = jqTool && tokens.stream().anyMatch(token -> "-f".equals(token)
                    || "--from-file".equals(token) || token.startsWith("--from-file="));
            this.patternPending = (searchTool && !explicitPattern) || (jqTool && !jqExplicitFilter);
        }
    }

    private CommandPolicyPathScanner() {
    }

    /**
     * 扫描文件类工具的参数列表，发现工作区外路径立即返回拒绝原因；全部合法返回 null
     */
    static String pathProblem(List<String> tokens, Path workdir, PathValidator paths) {
        PathScanState state = new PathScanState(tokens);
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (state.skipValues > 0) {
                state.skipValues--;
                continue;
            }
            if (state.pathValuePending) {
                state.pathValuePending = false;
                String problem = validateCheckedPath(state.executable, token, workdir, paths);
                if (problem != null) {
                    return problem;
                }
                continue;
            }
            if (!state.afterDoubleDash && "--".equals(token)) {
                state.afterDoubleDash = true;
                continue;
            }
            if (!state.afterDoubleDash) {
                String optionResult = consumeToolOption(state, token, workdir, paths);
                if (optionResult != null) {
                    return optionResult.isEmpty() ? null : optionResult;
                }
                if (state.skipValues > 0 || state.pathValuePending || isSkippedOptionToken(state, token)) {
                    continue;
                }
            }
            String value = extractCandidatePath(token, state.patternPending, state.afterDoubleDash);
            if ((state.afterDoubleDash || !token.startsWith("-")) && state.patternPending) {
                state.patternPending = false;
                continue;
            }
            if (value == null) {
                continue;
            }
            String problem = validateCheckedPath(state.executable, value, workdir, paths);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    static boolean containsGlob(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return value.indexOf('*') >= 0 || value.indexOf('?') >= 0 || value.indexOf('[') >= 0
                || value.indexOf('{') >= 0;
    }

    static boolean hasParentTraversalSegment(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String normalized = value.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 提取 glob 通配符之前的最长字面目录前缀，避免将通配符直接交给 Windows Path.of 抛出异常
     */
    static String globLiteralDirectoryPrefix(String value) {
        String normalized = value.replace('\\', '/');
        int firstGlob = -1;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '{') {
                firstGlob = i;
                break;
            }
        }
        if (firstGlob < 0) {
            return value;
        }
        String before = normalized.substring(0, firstGlob);
        int lastSlash = before.lastIndexOf('/');
        if (lastSlash < 0) {
            return "";
        }
        if (lastSlash == 0) {
            return "/";
        }
        if (lastSlash == 2 && before.charAt(1) == ':') {
            return before.substring(0, 3);
        }
        return before.substring(0, lastSlash);
    }

    private static String consumeToolOption(PathScanState state, String token, Path workdir, PathValidator paths) {
        if (state.searchTool) {
            if ("-e".equals(token) || "--regexp".equals(token) || SEARCH_NON_PATH_VALUED_FLAGS.contains(token)
                    || ("rg".equals(state.executable) && RG_ONLY_NON_PATH_VALUED_FLAGS.contains(token))) {
                state.skipValues = 1;
                return null;
            }
            if ("-f".equals(token) || "--file".equals(token)
                    || ("rg".equals(state.executable) && "--ignore-file".equals(token))) {
                state.pathValuePending = true;
                return null;
            }
        }
        if (state.sortTool && SORT_NON_PATH_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if (state.uniqTool && CommandPolicyArgumentValidator.UNIQ_VALUED_FLAGS.contains(token)) {
            state.skipValues = 1;
            return null;
        }
        if (state.jqTool) {
            return consumeJqOption(state, token, workdir, paths);
        }
        if ("find".equals(state.executable)) {
            consumeFindOption(state, token);
            return null;
        }
        if (isSingleValueNonPathFlag(state.executable, token)) {
            state.skipValues = 1;
            return null;
        }
        if ("cp".equals(state.executable) || "mv".equals(state.executable)) {
            if ("-t".equals(token) || "--target-directory".equals(token)) {
                state.pathValuePending = true;
                return null;
            }
            if (COPY_MOVE_NON_PATH_VALUED_FLAGS.contains(token)) {
                state.skipValues = 1;
                return null;
            }
        }
        return null;
    }

    private static boolean isSingleValueNonPathFlag(String executable, String token) {
        return switch (executable) {
            case "head", "tail" -> HEAD_TAIL_VALUED_FLAGS.contains(token);
            case "tree" -> TREE_NON_PATH_VALUED_FLAGS.contains(token);
            case "stat" -> STAT_NON_PATH_VALUED_FLAGS.contains(token);
            case "du" -> DU_NON_PATH_VALUED_FLAGS.contains(token);
            case "diff" -> DIFF_NON_PATH_VALUED_FLAGS.contains(token);
            case "ls" -> LS_NON_PATH_VALUED_FLAGS.contains(token);
            default -> false;
        };
    }

    private static String consumeJqOption(PathScanState state, String token, Path workdir, PathValidator paths) {
        int jqSkip = jqNonPathSkipCount(token);
        if (jqSkip > 0) {
            state.skipValues = jqSkip;
            return null;
        }
        if ("--rawfile".equals(token) || "--slurpfile".equals(token) || "--argfile".equals(token)) {
            state.skipValues = 1;
            state.pathValuePending = true;
            return null;
        }
        if ("-f".equals(token) || "--from-file".equals(token) || "-L".equals(token)) {
            state.pathValuePending = true;
            return null;
        }
        if (token.startsWith("--from-file=")) {
            return validateCheckedPath(state.executable, token.substring("--from-file=".length()), workdir, paths);
        }
        return null;
    }

    private static void consumeFindOption(PathScanState state, String token) {
        if (!state.findSeenPath && !state.expression) {
            if (Set.of("-H", "-L", "-P").contains(token) || token.matches("-O[0-9]+")) {
                return;
            }
            if ("-D".equals(token)) {
                state.skipValues = 1;
                return;
            }
        }
        if (token.startsWith("-") || "(".equals(token) || "!".equals(token)) {
            state.expression = true;
        } else if (!state.expression) {
            state.findSeenPath = true;
        }
    }

    private static boolean isSkippedOptionToken(PathScanState state, String token) {
        if (state.searchTool && (token.startsWith("--regexp=") || (token.startsWith("-e") && token.length() > 2))) {
            return true;
        }
        if (state.jqTool && token.startsWith("--from-file=")) {
            return true;
        }
        if ("find".equals(state.executable)) {
            return state.expression
                    || (!state.findSeenPath && (Set.of("-H", "-L", "-P").contains(token) || token.matches("-O[0-9]+")));
        }
        return false;
    }

    private static int jqNonPathSkipCount(String token) {
        if ("--arg".equals(token) || "--argjson".equals(token)) {
            return 2;
        }
        return "--indent".equals(token) ? 1 : 0;
    }

    private static String extractCandidatePath(String token, boolean patternPending, boolean afterDoubleDash) {
        if (afterDoubleDash) {
            return patternPending ? null : token;
        }
        if (token.startsWith("--") && token.contains("=")) {
            int eq = token.indexOf('=');
            String flagName = token.substring(0, eq);
            return PATH_VALUED_LONG_OPTIONS.contains(flagName) ? token.substring(eq + 1) : null;
        }
        if (token.startsWith("-") && token.length() > 2 && token.charAt(1) != '-'
                && (token.charAt(2) == '/' || token.charAt(2) == '~')) {
            return token.substring(2);
        }
        return !token.startsWith("-") && !patternPending ? token : null;
    }

    private static String validateCheckedPath(String executable, String value, Path workdir, PathValidator paths) {
        if (CommandPolicy.INSPECTION.contains(executable)
                && ("/dev/null".equals(value) || "nul".equalsIgnoreCase(value)
                        || CurlCommandPolicy.isSafeTempFile(value))) {
            return null;
        }
        if (containsGlob(value)) {
            return validateGlobCheckedPath(executable, value, workdir, paths);
        }
        try {
            paths.resolve(workdir.resolve(value).toString());
            return null;
        } catch (RuntimeException e) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
    }

    private static String validateGlobCheckedPath(String executable, String value, Path workdir, PathValidator paths) {
        if (value.startsWith("~") || hasParentTraversalSegment(value)) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
        String prefix = globLiteralDirectoryPrefix(value);
        try {
            Path target = prefix.isEmpty() ? workdir : workdir.resolve(prefix);
            paths.resolve(target.toString());
            return null;
        } catch (RuntimeException e) {
            return executable + " 的路径参数必须在工作区内：" + value;
        }
    }
}
