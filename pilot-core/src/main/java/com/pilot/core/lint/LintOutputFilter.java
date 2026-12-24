package com.pilot.core.lint;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 仓库 lint 输出裁剪与新行归因工具：只保留指向本次改动源码及新增行的诊断，并识别工具缺失错误
 */
final class LintOutputFilter {

    private static final int MAX_PROMPT_CHARS = 2_000; // 单次回传给模型的诊断最大字符数
    private static final int MAX_DETAIL_CHARS = 500; // 工具启动失败或缺失时的摘要最大字符数
    private static final Pattern STYLISH_LINE_COL = Pattern.compile("^(\\d+):(\\d+)(?:\\s|$)"); // ESLint stylish 行列前缀
    private static final Pattern NUMBER_TOKEN = Pattern.compile("(?<![\\w.])\\d{2,}(?![\\w.])"); // 诊断中引用的两位及以上数字

    private LintOutputFilter() {
    }

    /**
     * 当存在改动前原文基线时，将仓库 lint 输出过滤到本次新增行；无任何基线时退化为按文件过滤
     */
    static String filterToNewLines(String output, Path workspace, List<String> sources,
            Function<String, String> originalReader) {
        // 1. 收集具备写前基线的生产源码的新增行号与新增正文
        Map<String, Set<Integer>> addedLines = new HashMap<>();
        Map<String, String> addedBody = new HashMap<>();
        boolean scoped = false;
        for (String path : sources) {
            String before = LintLocalChecks.originalOrNull(originalReader, path);
            if (before == null) {
                continue;
            }
            scoped = true;
            String after = LintLocalChecks.readCurrent(workspace, path);
            addedLines.put(path, BuiltinLint.addedLineNumbers(before, after));
            addedBody.put(path, String.join("\n", BuiltinLint.addedLines(before, after)));
        }
        if (!scoped) {
            return filter(output, sources);
        }
        if (output == null || output.isBlank()) {
            return "";
        }

        // 2. 逐行扫描诊断：支持单行 file:line 格式及 ESLint stylish 多行文件头 + 缩进明细格式
        StringBuilder kept = new StringBuilder();
        String activeSource = null;
        String activeHeader = "";
        boolean headerEmitted = false;
        for (String raw : output.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                activeSource = null;
                activeHeader = "";
                headerEmitted = false;
                continue;
            }
            if (kept.length() >= MAX_PROMPT_CHARS) {
                break;
            }
            String matched = firstMentionedSource(line, sources);
            if (matched != null && looksLikeFileHeader(raw, line, matched)) {
                activeSource = matched;
                activeHeader = line;
                headerEmitted = false;
                continue;
            }
            if (matched != null) {
                activeSource = null;
                activeHeader = "";
                headerEmitted = false;
                appendIfAboutNewLine(kept, line, sources, addedLines, addedBody);
                continue;
            }
            if (!Character.isWhitespace(raw.charAt(0))) {
                activeSource = null;
                activeHeader = "";
                headerEmitted = false;
                continue;
            }
            if (activeSource == null || !aboutNewLine(line, List.of(activeSource), addedLines, addedBody)) continue;
            if (!headerEmitted && !activeHeader.isEmpty()) {
                kept.append(activeHeader).append('\n');
                headerEmitted = true;
            }
            kept.append(line).append('\n');
        }
        return kept.toString().strip();
    }

    private static void appendIfAboutNewLine(StringBuilder kept, String line, List<String> sources,
            Map<String, Set<Integer>> addedLines, Map<String, String> addedBody) {
        if (!aboutNewLine(line, sources, addedLines, addedBody)) return;
        kept.append(line).append('\n');
    }

    /**
     * 按改动源码路径裁剪 lint 输出，兼容独立文件头及其后的缩进诊断块
     */
    static String filter(String output, List<String> sources) {
        if (output == null || output.isBlank() || sources.isEmpty()) {
            return "";
        }
        StringBuilder kept = new StringBuilder();
        String activeSource = null;
        for (String raw : output.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                activeSource = null;
                continue;
            }
            if (kept.length() >= MAX_PROMPT_CHARS) {
                break;
            }
            String matched = firstMentionedSource(line, sources);
            if (matched != null) {
                activeSource = looksLikeFileHeader(raw, line, matched) ? matched : null;
                kept.append(line).append('\n');
                continue;
            }
            if (!Character.isWhitespace(raw.charAt(0))) {
                activeSource = null;
                continue;
            }
            if (activeSource != null) {
                kept.append(line).append('\n');
            }
        }
        return kept.toString().strip();
    }

    /**
     * 判断 lint 进程退出是否属于命令不存在或环境缺失
     */
    static boolean isToolMissing(LintRunner.LintResult result) {
        if (result.exitCode() == 127) {
            return true;
        }
        String lower = result.output().toLowerCase(Locale.ROOT);
        return lower.contains("not found") || lower.contains("no such file") || lower.contains("不是内部或外部命令")
                || (lower.contains("无法将") && lower.contains("识别为"));
    }

    /**
     * 裁剪失败摘要文本，避免长输出撑大提示
     */
    static String clipDetail(String text) {
        String stripped = text == null ? "" : text.strip();
        return stripped.length() <= MAX_DETAIL_CHARS ? stripped : stripped.substring(0, MAX_DETAIL_CHARS);
    }

    private static boolean aboutNewLine(String line, List<String> sources, Map<String, Set<Integer>> addedLines,
            Map<String, String> addedBody) {
        String normalized = line.replace('\\', '/');
        boolean sawNumber = false;
        for (String source : sources) {
            Set<Integer> fresh = addedLines.get(source);
            if (fresh == null) return true;
            int namedMatch = matchAnyNamedLineNumbers(normalized, source, fresh);
            if (namedMatch > 0) return true;
            if (namedMatch < 0) sawNumber = true;
            int stylishMatch = matchStylishLineNumber(normalized, fresh);
            if (stylishMatch > 0) return true;
            if (stylishMatch < 0) sawNumber = true;
            String body = addedBody.getOrDefault(source, "");
            if (!sawNumber && quotesNewText(normalized, body)) return true;
        }
        return false;
    }

    private static int matchAnyNamedLineNumbers(String normalized, String source, Set<Integer> fresh) {
        boolean sawNumber = false;
        for (String name : names(source)) {
            int matchResult = matchNamedLineNumbers(normalized, name, fresh);
            if (matchResult > 0) return 1;
            if (matchResult < 0) sawNumber = true;
        }
        return sawNumber ? -1 : 0;
    }

    private static int matchStylishLineNumber(String normalized, Set<Integer> fresh) {
        Matcher stylish = STYLISH_LINE_COL.matcher(normalized);
        if (!stylish.find()) return 0;
        Integer lineNo = parsePositiveInt(stylish.group(1));
        return lineNo != null && fresh.contains(lineNo) ? 1 : -1;
    }

    /**
     * 在诊断行中线性扫描 {@code name:行号}：命中新增行返回 1，仅见旧行号返回 -1，未出现行号返回 0
     */
    private static int matchNamedLineNumbers(String normalized, String name, Set<Integer> fresh) {
        String prefix = name + ":";
        boolean sawNumber = false;
        int from = 0;
        while (from < normalized.length()) {
            int hit = normalized.indexOf(prefix, from);
            if (hit < 0) {
                break;
            }
            int digitsStart = hit + prefix.length();
            int digitsEnd = digitsStart;
            while (digitsEnd < normalized.length() && isAsciiDigit(normalized.charAt(digitsEnd))) {
                digitsEnd++;
            }
            if (digitsEnd == digitsStart) {
                from = hit + 1;
                continue;
            }
            sawNumber = true;
            Integer lineNo = parsePositiveInt(normalized.substring(digitsStart, digitsEnd));
            if (lineNo != null && fresh.contains(lineNo)) return 1;
            from = digitsEnd;
        }
        return sawNumber ? -1 : 0;
    }

    private static boolean isAsciiDigit(char ch) {
        return ch >= '0' && ch <= '9';
    }

    private static Integer parsePositiveInt(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static List<String> names(String source) {
        int slash = source.lastIndexOf('/');
        if (slash < 0 || slash == source.length() - 1) {
            return List.of(source);
        }
        return List.of(source, source.substring(slash + 1));
    }

    private static boolean quotesNewText(String line, String body) {
        if (body.isBlank()) {
            return false;
        }
        Matcher numbers = NUMBER_TOKEN.matcher(body);
        while (numbers.find()) {
            if (line.contains(numbers.group())) {
                return true;
            }
        }
        return false;
    }

    private static String firstMentionedSource(String line, List<String> sources) {
        String lower = line.toLowerCase(Locale.ROOT).replace('\\', '/');
        for (String source : sources) {
            if (lower.contains(source.toLowerCase(Locale.ROOT))) {
                return source;
            }
        }
        return null;
    }

    private static boolean looksLikeFileHeader(String raw, String stripped, String source) {
        if (raw.isEmpty() || Character.isWhitespace(raw.charAt(0))) {
            return false;
        }
        String normalized = stripped.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.endsWith(source.toLowerCase(Locale.ROOT));
    }
}
