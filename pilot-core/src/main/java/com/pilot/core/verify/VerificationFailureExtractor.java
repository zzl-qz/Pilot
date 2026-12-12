package com.pilot.core.verify;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;

/**
 * 构建与测试失败错误流结构化提取器。
 *
 * <p>将 javac / tsc / Maven Surefire / Node / Vitest / Jest / pytest / go test 等原始长输出
 * 收敛为带文件/行号/用例名和归一化失败签名的紧凑摘要，支撑有界自修正循环并防止原始日志污染主上下文。
 */
public final class VerificationFailureExtractor {
    private static final int MAX_ITEMS = 6;
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile("exit\\s+(-?\\d+)");
    private static final Pattern PYTEST_FAILED_PATTERN =
        Pattern.compile("(?m)^FAILED\\s+([^\\s:]+(?:::\\S+)*)(?:\\s+-\\s+(.+))?$");
    private static final Pattern GO_FAIL_PATTERN = Pattern.compile("(?m)^---\\s+FAIL:\\s+(\\S+)\\s+\\(([^)]+)\\)$");
    private static final Pattern SUREFIRE_ERROR_LINE =
        Pattern.compile("(?m)^\\[ERROR\\]\\s+([A-Za-z0-9_$.#]+)(?::(\\d+))?\\s*(?:»|->|:)?\\s*(.+)$");

    public record FailureDigest(String adapter, List<TestFailureDetail> failures, String signature, String formatted) {
        public boolean hasDetails() {
            return !failures.isEmpty() && !formatted.isBlank();
        }
    }

    private VerificationFailureExtractor() {
    }

    public static FailureDigest extract(Path workspace, String checkSummary, String rawOutput) {
        return extract(workspace, checkSummary, rawOutput, null);
    }

    public static FailureDigest extract(Path workspace, String checkSummary, String rawOutput, Instant notBefore) {
        int exitCode = parseExitCode(checkSummary);
        if (exitCode == 0) {
            return new FailureDigest("", List.of(), "", "");
        }
        return extractForExitCode(workspace, rawOutput, exitCode, notBefore);
    }

    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode) {
        return extractForExitCode(workspace, rawOutput, exitCode, null);
    }

    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode, Instant notBefore) {
        if (exitCode == 0) {
            return new FailureDigest("", List.of(), "", "");
        }
        String text = Copies.text(rawOutput);
        List<TestFailureDetail> collected = new ArrayList<>();
        String adapter = "generic-compiler";

        VerifyReport compiler = new GenericCompilerAdapter().parseOutput(workspace, text, exitCode);
        List<TestFailureDetail> realCompiler = filterRealDetails(compiler.failures());
        if (!realCompiler.isEmpty()) {
            collected.addAll(realCompiler);
            adapter = compiler.adapterName();
        }

        VerifyReport node = new NodeTestAdapter().parseOutput(workspace, text, exitCode);
        List<TestFailureDetail> realNode = filterRealDetails(node.failures());
        if (!realNode.isEmpty()) {
            collected.addAll(realNode);
            if (realCompiler.isEmpty()) {
                adapter = node.adapterName();
            }
        }

        collectRegexFailures(PYTEST_FAILED_PATTERN, text, "pytest", collected);
        collectRegexFailures(GO_FAIL_PATTERN, text, "go-test", collected);
        collectSurefireConsoleFailures(text, collected);

        if (collected.isEmpty() && workspace != null && new MavenSurefireAdapter().canVerifyWorkspace(workspace)) {
            VerifyReport maven = new MavenSurefireAdapter().parseOutput(workspace, text, exitCode, notBefore);
            collected.addAll(filterRealDetails(maven.failures()));
            adapter = maven.adapterName();
        }

        List<TestFailureDetail> deduped = deduplicate(collected, MAX_ITEMS);
        if (deduped.isEmpty()) {
            String fallbackLine = extractFirstErrorLine(text, exitCode);
            deduped = List.of(new TestFailureDetail("verify", "", "", 0, fallbackLine));
        }

        String signature = computeSignature(deduped);
        String formatted = formatDigest(adapter, exitCode, deduped);
        return new FailureDigest(adapter, deduped, signature, formatted);
    }

    private static List<TestFailureDetail> filterRealDetails(List<TestFailureDetail> items) {
        return items.stream().filter(item -> {
            String msg = item.message().toLowerCase(Locale.ROOT);
            return !msg.startsWith("command exited with code") && !msg.startsWith("maven exited with code")
                && !msg.startsWith("node test runner exited") && !msg.startsWith("node test suite exited")
                && !msg.contains("no maven test results") && !msg.contains("no test results detected");
        }).toList();
    }

    private static void collectRegexFailures(Pattern pattern, String text, String suite,
        List<TestFailureDetail> target) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find() && target.size() < MAX_ITEMS * 2) {
            String test = Copies.trimmed(matcher.group(1));
            String msg = matcher.groupCount() >= 2 ? Copies.trimmed(matcher.group(2)) : "";
            target.add(new TestFailureDetail(suite, test, "", 0, msg.isEmpty() ? "Test failed" : msg));
        }
    }

    private static void collectSurefireConsoleFailures(String text, List<TestFailureDetail> target) {
        Matcher matcher = SUREFIRE_ERROR_LINE.matcher(text);
        while (matcher.find() && target.size() < MAX_ITEMS * 2) {
            String token = Copies.trimmed(matcher.group(1));
            String detail = Copies.trimmed(matcher.group(3));
            if (token.isEmpty() || detail.isEmpty() || token.startsWith("Failures") || token.startsWith("Errors")
                || token.startsWith("Tests") || token.startsWith("To") || token.startsWith("Re-run")
                || token.startsWith("For") || token.startsWith("Failed") || token.startsWith("[Help")) {
                continue;
            }
            int line = 0;
            if (matcher.group(2) != null) {
                try {
                    line = Integer.parseInt(matcher.group(2));
                } catch (NumberFormatException ignored) {
                    line = 0;
                }
            }
            target.add(new TestFailureDetail("maven", token, "", line, detail));
        }
    }

    private static List<TestFailureDetail> deduplicate(List<TestFailureDetail> items, int limit) {
        Set<String> seen = new LinkedHashSet<>();
        List<TestFailureDetail> unique = new ArrayList<>();
        for (TestFailureDetail item : items) {
            String summary = item.formatSummary();
            if (!summary.isBlank() && seen.add(summary)) {
                unique.add(item);
                if (unique.size() >= limit) {
                    break;
                }
            }
        }
        return List.copyOf(unique);
    }

    private static String extractFirstErrorLine(String text, int exitCode) {
        for (String line : text.lines().toList()) {
            String trimmed = line.strip();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && (lower.contains("error") || lower.contains("exception")
                || lower.contains("failed") || lower.contains("assertion"))) {
                return trimmed.length() > 220 ? trimmed.substring(0, 220) + "…" : trimmed;
            }
        }
        return "命令退出码 " + exitCode;
    }

    private static String computeSignature(List<TestFailureDetail> failures) {
        StringBuilder raw = new StringBuilder();
        for (TestFailureDetail item : failures) {
            raw.append(item.filePath()).append(':').append(item.lineNumber()).append('|').append(item.testName())
                .append('|').append(item.message()).append('\n');
        }
        return Sha256.hex(raw.toString()).substring(0, 12);
    }

    private static String formatDigest(String adapter, int exitCode, List<TestFailureDetail> failures) {
        StringBuilder out = new StringBuilder();
        out.append("[结构化错误分析 adapter=").append(adapter).append(" exit=").append(exitCode).append("]\n");
        for (int i = 0; i < failures.size(); i++) {
            out.append(i + 1).append(". ").append(failures.get(i).formatSummary()).append('\n');
        }
        out.append("自修正指引：请先基于以上精准错误定位分析根因并修复，再重跑受影响的定向测试或构建，不要直接把报错抛给用户。");
        return out.toString().strip();
    }

    private static int parseExitCode(String checkSummary) {
        if (checkSummary == null || checkSummary.isBlank()) {
            return 0;
        }
        Matcher matcher = EXIT_CODE_PATTERN.matcher(checkSummary);
        int code = 0;
        while (matcher.find()) {
            try {
                code = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        return code;
    }
}
