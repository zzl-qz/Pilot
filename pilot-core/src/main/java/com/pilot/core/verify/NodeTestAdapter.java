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

    @Override
    public VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode) {
        String output = ANSI_ESCAPE.matcher(Copies.text(rawOutput)).replaceAll("");

        // 1. 优先解析 JSON 报告；若混合输出里存在 TAP 失败，不让 JSON 掩盖 TAP 失败
        if (JSON_PASSED_PATTERN.matcher(output).find() || JSON_FAILED_PATTERN.matcher(output).find()) {
            VerifyReport json = parseJestOrVitestJson(output, exitCode);
            if (TAP_FAIL_PATTERN.matcher(output).find() || TAP_NOT_OK_PATTERN.matcher(output).find()) {
                VerifyReport tap = parseTapOutput(output, exitCode);
                if (tap.failedCount() > 0 || (json.failedCount() == 0 && tap.isPassed())) {
                    return tap;
                }
            }
            return json;
        }

        // 2. 依次回退 TAP 格式与 Jest / Vitest / Mocha 文本汇总格式
        if (hasTapMarkers(output)) {
            return parseTapOutput(output, exitCode);
        }
        VerifyReport runnerSummary = parseTextSummaryRunner(output, exitCode);
        return runnerSummary != null ? runnerSummary : parseTapOutput(output, exitCode);
    }

    static boolean recognizes(String text) {
        return TAP_PASS_PATTERN.matcher(text).find() || TAP_FAIL_PATTERN.matcher(text).find()
                || JSON_PASSED_PATTERN.matcher(text).find() || JSON_FAILED_PATTERN.matcher(text).find()
                || JEST_SUMMARY_LINE.matcher(text).find() || VITEST_SUMMARY_LINE.matcher(text).find()
                || MOCHA_PASSING_PATTERN.matcher(text).find() || MOCHA_FAILING_PATTERN.matcher(text).find();
    }

    private static boolean hasTapMarkers(String output) {
        return TAP_PASS_PATTERN.matcher(output).find() || TAP_FAIL_PATTERN.matcher(output).find()
                || TAP_NOT_OK_PATTERN.matcher(output).find() || TAP_HEADER_PATTERN.matcher(output).find();
    }

    private VerifyReport parseTextSummaryRunner(String output, int exitCode) {
        Matcher jest = JEST_SUMMARY_LINE.matcher(output);
        if (jest.find()) {
            return buildSummaryReport("Node Jest", jest.group(1), output, exitCode);
        }
        Matcher vitest = VITEST_SUMMARY_LINE.matcher(output);
        if (vitest.find()) {
            return buildSummaryReport("Node Vitest", vitest.group(1), output, exitCode);
        }
        boolean hasMochaPass = MOCHA_PASSING_PATTERN.matcher(output).find();
        boolean hasMochaFail = MOCHA_FAILING_PATTERN.matcher(output).find();
        if (hasMochaPass || hasMochaFail) {
            int passed = sumCounts(MOCHA_PASSING_PATTERN, output);
            int failed = sumCounts(MOCHA_FAILING_PATTERN, output);
            int skipped = sumCounts(MOCHA_PENDING_PATTERN, output);
            return buildTextReport("Node Mocha", passed, failed, skipped, output, exitCode);
        }
        return null;
    }

    private VerifyReport buildSummaryReport(String label, String summaryLine, String fullOutput, int exitCode) {
        int passed = sumCounts(COUNT_PASSED, summaryLine);
        int failed = sumCounts(COUNT_FAILED, summaryLine);
        int skipped = sumCounts(COUNT_SKIPPED, summaryLine);
        if (passed + failed + skipped == 0) {
            return null;
        }
        return buildTextReport(label, passed, failed, skipped, fullOutput, exitCode);
    }

    private VerifyReport buildTextReport(String label, int passed, int failed, int skipped, String fullOutput,
            int exitCode) {
        List<TestFailureDetail> failures = collectTextFailures(label, fullOutput);
        if ((failed > 0 || exitCode != 0) && failures.isEmpty()) {
            String message = failed > 0 ? "Failed tests: " + failed : label + " exited with " + exitCode;
            failures.add(new TestFailureDetail(label, "", "", 0, message));
        }
        if (exitCode == 0 && (passed + failed + skipped) == 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail(label, "", "", 0, "No test results detected in output"));
        }
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && passed > 0;
        String summary = label + ": passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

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

    private static List<TestFailureDetail> buildJsonFailures(int failed, int exitCode) {
        if (failed > 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Failed tests: " + failed));
        }
        if (exitCode != 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Node test suite exited with " + exitCode));
        }
        return List.of();
    }

    private static List<TestFailureDetail> collectTapFailures(String output) {
        List<TestFailureDetail> failures = new ArrayList<>();
        Matcher matcher = TAP_NOT_OK_PATTERN.matcher(output);
        while (matcher.find()) {
            failures.add(new TestFailureDetail("node-tap", matcher.group(1).strip(), "", 0, "TAP assertion failed"));
        }
        return failures;
    }

    private static int sumCounts(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        long total = 0;
        try {
            while (matcher.find()) {
                total += Integer.parseInt(matcher.group(1));
                if (total >= Integer.MAX_VALUE) {
                    return Integer.MAX_VALUE;
                }
            }
            return (int)total;
        } catch (NumberFormatException overflow) {
            return Integer.MAX_VALUE;
        }
    }
}
