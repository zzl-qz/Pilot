package com.pilot.core.verify;

import java.util.List;

import lombok.Getter;

/**
 * rustc 与 cargo test 诊断解析器（纯逐行线性扫描，不使用正则）：
 * 配对两行式编译错误与按用例分组的 panic 输出，防止不同错误退化成同一兜底签名
 */
final class RustDiagnostics {

    static final String COMPILER_SUITE = "rustc"; // 编译器诊断套件名
    static final String TEST_SUITE = "cargo-test"; // 测试 panic 诊断套件名

    private static final String ERROR_KEYWORD = "error"; // rustc 错误行前缀
    private static final String LOCATION_ARROW = "-->"; // rustc 位置指示箭头
    private static final String THREAD_PREFIX = "thread "; // panic 线程行前缀
    private static final String PANIC_MARKER = " panicked at "; // panic 位置分隔标记
    private static final String LEGACY_PANIC_SEPARATOR = "', "; // 旧版 rustc panic 消息与位置分隔符
    private static final String TEST_HEADER_PREFIX = "---- "; // cargo test 输出分组头前缀
    private static final String TEST_HEADER_SUFFIX = " stdout ----"; // cargo test 输出分组头后缀
    private static final String NOTE_PREFIX = "note:"; // panic 尾部附加提示前缀
    private static final String DEFAULT_PANIC_MESSAGE = "panicked"; // 无法提取正文时的默认 panic 消息
    private static final char ERROR_CODE_LETTER = 'E'; // rustc 错误码首字母
    private static final int MAX_ERROR_CODE_DIGITS = 5; // rustc 错误码最大数字位数
    private static final int MAX_LINE_DIGITS = 9; // 十进制行号上限位数（9 位内不会溢出 int）
    private static final int PANIC_MESSAGE_LOOKAHEAD = 6; // panic 头之后最多向下扫描的正文行数

    /** rustc 错误头：拆分后的错误码（可空）与正文 */
    @Getter
    private static class Header {

        private final String code; // 错误码（如 E0407），无错误码时为空串
        private final String message; // 错误描述文本

        /** 构造错误头 */
        Header(String code, String message) {
            this.code = code;
            this.message = message;
        }
    }

    /** 源码定位：文件路径与 1-based 行号 */
    @Getter
    private static class Location {

        private final String file; // 源码文件路径
        private final int line; // 报错行号

        /** 构造源码定位 */
        Location(String file, int line) {
            this.file = file;
            this.line = line;
        }
    }

    private RustDiagnostics() {
    }

    /**
     * 配对 `error[Exxxx]: msg` / `error: msg` 与紧随其后的 `--> file:line:col`；warning 不计入失败
     */
    static void collectCompilerErrors(String output, List<TestFailureDetail> target) {
        List<String> lines = output.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            Header header = parseErrorHeader(lines.get(i).strip());
            if (header == null) {
                continue;
            }
            Location location = i + 1 < lines.size() ? parseArrowLocation(lines.get(i + 1)) : null;
            // 无错误码且无位置的是 cargo 汇总行（could not compile / aborting due to），不代表独立错误
            if (location == null && header.getCode().isEmpty()) {
                continue;
            }
            String file = location == null ? "" : location.getFile();
            int line = location == null ? 0 : location.getLine();
            target.add(new TestFailureDetail(COMPILER_SUITE, header.getCode(), file, line, header.getMessage()));
        }
    }

    /**
     * 提取 cargo test 的 panic 用例名、位置与首行消息，兼容新版（位置在前）与旧版（消息在前）格式
     */
    static void collectTestPanics(String output, List<TestFailureDetail> target, int limit) {
        List<String> lines = output.lines().toList();
        String currentTest = "";
        for (int i = 0; i < lines.size() && target.size() < limit; i++) {
            // 先跟踪 "---- test_name stdout ----" 分组头，记住当前输出块归属哪个用例
            String line = lines.get(i).strip();
            if (line.startsWith(TEST_HEADER_PREFIX) && line.endsWith(TEST_HEADER_SUFFIX)
                    && line.length() > TEST_HEADER_PREFIX.length() + TEST_HEADER_SUFFIX.length()) {
                currentTest = line.substring(TEST_HEADER_PREFIX.length(),
                        line.length() - TEST_HEADER_SUFFIX.length()).strip();
                continue;
            }

            // 再找 "thread '...' panicked at ..." 行，没分组头时从线程名里兜底取用例名
            int markerIndex = line.indexOf(PANIC_MARKER);
            if (!line.startsWith(THREAD_PREFIX) || markerIndex < 0) {
                continue;
            }
            String testName = currentTest.isEmpty() ? threadName(line) : currentTest;

            // 旧版 rustc 以单引号消息开头，新版直接跟位置并把消息写在下一行
            String rest = line.substring(markerIndex + PANIC_MARKER.length()).strip();
            TestFailureDetail detail = rest.startsWith("'") ? legacyPanic(testName, rest)
                    : modernPanic(testName, rest, lines, i + 1);
            if (detail != null) {
                target.add(detail);
            }
        }
    }

    /** 解析新版 rustc panic：本行末尾是 file:line:col，panic 消息在紧随其后的几行里 */
    private static TestFailureDetail modernPanic(String testName, String rest, List<String> lines, int nextIndex) {
        String locationText = rest.endsWith(":") ? rest.substring(0, rest.length() - 1) : rest;
        Location location = parseLocation(locationText);
        if (location == null) {
            return null;
        }
        String message = panicMessage(lines, nextIndex);
        return new TestFailureDetail(TEST_SUITE, testName, location.getFile(), location.getLine(),
                message.isEmpty() ? DEFAULT_PANIC_MESSAGE : message);
    }

    /** 解析旧版 rustc panic：单引号包着消息，后面用 "', " 隔开源码位置 */
    private static TestFailureDetail legacyPanic(String testName, String rest) {
        int separator = rest.lastIndexOf(LEGACY_PANIC_SEPARATOR);
        if (separator <= 0) {
            return null;
        }
        Location location = parseLocation(rest.substring(separator + LEGACY_PANIC_SEPARATOR.length()));
        String message = rest.substring(1, separator).strip();
        String file = location == null ? "" : location.getFile();
        int line = location == null ? 0 : location.getLine();
        return new TestFailureDetail(TEST_SUITE, testName, file, line,
                message.isEmpty() ? DEFAULT_PANIC_MESSAGE : message);
    }

    // panic 头后的正文可能先有空行与 ==== 分隔线，取第一条有意义的文本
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

    /** 从 "thread 'name' panicked at ..." 里抠出单引号中的线程名当作兜底用例名 */
    private static String threadName(String line) {
        int open = line.indexOf('\'');
        int close = open < 0 ? -1 : line.indexOf('\'', open + 1);
        return close > open + 1 ? line.substring(open + 1, close) : "";
    }

    /** 识别 "error[E0123]: msg" 或 "error: msg" 错误头，非错误行返回 null */
    private static Header parseErrorHeader(String line) {
        if (!line.startsWith(ERROR_KEYWORD)) return null;
        String rest = line.substring(ERROR_KEYWORD.length());
        if (!rest.startsWith("[")) return parseColonMessage("", rest);
        int close = rest.indexOf(']');
        if (close < 0 || !isErrorCode(rest.substring(1, close))) return null;
        return parseColonMessage(rest.substring(1, close), rest.substring(close + 1));
    }

    /** 剥掉前缀冒号并裁出非空错误文案，空白消息直接忽略 */
    private static Header parseColonMessage(String code, String rest) {
        if (!rest.startsWith(":")) return null;
        String message = rest.substring(1).strip();
        return message.isEmpty() ? null : new Header(code, message);
    }

    /** 校验方括号里的内容是不是合法的 rustc 错误码（E 后跟 1~5 位纯数字） */
    private static boolean isErrorCode(String code) {
        int digits = code.length() - 1;
        return digits > 0 && digits <= MAX_ERROR_CODE_DIGITS && code.charAt(0) == ERROR_CODE_LETTER
                && isDigits(code.substring(1), MAX_ERROR_CODE_DIGITS);
    }

    /** 解析紧跟在错误头后面的 "--> path:line:col" 定位行 */
    private static Location parseArrowLocation(String line) {
        String stripped = line.strip();
        if (!stripped.startsWith(LOCATION_ARROW)) {
            return null;
        }
        return parseLocation(stripped.substring(LOCATION_ARROW.length()).strip());
    }

    // 从右往左剥离 :line[:col]，Windows 盘符（C:\...）与反斜杠路径不会被误拆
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

    /** 校验字符串是否为长度在上限内的纯 ASCII 数字，防止 parseInt 抛异常或溢出 */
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

    /** 判断整行是否全由同一装饰字符重复组成（例如 panic 分隔横线） */
    private static boolean isRepeatedChar(String text, char expected) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != expected) {
                return false;
            }
        }
        return true;
    }
}
