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

    /**
     * 快速探测命令头部与正文开头是否带有失败标志（用于决定高亮提取是否拉高报错权重）
     */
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

        // 逐行分桶：[失败摘要] 条目与核心断言/编译错进高优队列，其余诊断进次优队列并限流临时目录清理噪声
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
                continue;
            }
            if (isTempDirCleanupNoise(line) && ++tempDirCleanupCount > MAX_TEMP_DIR_NOISE_LINES) continue;
            secondaryLines.add(line);
        }

        // 先填满高优行，有余量再补次优行，全程去重且严守总字符上限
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
        // 跳过我们自己加的存档引用和分段标题，命中第一条真正的报错行就截断返回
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

    /**
     * 按字符预算把候选高亮行去重塞入 picked；就算第一条本身超长，只要预算 >=80 也强保一条截断版不返回空
     */
    private static int appendHighlights(LinkedHashSet<String> picked, List<String> candidates, int used, int maxChars) {
        int total = used;
        for (String line : candidates) {
            String clipped = clipHighlightLine(line, MAX_HIGHLIGHT_LINE_CHARS);
            if (picked.contains(clipped)) {
                continue;
            }
            int add = clipped.length() + (picked.isEmpty() ? 0 : 1);
            if (total + add <= maxChars) {
                picked.add(clipped);
                total += add;
                continue;
            }
            // 保底：一条都没装进去时强行头尾裁剪第一条塞进去，避免整个关键摘要块为空
            if (picked.isEmpty() && maxChars >= 80) {
                picked.add(clipHighlightLine(line, maxChars));
                return maxChars;
            }
            return total;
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

    /**
     * 判断某行是否值得进入高亮摘要：排除过时 API 告警与普通 Maven INFO/WARNING，优先收测试结论与失败报错
     */
    private static boolean isHighlightLine(String line, boolean failed) {
        // 先剔除过时/未检查告警噪声，但构建总结和测试统计行无条件保留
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

    /**
     * 判断是否属于最高优先级的断言失败、编译错误或核心构建结论行
     */
    private static boolean isHighSignalHighlightLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return isAlwaysHighlightLine(line) || lower.contains("assertionfailederror") || lower.contains("assertionerror")
            || lower.contains("expected:") || lower.contains("compilation error") || line.contains("找不到符号")
            || line.contains("不兼容的类型");
    }

    /**
     * 无论成功失败都必须保留的构建与测试总览行
     */
    private static boolean isAlwaysHighlightLine(String line) {
        return line.contains("Tests run:") || line.contains("BUILD SUCCESS") || line.contains("BUILD FAILURE")
            || line.contains("[quality-gate]") || line.contains("<<< FAILURE") || line.contains("<<< ERROR");
    }

    /**
     * 仅在命令失败时额外纳入的常规异常与报错行
     */
    private static boolean isFailedDiagnosticLine(String line, String lower) {
        return line.startsWith("[ERROR]") || lower.startsWith("error:") || lower.contains("exception")
            || lower.contains("assertionfailederror") || lower.contains("assertionerror")
            || lower.contains("compilation error") || lower.contains("violation") || lower.contains("expected:");
    }

    /**
     * 识别 Windows 常见的临时目录清理报错，避免刷满摘要把真正根因挤掉
     */
    private static boolean isTempDirCleanupNoise(String line) {
        return line.contains("Failed to delete temp directory") || line.contains("另一个程序正在使用此文件");
    }

    /**
     * 过滤 javac 的 deprecated/unchecked 提示行，防止无害编译告警冒充高信号错误
     */
    private static boolean isCompilerNoticeNoise(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return line.contains("已过时的 API") || lower.contains("deprecated api")
            || lower.contains("unchecked or unsafe operations") || lower.contains("-xlint:deprecation")
            || lower.contains("-xlint:unchecked");
    }
}
