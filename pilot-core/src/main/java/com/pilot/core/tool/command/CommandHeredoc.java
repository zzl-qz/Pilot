package com.pilot.core.tool.command;

import lombok.Getter;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 字面量 heredoc（{@code cmd <<'EOF'\n...\nEOF} 或 {@code cmd <<EOF\n...\nEOF}）提取与组合校验器：
 * 仅识别显式单条命令或单个工作区内 {@code cd <dir> && <cmd>} 的字面量 heredoc，不展开变量也不执行命令替换
 */
final class CommandHeredoc {

    private static final int MAX_HEREDOC_CHARS = 256 * 1024; // heredoc 正文体积上限（256 KiB）
    /** heredoc 管道下游禁止直接喂入交互或动态求值解释器，防止经由管道绕过内联脚本审查 */
    private static final Set<String> DANGEROUS_HEREDOC_PIPE_SINKS = Set.of(
            "sh", "bash", "zsh", "dash", "ksh", "fish", "cmd", "cmd.exe", "powershell", "powershell.exe",
            "pwsh", "pwsh.exe", "eval", "exec", "source", ".");

    /**
     * heredoc 首行命令与正文拆分结果
     */
    @Getter
    static class Split {

        private final String header; // 去除 <<EOF 标记后的首行命令头
        private final String body; // 提取出的字面量正文
        private final int segmentIndex; // heredoc 归属的命令段序号
        private final String error; // 语法或超限错误提示（合法时为 null）

        Split(String header, String body, int segmentIndex, String error) {
            this.header = header;
            this.body = body;
            this.segmentIndex = segmentIndex;
            this.error = error;
        }
    }

    @Getter
    private static class DelimiterParse {

        private final String delimiter; // 解析出的结束标记名称
        private final boolean stripTabs; // 是否使用 <<- 剥离正文行首 Tab
        private final int nextCursor; // 标记解析结束后的字符索引
        private final String error; // 标记语法错误提示

        private DelimiterParse(String delimiter, boolean stripTabs, int nextCursor, String error) {
            this.delimiter = delimiter;
            this.stripTabs = stripTabs;
            this.nextCursor = nextCursor;
            this.error = error;
        }
    }

    @Getter
    private static class MarkerLocation {

        private final int position; // 首行中 << 符号起始位置
        private final int segmentIndex; // 该 << 归属的命令段索引

        private MarkerLocation(int position, int segmentIndex) {
            this.position = position;
            this.segmentIndex = segmentIndex;
        }
    }

    private CommandHeredoc() {
    }

    /**
     * 尝试从多行命令中提取字面量 heredoc；首行不含未加引号的 {@code <<} 时返回 null
     */
    static Split tryExtract(String raw) {
        // 先统一换行符，定位第一行里未加引号的 << 标记
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        int firstNewline = normalized.indexOf('\n');
        if (firstNewline < 0) {
            return null;
        }
        String firstLine = normalized.substring(0, firstNewline);
        MarkerLocation marker = findUnquotedHeredoc(firstLine);
        if (marker == null) {
            return null;
        }

        // 解析结束标记（如 <<'EOF' 或 <<-EOF），把这段标记从首行抠掉后得到纯命令头
        DelimiterParse parsed = parseDelimiter(firstLine, marker.getPosition());
        if (parsed.getError() != null) {
            return new Split(null, null, 0, parsed.getError());
        }
        String header = (firstLine.substring(0, marker.getPosition())
                + firstLine.substring(parsed.getNextCursor())).strip();
        if (header.isEmpty()) {
            return new Split(null, null, 0, "heredoc 缺少主命令");
        }
        return extractBody(normalized.substring(firstNewline + 1), header, parsed.getDelimiter(),
                parsed.isStripTabs(), marker.getSegmentIndex());
    }

    /**
     * 严格约束 heredoc 的组合形态：仅放行单条命令、工作区内单个 {@code cd <dir> && <cmd>} 以及单级安全管道/串联
     */
    static String validateChain(CommandChain.Parsed parsed, int segmentIndex) {
        int count = parsed.segments().size();
        if (count == 1) {
            return segmentIndex == 0 ? null : "heredoc 无法定位所属命令段";
        }
        if (count > 2) {
            return "heredoc 仅支持单条命令或单个工作区内 cd <dir> && <cmd>，禁止多级管道或额外命令拼接";
        }

        // heredoc 在第二段时，只允许前缀是工作区内的 cd <dir> &&
        String operator = parsed.operators().getFirst();
        if (segmentIndex == 1) {
            if (!"&&".equals(operator)) {
                return "带前缀的 heredoc 仅支持单个 cd <dir> && <cmd> 组合";
            }
            return validateLeadingCd(parsed.segments().getFirst());
        }
        if (segmentIndex != 0) {
            return "heredoc 无法定位所属命令段";
        }

        // heredoc 在第一段时，后接单级 | 或 && 才放行，且禁止通过管道直接喂给 shell/eval
        if (!"|".equals(operator) && !"&&".equals(operator)) {
            return "heredoc 不能与 " + operator + " 混用";
        }
        if ("|".equals(operator) && isDangerousPipeSink(parsed.segments().get(1))) {
            return "禁止将 heredoc 内容通过管道直接喂给 shell/eval 解释器";
        }
        return null;
    }

    // 解析 << 后的可选 '-'（剥离行首 Tab）、可选引号和合法标识符形式的结束标记名
    private static DelimiterParse parseDelimiter(String firstLine, int markerPos) {
        int cursor = markerPos + 2;
        boolean stripTabs = false;
        if (cursor < firstLine.length() && firstLine.charAt(cursor) == '-') {
            stripTabs = true;
            cursor++;
        }
        while (cursor < firstLine.length() && (firstLine.charAt(cursor) == ' ' || firstLine.charAt(cursor) == '\t')) {
            cursor++;
        }
        if (cursor >= firstLine.length()) {
            return new DelimiterParse(null, stripTabs, cursor, "heredoc 缺少结束标记（例如 <<'EOF'）");
        }

        // 读取引号包裹或无引号的标记名，直到遇到闭合引号、空白或下一个 shell 操作符
        char delimQuote = 0;
        if (firstLine.charAt(cursor) == '\'' || firstLine.charAt(cursor) == '"') {
            delimQuote = firstLine.charAt(cursor++);
        }
        int start = cursor;
        while (cursor < firstLine.length()) {
            char c = firstLine.charAt(cursor);
            boolean done = delimQuote != 0 ? c == delimQuote : (Character.isWhitespace(c) || "&|;<>".indexOf(c) >= 0);
            if (done) break;
            cursor++;
        }

        // 校验引号闭合以及标记名字符集，防止奇怪符号混进结束行判定
        String delimiter = firstLine.substring(start, cursor);
        if (delimQuote != 0 && (cursor >= firstLine.length() || firstLine.charAt(cursor) != delimQuote)) {
            return new DelimiterParse(null, stripTabs, cursor, "heredoc 标记引号没有闭合");
        }
        if (delimQuote != 0) cursor++;
        if (!delimiter.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")) {
            return new DelimiterParse(null, stripTabs, cursor, "heredoc 结束标记只允许字母、数字、下划线或连字符：" + delimiter);
        }
        return new DelimiterParse(delimiter, stripTabs, cursor, null);
    }

    // 扫描首行之后的文本提取 heredoc 正文，确保结束标记独占一行且后面不夹带额外命令
    private static Split extractBody(String rest, String header, String delimiter, boolean stripTabs,
                                     int segmentIndex) {
        // 先找到结束标记所在行，顺便拦截 "EOF && rm -rf ..." 这种把命令塞在结束行后的偷渡写法
        String[] bodyLines = rest.split("\n", -1);
        int closing = -1;
        for (int idx = 0; idx < bodyLines.length; idx++) {
            String candidate = bodyLines[idx].strip();
            if (candidate.equals(delimiter)) {
                closing = idx;
                break;
            }
            if (hasTrailingCommandAfterDelimiter(candidate, delimiter)) {
                return new Split(null, null, 0, "heredoc 结束标记后不能再跟其他命令，请分次调用");
            }
        }
        if (closing < 0) {
            return new Split(null, null, 0, "heredoc 缺少结束行：" + delimiter);
        }
        for (int after = closing + 1; after < bodyLines.length; after++) {
            if (!bodyLines[after].isBlank()) {
                return new Split(null, null, 0, "heredoc 结束标记后不能再跟其他命令，请分次调用");
            }
        }

        // 按原样拼接正文（<<- 时去掉每行前导 Tab），并守住 256 KiB 体积上限
        StringBuilder body = new StringBuilder();
        for (int idx = 0; idx < closing; idx++) {
            if (idx > 0) {
                body.append('\n');
            }
            body.append(stripTabs ? stripLeadingTabs(bodyLines[idx]) : bodyLines[idx]);
        }
        if (closing > 0) {
            body.append('\n');
        }
        if (body.length() > MAX_HEREDOC_CHARS) {
            return new Split(null, null, 0, "heredoc 内容超过上限（256 KiB）");
        }
        return new Split(header, body.toString(), segmentIndex, null);
    }

    // 判断某行是不是以结束标记开头但后面又紧跟空白或连接符（试图在结束行后面偷接命令）
    private static boolean hasTrailingCommandAfterDelimiter(String trimmedLine, String delimiter) {
        if (trimmedLine.length() <= delimiter.length() || !trimmedLine.startsWith(delimiter)) {
            return false;
        }
        char next = trimmedLine.charAt(delimiter.length());
        return Character.isWhitespace(next) || ";|&><".indexOf(next) >= 0;
    }

    // 去掉行首连续 Tab，对应 shell 的 <<- 语义
    private static String stripLeadingTabs(String line) {
        int start = 0;
        while (start < line.length() && line.charAt(start) == '\t') {
            start++;
        }
        return start == 0 ? line : line.substring(start);
    }

    // 在首行中查找未加引号的 << 位置（跳过 <<< here-string），同时统计它落在第几个命令段
    private static MarkerLocation findUnquotedHeredoc(String line) {
        int segmentIndex = 0;
        char quote = 0;
        for (int i = 0; i + 1 < line.length(); i++) {
            if (quote != 0 && CommandChain.isDoubleQuoteEscape(quote, line, i)) {
                i++;
                continue;
            }
            char ch = line.charAt(i);
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == ';') {
                segmentIndex++;
            } else if (ch == '&' && i > 0 && line.charAt(i - 1) == '>') {
                // 2>&1 / 1>&2 等文件描述符复制不是命令段分隔符
                continue;
            } else if (ch == '&' || ch == '|') {
                i += (i + 1 < line.length() && line.charAt(i + 1) == ch) ? 1 : 0;
                segmentIndex++;
            } else if (ch == '<' && line.charAt(i + 1) == '<'
                    && (i + 2 >= line.length() || line.charAt(i + 2) != '<')) {
                return new MarkerLocation(i, segmentIndex);
            }
        }
        return null;
    }

    // 校验 heredoc 前置的 cd 段：必须是不带重定向、单目标且不越出工作区的相对目录
    private static String validateLeadingCd(CommandChain.Segment firstSegment) {
        List<String> tokens = firstSegment.tokens();
        if (tokens.isEmpty() || !"cd".equals(tokens.getFirst())) {
            return "带前缀的 heredoc 仅允许以工作区内 cd <dir> && 开头";
        }
        if (firstSegment.redirectTo() != null || firstSegment.redirectFrom() != null
                || firstSegment.stderrRedirectTo() != null) {
            return "heredoc 前置 cd 段不允许携带重定向";
        }

        // 只接受 cd <dir> 或 cd -- <dir>，再通过深度计数确认不会用 .. 跳出工作区
        String target = extractSafeCdTarget(tokens);
        if (target == null) {
            return "heredoc 前置 cd 必须且只能指定单个工作区内相对目录";
        }
        return isWithinRelativeWorkspace(target)
                ? null
                : "heredoc 前置 cd 禁止越出工作区或使用绝对/主目录路径：" + target;
    }

    // 提取 cd 的单个目标目录参数，拒绝 cd - 或带多个参数的写法
    private static String extractSafeCdTarget(List<String> tokens) {
        if (tokens.size() == 2) {
            String candidate = tokens.get(1);
            return candidate.startsWith("-") ? null : candidate;
        }
        if (tokens.size() == 3 && "--".equals(tokens.get(1))) {
            return tokens.get(2);
        }
        return null;
    }

    /**
     * 线性检查相对目录词法深度：拒绝绝对路径、波浪号、变量展开与越出当前工作区的 {@code ..} 跳转
     */
    private static boolean isWithinRelativeWorkspace(String rawTarget) {
        if (rawTarget == null || rawTarget.isBlank()) {
            return false;
        }

        // 先拦下绝对路径、~ 主目录、$ 变量以及 Windows 盘符路径（如 C:\...）
        String target = rawTarget.strip();
        if ("-".equals(target) || target.startsWith("~") || target.startsWith("/") || target.startsWith("\\")
                || target.indexOf('$') >= 0
                || (target.length() >= 2 && Character.isLetter(target.charAt(0)) && target.charAt(1) == ':')) {
            return false;
        }

        // 按路径段累计深度，只要任意时刻 depth 跌破 0 说明已经用 .. 越出起始目录
        int depth = 0;
        for (String part : target.replace('\\', '/').split("/", -1)) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if (!"..".equals(part)) {
                depth++;
                continue;
            }
            if (--depth < 0) return false;
        }
        return true;
    }

    // 剥掉环境变量前缀和 env/timeout 等包装器后，判断管道下游是不是 shell/eval 等危险解释器
    private static boolean isDangerousPipeSink(CommandChain.Segment sinkSegment) {
        List<String> tokens = sinkSegment.tokens();
        if (tokens.isEmpty()) {
            return false;
        }
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(tokens);
        List<String> effective = prefix.error() == null && !prefix.tokens().isEmpty() ? prefix.tokens() : tokens;
        List<String> unwrapped = CommandPolicy.unwrapWrappers(effective).tokens();
        if (unwrapped.isEmpty()) {
            return false;
        }
        String leaf = CommandPolicy.leaf(unwrapped.getFirst()).toLowerCase(Locale.ROOT);
        return DANGEROUS_HEREDOC_PIPE_SINKS.contains(leaf);
    }
}
