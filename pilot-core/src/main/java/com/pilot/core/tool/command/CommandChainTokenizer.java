package com.pilot.core.tool.command;

import com.pilot.core.tool.command.CommandChain.Parsed;
import com.pilot.core.tool.command.CommandChain.Segment;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

/**
 * 单行命令行词法拆分器：识别引号字面量、{@code && || ; |} 连接符与标准输入/输出/错误重定向，
 * 并拒绝引号外的命令替换、进程替换、ANSI-C 转义与后台符号
 */
final class CommandChainTokenizer {

    @Getter
    private static class RedirectTarget {

        private final String target; // 解析出的重定向目标路径
        private final int nextIndex; // 解析结束后在原始字符串中的下一个游标位置
        private final String error; // 语法错误文本（合法时为 null）

        private RedirectTarget(String target, int nextIndex, String error) {
            this.target = target;
            this.nextIndex = nextIndex;
            this.error = error;
        }
    }

    private static class LineScanState {

        private final List<Segment> segments = new ArrayList<>(); // 已切分的命令段列表
        private final List<String> operators = new ArrayList<>(); // 相邻命令段之间的连接符
        private List<String> tokens = new ArrayList<>(); // 当前命令段已收集的词列表
        private final StringBuilder current = new StringBuilder(); // 当前正在拼装的词缓冲区
        private boolean hasToken; // 当前缓冲区是否已包含有效词（含空引号）
        private boolean mergeStderr; // 当前段是否带 2>&1
        private boolean discardStderr; // 当前段是否带 2>/dev/null 或 2>NUL
        private String redirectTo; // 当前段标准输出重定向目标
        private boolean append; // 标准输出重定向是否为追加模式 >>
        private String redirectFrom; // 当前段标准输入重定向源文件
        private String stderrRedirectTo; // 当前段标准错误重定向目标
        private boolean stderrAppend; // 标准错误重定向是否为追加模式 2>>
        private char quote; // 当前引号状态（0 / '\'' / '"'）
        private String error; // 扫描过程中遇到的首个语法错误

        private void flushTokenIfPresent() {
            if (hasToken) {
                tokens.add(current.toString());
                current.setLength(0);
                hasToken = false;
            }
        }

        private void clearCurrentBuffer() {
            current.setLength(0);
            hasToken = false;
        }

        private void pushCurrentSegment() {
            segments.add(new Segment(List.copyOf(tokens), mergeStderr, discardStderr, redirectTo, append,
                    redirectFrom, stderrRedirectTo, stderrAppend, null));
            tokens = new ArrayList<>();
            mergeStderr = false;
            discardStderr = false;
            redirectTo = null;
            append = false;
            redirectFrom = null;
            stderrRedirectTo = null;
            stderrAppend = false;
        }
    }

    private CommandChainTokenizer() {
    }

    /**
     * 解析单行命令为段数组与连接符数组；遇非法 shell 构造时返回带错误原因的 {@link Parsed}
     */
    static Parsed parseSingleLine(String raw, String heredocBody) {
        LineScanState state = new LineScanState();
        int length = raw.length();

        // 逐字符扫描：引号内只认双引号转义和闭合引号，引号外再交给连接符与重定向状态机
        for (int i = 0; i < length; i++) {
            char ch = raw.charAt(i);
            if (state.quote != 0 && CommandChain.isDoubleQuoteEscape(state.quote, raw, i)) {
                state.current.append(raw.charAt(++i));
                continue;
            }
            if (state.quote != 0 && ch == state.quote) {
                state.quote = 0;
                continue;
            }
            if (state.quote != 0) {
                state.current.append(ch);
                continue;
            }

            // 引号外的普通字符、空白、重定向和连接符统一在这里推进游标
            i = stepUnquoted(state, raw, i, length, ch);
            if (state.error != null) return Parsed.error(state.error);
        }
        return finishSingleLine(state, heredocBody);
    }

    // 处理引号外的单个字符，识别引号开启、空白分词、禁止构造以及重定向/连接符
    private static int stepUnquoted(LineScanState state, String raw, int i, int length, char ch) {
        switch (ch) {
            case '"', '\'' -> {
                // 空引号（"" / ''）也要算一个有效空词，所以这里立刻置 hasToken=true
                state.quote = ch;
                state.hasToken = true;
            }
            case ' ', '\t' -> state.flushTokenIfPresent();
            case '\n', '\r' -> state.error = "命令不能包含换行；多条命令用 && 连接，或分次调用";
            case '`' -> state.error = "不支持反引号命令替换";
            case '$' -> handleDollar(state, raw, i, length, ch);
            case '<' -> {
                // 输入重定向失败时，统一交给 inputRedirectError 生成更具体的中文拒绝原因
                int next = handleInputRedirect(state, raw, i, length);
                if (next < 0) {
                    state.error = inputRedirectError(state, raw, i, length);
                    return i;
                }
                return next;
            }
            case '>' -> {
                // 输出/错误重定向解析成功后，游标直接跳到目标路径末尾
                RedirectTarget step = handleOutputRedirect(state, raw, i, length);
                if (step.getError() != null) {
                    state.error = step.getError();
                    return i;
                }
                return step.getNextIndex();
            }
            case '&', '|', ';' -> {
                return handleOperator(state, raw, i, length, ch);
            }
            default -> {
                state.current.append(ch);
                state.hasToken = true;
            }
        }
        return i;
    }

    // 拦截 $(...) 命令替换和 $'...' ANSI-C 转义，普通 $VAR 按字面保留给后续策略检查
    private static void handleDollar(LineScanState state, String raw, int i, int length, char ch) {
        if (i + 1 < length && raw.charAt(i + 1) == '(') {
            state.error = "不支持 $( ) 命令替换";
            return;
        }
        if (i + 1 < length && raw.charAt(i + 1) == '\'') {
            state.error = "命令包含 ANSI-C 转义字符串（$'...'），可能夹带换行或控制字符，已拒绝执行";
            return;
        }
        state.current.append(ch);
        state.hasToken = true;
    }

    // 识别 ; / && / || / | 四种合法连接符，拒绝单独的 &，并把前一段命令打包入队
    private static int handleOperator(LineScanState state, String raw, int i, int length, char ch) {
        String operator;
        if (ch == ';') {
            operator = ";";
        } else if (i + 1 < length && raw.charAt(i + 1) == ch) {
            operator = String.valueOf(ch) + ch;
            i++;
        } else if (ch == '|') {
            operator = "|";
        } else {
            state.error = "不支持单个 &（后台运行）；后台运行请用 background=true";
            return i;
        }

        // 先冲刷当前缓冲词，再校验连接符前面确实有命令（防止出现 "&& ls" 或 "ls && && pwd"）
        state.flushTokenIfPresent();
        if (state.tokens.isEmpty()) {
            state.error = "连接符 " + operator + " 前缺少命令";
            return i;
        }
        state.pushCurrentSegment();
        state.operators.add(operator);
        return i;
    }

    // 解析单个 < 输入重定向，拒绝 <(...) 进程替换、<< / <<< 和重复输入重定向
    private static int handleInputRedirect(LineScanState state, String raw, int i, int length) {
        if ((i + 1 < length && (raw.charAt(i + 1) == '(' || raw.charAt(i + 1) == '<')) || state.redirectFrom != null) {
            return -1;
        }
        RedirectTarget parsedTarget = readRedirectTarget(raw, i + 1, length, "输入重定向缺少源文件");
        if (parsedTarget.getError() != null) {
            return -1;
        }
        state.flushTokenIfPresent();
        state.redirectFrom = parsedTarget.getTarget();
        return parsedTarget.getNextIndex() - 1;
    }

    // 根据 < 后紧跟的字符给出精确报错提示
    private static String inputRedirectError(LineScanState state, String raw, int i, int length) {
        if (i + 1 < length && raw.charAt(i + 1) == '(') {
            return "命令包含进程替换（<(...) / >(...)），已拒绝执行";
        }
        if (i + 1 < length && raw.charAt(i + 1) == '<') {
            return "单行命令不支持 << / <<< 重定向；字面量 heredoc 请换行书写";
        }
        if (state.redirectFrom != null) {
            return "一条命令只支持一个输入重定向";
        }
        return readRedirectTarget(raw, i + 1, length, "输入重定向缺少源文件").getError();
    }

    // 解析 > / >> / 2>&1 / 2> / 2>> 输出与错误重定向，先拦截 >(...) 进程替换
    private static RedirectTarget handleOutputRedirect(LineScanState state, String raw, int i, int length) {
        if (i + 1 < length && raw.charAt(i + 1) == '(') {
            return new RedirectTarget(null, i, "命令包含进程替换（<(...) / >(...)），已拒绝执行");
        }

        // 2>&1 属于合并输出，不写入本地文件
        boolean merge = state.hasToken && "2".equals(state.current.toString()) && raw.startsWith(">&1", i)
                && (i + 3 >= length || Character.isWhitespace(raw.charAt(i + 3))
                        || "&|;".indexOf(raw.charAt(i + 3)) >= 0);
        if (merge) {
            state.clearCurrentBuffer();
            state.mergeStderr = true;
            return new RedirectTarget(null, i + 2, null);
        }

        // 2> / 2>> 标准错误重定向（/dev/null / NUL / $null 仅标记丢弃标准错误）
        if (state.hasToken && "2".equals(state.current.toString())) {
            return handleStderrRedirect(state, raw, i, length);
        }

        // > / >> 标准输出重定向
        if (state.redirectTo != null) {
            return new RedirectTarget(null, i, "一条命令只支持一个输出重定向");
        }
        boolean appending = i + 1 < length && raw.charAt(i + 1) == '>';
        RedirectTarget parsedOut = readRedirectTarget(raw, i + (appending ? 2 : 1), length, "输出重定向缺少目标文件");
        if (parsedOut.getError() != null) {
            return parsedOut;
        }
        state.flushTokenIfPresent();
        state.redirectTo = parsedOut.getTarget();
        state.append = appending;
        return new RedirectTarget(null, parsedOut.getNextIndex() - 1, null);
    }

    // 解析 2> / 2>> 标准错误重定向；目标是空设备时仅标记丢弃，避免把 /dev/null 当普通文件校验
    private static RedirectTarget handleStderrRedirect(LineScanState state, String raw, int i, int length) {
        boolean errAppending = i + 1 < length && raw.charAt(i + 1) == '>';
        RedirectTarget parsedErr = readRedirectTarget(raw, i + (errAppending ? 2 : 1), length, "标准错误重定向缺少目标文件");
        if (parsedErr.getError() != null) return parsedErr;

        // 缓冲区里的 "2" 属于文件描述符而不是命令参数，这里要清空
        String stderrTarget = parsedErr.getTarget();
        state.clearCurrentBuffer();
        if (!errAppending && ("/dev/null".equals(stderrTarget) || "nul".equalsIgnoreCase(stderrTarget)
                || "$null".equalsIgnoreCase(stderrTarget))) {
            state.discardStderr = true;
            return new RedirectTarget(null, parsedErr.getNextIndex() - 1, null);
        }
        if (state.stderrRedirectTo != null) return new RedirectTarget(null, i, "一条命令只支持一个标准错误重定向");
        state.stderrRedirectTo = stderrTarget;
        state.stderrAppend = errAppending;
        return new RedirectTarget(null, parsedErr.getNextIndex() - 1, null);
    }

    // 扫描到行尾后做收尾：检查未闭合引号、处理尾部分号、限制段数，并按需挂载 heredoc 正文
    private static Parsed finishSingleLine(LineScanState state, String heredocBody) {
        if (state.quote != 0) {
            return Parsed.error("引号没有闭合");
        }
        state.flushTokenIfPresent();
        if (state.tokens.isEmpty()) {
            // 末尾的分号允许（如 "cmd ;"），其余连接符后必须还有命令
            if (state.segments.isEmpty()) {
                return Parsed.error("命令为空");
            }
            if (!";".equals(state.operators.getLast())) {
                return Parsed.error("连接符 " + state.operators.getLast() + " 后缺少命令");
            }
            state.operators.removeLast();
        } else {
            state.pushCurrentSegment();
        }
        if (state.segments.size() > CommandChain.MAX_SEGMENTS) {
            return Parsed.error("单次最多 " + CommandChain.MAX_SEGMENTS + " 条命令串联，请拆开执行");
        }

        // 无 heredoc 直接返回；带 heredoc 时只允许单段且不能同时再用 < 输入重定向
        if (heredocBody == null) {
            return new Parsed(List.copyOf(state.segments), List.copyOf(state.operators), null);
        }
        if (state.segments.size() != 1) {
            return Parsed.error("heredoc 只支持单条命令，不能与管道或串联符混用");
        }
        Segment only = state.segments.getFirst();
        if (only.redirectFrom() != null) return Parsed.error("heredoc 与输入重定向 < 不能混用");
        state.segments.set(0, new Segment(only.tokens(), only.mergeStderr(), only.discardStderr(),
                only.redirectTo(), only.append(), null, only.stderrRedirectTo(), only.stderrAppend(),
                heredocBody));
        return new Parsed(List.copyOf(state.segments), List.copyOf(state.operators), null);
    }

    // 读取紧跟在重定向符号后面的目标路径（支持带引号路径与普通无空白路径）
    private static RedirectTarget readRedirectTarget(String raw, int start, int length, String missingMessage) {
        int cursor = start;
        while (cursor < length && (raw.charAt(cursor) == ' ' || raw.charAt(cursor) == '\t')) {
            cursor++;
        }
        if (cursor >= length) return new RedirectTarget(null, cursor, missingMessage);
        if (raw.charAt(cursor) == '"' || raw.charAt(cursor) == '\'') {
            return readQuotedRedirectTarget(raw, cursor, length, missingMessage);
        }

        // 未加引号时一直读到空白或下一个 shell 操作符为止
        int end = cursor;
        while (end < length && !Character.isWhitespace(raw.charAt(end)) && "&|;<>".indexOf(raw.charAt(end)) < 0) {
            end++;
        }
        String target = raw.substring(cursor, end);
        if (target.isBlank()) return new RedirectTarget(null, end, missingMessage);
        return new RedirectTarget(target, end, null);
    }

    // 读取带单/双引号的重定向目标路径，双引号内支持 \" 和 \\ 转义
    private static RedirectTarget readQuotedRedirectTarget(String raw, int cursor, int length, String missingMessage) {
        char mark = raw.charAt(cursor);
        StringBuilder targetBuf = new StringBuilder();
        int end = -1;

        // 逐字符找到匹配的闭合引号，找不到则报引号未闭合
        for (int p = cursor + 1; p < length; p++) {
            char tc = raw.charAt(p);
            if (CommandChain.isDoubleQuoteEscape(mark, raw, p)) {
                targetBuf.append(raw.charAt(++p));
            } else if (tc == mark) {
                end = p;
                break;
            } else {
                targetBuf.append(tc);
            }
        }
        if (end < 0) return new RedirectTarget(null, cursor, "引号没有闭合");
        String target = targetBuf.toString();
        int next = end + 1;
        if (target.isBlank()) return new RedirectTarget(null, next, missingMessage);
        return new RedirectTarget(target, next, null);
    }
}
