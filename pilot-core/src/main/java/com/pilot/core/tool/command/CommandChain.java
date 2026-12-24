package com.pilot.core.tool.command;

import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.util.HostOs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 命令行安全拆分与多行只读/heredoc 解析入口：只认 {@code && || ; |} 四种连接符，
 * 结合原生 tree-sitter AST 纵深防御拦下危险语法，确保解析结果不再经由 shell 做二次变量或通配符展开
 */
final class CommandChain {

    static final int MAX_SEGMENTS = 32; // 单次串联允许的最大命令段数量
    /** 无原生 AST 时允许在多行脚本中安全拆段执行的严格只读诊断与查看命令 */
    private static final Set<String> SAFE_MULTILINE_READONLY_COMMANDS = Set.of(
            "git", "ls", "ps", "lsof", "pwd", "which", "where", "uname", "id", "whoami", "wc", "stat", "file", "rg",
            "grep", "head", "tail", "ss", "netstat", "df", "du", "env", "printenv", "curl");

    /**
     * 单条命令段解析结果（含重定向目标与字面量 heredoc 正文）
     */
    record Segment(List<String> tokens, boolean mergeStderr, boolean discardStderr, String redirectTo, boolean append,
                   String redirectFrom, String stderrRedirectTo, boolean stderrAppend, String stdinText) {
        Segment(List<String> tokens, boolean mergeStderr) {
            this(tokens, mergeStderr, false, null, false, null, null, false, null);
        }

        Segment(List<String> tokens, boolean mergeStderr, String redirectTo, boolean append) {
            this(tokens, mergeStderr, false, redirectTo, append, null, null, false, null);
        }

        Segment(List<String> tokens, boolean mergeStderr, boolean discardStderr, String redirectTo, boolean append,
                String stdinText) {
            this(tokens, mergeStderr, discardStderr, redirectTo, append, null, null, false, stdinText);
        }
    }

    /**
     * 整条命令行的段与连接符解析结果
     */
    record Parsed(List<Segment> segments, List<String> operators, String error) {
        static Parsed error(String message) {
            return new Parsed(List.of(), List.of(), message);
        }

        boolean chained() {
            return segments.size() > 1;
        }
    }

    private CommandChain() {
    }

    static Parsed parse(String raw) {
        return parseInternal(raw, null);
    }

    /**
     * 供单测注入预解析 AST 结果，验证多行只读放行与 fail-closed 拒绝路径
     */
    static Parsed parseWithAst(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        return parseInternal(raw, precomputedAst);
    }

    private static Parsed parseInternal(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        if (raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0) {
            return parseSingleLineWithAst(raw, precomputedAst, null, 0);
        }
        CommandHeredoc.Split split = CommandHeredoc.tryExtract(raw);
        if (split == null) return parseSafeMultilineReadonly(raw, precomputedAst);
        if (split.getError() != null) return Parsed.error(split.getError());
        return parseSingleLineWithAst(split.getHeader(), precomputedAst, split.getBody(), split.getSegmentIndex());
    }

    private static Parsed parseSingleLineWithAst(String effective, PilotNativeShell.ShellAstAnalysis precomputedAst,
                                                 String heredocBody, int heredocSegmentIndex) {
        String astReject = checkNativeShellAst(effective, precomputedAst);
        if (astReject != null) return Parsed.error(astReject);
        Parsed parsed = CommandChainTokenizer.parseSingleLine(effective, null);
        return heredocBody == null || parsed.error() != null
                ? parsed
                : attachHeredoc(parsed, heredocBody, heredocSegmentIndex);
    }

    private static Parsed attachHeredoc(Parsed parsed, String heredocBody, int segmentIndex) {
        if (segmentIndex < 0 || segmentIndex >= parsed.segments().size()) {
            return Parsed.error("heredoc 无法定位所属命令段");
        }
        String chainError = CommandHeredoc.validateChain(parsed, segmentIndex);
        if (chainError != null) {
            return Parsed.error(chainError);
        }
        Segment target = parsed.segments().get(segmentIndex);
        if (target.redirectFrom() != null) {
            return Parsed.error("heredoc 与输入重定向 < 不能混用");
        }
        List<Segment> updated = new ArrayList<>(parsed.segments());
        updated.set(segmentIndex, new Segment(target.tokens(), target.mergeStderr(), target.discardStderr(),
                target.redirectTo(), target.append(), null, target.stderrRedirectTo(), target.stderrAppend(),
                heredocBody));
        return new Parsed(List.copyOf(updated), parsed.operators(), null);
    }

    private static String defaultShellDialect() {
        return HostOs.isWindows() ? PilotNativeShell.SHELL_POWERSHELL : PilotNativeShell.SHELL_BASH;
    }

    private static PilotNativeShell.ShellAstAnalysis resolveAst(String command,
                                                                PilotNativeShell.ShellAstAnalysis precomputedAst) {
        if (precomputedAst != null) {
            return precomputedAst;
        }
        return PilotNativeShell.analyze(command, defaultShellDialect()).orElse(null);
    }

    /**
     * 安全多行只读放行：优先折叠引号外反斜杠续行，有真 AST 时严格遵循 AST fail-closed 结论，
     * 无原生 AST 时仅当每行均为无重定向的严格只读白名单命令才拆段放行
     */
    private static Parsed parseSafeMultilineReadonly(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        String rejectMsg = "命令不能包含换行；多条命令用 && 连接，或分次调用";
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String collapsed = collapseLineContinuations(normalized);
        if (collapsed.indexOf('\n') < 0 && precomputedAst == null) {
            String astReject = checkNativeShellAst(collapsed, null);
            return astReject != null ? Parsed.error(astReject) : CommandChainTokenizer.parseSingleLine(collapsed, null);
        }

        PilotNativeShell.ShellAstAnalysis ast = resolveAst(raw, precomputedAst);
        boolean astVerified = isSafeMultilineAst(ast);
        if (ast != null && !astVerified) {
            return Parsed.error(rejectMsg);
        }

        List<Segment> allSegments = new ArrayList<>();
        List<String> allOperators = new ArrayList<>();
        for (String line : collapsed.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Parsed single = CommandChainTokenizer.parseSingleLine(trimmed, null);
            if (single.error() != null) {
                return Parsed.error(rejectMsg);
            }
            if (single.segments().stream().anyMatch(
                    seg -> seg.redirectTo() != null || seg.redirectFrom() != null || seg.stderrRedirectTo() != null)) {
                return Parsed.error(rejectMsg);
            }
            if (!astVerified && !allSegmentsStrictReadonly(single.segments())) {
                return Parsed.error(rejectMsg);
            }
            if (!allSegments.isEmpty()) {
                allOperators.add(";");
            }
            allSegments.addAll(single.segments());
            allOperators.addAll(single.operators());
            if (allSegments.size() > MAX_SEGMENTS) {
                return Parsed.error("单次最多 " + MAX_SEGMENTS + " 条命令串联，请拆开执行");
            }
        }
        if (allSegments.isEmpty()) {
            return Parsed.error("命令为空");
        }
        return new Parsed(List.copyOf(allSegments), List.copyOf(allOperators), null);
    }

    /**
     * 仅折叠引号外的反斜杠续行（{@code \\\n}），不改变引号内字面量
     */
    private static String collapseLineContinuations(String normalized) {
        StringBuilder out = new StringBuilder(normalized.length());
        char quote = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (quote != 0 && isDoubleQuoteEscape(quote, normalized, i)) {
                out.append(ch).append(normalized.charAt(++i));
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                out.append(ch);
                continue;
            }
            if (quote != 0) {
                out.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                out.append(ch);
            } else if (ch == '\\' && i + 1 < normalized.length() && normalized.charAt(i + 1) == '\n') {
                out.append(' ');
                i++;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static boolean allSegmentsStrictReadonly(List<Segment> segments) {
        for (Segment seg : segments) {
            List<String> tokens = seg.tokens();
            if (tokens.isEmpty()) {
                return false;
            }
            CommandPolicy.Prefix prefix = CommandPolicy.prefix(tokens);
            if (prefix.error() != null || prefix.tokens().isEmpty() || !prefix.env().isEmpty()) {
                return false;
            }
            List<String> effective = prefix.tokens();
            String leaf = CommandPolicy.leaf(effective.getFirst()).toLowerCase(Locale.ROOT);
            if (!SAFE_MULTILINE_READONLY_COMMANDS.contains(leaf) || !CommandPolicy.readOnly(effective)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeMultilineAst(PilotNativeShell.ShellAstAnalysis ast) {
        return ast != null && ast.parsed() && !ast.depthExceeded() && !ast.hasSyntaxError()
                && ast.safeMultilineReadonly() && !ast.hasCommandSubstitution() && !ast.hasProcessSubstitution()
                && !ast.hasSubshell() && !ast.hasAnsiCString() && !ast.hasBackground() && !ast.hasEvalOrSource()
                && !ast.hasRedirection() && !ast.hasVariableAssignment() && !ast.hasInvokeOrCall()
                && !ast.hasWriteOrElevation();
    }

    /**
     * 纵深防御：调用 Rust tree-sitter-bash / tree-sitter-powershell 真 AST 拦下危险构造（fail-closed）
     */
    private static String checkNativeShellAst(String command, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        PilotNativeShell.ShellAstAnalysis ast = resolveAst(command, precomputedAst);
        if (ast == null) {
            return null;
        }
        if (!ast.parsed() || ast.depthExceeded()) {
            return "命令语法结构过深或无法安全解析，已拒绝执行";
        }
        if (ast.hasAnsiCString()) {
            return "命令包含 ANSI-C 转义字符串（$'...'），可能夹带换行或控制字符，已拒绝执行";
        }
        if (ast.hasProcessSubstitution()) {
            return "命令包含进程替换（<(...) / >(...)），已拒绝执行";
        }
        if (PilotNativeShell.SHELL_POWERSHELL.equalsIgnoreCase(ast.shell())
                && (ast.hasEvalOrSource() || ast.hasInvokeOrCall() || ast.hasCommandSubstitution())) {
            return "PowerShell 命令包含动态求值、调用运算符或命令替换（iex / Invoke-Expression / & / $(...)），已拒绝执行";
        }
        return null;
    }

    /**
     * 双引号内仅将 {@code \"} 与 {@code \\} 视为转义，其余反斜杠按字面保留以兼容正则与 Windows 路径
     */
    static boolean isDoubleQuoteEscape(char quote, String raw, int index) {
        if (quote != '"' || raw.charAt(index) != '\\' || index + 1 >= raw.length()) {
            return false;
        }
        char next = raw.charAt(index + 1);
        return next == '"' || next == '\\';
    }

    /**
     * POSIX 单引号转义：词内的单引号写成 {@code '\''}
     */
    static String quote(String word) {
        return "'" + word.replace("'", "'\\''") + "'";
    }
}
