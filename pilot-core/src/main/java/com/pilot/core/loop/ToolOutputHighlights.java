package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 工具输出高信号诊断行提取器：按优先级筛选失败摘要、断言错误、编译异常与测试统计行，过滤构建告警与临时目录清理噪声
 */
final class ToolOutputHighlights {

    private static final int MAX_HIGHLIGHT_LINE_CHARS = 1_000; // 单条高信号高亮行最大字符预算
    private static final int FAILED_PROBE_HEAD_CHARS = 1_200; // 失败状态探测读取的正文头部窗口
    private static final int MAX_TEMP_DIR_NOISE_LINES = 2; // 临时目录清理错误最多保留条数

    private ToolOutputHighlights() {
    }

    static boolean looksFailed(String header, String body) {
        String combined = header + "\n" + body.substring(0, Math.min(body.length(), FAILED_PROBE_HEAD_CHARS));
        return combined.contains("ERROR:") || combined.contains("状态: FAILED") || combined.contains("退出码: 1")
            || combined.contains("BUILD FAILURE")
            || combined.contains("Failures: ") && !combined.contains("Failures: 0");
    }

    /**
     * 提取命令输出中的高信号摘要与错误行，优先保留失败摘要与断言/编译错误，在总字符上限内去重拼接
     */
    static String extract(String body, boolean failed, int maxChars) {
        String[] lines = body.split("\n", -1);
        List<String> priorityLines = new ArrayList<>();
        List<String> secondaryLines = new ArrayList<>();
        boolean inFailureDigest = false;
        int tempDirCleanupCount = 0;

        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                inFailureDigest = false;
                continue;
            }
            if ("[失败摘要]".equals(line)) {
                inFailureDigest = true;
                continue;
            }
            if (inFailureDigest && line.startsWith("- ")) {
                priorityLines.add(line);
                continue;
            }
            inFailureDigest = false;
            if (line.length() < 4 || !isHighlightLine(line, failed)) {
                continue;
            }
            if (isHighSignalHighlightLine(line)) {
                priorityLines.add(line);
            } else {
                if (isTempDirCleanupNoise(line) && ++tempDirCleanupCount > MAX_TEMP_DIR_NOISE_LINES) {
                    continue;
                }
                secondaryLines.add(line);
            }
        }

        LinkedHashSet<String> picked = new LinkedHashSet<>();
        int used = appendHighlights(picked, priorityLines, 0, maxChars);
        appendHighlights(picked, secondaryLines, used, maxChars);
        return picked.isEmpty() ? "" : String.join("\n", picked);
    }

    /**
     * 提取失败命令正文中的首条高信号诊断行，供本地压缩摘要复用同一高亮规则
     */
    static String firstDiagnosticLine(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        for (String rawLine : body.split("\n", -1)) {
            String line = rawLine.strip();
            if (line.length() < 4 || line.startsWith("[工具输出存档 ") || line.equals("[关键摘要/错误行]")
                || line.equals("[输出开头]") || line.equals("[输出结尾]")) {
                continue;
            }
            if (isHighlightLine(line, true)) {
                return clipHighlightLine(line, MAX_HIGHLIGHT_LINE_CHARS);
            }
        }
        return "";
    }

    private static int appendHighlights(LinkedHashSet<String> picked, List<String> candidates, int used, int maxChars) {
        int total = used;
        for (String line : candidates) {
            String clipped = clipHighlightLine(line, MAX_HIGHLIGHT_LINE_CHARS);
            if (picked.contains(clipped)) {
                continue;
            }
            int add = clipped.length() + (picked.isEmpty() ? 0 : 1);
            if (total + add > maxChars) {
                if (picked.isEmpty() && maxChars >= 80) {
                    picked.add(clipHighlightLine(line, maxChars));
                    total = maxChars;
                }
                break;
            }
            picked.add(clipped);
            total += add;
        }
        return total;
    }

    /**
     * 单行超长异常或断言采用头尾保留，避免末尾方法签名、参数列表或 actual 值被截断
     */
    private static String clipHighlightLine(String line, int maxChars) {
        if (line.length() <= maxChars) {
            return line;
        }
        String ellipsis = " … ";
        if (maxChars <= ellipsis.length() + 20) {
            return line.substring(0, Math.max(0, maxChars - 1)) + "…";
        }
        int available = maxChars - ellipsis.length();
        int keepHead = (available * 3) / 5;
        int keepTail = available - keepHead;
        return line.substring(0, keepHead).stripTrailing() + ellipsis
            + line.substring(line.length() - keepTail).stripLeading();
    }

    private static boolean isHighlightLine(String line, boolean failed) {
        if (isCompilerNoticeNoise(line)) {
            return false;
        }
        if (isAlwaysHighlightLine(line)) {
            return true;
        }
        if (line.startsWith("[INFO]") || line.startsWith("[WARNING]")) {
            return false;
        }
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.startsWith("fail ") || lower.startsWith("pass ") || lower.contains("tests passed")
            || lower.contains("tests failed")) {
            return true;
        }
        return failed && isFailedDiagnosticLine(line, lower);
    }

    private static boolean isHighSignalHighlightLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return isAlwaysHighlightLine(line) || lower.contains("assertionfailederror") || lower.contains("assertionerror")
            || lower.contains("expected:") || lower.contains("compilation error") || line.contains("找不到符号")
            || line.contains("不兼容的类型");
    }

    private static boolean isAlwaysHighlightLine(String line) {
        return line.contains("Tests run:") || line.contains("BUILD SUCCESS") || line.contains("BUILD FAILURE")
            || line.contains("[quality-gate]") || line.contains("<<< FAILURE") || line.contains("<<< ERROR");
    }

    private static boolean isFailedDiagnosticLine(String line, String lower) {
        return line.startsWith("[ERROR]") || lower.startsWith("error:") || lower.contains("exception")
            || lower.contains("assertionfailederror") || lower.contains("assertionerror")
            || lower.contains("compilation error") || lower.contains("violation") || lower.contains("expected:");
    }

    private static boolean isTempDirCleanupNoise(String line) {
        return line.contains("Failed to delete temp directory") || line.contains("另一个程序正在使用此文件");
    }

    private static boolean isCompilerNoticeNoise(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return line.contains("已过时的 API") || lower.contains("deprecated api")
            || lower.contains("unchecked or unsafe operations") || lower.contains("-xlint:deprecation")
            || lower.contains("-xlint:unchecked");
    }
}
