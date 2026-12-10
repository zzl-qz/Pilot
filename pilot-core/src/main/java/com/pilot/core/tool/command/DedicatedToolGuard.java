package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 专用工具优先硬拦截器：当模型试图用通用 {@code run_command} 执行已有专用工具覆盖的
 * 读文件（cat/head/tail/Get-Content）、改文件（sed/awk）、搜内容（grep/rg/Select-String）
 * 或找文件（find/ls/Get-ChildItem）操作时，直接拦截并返回明确改用提示。
 *
 * <p>保留合理用法：不误伤 heredoc（{@code cat <<'EOF'}）以及上游为 git/进程/构建命令的管道过滤
 * （如 {@code git diff --stat | head -20}、{@code ps aux | grep java}）。
 */
public final class DedicatedToolGuard {
    static final Set<String> READ_COMMANDS =
        Set.of("cat", "head", "tail", "nl", "bat", "less", "more", "type", "get-content", "gc");
    static final Set<String> EDIT_COMMANDS = Set.of("sed", "awk", "gawk", "mawk");
    static final Set<String> SEARCH_COMMANDS =
        Set.of("grep", "egrep", "fgrep", "rg", "ag", "ack", "findstr", "select-string", "sls");
    static final Set<String> DISCOVERY_COMMANDS = Set.of("find", "fd", "ls", "dir", "tree", "get-childitem", "gci");
    /** 不再在 run_command 工具说明的 inspection 列表里向模型推荐这些已被专用工具覆盖的命令。 */
    static final Set<String> COVERED_INSPECTION_COMMANDS =
        Set.of("ls", "cat", "head", "tail", "rg", "grep", "find", "tree");

    private DedicatedToolGuard() {
    }

    /**
     * 检查原始命令是否试图用通用 shell 替代专用工具。
     *
     * @return 命中时返回 {@code ERROR: ...} 拦截提示；放行返回 {@code null}
     */
    public static String check(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return null;
        }
        CommandChain.Parsed parsed = CommandChain.parse(rawCommand.strip());
        if (parsed.error() != null || parsed.segments().isEmpty()) {
            return null;
        }
        List<CommandChain.Segment> segments = parsed.segments();
        List<String> operators = parsed.operators();
        for (int i = 0; i < segments.size(); i++) {
            CommandChain.Segment segment = segments.get(i);
            List<String> tokens = segment.tokens();
            if (tokens.isEmpty()) {
                continue;
            }
            boolean downstreamPipe = i > 0 && i - 1 < operators.size() && "|".equals(operators.get(i - 1));
            String blocked = checkSegment(segment, tokens, downstreamPipe);
            if (blocked != null) {
                return blocked;
            }
        }
        return null;
    }

    private static String checkSegment(CommandChain.Segment segment, List<String> tokens, boolean downstreamPipe) {
        int start = skipEnvAssignments(tokens);
        if (start >= tokens.size()) {
            return null;
        }
        String leaf = CommandPolicy.leaf(tokens.get(start)).toLowerCase(Locale.ROOT);
        if ("cd".equals(leaf)) {
            return null;
        }
        // 识别 powershell -Command "Get-Content ..." / cmd /c "type ..." 等内联壳封装
        if (!downstreamPipe && isShellWrapper(leaf)) {
            String nested = extractInlineShellScript(tokens, start + 1);
            if (nested != null && !nested.isBlank()) {
                return check(nested);
            }
        }
        if (isInPlaceEdit(leaf, tokens, start)) {
            return "ERROR: 请改用专用工具 `edit_file` 或 `apply_patch` 修改工作区文件，禁止通过 `run_command` 执行 `" + leaf
                + "` 进行文本替换或就地编辑。";
        }
        if (downstreamPipe) {
            return null;
        }
        if ("cat".equals(leaf) && segment.stdinText() != null) {
            return null;
        }
        if (READ_COMMANDS.contains(leaf)) {
            return "ERROR: 请改用专用工具 `read_file`（支持精确行号区间、图片/PDF 与大文件分页）读取文件内容，禁止通过 `run_command` 执行 `" + leaf + "`。";
        }
        if (EDIT_COMMANDS.contains(leaf)) {
            return "ERROR: 请改用专用工具 `edit_file` 或 `apply_patch` 修改工作区文件，禁止通过 `run_command` 执行 `" + leaf + "`。";
        }
        if (SEARCH_COMMANDS.contains(leaf)) {
            return "ERROR: 请改用专用工具 `search_text` 搜索文件内容，禁止通过 `run_command` 执行 `" + leaf + "`。";
        }
        if (DISCOVERY_COMMANDS.contains(leaf)) {
            return "ERROR: 请改用专用工具 `glob_files` 或 `list_dir` 查找与列举工作区文件，禁止通过 `run_command` 执行 `" + leaf + "`。";
        }
        return null;
    }

    private static boolean isInPlaceEdit(String leaf, List<String> tokens, int start) {
        if ("sed".equals(leaf)) {
            for (int i = start + 1; i < tokens.size(); i++) {
                String tok = tokens.get(i);
                if ("-i".equals(tok) || tok.startsWith("-i") || "--in-place".equals(tok)
                    || tok.startsWith("--in-place=")) {
                    return true;
                }
            }
            return false;
        }
        if ("perl".equals(leaf)) {
            for (int i = start + 1; i < tokens.size(); i++) {
                String tok = tokens.get(i);
                if (tok.startsWith("-") && !tok.startsWith("--") && tok.contains("i")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isShellWrapper(String leaf) {
        return "powershell".equals(leaf) || "pwsh".equals(leaf) || "cmd".equals(leaf) || "sh".equals(leaf)
            || "bash".equals(leaf) || "zsh".equals(leaf);
    }

    private static String extractInlineShellScript(List<String> tokens, int from) {
        for (int i = from; i < tokens.size() - 1; i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("-c".equals(flag) || "/c".equals(flag) || "-command".equals(flag) || "-lc".equals(flag)) {
                return tokens.get(i + 1);
            }
        }
        return null;
    }

    private static int skipEnvAssignments(List<String> tokens) {
        int i = 0;
        while (i < tokens.size() && tokens.get(i).matches("[A-Za-z_][A-Za-z0-9_]*=.*")) {
            i++;
        }
        return i;
    }
}
