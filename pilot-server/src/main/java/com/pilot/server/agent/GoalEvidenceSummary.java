package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.util.Texts;
import com.pilot.server.run.TaskControlService;

/**
 * 从命令输出中挑出退出码、测试统计和构建结论，避免关键结果淹没在长日志里。
 */
final class GoalEvidenceSummary {

    private static final Set<String> COMMAND_OUTPUT_TOOLS =
        Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS, ToolNames.COMMAND_LOGS);
    private static final Pattern CHECKSTYLE_SUMMARY_LINE = Pattern.compile("(?i)Checkstyle violations");
    private static final Pattern MAVEN_TESTS_RUN_LINE = Pattern.compile("(?i)Tests run:\\s*\\d+");
    private static final Pattern MAVEN_PER_CLASS_TEST_LINE = Pattern.compile("(?i)(?:--\\s+in\\s+\\S+|Time elapsed:)");
    private static final Pattern BUILD_STATUS_LINE = Pattern.compile("(?i)\\bBUILD\\s+(?:SUCCESS|FAILURE)\\b");
    private static final Pattern OTHER_TEST_SUMMARY_LINE = Pattern.compile(
        "(?i)(?:test result:\\s*(?:ok|FAILED)|\\b\\d+\\s+(?:passed|passing|failed|failing)\\b|^ok\\s+\\S+|^(?:PASS|FAIL)\\b)");
    private static final List<String> COMMAND_BOILERPLATE_PREFIXES =
        List.of("隔离：", "任务ID:", "状态:", "工作目录:", "后台运行:", "超时秒数:", "PID:", "耗时:", "日志:");

    private GoalEvidenceSummary() {
    }

    /** 命令输出保留头部元信息、关键验证摘要与尾部输出，避免长日志丢掉中间 Checkstyle 或末尾 Tests run / BUILD SUCCESS。 */
    static String clipStoredResult(String tool, String value, int max) {
        String text = value == null ? "" : value;
        if (text.length() <= max) return text;
        if (!COMMAND_OUTPUT_TOOLS.contains(tool) || max <= 400) {
            return text.substring(0, max) + "\n[展示已截断，可按目标定向补查]";
        }
        String summary = verificationSummaryLine(text);
        String marker = summary.isEmpty() ? "\n...[中间输出已省略]...\n" : "\n...[中间输出已省略；关键摘要: " + summary + "]...\n";
        int head = Math.min(700, max / 4);
        int tail = Math.max(120, max - head - marker.length());
        if (head + marker.length() + tail > max) head = Math.max(120, max - marker.length() - tail);
        return text.substring(0, Math.min(head, text.length())) + marker
            + text.substring(Math.max(0, text.length() - tail));
    }

    /** 按类别提取验证命令输出中的关键统计与终态行，避免单类 Tests run 挤掉 Checkstyle 与总计。 */
    static String verificationSummaryLine(String commandResult) {
        if (commandResult == null || commandResult.isBlank()) {
            return "";
        }
        String checkstyle = "";
        String aggregateTests = "";
        String perClassTests = "";
        String buildStatus = "";
        List<String> otherTests = new ArrayList<>();
        // 同一次构建可能先报单个类的结果，再报全部结果，分开记以免混淆。
        for (String raw : commandResult.lines().toList()) {
            String line = raw.strip();
            if (isVerificationNoiseLine(line)) {
                continue;
            }
            if (CHECKSTYLE_SUMMARY_LINE.matcher(line).find()) {
                checkstyle = line;
            } else if (MAVEN_TESTS_RUN_LINE.matcher(line).find() && MAVEN_PER_CLASS_TEST_LINE.matcher(line).find()) {
                perClassTests = line;
            } else if (MAVEN_TESTS_RUN_LINE.matcher(line).find()) {
                aggregateTests = line;
            } else if (BUILD_STATUS_LINE.matcher(line).find()) {
                buildStatus = line;
            } else if (OTHER_TEST_SUMMARY_LINE.matcher(line).find()) {
                // 重复的统计行只保留最后一次出现的位置。
                otherTests.remove(line);
                otherTests.add(line);
            }
        }
        return formatVerificationSummary(checkstyle, aggregateTests, perClassTests, otherTests, buildStatus);
    }

    /** 为 Goal 独立核验账本生成高信息密度结果摘要：命令跳过沙箱头直出关键验证/尾部输出，文件读取跳过分隔线。 */
    static String reviewResultPreview(TaskControlService.Evidence evidence) {
        String result = Objects.toString(evidence == null ? null : evidence.result(), "");
        if (result.isBlank()) {
            return "";
        }
        String tool = evidence.tool();
        if (COMMAND_OUTPUT_TOOLS.contains(tool)) return previewCommandOutput(evidence, result);
        if (ToolNames.READ_FILE.equals(tool)) {
            String cleaned = result.lines().filter(line -> !isDividerLine(line)).collect(Collectors.joining("\n"));
            return Texts.oneLine(cleaned.isBlank() ? result : cleaned, 480);
        }
        return Texts.oneLine(result, 360);
    }

    /** 已经拆出检查记录的直接展示结果，普通命令尽量先提炼出命令和结论。 */
    private static String previewCommandOutput(TaskControlService.Evidence evidence, String result) {
        if (evidence.check() != null && !evidence.check().isBlank()) return Texts.oneLine(result, 480);
        String summary = compactCommandForReview(result);
        return Texts.oneLine(summary.isBlank() ? result : summary, 480);
    }

    private static boolean isVerificationNoiseLine(String line) {
        return line.isEmpty() || line.startsWith("隔离：") || line.startsWith("任务ID:") || line.startsWith("命令:")
            || line.startsWith("工作目录:") || line.startsWith("日志:");
    }

    /** 把检查、测试和构建结果压成一行，给验收时快速核对。 */
    private static String formatVerificationSummary(String checkstyle, String aggregateTests, String perClassTests,
        List<String> otherTests, String buildStatus) {
        List<String> summary = new ArrayList<>();
        if (!checkstyle.isEmpty()) {
            summary.add(checkstyle);
        }
        // 优先展示全部测试的总数，只有找不到汇总时才退回局部结果。
        if (!aggregateTests.isEmpty()) {
            summary.add(aggregateTests);
        } else if (!otherTests.isEmpty()) {
            int start = Math.max(0, otherTests.size() - 2);
            summary.addAll(otherTests.subList(start, otherTests.size()));
        } else if (!perClassTests.isEmpty()) {
            summary.add(perClassTests);
        }
        if (!buildStatus.isEmpty()) {
            summary.add(buildStatus);
        }
        return summary.isEmpty() ? "" : Texts.oneLine(String.join(" | ", summary), 300);
    }

    /** 从命令记录里留下执行内容、退出码和最能说明结果的几行。 */
    private static String compactCommandForReview(String result) {
        String command = "";
        String exitCode = "";
        List<String> bodyLines = new ArrayList<>();
        boolean inOutput = false;
        for (String raw : result.lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            // 进入输出区后，即便正文包含“命令”或“退出码”也不再当成表头。
            if (inOutput) {
                bodyLines.add(line);
                continue;
            }
            if (line.startsWith("命令:")) {
                command = line;
            } else if (line.startsWith("退出码:")) {
                exitCode = line;
            } else if (line.startsWith("输出:") || line.startsWith("输出（")) {
                inOutput = true;
            } else if (!isCommandBoilerplate(line)) {
                bodyLines.add(line);
            }
        }
        List<String> parts = new ArrayList<>();
        if (!command.isEmpty()) {
            parts.add(command);
        }
        if (!exitCode.isEmpty()) {
            parts.add(exitCode);
        }
        // 测试输出优先看统计，普通命令看最后几行。
        String verifySummary = verificationSummaryLine(result);
        if (!verifySummary.isEmpty()) {
            parts.add(verifySummary);
        } else if (!bodyLines.isEmpty()) {
            List<String> tail = bodyLines.subList(Math.max(0, bodyLines.size() - 4), bodyLines.size());
            parts.add(String.join(" | ", tail));
        }
        return String.join(" ; ", parts);
    }

    private static boolean isCommandBoilerplate(String line) {
        return COMMAND_BOILERPLATE_PREFIXES.stream().anyMatch(line::startsWith);
    }

    /** 判断是不是一整行分隔符，免得把有限的预览位置浪费在横线上。 */
    private static boolean isDividerLine(String raw) {
        String stripped = raw.strip();
        // 日志有时自带行号，先跳过这一段再判断。
        int pipe = stripped.indexOf(" | ");
        if (pipe > 0 && stripped.substring(0, pipe).chars().allMatch(Character::isDigit)) {
            stripped = stripped.substring(pipe + 3).strip();
        }
        if (stripped.length() < 8) {
            return false;
        }
        char first = stripped.charAt(0);
        if (first != '-' && first != '=' && first != '*') {
            return false;
        }
        // 整行都得是同一个符号，以横线开头的真实内容要保留。
        for (int i = 1; i < stripped.length(); i++) {
            if (stripped.charAt(i) != first) {
                return false;
            }
        }
        return true;
    }
}
