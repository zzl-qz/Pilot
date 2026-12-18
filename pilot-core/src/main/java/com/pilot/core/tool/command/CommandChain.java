package com.pilot.core.tool.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.util.HostOs;

/**
 * 把一条命令行解析成「命令段 + 连接符」，只认 {@code && || ; |} 四种连接符。
 *
 * <p>解析是 run_command 安全模型的第一道门：单引号内的任何字符都是字面量；双引号内除
 * {@code \"} 与 {@code \\} 转义外均为字面量（保留正则 {@code \|} 与 Windows 路径反斜杠）；引号外的
 * 命令替换、后台符、换行一律拒绝（括号只是普通字符，不会形成子 shell）。输出重定向只记下目标，
 * 由调用方确认落在工作区内。解析结果不再交给 shell 做二次解释——
 * 单条命令直接以参数数组启动，多条命令由调用方把每个词重新加单引号后拼成脚本，
 * 所以变量、通配符、波浪号都不会被展开。
 */
final class CommandChain {
    static final int MAX_SEGMENTS = 32;
    private static final int MAX_HEREDOC_CHARS = 256 * 1024;
    /** 无原生 AST 时允许在多行脚本中安全拆段执行的严格只读诊断/查看命令（禁止任何写、控制流、未知或可变命令）。 */
    private static final Set<String> SAFE_MULTILINE_READONLY_COMMANDS =
        Set.of("git", "ls", "ps", "lsof", "pwd", "which", "where", "uname", "id", "whoami", "wc", "stat", "file", "rg",
            "grep", "head", "tail", "ss", "netstat", "df", "du", "env", "printenv", "curl");

    /**
     * @param mergeStderr      该段带 {@code 2>&1}；受管命令本来就合并输出，多段脚本里需要原样保留
     * @param discardStderr    该段带 {@code 2>/dev/null} 或 {@code 2> NUL}；丢弃标准错误而不写任何文件
     * @param redirectTo       引号外的 {@code >} 或 {@code >>} 目标，尚未校验是否在工作区内
     * @param append           {@code true} 表示 {@code >>}
     * @param redirectFrom     引号外的 {@code <} 输入重定向源文件，尚未校验是否在工作区或临时目录内
     * @param stderrRedirectTo 引号外的 {@code 2>} 或 {@code 2>>} 目标，尚未校验是否在工作区或临时目录内
     * @param stderrAppend     {@code true} 表示 {@code 2>>}
     * @param stdinText        安全单条命令字面量 heredoc（{@code <<'EOF' ... EOF}）内容，通过管道喂给 stdin，不经 shell 解释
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

    private record RedirectTarget(String target, int nextIndex, String error) {
    }

    record Parsed(List<Segment> segments, List<String> operators, String error) {
        static Parsed error(String message) {
            return new Parsed(List.of(), List.of(), message);
        }

        boolean chained() {
            return segments.size() > 1;
        }
    }

    private record HeredocSplit(String header, String body, String error) {
    }

    private CommandChain() {
    }

    static Parsed parse(String raw) {
        return parseInternal(raw, null);
    }

    /** 供单测注入预解析 AST 结果，验证多行只读放行与 fail-closed 拒绝路径。 */
    static Parsed parseWithAst(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        return parseInternal(raw, precomputedAst);
    }

    private static Parsed parseInternal(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        String effective = raw;
        String heredocBody = null;
        if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
            HeredocSplit split = tryExtractHeredoc(raw);
            if (split == null) {
                return parseSafeMultilineReadonly(raw, precomputedAst);
            }
            if (split.error() != null) {
                return Parsed.error(split.error());
            }
            effective = split.header();
            heredocBody = split.body();
        }
        String astReject = checkNativeShellAst(effective, precomputedAst);
        if (astReject != null) {
            return Parsed.error(astReject);
        }
        return parseSingleLine(effective, heredocBody);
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
     * 安全多行只读放行：
     * <ol>
     *   <li>若存在 Rust 真 AST（或单测注入的 AST），严格遵循 AST 结论（fail-closed）；</li>
     *   <li>若多行仅来自反斜杠续行（{@code \\\n}）折叠后即为单行命令，走正常单行解析与策略校验；</li>
     *   <li>原生 AST 不可用时，仅当每一行都能通过单行解析且所有段均为无重定向的严格只读命令时才拆段放行。</li>
     * </ol>
     */
    private static Parsed parseSafeMultilineReadonly(String raw, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        String rejectMsg = "命令不能包含换行；多条命令用 && 连接，或分次调用";
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String collapsed = collapseLineContinuations(normalized);
        if (collapsed.indexOf('\n') < 0 && precomputedAst == null) {
            String astReject = checkNativeShellAst(collapsed, null);
            return astReject != null ? Parsed.error(astReject) : parseSingleLine(collapsed, null);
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
            Parsed single = parseSingleLine(trimmed, null);
            if (single.error() != null) {
                return Parsed.error(rejectMsg);
            }
            if (single.segments().stream()
                .anyMatch(seg -> seg.redirectTo() != null || seg.redirectFrom() != null
                    || seg.stderrRedirectTo() != null)) {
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

    /** 仅折叠引号外的反斜杠续行（{@code \\\n}），不改变引号内字面量。 */
    private static String collapseLineContinuations(String normalized) {
        StringBuilder out = new StringBuilder(normalized.length());
        char quote = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (quote != 0) {
                if (isDoubleQuoteEscape(quote, normalized, i)) {
                    out.append(ch).append(normalized.charAt(++i));
                } else {
                    if (ch == quote) {
                        quote = 0;
                    }
                    out.append(ch);
                }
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

    /** 纵深防御：调用 Rust {@code tree-sitter-bash}/{@code tree-sitter-powershell} 真 AST 拦下危险构造（fail-closed）。 */
    private static String checkNativeShellAst(String command, PilotNativeShell.ShellAstAnalysis precomputedAst) {
        var ast = resolveAst(command, precomputedAst);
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

    /** 仅识别显式单条命令的字面量 heredoc（{@code cmd <<'EOF'\n...\nEOF} 或 {@code cmd <<EOF\n...\nEOF}），不展开变量也不执行替换。 */
    private static HeredocSplit tryExtractHeredoc(String raw) {
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        int firstNewline = normalized.indexOf('\n');
        if (firstNewline < 0) {
            return null;
        }
        String firstLine = normalized.substring(0, firstNewline);
        int markerPos = findUnquotedHeredoc(firstLine);
        if (markerPos < 0) {
            return null;
        }
        int cursor = markerPos + 2;
        if (cursor < firstLine.length() && firstLine.charAt(cursor) == '-') {
            cursor++;
        }
        while (cursor < firstLine.length() && (firstLine.charAt(cursor) == ' ' || firstLine.charAt(cursor) == '\t')) {
            cursor++;
        }
        if (cursor >= firstLine.length()) {
            return new HeredocSplit(null, null, "heredoc 缺少结束标记（例如 <<'EOF'）");
        }
        char delimQuote = 0;
        if (firstLine.charAt(cursor) == '\'' || firstLine.charAt(cursor) == '"') {
            delimQuote = firstLine.charAt(cursor++);
        }
        int start = cursor;
        while (cursor < firstLine.length()) {
            char c = firstLine.charAt(cursor);
            if (delimQuote != 0) {
                if (c == delimQuote) {
                    break;
                }
            } else if (Character.isWhitespace(c) || "&|;<>".indexOf(c) >= 0) {
                break;
            }
            cursor++;
        }
        String delimiter = firstLine.substring(start, cursor);
        if (delimQuote != 0) {
            if (cursor >= firstLine.length() || firstLine.charAt(cursor) != delimQuote) {
                return new HeredocSplit(null, null, "heredoc 标记引号没有闭合");
            }
            cursor++;
        }
        if (!delimiter.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")) {
            return new HeredocSplit(null, null, "heredoc 结束标记只允许字母、数字、下划线或连字符：" + delimiter);
        }
        String header = (firstLine.substring(0, markerPos) + firstLine.substring(cursor)).strip();
        if (header.isEmpty()) {
            return new HeredocSplit(null, null, "heredoc 缺少主命令");
        }
        String rest = normalized.substring(firstNewline + 1);
        String[] bodyLines = rest.split("\n", -1);
        int closing = -1;
        for (int idx = 0; idx < bodyLines.length; idx++) {
            if (bodyLines[idx].strip().equals(delimiter)) {
                closing = idx;
                break;
            }
        }
        if (closing < 0) {
            return new HeredocSplit(null, null, "heredoc 缺少结束行：" + delimiter);
        }
        for (int after = closing + 1; after < bodyLines.length; after++) {
            if (!bodyLines[after].isBlank()) {
                return new HeredocSplit(null, null, "heredoc 结束标记后不能再跟其他命令，请分次调用");
            }
        }
        StringBuilder body = new StringBuilder();
        for (int idx = 0; idx < closing; idx++) {
            if (idx > 0) {
                body.append('\n');
            }
            body.append(bodyLines[idx]);
        }
        if (closing > 0) {
            body.append('\n');
        }
        if (body.length() > MAX_HEREDOC_CHARS) {
            return new HeredocSplit(null, null, "heredoc 内容超过上限（256 KiB）");
        }
        return new HeredocSplit(header, body.toString(), null);
    }

    private static int findUnquotedHeredoc(String line) {
        char quote = 0;
        for (int i = 0; i + 1 < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (isDoubleQuoteEscape(quote, line, i)) {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '<' && line.charAt(i + 1) == '<'
                && (i + 2 >= line.length() || line.charAt(i + 2) != '<')) {
                return i;
            }
        }
        return -1;
    }

    private static Parsed parseSingleLine(String raw, String heredocBody) {
        List<Segment> segments = new ArrayList<>();
        List<String> operators = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean hasToken = false;
        boolean mergeStderr = false;
        boolean discardStderr = false;
        String redirectTo = null;
        boolean append = false;
        String redirectFrom = null;
        String stderrRedirectTo = null;
        boolean stderrAppend = false;
        char quote = 0;
        int length = raw.length();
        for (int i = 0; i < length; i++) {
            char ch = raw.charAt(i);
            if (quote != 0) {
                if (isDoubleQuoteEscape(quote, raw, i)) {
                    current.append(raw.charAt(++i));
                } else if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            switch (ch) {
                case '"', '\'' -> {
                    quote = ch;
                    hasToken = true;
                }
                case ' ', '\t' -> {
                    if (hasToken) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                }
                case '\n', '\r' -> {
                    return Parsed.error("命令不能包含换行；多条命令用 && 连接，或分次调用");
                }
                case '`' -> {
                    return Parsed.error("不支持反引号命令替换");
                }
                case '$' -> {
                    if (i + 1 < length && raw.charAt(i + 1) == '(') {
                        return Parsed.error("不支持 $( ) 命令替换");
                    }
                    if (i + 1 < length && raw.charAt(i + 1) == '\'') {
                        return Parsed.error("命令包含 ANSI-C 转义字符串（$'...'），可能夹带换行或控制字符，已拒绝执行");
                    }
                    current.append(ch);
                    hasToken = true;
                }
                case '<' -> {
                    if (i + 1 < length && raw.charAt(i + 1) == '(') {
                        return Parsed.error("命令包含进程替换（<(...) / >(...)），已拒绝执行");
                    }
                    if (i + 1 < length && raw.charAt(i + 1) == '<') {
                        return Parsed.error("单行命令不支持 << / <<< 重定向；字面量 heredoc 请换行书写");
                    }
                    if (redirectFrom != null) {
                        return Parsed.error("一条命令只支持一个输入重定向");
                    }
                    RedirectTarget parsedTarget = readRedirectTarget(raw, i + 1, length, "输入重定向缺少源文件");
                    if (parsedTarget.error() != null) {
                        return Parsed.error(parsedTarget.error());
                    }
                    if (hasToken) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                    redirectFrom = parsedTarget.target();
                    i = parsedTarget.nextIndex() - 1;
                }
                case '>' -> {
                    if (i + 1 < length && raw.charAt(i + 1) == '(') {
                        return Parsed.error("命令包含进程替换（<(...) / >(...)），已拒绝执行");
                    }
                    // 2>&1 是合并输出，不是把内容写进文件。
                    boolean merge =
                        hasToken && current.toString().equals("2") && raw.startsWith(">&1", i) && (i + 3 >= length
                            || Character.isWhitespace(raw.charAt(i + 3)) || "&|;".indexOf(raw.charAt(i + 3)) >= 0);
                    if (merge) {
                        current.setLength(0);
                        hasToken = false;
                        mergeStderr = true;
                        i += 2;
                        break;
                    }
                    if (hasToken && current.toString().equals("2")) {
                        boolean errAppending = i + 1 < length && raw.charAt(i + 1) == '>';
                        RedirectTarget parsedErr =
                            readRedirectTarget(raw, i + (errAppending ? 2 : 1), length, "标准错误重定向缺少目标文件");
                        if (parsedErr.error() != null) {
                            return Parsed.error(parsedErr.error());
                        }
                        String stderrTarget = parsedErr.target();
                        current.setLength(0);
                        hasToken = false;
                        if (!errAppending && ("/dev/null".equals(stderrTarget) || "nul".equalsIgnoreCase(stderrTarget)
                            || "$null".equalsIgnoreCase(stderrTarget))) {
                            discardStderr = true;
                        } else {
                            if (stderrRedirectTo != null) {
                                return Parsed.error("一条命令只支持一个标准错误重定向");
                            }
                            stderrRedirectTo = stderrTarget;
                            stderrAppend = errAppending;
                        }
                        i = parsedErr.nextIndex() - 1;
                        break;
                    }
                    if (redirectTo != null) {
                        return Parsed.error("一条命令只支持一个输出重定向");
                    }
                    boolean appending = i + 1 < length && raw.charAt(i + 1) == '>';
                    RedirectTarget parsedOut =
                        readRedirectTarget(raw, i + (appending ? 2 : 1), length, "输出重定向缺少目标文件");
                    if (parsedOut.error() != null) {
                        return Parsed.error(parsedOut.error());
                    }
                    if (hasToken) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                    redirectTo = parsedOut.target();
                    append = appending;
                    i = parsedOut.nextIndex() - 1;
                }
                case '&', '|', ';' -> {
                    String operator;
                    if (ch == ';') {
                        operator = ";";
                    } else if (i + 1 < length && raw.charAt(i + 1) == ch) {
                        operator = String.valueOf(ch) + ch;
                        i++;
                    } else if (ch == '|') {
                        operator = "|";
                    } else {
                        return Parsed.error("不支持单个 &（后台运行）；后台运行请用 background=true");
                    }
                    if (hasToken) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        hasToken = false;
                    }
                    if (tokens.isEmpty()) {
                        return Parsed.error("连接符 " + operator + " 前缺少命令");
                    }
                    segments.add(new Segment(List.copyOf(tokens), mergeStderr, discardStderr, redirectTo, append,
                        redirectFrom, stderrRedirectTo, stderrAppend, null));
                    operators.add(operator);
                    tokens = new ArrayList<>();
                    mergeStderr = false;
                    discardStderr = false;
                    redirectTo = null;
                    append = false;
                    redirectFrom = null;
                    stderrRedirectTo = null;
                    stderrAppend = false;
                }
                default -> {
                    current.append(ch);
                    hasToken = true;
                }
            }
        }
        if (quote != 0) {
            return Parsed.error("引号没有闭合");
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        if (tokens.isEmpty()) {
            // 末尾的 ; 允许（"cmd ;"），其余连接符后必须还有命令
            if (segments.isEmpty()) {
                return Parsed.error("命令为空");
            }
            if (!operators.getLast().equals(";")) {
                return Parsed.error("连接符 " + operators.getLast() + " 后缺少命令");
            }
            operators.removeLast();
        } else {
            segments.add(new Segment(List.copyOf(tokens), mergeStderr, discardStderr, redirectTo, append, redirectFrom,
                stderrRedirectTo, stderrAppend, null));
        }
        if (segments.size() > MAX_SEGMENTS) {
            return Parsed.error("单次最多 " + MAX_SEGMENTS + " 条命令串联，请拆开执行");
        }
        if (heredocBody != null) {
            if (segments.size() != 1) {
                return Parsed.error("heredoc 只支持单条命令，不能与管道或串联符混用");
            }
            Segment only = segments.getFirst();
            if (only.redirectFrom() != null) {
                return Parsed.error("heredoc 与输入重定向 < 不能混用");
            }
            segments.set(0, new Segment(only.tokens(), only.mergeStderr(), only.discardStderr(), only.redirectTo(),
                only.append(), null, only.stderrRedirectTo(), only.stderrAppend(), heredocBody));
        }
        return new Parsed(List.copyOf(segments), List.copyOf(operators), null);
    }

    private static RedirectTarget readRedirectTarget(String raw, int start, int length, String missingMessage) {
        int cursor = start;
        while (cursor < length && (raw.charAt(cursor) == ' ' || raw.charAt(cursor) == '\t')) {
            cursor++;
        }
        if (cursor >= length) {
            return new RedirectTarget(null, cursor, missingMessage);
        }
        String target;
        if (raw.charAt(cursor) == '"' || raw.charAt(cursor) == '\'') {
            char mark = raw.charAt(cursor);
            StringBuilder targetBuf = new StringBuilder();
            int end = -1;
            for (int p = cursor + 1; p < length; p++) {
                char tc = raw.charAt(p);
                if (isDoubleQuoteEscape(mark, raw, p)) {
                    targetBuf.append(raw.charAt(++p));
                } else if (tc == mark) {
                    end = p;
                    break;
                } else {
                    targetBuf.append(tc);
                }
            }
            if (end < 0) {
                return new RedirectTarget(null, cursor, "引号没有闭合");
            }
            target = targetBuf.toString();
            cursor = end + 1;
        } else {
            int end = cursor;
            while (end < length && !Character.isWhitespace(raw.charAt(end)) && "&|;<>".indexOf(raw.charAt(end)) < 0) {
                end++;
            }
            target = raw.substring(cursor, end);
            cursor = end;
        }
        if (target.isBlank()) {
            return new RedirectTarget(null, cursor, missingMessage);
        }
        return new RedirectTarget(target, cursor, null);
    }

    /** 双引号内仅将 {@code \"} 与 {@code \\} 视为转义，其余反斜杠按字面保留以兼容正则与 Windows 路径。 */
    static boolean isDoubleQuoteEscape(char quote, String raw, int index) {
        if (quote != '"' || raw.charAt(index) != '\\' || index + 1 >= raw.length()) {
            return false;
        }
        char next = raw.charAt(index + 1);
        return next == '"' || next == '\\';
    }

    /** POSIX 单引号转义：词内的单引号写成 {@code '\''}。 */
    static String quote(String word) {
        return "'" + word.replace("'", "'\\''") + "'";
    }
}
