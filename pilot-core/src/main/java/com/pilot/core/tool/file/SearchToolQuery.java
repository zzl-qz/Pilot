package com.pilot.core.tool.file;

import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@link SearchTool} 的请求模型、glob/正则编译与检索输出格式化工具
 */
final class SearchToolQuery {

    static final int MAX_MATCHES = 200; // 单次默认最大返回命中行数或文件数
    static final int MAX_CONTEXT_LINES = 5; // 每处命中前后最大上下文行数
    static final int MAX_CONTEXT_OUTPUT_LINES = 300; // 带上下文模式最大输出行数
    static final Pattern RG_LINE_MARKER = Pattern.compile("([:-])(\\d+)\\1"); // 命中/上下文行号分隔标记
    private static final int MAX_OMITTED_FILES_SUMMARY = 8; // 字符截断时最多展示的省略文件数
    private static final int MAX_LINE_CHARS = 300; // 单行匹配文本截断字符上限

    /**
     * 规范化后的单次文本搜索请求
     */
    @Getter
    static class Request {

        private final Path base; // 检索根路径（文件或目录）
        private final String regex; // 传给 rg 与 Java Pattern 的有效正则串
        private final String displayPattern; // 用户原始输入的检索表达式
        private final Pattern pattern; // 已编译的 Java 正则对象
        private final String glob; // 可选文件名或相对路径 glob 过滤条件
        private final boolean includeIgnored; // 是否包含 .gitignore 与构建依赖目录
        private final boolean caseInsensitive; // 是否忽略大小写

        Request(Path base, String regex, String displayPattern, Pattern pattern, String glob,
                boolean includeIgnored, boolean caseInsensitive) {
            this.base = base;
            this.regex = regex;
            this.displayPattern = displayPattern;
            this.pattern = pattern;
            this.glob = glob;
            this.includeIgnored = includeIgnored;
            this.caseInsensitive = caseInsensitive;
        }

        String nativeRegex() {
            return caseInsensitive ? "(?i)" + regex : regex;
        }
    }

    /**
     * 兜底目录遍历完整性状态
     */
    @Getter
    static class WalkStatus {

        static final WalkStatus COMPLETE = new WalkStatus(false, "");

        private final boolean incomplete; // 是否因超时或文件数上限提前结束
        private final String notice; // 提前结束时的中文说明

        WalkStatus(boolean incomplete, String notice) {
            this.incomplete = incomplete;
            this.notice = notice;
        }
    }

    /**
     * 文件命中统计结果与遍历状态
     */
    @Getter
    static class CountsResult {

        private final Map<String, Integer> counts; // 文件相对路径 -> 命中行数
        private final WalkStatus status; // 遍历完整性状态

        CountsResult(Map<String, Integer> counts, WalkStatus status) {
            this.counts = counts;
            this.status = status;
        }
    }

    /**
     * 正文命中行集合与遍历状态
     */
    @Getter
    static class MatchesResult {

        private final List<String> matches; // 已格式化的命中与上下文行
        private final WalkStatus status; // 遍历完整性状态

        MatchesResult(List<String> matches, WalkStatus status) {
            this.matches = matches;
            this.status = status;
        }
    }

    private SearchToolQuery() {
    }

    /** 提取单行精简的正则语法错误说明，供降级为字面量搜索时在前置提示里回显。 */
    static String formatInvalidRegexReason(PatternSyntaxException error) {
        String description = error.getDescription();
        if (description != null && !description.isBlank()) {
            return description.replace('\r', ' ').replace('\n', ' ').strip();
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return "语法错误";
        }
        int lineBreak = message.indexOf('\n');
        String firstLine = lineBreak >= 0 ? message.substring(0, lineBreak) : message;
        return firstLine.replace('\r', ' ').strip();
    }

    /**
     * 检查目标路径是否位于 .git 等强制跳过目录内部（无论是否开启 include_ignored 均禁止进入）
     */
    static boolean isInsideGitDir(Path root, Path target) {
        if (target == null) {
            return false;
        }
        // 优先在工作区相对路径上逐段检查，避免工作区外层的父目录碰巧叫 .git 导致误判
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path normalizedRoot = root == null ? null : root.toAbsolutePath().normalize();
        Path relative = normalizedRoot != null && normalizedTarget.startsWith(normalizedRoot)
                ? normalizedRoot.relativize(normalizedTarget)
                : normalizedTarget;
        for (Path segment : relative) {
            if (SearchTool.ALWAYS_SKIPPED_DIRECTORIES.contains(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将任意字符串转义为同时兼容 Java Pattern、ripgrep 与 Rust regex 的精确字面量正则
     */
    static String escapeRegexLiteral(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ("\\.^$|?*+()[]{}".indexOf(c) >= 0) {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    static boolean matchesGlob(String path, String glob) {
        String normalizedPath = path.replace('\\', '/');
        String normalizedGlob = glob.replace('\\', '/');
        if (!normalizedGlob.contains("/")) {
            int slash = normalizedPath.lastIndexOf('/');
            normalizedPath = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        }
        return compileGlob(normalizedGlob).matcher(normalizedPath).matches();
    }

    static boolean matchesGlobSafe(String fileName, String glob) {
        return compileGlobSafe(glob.replace('\\', '/')).matcher(fileName).matches();
    }

    static Pattern compileGlobSafe(String glob) {
        try {
            return compileGlob(glob);
        } catch (IllegalArgumentException ignored) {
            return Pattern.compile("^" + Pattern.quote(glob) + "$");
        }
    }

    /**
     * 跨平台 glob 编译：支持零层或多层递归通配符（双星号斜杠）、单层星号、问号、花括号分组与字符类
     */
    static Pattern compileGlob(String glob) {
        // 统一为 POSIX 斜杠并剥掉多余的 ./ 前缀
        String normalized = glob == null ? "" : glob.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }

        // 逐字符翻译为等价 Java 正则，同时校验花括号与字符类必须成对闭合
        StringBuilder regex = new StringBuilder("^");
        int braceDepth = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (ch == '*') {
                i = appendGlobWildcard(normalized, i, regex);
            } else if (ch == '?') {
                regex.append("[^/]");
            } else if (ch == '{') {
                braceDepth++;
                regex.append("(?:");
            } else if (ch == '}') {
                Checks.isTrue(braceDepth != 0, "未匹配的 '}'");
                braceDepth--;
                regex.append(')');
            } else if (ch == ',' && braceDepth > 0) {
                regex.append('|');
            } else if (ch == '[') {
                i = appendGlobCharClass(normalized, i, regex);
            } else if (ch == '/' && i + 3 == normalized.length() && normalized.endsWith("/**")) {
                regex.append("(?:/.*)?");
                i += 2;
            } else {
                regex.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        Checks.isTrue(braceDepth == 0, "未闭合的 '{'");
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    private static int appendGlobWildcard(String normalized, int index, StringBuilder regex) {
        if (index + 1 >= normalized.length() || normalized.charAt(index + 1) != '*') {
            regex.append("[^/]*");
            return index;
        }
        int next = index + 1;
        if (next + 1 < normalized.length() && normalized.charAt(next + 1) == '/') {
            regex.append("(?:.*/)?");
            return next + 1;
        }
        regex.append(".*");
        return next;
    }

    private static int appendGlobCharClass(String normalized, int index, StringBuilder regex) {
        int close = normalized.indexOf(']', index + 1);
        Checks.isTrue(close >= 0, "未闭合的字符类 '['");
        String content = normalized.substring(index + 1, close);
        regex.append('[');
        if (content.startsWith("!") || content.startsWith("^")) {
            regex.append('^');
            content = content.substring(1);
        }
        regex.append(content.replace("\\", "\\\\"));
        regex.append(']');
        return close;
    }

    /** 格式化 files_only 结果：按命中次数降序、路径字典序排列，超出 200 个文件时截断。 */
    static String formatFilesOnly(String displayPattern, Map<String, Integer> counts, WalkStatus status) {
        if (counts.isEmpty()) {
            return status.isIncomplete()
                    ? "未找到匹配项: " + displayPattern + "\n… " + status.getNotice()
                    : "未找到匹配项: " + displayPattern;
        }

        // 命中次数多的文件排在最前，方便先看主战场
        List<Map.Entry<String, Integer>> sorted = counts.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                        .reversed()
                        .thenComparing(Map.Entry::getKey))
                .toList();
        boolean truncated = sorted.size() > MAX_MATCHES;
        List<Map.Entry<String, Integer>> shown = truncated ? sorted.subList(0, MAX_MATCHES) : sorted;

        // 拼装每行“路径 (N 处匹配)”并在末尾补截断及遍历不完整提示
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) {
            if (i > 0) {
                out.append('\n');
            }
            Map.Entry<String, Integer> entry = shown.get(i);
            out.append(entry.getKey()).append(" (").append(entry.getValue()).append(" 处匹配)");
        }
        if (truncated) {
            out.append("\n… 结果已截断（共 ").append(sorted.size()).append(" 个文件，仅显示前 ").append(MAX_MATCHES).append(" 个）");
        }
        if (status.isIncomplete()) {
            out.append("\n… ").append(status.getNotice());
        }
        return out.toString();
    }

    static List<String> trimTrailingSeparators(List<String> matches) {
        while (!matches.isEmpty() && "--".equals(matches.getLast())) {
            matches.removeLast();
        }
        return matches;
    }

    /** 在字符预算内渲染正文命中结果，回调登记已展示文件的观察态，并在末尾附加截断与省略分布。 */
    static String renderContentMatches(List<String> matches, boolean truncated, int limit, WalkStatus status,
                                       Consumer<List<String>> onShownMatches) {
        StringBuilder body = new StringBuilder();
        List<String> shownMatches = new ArrayList<>(matches.size());
        int omittedLines = 0;
        Map<String, Integer> omittedByFile = new LinkedHashMap<>();
        boolean charCapped = false;

        // 按字符预算拼装正文，超出预算后仅统计省略文件分布
        for (String line : matches) {
            int extra = (body.isEmpty() ? 0 : 1) + line.length();
            if (!shownMatches.isEmpty() && body.length() + extra > SearchTool.MAX_CONTENT_CHARS) {
                charCapped = true;
                omittedLines++;
                recordOmittedFile(line, omittedByFile);
                continue;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(line);
            shownMatches.add(line);
        }

        if (onShownMatches != null) {
            onShownMatches.accept(shownMatches);
        }
        appendContentFooter(body, shownMatches.size(), omittedLines, omittedByFile, charCapped, truncated, limit, status);
        return body.toString();
    }

    /** 追加字符上限截断、行数上限截断以及兜底遍历不完整的尾部说明。 */
    private static void appendContentFooter(StringBuilder body, int shownCount, int omittedLines,
                                            Map<String, Integer> omittedByFile, boolean charCapped,
                                            boolean truncated, int limit, WalkStatus status) {
        // 字符截断优先展示省略行数与被省略命中的文件分布，方便直接二次收窄
        if (charCapped) {
            body.append("\n… 结果已按 ").append(SearchTool.MAX_CONTENT_CHARS).append(" 字符上限截断（已展示 ")
                    .append(shownCount).append(" 行，省略后 ").append(omittedLines).append(" 行");
            if (truncated) {
                body.append("，原始命中还超过 ").append(limit).append(" 行上限");
            }
            String distribution = formatOmittedDistribution(omittedByFile);
            if (!distribution.isEmpty()) {
                body.append("；其余主要分布：").append(distribution);
            }
            body.append("），请收窄 path / glob 或改用 files_only=true");
        } else if (truncated) {
            body.append("\n… 结果已截断（上限 ").append(limit).append(" 行）");
        }
        if (status.isIncomplete()) {
            body.append("\n… ").append(status.getNotice());
        }
    }

    private static void recordOmittedFile(String line, Map<String, Integer> omittedByFile) {
        if ("--".equals(line)) {
            return;
        }
        Matcher marker = RG_LINE_MARKER.matcher(line);
        if (marker.find() && marker.start() > 0) {
            omittedByFile.merge(line.substring(0, marker.start()), 1, Integer::sum);
        }
    }

    /** 把因字符截断被省掉的命中按文件聚合，列出命中数排前 8 的文件分布。 */
    private static String formatOmittedDistribution(Map<String, Integer> omittedByFile) {
        if (omittedByFile.isEmpty()) {
            return "";
        }

        // 按省略行数倒序取 Top N，让模型一眼知道还有哪些文件命中最密集
        List<Map.Entry<String, Integer>> top = omittedByFile.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                        .reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(MAX_OMITTED_FILES_SUMMARY)
                .toList();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < top.size(); i++) {
            if (i > 0) {
                out.append("、");
            }
            out.append(top.get(i).getKey()).append(" (").append(top.get(i).getValue()).append(")");
        }
        if (omittedByFile.size() > MAX_OMITTED_FILES_SUMMARY) {
            out.append(" 等 ").append(omittedByFile.size()).append(" 个文件");
        }
        return out.toString();
    }

    static String formatMatch(String file, String line, String text) {
        return file + ":" + line + ": " + compactLine(text);
    }

    static String formatContext(String file, String line, String text) {
        return file + "-" + line + "- " + compactLine(text);
    }

    private static String compactLine(String text) {
        String compact = text.strip();
        if (compact.length() > MAX_LINE_CHARS) {
            return compact.substring(0, MAX_LINE_CHARS) + "…";
        }
        return compact;
    }
}
