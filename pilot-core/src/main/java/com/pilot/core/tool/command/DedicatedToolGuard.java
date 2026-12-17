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
    static final Set<String> DISCOVERY_COMMANDS = Set.of("find", "fd", "tree");
    /** 不再在 run_command 工具说明的 inspection 列表里向模型推荐这些已被专用工具覆盖的命令。 */
    static final Set<String> COVERED_INSPECTION_COMMANDS = Set.of("cat", "head", "tail", "rg", "grep", "find", "tree");

    private static final Set<String> COMPOUND_INSPECTION_COMMANDS = Set.of("ls", "tail", "head");
    private static final Set<String> PIPE_SOURCE_READ_COMMANDS = Set.of("cat", "head", "tail");
    private static final Set<String> PIPE_FILTER_TRANSFORM_COMMANDS = Set.of("grep", "egrep", "fgrep", "rg", "awk",
        "gawk", "mawk", "sort", "uniq", "wc", "cut", "jq", "tr", "python", "python3", "node");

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
        boolean hasPrimaryNonBlocked = segments.size() > 1 && hasPrimaryWorkSegment(segments);
        for (int i = 0; i < segments.size(); i++) {
            CommandChain.Segment segment = segments.get(i);
            List<String> tokens = segment.tokens();
            if (tokens.isEmpty()) {
                continue;
            }
            boolean downstreamPipe = i > 0 && i - 1 < operators.size() && "|".equals(operators.get(i - 1));
            boolean upstreamOfWorkPipe =
                i < operators.size() && "|".equals(operators.get(i)) && pipeHasPrimaryWork(segments, operators, i);
            String blocked = checkSegment(segment, tokens, downstreamPipe, upstreamOfWorkPipe, hasPrimaryNonBlocked);
            if (blocked != null) {
                return blocked;
            }
        }
        return null;
    }

    private static boolean hasPrimaryWorkSegment(List<CommandChain.Segment> segments) {
        for (CommandChain.Segment segment : segments) {
            if (isPrimaryWorkSegment(segment)) {
                return true;
            }
        }
        return false;
    }

    /** 检查从 {@code start} 开始的连续管道组（由 {@code |} 连接）里是否存在过滤/聚合/处理命令（如 grep/awk/sort/uniq/wc/cut/jq/tr/python3/node）。 */
    private static boolean pipeHasPrimaryWork(List<CommandChain.Segment> segments, List<String> operators, int start) {
        int end = start;
        while (end < operators.size() && "|".equals(operators.get(end)) && end + 1 < segments.size()) {
            end++;
            if (isPipeFilterOrWork(segments.get(end))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPipeFilterOrWork(CommandChain.Segment segment) {
        List<String> effective = unwrapEffectiveTokens(segment.tokens());
        if (effective.isEmpty()) {
            return false;
        }
        String leaf = CommandPolicy.leaf(effective.getFirst()).toLowerCase(Locale.ROOT);
        return PIPE_FILTER_TRANSFORM_COMMANDS.contains(leaf) || isPrimaryWorkSegment(segment);
    }

    private static boolean isPrimaryWorkSegment(CommandChain.Segment segment) {
        List<String> effective = unwrapEffectiveTokens(segment.tokens());
        if (effective.isEmpty()) {
            return false;
        }
        String leaf = CommandPolicy.leaf(effective.getFirst()).toLowerCase(Locale.ROOT);
        return !"cd".equals(leaf) && !READ_COMMANDS.contains(leaf) && !EDIT_COMMANDS.contains(leaf)
            && !SEARCH_COMMANDS.contains(leaf) && !DISCOVERY_COMMANDS.contains(leaf);
    }

    private static List<String> unwrapEffectiveTokens(List<String> tokens) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(tokens);
        List<String> stripped = prefix.error() == null && !prefix.tokens().isEmpty() ? prefix.tokens() : tokens;
        return CommandPolicy.unwrapWrappers(stripped).tokens();
    }

    private static String checkSegment(CommandChain.Segment segment, List<String> tokens, boolean downstreamPipe,
        boolean upstreamOfWorkPipe, boolean hasPrimaryNonBlocked) {
        List<String> effective = unwrapEffectiveTokens(tokens);
        if (effective.isEmpty()) {
            return null;
        }
        String leaf = CommandPolicy.leaf(effective.getFirst()).toLowerCase(Locale.ROOT);
        if ("cd".equals(leaf)) {
            return null;
        }
        // 识别 powershell -Command "Get-Content ..." / cmd /c "type ..." / bash -ec "cat ..." 等内联壳封装
        if (!downstreamPipe && isShellWrapper(leaf)) {
            String nested = extractInlineShellScript(effective, 1);
            if (nested != null && !nested.isBlank()) {
                return check(nested);
            }
        }
        if (isInPlaceEdit(leaf, effective, 0)) {
            return "ERROR: 请改用专用工具 `edit_file` 或 `apply_patch` 修改工作区文件，禁止通过 `run_command` 执行 `" + leaf
                + "` 进行文本替换或就地编辑。";
        }
        if (downstreamPipe) {
            return checkDownstreamPipe(leaf, effective);
        }
        if (isExemptSegment(segment, leaf, effective, upstreamOfWorkPipe, hasPrimaryNonBlocked)) {
            return null;
        }
        return blockedCommandMessage(leaf);
    }

    private static boolean isExemptSegment(CommandChain.Segment segment, String leaf, List<String> effective,
        boolean upstreamOfWorkPipe, boolean hasPrimaryNonBlocked) {
        if (hasPrimaryNonBlocked && COMPOUND_INSPECTION_COMMANDS.contains(leaf)) {
            return true;
        }
        // cat / head / tail / grep / rg 作为管道上游喂给同一管道内的 grep / awk / sort / uniq / wc / cut / jq / tr / python3 / node 等过滤聚合命令时放行；
        // 裸读或纯读切片管道（如 cat a | head -20、tail -n 50 a | head -n 10）仍拦截改用专用工具。
        if (upstreamOfWorkPipe && (PIPE_SOURCE_READ_COMMANDS.contains(leaf) || SEARCH_COMMANDS.contains(leaf))) {
            return true;
        }
        if ("cat".equals(leaf) && (segment.stdinText() != null || segment.redirectTo() != null)) {
            return true;
        }
        if ("tail".equals(leaf) && hasFollowFlag(effective)) {
            return true;
        }
        if ("type".equals(leaf) && isPosixTypeLookup(effective)) {
            return true;
        }
        return "find".equals(leaf) && hasFindActionFlag(effective);
    }

    private static String blockedCommandMessage(String leaf) {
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

    /** 管道下游放行常见过滤（如 git diff | head -20、ps | grep java），但拦住空管道绕过（如 echo | find . / echo | cat README.md）。 */
    private static String checkDownstreamPipe(String leaf, List<String> tokens) {
        if (DISCOVERY_COMMANDS.contains(leaf) && !("find".equals(leaf) && hasFindActionFlag(tokens))) {
            return "ERROR: 请改用专用工具 `glob_files` 或 `list_dir` 查找与列举工作区文件，禁止通过管道绕过执行 `" + leaf + "`。";
        }
        if ("cat".equals(leaf) && hasExplicitFileArg(tokens)) {
            return "ERROR: 请改用专用工具 `read_file` 读取工作区文件，禁止通过管道绕过执行 `cat` 读取文件。";
        }
        return null;
    }

    private static boolean hasExplicitFileArg(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (!tok.startsWith("-") && !"-".equals(tok)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasFollowFlag(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("-f".equals(tok) || "-F".equals(tok) || "--follow".equals(tok) || tok.startsWith("--follow=")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasFindActionFlag(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("-delete".equals(tok) || "-exec".equals(tok) || "-execdir".equals(tok) || "-ok".equals(tok)) {
                return true;
            }
        }
        return false;
    }

    /** POSIX `type node` / `type -a mvn` 用于查命令路径，放行；带路径或文件扩展名（如 `type pom.xml`）按 Windows 读文件拦截。 */
    private static boolean isPosixTypeLookup(List<String> tokens) {
        if (tokens.size() < 2) {
            return true;
        }
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.startsWith("-")) {
                continue;
            }
            if (tok.contains(".") || tok.contains("/") || tok.contains("\\")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInPlaceEdit(String leaf, List<String> tokens, int start) {
        if ("sed".equals(leaf)) {
            for (int i = start + 1; i < tokens.size(); i++) {
                String tok = tokens.get(i);
                if ("--".equals(tok)) {
                    break;
                }
                if ("-e".equals(tok) || "-f".equals(tok)) {
                    i++;
                    continue;
                }
                if (!tok.startsWith("-")) {
                    break;
                }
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
                if ("--".equals(tok)) {
                    break;
                }
                if ("-e".equals(tok) || "-E".equals(tok)) {
                    i++;
                    continue;
                }
                if (!tok.startsWith("-")) {
                    break;
                }
                if (!tok.startsWith("--") && tok.contains("i")) {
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
            if ("-c".equals(flag) || "/c".equals(flag) || "/k".equals(flag) || "-command".equals(flag)
                || "-lc".equals(flag)
                || (flag.startsWith("-") && !flag.startsWith("--") && flag.endsWith("c") && flag.length() <= 4)) {
                return tokens.get(i + 1);
            }
        }
        return null;
    }
}
