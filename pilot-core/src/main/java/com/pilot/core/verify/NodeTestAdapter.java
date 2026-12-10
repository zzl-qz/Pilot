// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Copies;

/**
 * Node / Vitest / Jest 结构化验证适配器：解析 TAP（含缩进子测试）与 JSON 汇总指标，零测试输出默认失败关闭。
 */
public final class NodeTestAdapter implements VerifyAdapter {
    private static final Pattern TAP_PASS_PATTERN = Pattern.compile("(?m)^\\s*#\\s*pass\\s+(\\d+)\\s*$");
    private static final Pattern TAP_FAIL_PATTERN = Pattern.compile("(?m)^\\s*#\\s*fail\\s+(\\d+)\\s*$");
    private static final Pattern TAP_SKIP_PATTERN = Pattern.compile("(?m)^\\s*#\\s*skipped\\s+(\\d+)\\s*$");
    private static final Pattern TAP_NOT_OK_PATTERN = Pattern.compile("(?m)^\\s*not ok\\s+\\d+(?:\\s*-)?\\s*(.+)$");
    private static final Pattern JSON_PASSED_PATTERN = Pattern.compile("\"numPassedTests\"\\s*:\\s*(\\d+)");
    private static final Pattern JSON_FAILED_PATTERN = Pattern.compile("\"numFailedTests\"\\s*:\\s*(\\d+)");
    private static final Pattern JSON_PENDING_PATTERN = Pattern.compile("\"numPendingTests\"\\s*:\\s*(\\d+)");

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
        String output = Copies.text(rawOutput);
        if (JSON_PASSED_PATTERN.matcher(output).find() || JSON_FAILED_PATTERN.matcher(output).find()) {
            return parseJestOrVitestJson(output, exitCode);
        }
        return parseTapOutput(output, exitCode);
    }

    private VerifyReport parseJestOrVitestJson(String output, int exitCode) {
        int passed = extractFirstInt(JSON_PASSED_PATTERN, output);
        int failed = extractFirstInt(JSON_FAILED_PATTERN, output);
        int skipped = extractFirstInt(JSON_PENDING_PATTERN, output);
        List<TestFailureDetail> failures = buildJsonFailures(passed, failed, skipped, exitCode);
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && (passed + skipped) > 0;
        String summary = "Node JSON: passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

    private VerifyReport parseTapOutput(String output, int exitCode) {
        int passed = extractFirstInt(TAP_PASS_PATTERN, output);
        int failed = extractFirstInt(TAP_FAIL_PATTERN, output);
        int skipped = extractFirstInt(TAP_SKIP_PATTERN, output);
        List<TestFailureDetail> failures = collectTapFailures(output);
        if (exitCode != 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail("node-tap", "", "", 0, "Node test runner exited with " + exitCode));
        }
        if (exitCode == 0 && (passed + failed + skipped) == 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail("node-tap", "", "", 0, "No test results detected in TAP output"));
        }
        int effectiveFailed = Math.max(failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && (passed + skipped) > 0;
        String summary = "Node TAP: passed=" + passed + ", failed=" + effectiveFailed + ", skipped=" + skipped;
        return new VerifyReport(getAdapterName(), isPassed, passed, effectiveFailed, skipped, failures, summary);
    }

    private static List<TestFailureDetail> buildJsonFailures(int passed, int failed, int skipped, int exitCode) {
        if (failed > 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Failed tests: " + failed));
        }
        if (exitCode != 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "Node test suite exited with " + exitCode));
        }
        if (passed + skipped == 0) {
            return List.of(new TestFailureDetail("node-json", "", "", 0, "No test results detected in JSON output"));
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

    private static int extractFirstInt(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException overflow) {
            return Integer.MAX_VALUE;
        }
    }
}
