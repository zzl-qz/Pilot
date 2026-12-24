package com.pilot.core.tool.command;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多生态失败日志提取器：线性扫描 Maven/Gradle、JS/TS、Pytest、Cargo 与 Go 日志，提取高信号失败用例、断言与编译错误行
 */
final class BuildTestFailureExtractor {

    private static final int MAX_ITEMS = 24; // 单次摘要最多保留条目数
    private static final int MAX_ERRORS_PER_CLASS = 3; // 单测试类下同类错误最大保留数

    private BuildTestFailureExtractor() {
    }

    // 按识别出的构建/测试生态分派对应日志提取器，返回去重后的高信号错误行
    static List<String> extractItems(BuildTestFailureDigest.Kind kind, String cleanOutput) {
        List<String> lines = BuildTestFailureDigest.splitLines(cleanOutput);
        Set<String> items = new LinkedHashSet<>();
        switch (kind) {
            case MAVEN -> extractMaven(lines, items);
            case JS -> extractJs(lines, items);
            case PYTEST -> extractPytest(lines, items);
            case CARGO -> extractCargo(lines, items);
            case GO -> extractGo(lines, items);
            default -> {
            }
        }
        return List.copyOf(items);
    }

    // 扫 Maven/Gradle 日志：把断言失败/编译错误放 critical，把同类 Errors 放 errors，把内联栈头放 inline，最后按优先级装入上限
    private static void extractMaven(List<String> lines, Set<String> items) {
        // 三级优先级全量线性扫描，避免重复清理异常挤掉底部的真实断言失败与汇总
        Set<String> critical = new LinkedHashSet<>();
        List<String> errors = new ArrayList<>();
        Set<String> inline = new LinkedHashSet<>();
        int summaryKind = 0; // 0=无, 1=Failures, 2=Errors
        int followDetails = 0;
        for (String raw : lines) {
            String trimmed = raw.strip();
            String body = stripMavenPrefix(trimmed);
            if (trimmed.isEmpty() || trimmed.startsWith("[INFO]")) {
                summaryKind = 0;
                followDetails = 0;
                addIfMavenReactorFailure(trimmed, critical);
                continue;
            }
            if ("[ERROR] Failures:".equals(trimmed)) {
                summaryKind = 1;
                continue;
            }
            if ("[ERROR] Errors:".equals(trimmed)) {
                summaryKind = 2;
                continue;
            }
            if (body.startsWith("Tests run:") && hasNonZeroMavenFailureCount(body)) {
                summaryKind = 0;
                critical.add(body);
                continue;
            }
            if (summaryKind == 1 && trimmed.startsWith("[ERROR]") && !body.isEmpty()) {
                critical.add(body);
                continue;
            }
            if (summaryKind == 2 && trimmed.startsWith("[ERROR]") && !body.isEmpty()) {
                errors.add(body);
                continue;
            }
            if (isJavaCompilerError(body) || isMavenStyleOrLintViolation(body)) {
                critical.add(body);
                followDetails = isJavaCompilerError(body) ? 2 : 0;
                continue;
            }
            if (body.contains("<<< FAILURE!") || body.contains("<<< ERROR!") || isGradleFailureLine(body)) {
                inline.add(body);
                followDetails = 2;
                continue;
            }
            if (followDetails <= 0) continue;
            if (!isJavaDetailLine(body)) {
                followDetails = 0;
                continue;
            }
            (summaryKind == 0 && !critical.isEmpty() && isJavaSymbolDetail(body) ? critical : inline).add(body);
            followDetails--;
        }
        appendBounded(items, critical);
        appendPerClassCapped(items, errors);
        appendBounded(items, inline);
    }

    private static void addIfMavenReactorFailure(String trimmed, Set<String> critical) {
        if (!isMavenReactorFailureLine(trimmed)) return;
        critical.add(trimmed.substring("[INFO]".length()).strip());
    }

    private static void appendBounded(Set<String> target, Iterable<String> source) {
        for (String entry : source) {
            if (target.size() >= MAX_ITEMS) {
                return;
            }
            target.add(entry);
        }
    }

    /**
     * 同一测试类下同类错误最多保留 3 条并折叠计数，防止批量清理异常挤掉其他类失败
     */
    private static void appendPerClassCapped(Set<String> target, List<String> errors) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> omitted = new LinkedHashMap<>();
        // 第一遍按测试类名限流，每个类只收前 3 条，超出部分累计到 omitted
        for (String entry : errors) {
            String key = mavenErrorClassKey(entry);
            int seen = counts.merge(key, 1, Integer::sum);
            if (seen > MAX_ERRORS_PER_CLASS) {
                omitted.merge(key, 1, Integer::sum);
                continue;
            }
            if (target.size() < MAX_ITEMS) target.add(entry);
        }
        // 第二遍把被折叠的条数以摘要行补到末尾，既省篇幅又不掩盖规模
        for (Map.Entry<String, Integer> pair : omitted.entrySet()) {
            if (target.size() >= MAX_ITEMS) {
                return;
            }
            target.add(pair.getKey() + ": 同类错误另省略 " + pair.getValue() + " 条");
        }
    }

    private static String mavenErrorClassKey(String entry) {
        int dot = entry.indexOf('.');
        int space = entry.indexOf(' ');
        if (dot > 0 && (space < 0 || dot < space)) {
            return entry.substring(0, dot);
        }
        return space > 0 ? entry.substring(0, space) : entry;
    }

    private static boolean isMavenReactorFailureLine(String trimmed) {
        return trimmed.startsWith("[INFO]") && trimmed.contains(" FAILURE [");
    }

    private static boolean isJavaSymbolDetail(String line) {
        return line.startsWith("symbol:") || line.startsWith("location:") || line.startsWith("符号:")
            || line.startsWith("位置:") || line.startsWith("需要:") || line.startsWith("找到:");
    }

    // 提取 Jest/Vitest/Node/TS 失败用例头、TS 编译错误、断言行与底部失败汇总
    private static void extractJs(List<String> lines, Set<String> items) {
        for (String raw : lines) {
            if (items.size() >= MAX_ITEMS) {
                break;
            }
            String trimmed = raw.strip();
            if (!trimmed.isEmpty() && (isJsFailureHeader(trimmed) || isTypeScriptError(trimmed)
                || isJsSummaryLine(trimmed) || isJsAssertionLine(trimmed))) {
                items.add(trimmed);
            }
        }
    }

    // 提取 Pytest 失败用例、E 断言行与底部 failed/error 统计行
    private static void extractPytest(List<String> lines, Set<String> items) {
        for (String raw : lines) {
            if (items.size() >= MAX_ITEMS) {
                break;
            }
            String trimmed = raw.strip();
            if (!trimmed.isEmpty()
                && (isPytestFailureLine(trimmed) || isPytestAssertionLine(trimmed) || isPytestSummaryLine(trimmed))) {
                items.add(trimmed);
            }
        }
    }

    // 提取 Cargo 测试失败、rustc 编译错误、panic/断言行以及紧跟错误后的源码定位行（-->）
    private static void extractCargo(List<String> lines, Set<String> items) {
        int followLocation = 0;
        for (String raw : lines) {
            if (items.size() >= MAX_ITEMS) {
                break;
            }
            String trimmed = raw.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 命中用例失败或编译错误时，顺手放行后面紧跟的 "--> file:line" 位置行
            if (isCargoTestFailure(trimmed) || isCargoCompilerError(trimmed)) {
                items.add(trimmed);
                followLocation = 2;
                continue;
            }
            if (isCargoPanicOrAssertion(trimmed) || trimmed.startsWith("test result: FAILED.")) {
                items.add(trimmed);
                continue;
            }
            if (followLocation > 0 && trimmed.startsWith("-->")) {
                items.add(trimmed);
                followLocation = 0;
            }
        }
    }

    // 提取 Go test 失败用例、包级 FAIL 行、编译报错行以及失败用例下缩进的最多 3 条断言详情
    private static void extractGo(List<String> lines, Set<String> items) {
        boolean inFailedTest = false;
        int testDetailRemaining = 0;
        for (String raw : lines) {
            if (items.size() >= MAX_ITEMS) {
                break;
            }
            String trimmed = raw.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 遇到新的 RUN/PASS/SKIP 立刻重置状态，防止把通过用例的缩进日志误归到上一个失败用例
            if (trimmed.startsWith("=== RUN") || trimmed.startsWith("--- PASS:") || trimmed.startsWith("--- SKIP:")
                || "PASS".equals(trimmed)) {
                inFailedTest = false;
                testDetailRemaining = 0;
                continue;
            }
            if (trimmed.startsWith("--- FAIL:")) {
                items.add(trimmed);
                inFailedTest = true;
                testDetailRemaining = 3;
                continue;
            }
            if (trimmed.startsWith("FAIL\t") || trimmed.startsWith("FAIL ")) {
                items.add(trimmed);
                inFailedTest = false;
                testDetailRemaining = 0;
                continue;
            }
            // 顶格的 foo.go:123 多为编译错误直接收录；缩进的只在当前失败用例配额内收录
            boolean indented = !raw.isEmpty() && Character.isWhitespace(raw.charAt(0));
            if (!isGoCompilerOrTestLine(trimmed)) continue;
            if (!indented) {
                items.add(trimmed);
            } else if (inFailedTest && testDetailRemaining > 0) {
                items.add(trimmed);
                testDetailRemaining--;
            }
        }
    }

    private static String stripMavenPrefix(String line) {
        return line.startsWith("[ERROR]") ? line.substring("[ERROR]".length()).strip() : line;
    }

    private static boolean hasNonZeroMavenFailureCount(String line) {
        return hasPositiveNumberAfter(line, "Failures:") || hasPositiveNumberAfter(line, "Errors:");
    }

    private static boolean hasPositiveNumberAfter(String text, String label) {
        int idx = text.indexOf(label);
        if (idx < 0) {
            return false;
        }
        int cursor = idx + label.length();
        while (cursor < text.length() && text.charAt(cursor) == ' ') {
            cursor++;
        }
        return cursor < text.length() && text.charAt(cursor) >= '1' && text.charAt(cursor) <= '9';
    }

    private static boolean isGradleFailureLine(String line) {
        return line.contains(" > ") && line.endsWith(" FAILED");
    }

    private static boolean isJavaCompilerError(String line) {
        return (line.contains(".java:[") && line.contains("]"))
            || (line.contains(".java:") && line.contains(": error:"));
    }

    private static boolean isMavenStyleOrLintViolation(String line) {
        return (line.contains(".java:") && line.endsWith("]") && line.lastIndexOf('[') > line.lastIndexOf(':'))
            || line.contains("Checkstyle violation") || line.contains("The following files had format violations:");
    }

    private static boolean isJavaDetailLine(String line) {
        return !line.startsWith("at ") && (isJavaSymbolDetail(line) || line.contains("Assertion")
            || line.contains("Exception") || line.contains("Error:") || line.contains("expected:")
            || line.contains("Expected") || line.contains("but was"));
    }

    private static boolean isJsFailureHeader(String line) {
        return line.startsWith("FAIL ") || line.startsWith("FAIL\t") || line.startsWith("× ") || line.startsWith("✕ ")
            || line.startsWith("✖ ") || line.startsWith("● ") || line.startsWith("not ok ");
    }

    private static boolean isTypeScriptError(String line) {
        return line.contains(": error TS") || line.contains(" - error TS");
    }

    private static boolean isJsAssertionLine(String line) {
        return line.startsWith("AssertionError:") || line.startsWith("TypeError:") || line.startsWith("ReferenceError:")
            || line.startsWith("RangeError:") || line.startsWith("TimeoutError:") || line.startsWith("Error:")
            || line.startsWith("Expected:") || line.startsWith("Received:") || line.startsWith("- Expected")
            || line.startsWith("+ Received") || line.startsWith("expect(") || line.startsWith("locator.")
            || line.startsWith("[quality-gate]") || line.contains("质量门禁") && line.contains("失败");
    }

    private static boolean isJsSummaryLine(String line) {
        return (line.startsWith("Tests:") && line.contains("failed"))
            || (line.startsWith("Test Files") && line.contains("failed"))
            || (line.startsWith("# fail ") && !line.equals("# fail 0"));
    }

    private static boolean isPytestFailureLine(String line) {
        return (line.startsWith("FAILED ") && (line.contains("::") || line.contains(".py")))
            || (line.startsWith("ERROR ") && (line.contains("::") || line.contains(".py"))) || line.startsWith("FAIL: ")
            || line.startsWith("ERROR: ");
    }

    private static boolean isPytestAssertionLine(String line) {
        return line.startsWith("E   ") || line.startsWith("AssertionError:") || line.startsWith("SyntaxError:")
            || line.startsWith("ImportError:") || line.startsWith("ModuleNotFoundError:")
            || line.startsWith("TypeError:") || line.startsWith("ValueError:");
    }

    private static boolean isPytestSummaryLine(String line) {
        return (line.startsWith("=") && line.endsWith("=") && (line.contains(" failed") || line.contains(" error")))
            || line.startsWith("FAILED (");
    }

    private static boolean isCargoTestFailure(String line) {
        return line.startsWith("test ") && line.endsWith("... FAILED");
    }

    private static boolean isCargoCompilerError(String line) {
        return line.startsWith("error[E") || (line.startsWith("error:") && !line.startsWith("error: test failed"));
    }

    private static boolean isCargoPanicOrAssertion(String line) {
        return (line.startsWith("thread '") && line.contains("panicked at"))
            || (line.startsWith("assertion") && line.contains("failed")) || line.startsWith("left:")
            || line.startsWith("right:");
    }

    private static boolean isGoCompilerOrTestLine(String line) {
        int goIdx = line.indexOf(".go:");
        if (goIdx <= 0) {
            return false;
        }
        int after = goIdx + 4;
        return after < line.length() && Character.isDigit(line.charAt(after));
    }
}
