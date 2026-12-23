package com.pilot.core.verify;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.Sha256;

/**
 * 验证失败摘要格式化、归一化签名、异常信号检测与缩小复测建议辅助
 */
final class VerificationFailureFormatter {

    private static final int SIGNATURE_MSG_MAX_CHARS = 120; // 参与签名哈希的单条消息最大长度
    private static final double SLOW_TEST_WARN_SECONDS = 15.0; // 触发慢测/超时提示的最小单测耗时（秒）
    private static final int EXIT_SIGKILL_POSIX = 137; // POSIX SIGKILL 常见退出码（128 + 9）
    private static final int EXIT_SIGKILL_NEGATIVE = -9; // 子进程负信号 SIGKILL 退出码
    private static final List<String> SIGKILL_OOM_MARKERS = List.of(
            "killed: 9", "fatal error: reached heap limit", "javascript heap out of memory", "outofmemoryerror"); // SIGKILL/OOM 文本特征
    private static final String SIGKILL_OOM_HINT =
            "进程被系统 SIGKILL/OOM 终止（常见于内存溢出或将大型 DOM/循环引用对象直接传入断言序列化），"
                    + "请先定位导致内存暴涨的用例或断言写法（如避免对大型对象直接 assert.equal），切勿盲目重复执行。"; // SIGKILL/OOM 处置提示
    private static final Pattern SUREFIRE_ELAPSED_FAILURE = Pattern.compile(
            "Time elapsed:\\s*([0-9]+(?:\\.[0-9]+)?)\\s*s\\s*<<<\\s*(?:FAILURE|ERROR)!"); // Surefire 失败耗时行
    private static final Pattern TIMEOUT_MARKER = Pattern.compile(
            "(?i)(?:exceeded timeout of|timed out|timeoutexception|wait timeout|awaitility|interruptedexception|deadline exceeded)"); // 超时异常标记
    private static final Pattern NULL_POLL_MISMATCH = Pattern.compile(
            "expected:\\s*<[^>\n]+>\\s*but was:\\s*<null>"); // 轮询返回 null 的断言失配
    private static final Pattern EXPECTED_BUT_WAS = Pattern.compile(
            "(?i)expected:\\s*<[^>\n]+>\\s*but was:\\s*<[^>\n]+>"); // 同步值比对断言特征
    private static final List<String> SYNC_FAILURE_MARKERS = List.of(
            "assertionfailederror", "assertionerror", "comparisonfailure", "nullpointerexception",
            "illegalargumentexception", "illegalstateexception", "httpstatus"); // 同步断言或业务异常标记
    private static final Pattern DYNAMIC_UUID = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b"); // 动态 UUID 占位正则
    private static final Pattern DYNAMIC_IDS = Pattern.compile(
            "\\b(?:run|ses|call|cmd)_[A-Za-z0-9_-]+\\b"); // 动态运行/会话/调用 ID 正则
    private static final Pattern ISO_TIMESTAMP = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?"); // ISO 时间戳正则
    private static final Pattern OBJECT_HASH = Pattern.compile("@[0-9a-fA-F]{4,}"); // Java 对象哈希后缀正则
    private static final Pattern DURATION_TOKEN = Pattern.compile(
            "\\b\\d+(?:\\.\\d+)?\\s*(?:ms|s|sec|seconds)\\b"); // 耗时数字正则
    private static final Pattern LINE_SUFFIX = Pattern.compile(":\\d+\\b"); // 文件/方法末尾行号后缀正则
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+"); // 连续空白折叠正则

    private VerificationFailureFormatter() {
    }

    /**
     * 计算归一化失败签名，供停滞检测识别连续相同错误
     */
    static String computeSignature(List<TestFailureDetail> failures) {
        StringBuilder raw = new StringBuilder();
        for (TestFailureDetail item : failures) {
            raw.append(normalizeForSignature(item)).append('\n');
        }
        return Sha256.hex(raw.toString()).substring(0, 12);
    }

    /**
     * 格式化面向模型与账本的结构化错误分析块
     */
    static String formatDigest(String adapter, int exitCode, List<TestFailureDetail> failures,
            String checkSummary, String rawOutput) {
        // 1. 输出错误头、失败项明细与根因分类
        TestFailureClassifier.Classification classification =
                TestFailureClassifier.classify(adapter, checkSummary, rawOutput, failures);
        StringBuilder out = new StringBuilder();
        out.append("[结构化错误分析 adapter=").append(adapter).append(" exit=").append(exitCode).append(" category=")
                .append(classification.category().name()).append("]\n");
        for (int i = 0; i < failures.size(); i++) {
            out.append(i + 1).append(". ").append(failures.get(i).formatSummary()).append('\n');
        }
        out.append("失败分类：").append(classification.category().name()).append("（").append(classification.reason())
                .append("）\n");

        // 2. 补充 SIGKILL/OOM 与慢测/空等诊断信号
        if (hasSigkillOrOomSignal(exitCode, rawOutput)) {
            out.append("SIGKILL/OOM 信号：").append(SIGKILL_OOM_HINT).append('\n');
        }
        if (hasTimeoutOrNullPollSignal(rawOutput)) {
            out.append("超时/空等信号：检测到慢测或等待返回 null，请先排查预期事件为何未触发或重试退避是否超出等待窗口，勿盲目调大超时。\n");
        }

        // 3. 按是否端口冲突输出环境警告或缩小复测与自修正指引
        if (classification.isPortCollision()) {
            out.append("环境冲突警告：").append(classification.guidance()).append('\n');
        } else {
            String narrowHint = suggestNarrowRerun(checkSummary, failures);
            if (!narrowHint.isEmpty()) {
                out.append(narrowHint).append('\n');
            }
            out.append("自修正指引：").append(classification.guidance());
        }
        return out.toString().strip();
    }

    static boolean isSurefireElapsedFailure(String detail) {
        return SUREFIRE_ELAPSED_FAILURE.matcher(detail).find();
    }

    static boolean hasSigkillOrOomMarker(String lower) {
        return containsAny(lower, SIGKILL_OOM_MARKERS) || containsStandaloneToken(lower, "sigkill");
    }

    static boolean containsAny(String haystack, List<String> markers) {
        for (String marker : markers) {
            if (haystack.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将 Maven 全限定测试名规范为 `SimpleClass#method` 目标形式
     */
    static String toMavenClassMethodTarget(String testName) {
        if (testName == null || testName.isBlank()) {
            return "";
        }
        String normalized = LINE_SUFFIX.matcher(testName.strip()).replaceAll("");
        if (normalized.contains("#")) {
            int lastDot = normalized.lastIndexOf('.', normalized.indexOf('#'));
            return lastDot >= 0 ? normalized.substring(lastDot + 1) : normalized;
        }
        int methodDot = normalized.lastIndexOf('.');
        if (methodDot <= 0 || methodDot + 1 >= normalized.length()) {
            return "";
        }
        String classPart = normalized.substring(0, methodDot);
        String methodPart = normalized.substring(methodDot + 1);
        int pkgDot = classPart.lastIndexOf('.');
        String simpleClass = pkgDot >= 0 ? classPart.substring(pkgDot + 1) : classPart;
        if (simpleClass.isEmpty() || methodPart.isEmpty() || !Character.isUpperCase(simpleClass.charAt(0))) {
            return "";
        }
        return simpleClass + "#" + methodPart;
    }

    // 剥离行号、路径分隔符差异、随机 ID、耗时与事件转储，避免编辑漂移或重跑时间差伪造“新错误”
    private static String normalizeForSignature(TestFailureDetail item) {
        String file = item.filePath().replace('\\', '/');
        String test = LINE_SUFFIX.matcher(item.testName().replace('\\', '/')).replaceAll("");
        String msg = item.message();
        int dumpIdx = msg.indexOf("已发事件：");
        if (dumpIdx >= 0) {
            msg = msg.substring(0, dumpIdx);
        }
        msg = DYNAMIC_UUID.matcher(msg).replaceAll("<uuid>");
        msg = DYNAMIC_IDS.matcher(msg).replaceAll("<id>");
        msg = ISO_TIMESTAMP.matcher(msg).replaceAll("<ts>");
        msg = OBJECT_HASH.matcher(msg).replaceAll("@<hash>");
        msg = DURATION_TOKEN.matcher(msg).replaceAll("<dur>");
        msg = LINE_SUFFIX.matcher(msg).replaceAll("");
        msg = MULTI_SPACE.matcher(msg).replaceAll(" ").strip();
        if (msg.length() > SIGNATURE_MSG_MAX_CHARS) {
            msg = msg.substring(0, SIGNATURE_MSG_MAX_CHARS);
        }
        return file + '|' + test + '|' + msg;
    }

    private static boolean hasSigkillOrOomSignal(int exitCode, String text) {
        if (exitCode == EXIT_SIGKILL_POSIX || exitCode == EXIT_SIGKILL_NEGATIVE) {
            return true;
        }
        if (text == null || text.isBlank()) {
            return false;
        }
        return hasSigkillOrOomMarker(text.toLowerCase(Locale.ROOT));
    }

    private static boolean containsStandaloneToken(String text, String token) {
        int len = token.length();
        int from = 0;
        while ((from = text.indexOf(token, from)) >= 0) {
            boolean leftOk = from == 0 || !isWordChar(text.charAt(from - 1));
            int end = from + len;
            boolean rightOk = end == text.length() || !isWordChar(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = end;
        }
        return false;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean hasTimeoutOrNullPollSignal(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (TIMEOUT_MARKER.matcher(text).find() || NULL_POLL_MISMATCH.matcher(text).find()) {
            return true;
        }
        // 明确存在同步断言或业务异常失败且无超时特征时，不因墙钟耗时受休眠/慢启动拉长而误报超时/空等信号
        if (hasSynchronousFailureMarker(text)) {
            return false;
        }
        Matcher elapsed = SUREFIRE_ELAPSED_FAILURE.matcher(text);
        while (elapsed.find()) {
            if (Double.parseDouble(elapsed.group(1)) >= SLOW_TEST_WARN_SECONDS) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSynchronousFailureMarker(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return containsAny(lower, SYNC_FAILURE_MARKERS) || EXPECTED_BUT_WAS.matcher(text).find();
    }

    private static String suggestNarrowRerun(String checkSummary, List<TestFailureDetail> failures) {
        if (checkSummary == null || checkSummary.isBlank() || failures == null || failures.isEmpty()) {
            return "";
        }
        int arrow = checkSummary.indexOf('→');
        String cmd = (arrow >= 0 ? checkSummary.substring(0, arrow) : checkSummary).strip();
        String lowerCmd = cmd.toLowerCase(Locale.ROOT);
        String maven = narrowMavenSuggestion(cmd, lowerCmd, failures);
        if (!maven.isEmpty()) {
            return maven;
        }
        String pytest = narrowPytestSuggestion(cmd, lowerCmd, failures);
        return !pytest.isEmpty() ? pytest : narrowJsTestSuggestion(lowerCmd, failures);
    }

    private static String narrowMavenSuggestion(String cmd, String lowerCmd, List<TestFailureDetail> failures) {
        if ((!lowerCmd.contains("mvn") && !lowerCmd.contains("mvnw")) || cmd.contains("#")) {
            return "";
        }
        for (TestFailureDetail item : failures) {
            String methodTarget = toMavenClassMethodTarget(item.testName());
            if (!methodTarget.isEmpty()) {
                return "缩小复测范围：可先仅跑失败用例（如 `-Dtest=" + methodTarget + "`），修通后再跑整类回归。";
            }
        }
        return "";
    }

    private static String narrowPytestSuggestion(String cmd, String lowerCmd, List<TestFailureDetail> failures) {
        if (!lowerCmd.contains("pytest") || cmd.contains("::") || lowerCmd.contains(" -k ")) {
            return "";
        }
        for (TestFailureDetail item : failures) {
            if (item.testName().contains("::")) {
                return "缩小复测范围：可先仅跑失败用例（如 `pytest " + item.testName() + "`），修通后再跑全量。";
            }
        }
        return "";
    }

    private static String narrowJsTestSuggestion(String lowerCmd, List<TestFailureDetail> failures) {
        boolean isJsRunner = lowerCmd.contains("vitest") || lowerCmd.contains("jest")
                || lowerCmd.contains("node --test");
        if (!isJsRunner || lowerCmd.contains(" -t ") || lowerCmd.contains("--test-name-pattern")) {
            return "";
        }
        for (TestFailureDetail item : failures) {
            String name = item.testName();
            if (!name.isBlank() && !"verify".equals(name)) {
                return "缩小复测范围：可先用过滤参数仅复测失败用例（如 `-t \"" + name + "\"`），修通后再跑全量。";
            }
        }
        return "";
    }
}
