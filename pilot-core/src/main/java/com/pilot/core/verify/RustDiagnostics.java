package com.pilot.core.verify;

import java.util.List;

/**
 * rustc 与 cargo test 诊断解析（纯逐行线性扫描，不使用正则）。
 *
 * <p>rustc 默认把错误头与位置拆成两行（{@code error[E0407]: msg} 换行 {@code --> path:line:col}），
 * cargo test 的 panic 则按 {@code ---- name stdout ----} 分组；必须单独配对解析，
 * 否则不同编译错误会全部退化成同一条兜底摘要，进而产生相同失败签名误触发连败熔断。
 */
final class RustDiagnostics {
    static final String COMPILER_SUITE = "rustc";
    static final String TEST_SUITE = "cargo-test";
    private static final String ERROR_KEYWORD = "error";
    private static final String LOCATION_ARROW = "-->";
    private static final String THREAD_PREFIX = "thread ";
    private static final String PANIC_MARKER = " panicked at ";
    private static final String LEGACY_PANIC_SEPARATOR = "', ";
    private static final String TEST_HEADER_PREFIX = "---- ";
    private static final String TEST_HEADER_SUFFIX = " stdout ----";
    private static final String NOTE_PREFIX = "note:";
    private static final String DEFAULT_PANIC_MESSAGE = "panicked";
    private static final char ERROR_CODE_LETTER = 'E';
    private static final int MAX_ERROR_CODE_DIGITS = 5;
    /** 9 位以内的十进制行号不会溢出 int，超长数字视为非位置信息。 */
    private static final int MAX_LINE_DIGITS = 9;
    /** panic 头之后最多向下找几行正文，避免把后续用例的输出误当作本次 panic 消息。 */
    private static final int PANIC_MESSAGE_LOOKAHEAD = 6;

    private record Header(String code, String message) {
    }

    private record Location(String file, int line) {
    }

    private RustDiagnostics() {
    }

    /** 配对 {@code error[Exxxx]: msg} / {@code error: msg} 与紧随其后的 {@code --> file:line:col}；warning 不计入失败。 */
    static void collectCompilerErrors(String output, List<TestFailureDetail> target) {
        List<String> lines = output.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            Header header = parseErrorHeader(lines.get(i).strip());
            if (header == null) {
                continue;
            }
            Location location = i + 1 < lines.size() ? parseArrowLocation(lines.get(i + 1)) : null;
            // 无错误码且无位置的是 cargo 汇总行（could not compile / aborting due to），不代表独立错误
            if (location == null && header.code().isEmpty()) {
                continue;
            }
            String file = location == null ? "" : location.file();
            int line = location == null ? 0 : location.line();
            target.add(new TestFailureDetail(COMPILER_SUITE, header.code(), file, line, header.message()));
        }
    }

    /** 提取 cargo test 的 panic 用例名、panic 位置与首行消息，兼容新版（位置在前）与旧版（消息在前）格式。 */
    static void collectTestPanics(String output, List<TestFailureDetail> target, int limit) {
        List<String> lines = output.lines().toList();
        String currentTest = "";
        for (int i = 0; i < lines.size() && target.size() < limit; i++) {
            String line = lines.get(i).strip();
            if (line.startsWith(TEST_HEADER_PREFIX) && line.endsWith(TEST_HEADER_SUFFIX)
                && line.length() > TEST_HEADER_PREFIX.length() + TEST_HEADER_SUFFIX.length()) {
                currentTest =
                    line.substring(TEST_HEADER_PREFIX.length(), line.length() - TEST_HEADER_SUFFIX.length()).strip();
                continue;
            }
            int markerIndex = line.indexOf(PANIC_MARKER);
            if (!line.startsWith(THREAD_PREFIX) || markerIndex < 0) {
                continue;
            }
            String testName = currentTest.isEmpty() ? threadName(line) : currentTest;
            String rest = line.substring(markerIndex + PANIC_MARKER.length()).strip();
            TestFailureDetail detail =
                rest.startsWith("'") ? legacyPanic(testName, rest) : modernPanic(testName, rest, lines, i + 1);
            if (detail != null) {
                target.add(detail);
            }
        }
    }

    private static TestFailureDetail modernPanic(String testName, String rest, List<String> lines, int nextIndex) {
        String locationText = rest.endsWith(":") ? rest.substring(0, rest.length() - 1) : rest;
        Location location = parseLocation(locationText);
        if (location == null) {
            return null;
        }
        String message = panicMessage(lines, nextIndex);
        return new TestFailureDetail(TEST_SUITE, testName, location.file(), location.line(),
            message.isEmpty() ? DEFAULT_PANIC_MESSAGE : message);
    }

    private static TestFailureDetail legacyPanic(String testName, String rest) {
        int separator = rest.lastIndexOf(LEGACY_PANIC_SEPARATOR);
        if (separator <= 0) {
            return null;
        }
        Location location = parseLocation(rest.substring(separator + LEGACY_PANIC_SEPARATOR.length()));
        String message = rest.substring(1, separator).strip();
        String file = location == null ? "" : location.file();
        int line = location == null ? 0 : location.line();
        return new TestFailureDetail(TEST_SUITE, testName, file, line,
            message.isEmpty() ? DEFAULT_PANIC_MESSAGE : message);
    }

    /** panic 头后的正文可能先有空行与 {@code ====} 分隔线，取第一条有意义的文本。 */
    private static String panicMessage(List<String> lines, int start) {
        int end = Math.min(lines.size(), start + PANIC_MESSAGE_LOOKAHEAD);
        for (int i = start; i < end; i++) {
            String candidate = lines.get(i).strip();
            if (candidate.startsWith(NOTE_PREFIX) || candidate.startsWith(THREAD_PREFIX)
                || candidate.startsWith(TEST_HEADER_PREFIX)) {
                return "";
            }
            if (!candidate.isEmpty() && !isRepeatedChar(candidate, '=')) {
                return candidate;
            }
        }
        return "";
    }

    private static String threadName(String line) {
        int open = line.indexOf('\'');
        int close = open < 0 ? -1 : line.indexOf('\'', open + 1);
        return close > open + 1 ? line.substring(open + 1, close) : "";
    }

    private static Header parseErrorHeader(String line) {
        if (!line.startsWith(ERROR_KEYWORD)) {
            return null;
        }
        String rest = line.substring(ERROR_KEYWORD.length());
        String code = "";
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            if (close < 0 || !isErrorCode(rest.substring(1, close))) {
                return null;
            }
            code = rest.substring(1, close);
            rest = rest.substring(close + 1);
        }
        if (!rest.startsWith(":")) {
            return null;
        }
        String message = rest.substring(1).strip();
        return message.isEmpty() ? null : new Header(code, message);
    }

    private static boolean isErrorCode(String code) {
        int digits = code.length() - 1;
        return digits > 0 && digits <= MAX_ERROR_CODE_DIGITS && code.charAt(0) == ERROR_CODE_LETTER
            && isDigits(code.substring(1), MAX_ERROR_CODE_DIGITS);
    }

    private static Location parseArrowLocation(String line) {
        String stripped = line.strip();
        if (!stripped.startsWith(LOCATION_ARROW)) {
            return null;
        }
        return parseLocation(stripped.substring(LOCATION_ARROW.length()).strip());
    }

    /** 从右往左剥离 {@code :line[:col]}，Windows 盘符（{@code C:\...}）与反斜杠路径不会被误拆。 */
    private static Location parseLocation(String text) {
        String location = text.strip();
        int lastColon = location.lastIndexOf(':');
        if (lastColon <= 0 || !isDigits(location.substring(lastColon + 1), MAX_LINE_DIGITS)) {
            return null;
        }
        String head = location.substring(0, lastColon);
        int previousColon = head.lastIndexOf(':');
        if (previousColon > 0 && isDigits(head.substring(previousColon + 1), MAX_LINE_DIGITS)) {
            return new Location(head.substring(0, previousColon), Integer.parseInt(head.substring(previousColon + 1)));
        }
        return new Location(head, Integer.parseInt(location.substring(lastColon + 1)));
    }

    private static boolean isDigits(String text, int maxLength) {
        if (text.isEmpty() || text.length() > maxLength) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current < '0' || current > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isRepeatedChar(String text, char expected) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != expected) {
                return false;
            }
        }
        return true;
    }
}
