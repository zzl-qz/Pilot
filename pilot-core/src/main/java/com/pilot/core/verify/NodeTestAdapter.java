package com.pilot.core.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Copies;

/**
 * Node / Vitest / Jest / Mocha 结构化验证适配器：支持 JSON、TAP（含缩进子测试）与文本汇总指标，零测试输出默认失败关闭
 */
public class NodeTestAdapter implements VerifyAdapter {

    private static final int MAX_TEXT_FAILURES = 20; // 文本汇总模式最多采集的失败标题条数
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[0-9;]*[A-Za-z]"); // ANSI 控制转义序列
    private static final Pattern TAP_PASS_PATTERN = Pattern.compile("(?m)^\\s*#\\s*pass\\s+(\\d+)\\s*$"); // TAP 通过数行
    private static final Pattern TAP_FAIL_PATTERN = Pattern.compile("(?m)^\\s*#\\s*fail\\s+(\\d+)\\s*$"); // TAP 失败数行
    private static final Pattern TAP_SKIP_PATTERN = Pattern.compile("(?m)^\\s*#\\s*skipped\\s+(\\d+)\\s*$"); // TAP 跳过数行
    private static final Pattern TAP_NOT_OK_PATTERN = Pattern.compile(
            "(?m)^\\s*not ok\\s+\\d+(?:\\s*-)?\\s*(.+)$"); // TAP 失败用例行
    private static final Pattern TAP_HEADER_PATTERN = Pattern.compile("(?m)^\\s*TAP version\\s+\\d+\\s*$"); // TAP 协议头
    private static final Pattern JSON_PASSED_PATTERN = Pattern.compile("\"numPassedTests\"\\s*:\\s*(\\d+)"); // JSON 通过数字段
    private static final Pattern JSON_FAILED_PATTERN = Pattern.compile("\"numFailedTests\"\\s*:\\s*(\\d+)"); // JSON 失败数字段
    private static final Pattern JSON_PENDING_PATTERN = Pattern.compile("\"numPendingTests\"\\s*:\\s*(\\d+)"); // JSON 跳过数字段
    private static final Pattern VITEST_SUMMARY_LINE = Pattern.compile("(?m)^\\s*Tests\\s+([^:\\r\\n]+)$"); // Vitest 汇总行
    private static final Pattern JEST_SUMMARY_LINE = Pattern.compile("(?m)^\\s*Tests:\\s+([^\\r\\n]+)$"); // Jest 汇总行
    private static final Pattern MOCHA_PASSING_PATTERN = Pattern.compile("(?m)^\\s*(\\d+)\\s+passing\\b"); // Mocha 通过数
    private static final Pattern MOCHA_FAILING_PATTERN = Pattern.compile("(?m)^\\s*(\\d+)\\s+failing\\b"); // Mocha 失败数
    private static final Pattern MOCHA_PENDING_PATTERN = Pattern.compile("(?m)^\\s*(\\d+)\\s+pending\\b"); // Mocha 跳过数
    private static final Pattern COUNT_PASSED = Pattern.compile("(\\d+)\\s+passed\\b"); // 文本汇总通过数
    private static final Pattern COUNT_FAILED = Pattern.compile("(\\d+)\\s+failed\\b"); // 文本汇总失败数
    private static final Pattern COUNT_SKIPPED = Pattern.compile("(\\d+)\\s+(?:skipped|pending|todo)\\b"); // 文本汇总跳过数
    private static final Pattern FAILURE_TITLE_PATTERN = Pattern.compile(
            "(?m)^\\s*(?:[×✕●]\\s+|\\d+\\)\\s+|FAIL\\s+)(.+)$"); // 文本模式失败用例标题行

    @Override
    public String getAdapterName() {
        return "node-test";
    }

    @Override
    public boolean canVerifyWorkspace(Path workspace) {
        return workspace != null && Files.isRegularFile(workspace.resolve("package.json"));
    }

    /** 剥掉终端颜色码后，按 JSON -> TAP -> 文本汇总的顺序把 Node 测试输出解析成统一报告 */
    @Override
    public VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode) {
        String output = ANSI_ESCAPE.matcher(Copies.text(rawOutput)).replaceAll("");

        // 1. 优先解析 JSON 报告；若混合输出里存在 TAP 失败，不让 JSON 掩盖 TAP 失败
        if (JSON_PASSED_PATTERN.matcher(output).find() || JSON_FAILED_PATTERN.matcher(output).find()) {
            return parseJsonWithTapFallback(output, exitCode);
        }

        // 2. 依次回退 TAP 格式与 Jest / Vitest / Mocha 文本汇总格式
        if (hasTapMarkers(output)) return parseTapOutput(output, exitCode);
        VerifyReport runnerSummary = parseTextSummaryRunner(output, exitCode);
        return runnerSummary != null ? runnerSummary : parseTapOutput(output, exitCode);
    }

    /** 解析 Jest/Vitest JSON 报告；如果同一次输出混了 node:test 的 TAP 失败，以 TAP 失败为准不漏报 */
    private VerifyReport parseJsonWithTapFallback(String output, int exitCode) {
        VerifyReport json = parseJestOrVitestJson(output, exitCode);
        if (!TAP_FAIL_PATTERN.matcher(output).find() && !TAP_NOT_OK_PATTERN.matcher(output).find()) return json;
        VerifyReport tap = parseTapOutput(output, exitCode);
        return tap.failedCount() > 0 || (json.failedCount() == 0 && tap.isPassed()) ? tap : json;
    }

    /** 供协调器快速探测这段文本是不是常见 Node 测试框架的输出 */
    static boolean recognizes(String text) {
        return TAP_PASS_PATTERN.matcher(text).find() || TAP_FAIL_PATTERN.matcher(text).find()
                || JSON_PASSED_PATTERN.matcher(text).find() || JSON_FAILED_PATTERN.matcher(text).find()
                || JEST_SUMMARY_LINE.matcher(text).find() || VITEST_SUMMARY_LINE.matcher(text).find()
                || MOCHA_PASSING_PATTERN.matcher(text).find() || MOCHA_FAILING_PATTERN.matcher(text).find();
    }

    /** 判断输出里是否带 TAP 协议头、通过/失败计数或 not ok 失败行 */
    private static boolean hasTapMarkers(String output) {
        return TAP_PASS_PATTERN.matcher(output).find() || TAP_FAIL_PATTERN.matcher(output).find()
                || TAP_NOT_OK_PATTERN.matcher(output).find() || TAP_HEADER_PATTERN.matcher(output).find();
    }

    /** 依次尝试匹配 Jest、Vitest 和 Mocha 的纯文本汇总行，都不像时返回 null 交回兜底 */
    private VerifyReport parseTextSummaryRunner(String output, int exitCode) {
        // 先看 Jest（带冒号 "Tests: ..."）和 Vitest（不带冒号 "Tests ..."）
        Matcher jest = JEST_SUMMARY_LINE.matcher(output);
        if (jest.find()) {
            return buildSummaryReport("Node Jest", jest.group(1), output, exitCode);
        }
        Matcher vitest = VITEST_SUMMARY_LINE.matcher(output);
        if (vitest.find()) {
            return buildSummaryReport("Node Vitest", vitest.group(1), output, exitCode);
        }

        // 最后尝试 Mocha 的 "N passing / N failing" 风格计数
        if (!MOCHA_PASSING_PATTERN.matcher(output).find() && !MOCHA_FAILING_PATTERN.matcher(output).find()) return null;
        int passed = sumCounts(MOCHA_PASSING_PATTERN, output);
        int failed = sumCounts(MOCHA_FAILING_PATTERN, output);
        int skipped = sumCounts(MOCHA_PENDING_PATTERN, output);
        return buildTextReport("Node Mocha", passed, failed, skipped, output, exitCode);
    }

    /** 从 Jest/Vitest 单行汇总里抠出通过/失败/跳过计数，全为 0 说明只是撞到了相似文本 */
    private VerifyReport buildSummaryReport(String label, String summaryLine, String fullOutput, int exitCode) {
        int passed = sumCounts(COUNT_PASSED, summaryLine);
        int failed = sumCounts(COUNT_FAILED, summaryLine);
        int skipped = sumCounts(COUNT_SKIPPED, summaryLine);
        if (passed + failed + skipped == 0) {
            return null;
        }
        return buildTextReport(label, passed, failed, skipped, fullOutput, exitCode);
    }

    /** 拼装文本模式验证报告：零测试输出强制判失败，防止空跑被当成绿灯 */
    private VerifyReport buildTextReport(String label, int passed, int failed, int skipped, String fullOutput,
            int exitCode) {
        // 先抓取日志里的失败用例标题，抓不到但有失败数或非零退出码时补一条兜底错误
        List<TestFailureDetail> failures = collectTextFailures(label, fullOutput);
        if ((failed > 0 || exitCode != 0) && failures.isEmpty()) {
            String message = failed > 0 ? "Failed tests: " + failed : label + " exited with " + exitCode;
            failures.add(new TestFailureDetail(label, "", "", 0, message));
        }

        // 零测试输出默认失败关闭，避免命令压根没跑到用例却返回通过
        if (exitCode == 0 && (passed + failed + skipped) == 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail(label, "", "", 0, "No test results detected in output"));
        }
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && passed > 0;
        String summary = label + ": passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

    /** 从文本日志提取失败用例标题，最多保留 MAX_TEXT_FAILURES 条防止输出爆炸 */
    private static List<TestFailureDetail> collectTextFailures(String suite, String output) {
        List<TestFailureDetail> failures = new ArrayList<>();
        Matcher matcher = FAILURE_TITLE_PATTERN.matcher(output);
        while (matcher.find() && failures.size() < MAX_TEXT_FAILURES) {
            String title = matcher.group(1).strip();
            if (!title.isEmpty()) {
                failures.add(new TestFailureDetail(suite, title, "", 0, "Test assertion failed"));
            }
        }
        return failures;
    }

    /** 按 Jest/Vitest JSON 字段汇总测试计数并生成报告，同样要求至少有 1 条通过才放行 */
    private VerifyReport parseJestOrVitestJson(String output, int exitCode) {
        int passed = sumCounts(JSON_PASSED_PATTERN, output);
        int failed = sumCounts(JSON_FAILED_PATTERN, output);
        int skipped = sumCounts(JSON_PENDING_PATTERN, output);
        List<TestFailureDetail> failures = buildJsonFailures(failed, exitCode);
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && passed > 0;
        String summary = "Node JSON: passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

    /** 解析 TAP 协议输出，收集所有 not ok 失败用例并在非零退出时补齐兜底错误 */
    private VerifyReport parseTapOutput(String output, int exitCode) {
        int passed = sumCounts(TAP_PASS_PATTERN, output);
        int failed = sumCounts(TAP_FAIL_PATTERN, output);
        int skipped = sumCounts(TAP_SKIP_PATTERN, output);
        List<TestFailureDetail> failures = collectTapFailures(output);
        if (exitCode != 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail("node-tap", "", "", 0, "Node test runner exited with " + exitCode));
        }
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && passed > 0;
        String summary = "Node TAP: passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

    /** JSON 报告缺少逐条失败栈时，按失败计数或非零退出码构造一条汇总失败项 */
    private static List<TestFailureDetail> buildJsonFailures(int failed, int exitCode) {
        if (failed > 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Failed tests: " + failed));
        }
        if (exitCode != 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Node test suite exited with " + exitCode));
        }
        return List.of();
    }

    /** 提取 TAP 输出中全部 not ok 开头的失败用例行 */
    private static List<TestFailureDetail> collectTapFailures(String output) {
        List<TestFailureDetail> failures = new ArrayList<>();
        Matcher matcher = TAP_NOT_OK_PATTERN.matcher(output);
        while (matcher.find()) {
            failures.add(new TestFailureDetail("node-tap", matcher.group(1).strip(), "", 0, "TAP assertion failed"));
        }
        return failures;
    }

    /** 把文本里同一模式匹配到的所有计数累加，带饱和上限防止 int 溢出变负数 */
    private static int sumCounts(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        long total = 0;
        while (matcher.find()) {
            total += parseCountOrMax(matcher.group(1));
            if (total >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        }
        return (int)total;
    }

    /** 解析单次计数字串，超出 int 范围时饱和到 MAX_VALUE */
    private static int parseCountOrMax(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException overflow) {
            return Integer.MAX_VALUE;
        }
    }
}
