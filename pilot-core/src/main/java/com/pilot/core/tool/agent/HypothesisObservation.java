package com.pilot.core.tool.agent;

import lombok.Getter;

import java.util.List;

/**
 * 供假设账本核对的工具观察快照，支持命令行原文与 {@code read_file} 编号行/行范围引用校验
 */
@Getter
class HypothesisObservation {

    private static final List<String> LOG_LEVEL_PREFIXES = List.of("[INFO]", "[ERROR]", "[WARNING]", "[WARN]"); // 命令输出常见日志级别前缀

    private final String path; // 文件观察对应的工作区路径（命令观察为空串）
    private final String digest; // 文件观察对应的内容摘要（命令观察为空串）
    private final String output; // 工具实际交付的原始文本输出

    HypothesisObservation(String path, String digest, String output) {
        this.path = path;
        this.digest = digest;
        this.output = output;
    }

    /**
     * 核对模型给出的证据引用是否命中本次工具实际交付的原文行或文件行范围
     */
    String match(String citation) {
        if (path.isEmpty()) {
            return output.lines()
                    .map(String::strip)
                    .filter(line -> citation.equals(line) || citation.equals(stripLogLevelPrefix(line)))
                    .findFirst()
                    .orElse("");
        }

        String normalizedPath = normalizePathText(path);
        String normalizedCitation = normalizePathText(citation);
        LineRange range = parseLineRange(normalizedPath, normalizedCitation);
        String rangeStartBody = null;
        boolean rangeEndFound = false;

        // 只认 read_file 实际交付的编号行，跳过总行数提示、重复读取提示等元数据
        for (var lines = output.lines().iterator(); lines.hasNext();) {
            String line = lines.next().strip();
            int separator = line.indexOf(" | ");
            if (separator < 1 || !line.substring(0, separator).chars().allMatch(Character::isDigit)) {
                continue;
            }
            String lineNum = line.substring(0, separator);
            String body = line.substring(separator + 3).strip();
            String location = path + ":" + lineNum;
            String normalizedLocation = normalizedPath + ":" + lineNum;
            String normalizedL = normalizedPath + ":L" + lineNum;
            String cited = location + " " + body;
            String normalizedCited = normalizedLocation + " " + body;
            String normalizedColonCited = normalizedLocation + ": " + body;
            String normalizedTightColonCited = normalizedLocation + ":" + body;
            if (citation.equals(location) || citation.equals(cited) || citation.equals(line)
                    || normalizedCitation.equals(normalizedLocation) || normalizedCitation.equals(normalizedL)
                    || normalizedCitation.equals(normalizedCited) || normalizedCitation.equals(normalizedColonCited)
                    || normalizedCitation.equals(normalizedTightColonCited)) {
                return cited;
            }
            if (range != null) {
                int parsed = parsePositiveInt(lineNum);
                if (parsed == range.getStart()) {
                    rangeStartBody = body;
                }
                if (parsed == range.getEnd()) {
                    rangeEndFound = true;
                }
            }
        }

        if (range != null && rangeStartBody != null && rangeEndFound
                && (range.getExpectedBody().isEmpty() || range.getExpectedBody().equals(rangeStartBody))) {
            return path + ":" + range.getStart() + "-" + range.getEnd() + " " + rangeStartBody;
        }
        return "";
    }

    static String normalizePathText(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private static LineRange parseLineRange(String normalizedPath, String normalizedCitation) {
        String prefix = normalizedPath + ":";
        if (!normalizedCitation.startsWith(prefix)) {
            return null;
        }
        String rest = normalizedCitation.substring(prefix.length());
        int dash = rest.indexOf('-');
        if (dash <= 0 || dash >= rest.length() - 1) {
            return null;
        }
        int start = parseLineNumberToken(rest.substring(0, dash));
        String afterDash = rest.substring(dash + 1);
        int split = findRangeBodySeparator(afterDash);
        String endToken = split < 0 ? afterDash : afterDash.substring(0, split);
        String expectedBody = split < 0 ? "" : stripRangeBodyPrefix(afterDash.substring(split));
        int end = parseLineNumberToken(endToken);
        return start > 0 && end >= start ? new LineRange(start, end, expectedBody) : null;
    }

    private static int parseLineNumberToken(String token) {
        if (token == null || token.isEmpty()) {
            return -1;
        }
        String digits = token.charAt(0) == 'L' || token.charAt(0) == 'l' ? token.substring(1) : token;
        return parsePositiveInt(digits);
    }

    private static int findRangeBodySeparator(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ':' || Character.isWhitespace(c)) {
                return i;
            }
        }
        return -1;
    }

    private static String stripRangeBodyPrefix(String raw) {
        String text = raw.strip();
        if (text.startsWith(":")) {
            text = text.substring(1).strip();
        }
        return text;
    }

    private static int parsePositiveInt(String text) {
        if (text == null || text.isEmpty() || text.length() > 9 || !text.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        return Integer.parseInt(text);
    }

    private static String stripLogLevelPrefix(String line) {
        for (String prefix : LOG_LEVEL_PREFIXES) {
            if (line.startsWith(prefix) && line.length() > prefix.length()
                    && Character.isWhitespace(line.charAt(prefix.length()))) {
                return line.substring(prefix.length()).stripLeading();
            }
        }
        return line;
    }

    @Getter
    private static class LineRange {
        private final int start; // 起始行号（1-based）
        private final int end; // 结束行号（1-based，包含）
        private final String expectedBody; // 可选的起始行预期正文

        LineRange(int start, int end, String expectedBody) {
            this.start = start;
            this.end = end;
            this.expectedBody = expectedBody;
        }
    }
}
