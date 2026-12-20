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
    private static final int SIGNATURE_MSG_MAX_CHARS = 120;
    private static final double SLOW_TEST_WARN_SECONDS = 15.0;
    private static final int EXIT_SIGKILL_POSIX = 137;
    private static final int EXIT_SIGKILL_NEGATIVE = -9;
    private static final String COMMAND_FAILURE_HEADER = "error: 命令未成功完成";
    private static final List<String> SIGKILL_OOM_MARKERS =
        List.of("killed: 9", "fatal error: reached heap limit", "javascript heap out of memory", "outofmemoryerror");
    private static final String SIGKILL_OOM_HINT =
        "进程被系统 SIGKILL/OOM 终止（常见于内存溢出或将大型 DOM/循环引用对象直接传入断言序列化），请先定位导致内存暴涨的用例或断言写法（如避免对大型对象直接 assert.equal），切勿盲目重复执行。";
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile("exit\\s+(-?\\d+)");
    private static final Pattern PYTEST_FAILED_PATTERN =
        Pattern.compile("(?m)^FAILED[ \\t]+([^\\s:]++(?:::\\S++)?)(?:[ \\t]+-[ \\t]+(.+))?$");
    private static final Pattern GO_FAIL_PATTERN =
        Pattern.compile("(?m)^---[ \\t]+FAIL:[ \\t]+(\\S+)[ \\t]+\\(([^)]+)\\)$");
    private static final Pattern SUREFIRE_ERROR_LINE =
        Pattern.compile("(?m)^\\[ERROR\\][ \\t]+([A-Za-z0-9_$.#]+)(?::(\\d+))?[ \\t]*(?:»|->|:)?[ \\t]*(.+)$");
    private static final Pattern MAVEN_COMMAND_MARKER =
        Pattern.compile("(?i)(?:^|[\\s/\\\\\"'])mvnw?(?:\\.cmd|\\.bat)?\\b");
    private static final Pattern MAVEN_OUTPUT_MARKER = Pattern
        .compile("(?m)(?:^\\[(?:INFO|ERROR|WARNING)\\]\\s|surefire-reports|failsafe-reports|BUILD FAILURE|T E S T S)");
    private static final Set<String> MAVEN_BOILERPLATE_TOKENS =
        Set.of("Failures", "Errors", "Tests", "To", "Re", "Re-run", "For", "Failed", "See", "BUILD", "COMPILATION",
            "After", "mvn", "Please", "There", "Total", "Finished", "Final");
    private static final Pattern SUREFIRE_ELAPSED_FAILURE =
        Pattern.compile("Time elapsed:\\s*([0-9]+(?:\\.[0-9]+)?)\\s*s\\s*<<<\\s*(?:FAILURE|ERROR)!");
    private static final Pattern TIMEOUT_MARKER = Pattern.compile(
        "(?i)(?:exceeded timeout of|timed out|timeoutexception|wait timeout|awaitility|interruptedexception|deadline exceeded)");
    private static final Pattern NULL_POLL_MISMATCH = Pattern.compile("expected:\\s*<[^>\n]+>\\s*but was:\\s*<null>");
    private static final Pattern EXPECTED_BUT_WAS =
        Pattern.compile("(?i)expected:\\s*<[^>\n]+>\\s*but was:\\s*<[^>\n]+>");
    private static final List<String> SYNC_FAILURE_MARKERS = List.of("assertionfailederror", "assertionerror",
        "comparisonfailure", "nullpointerexception", "illegalargumentexception", "illegalstateexception", "httpstatus");
    private static final Pattern DYNAMIC_UUID =
        Pattern.compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern DYNAMIC_IDS = Pattern.compile("\\b(?:run|ses|call|cmd)_[A-Za-z0-9_-]+\\b");
    private static final Pattern ISO_TIMESTAMP =
        Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?");
    private static final Pattern OBJECT_HASH = Pattern.compile("@[0-9a-fA-F]{4,}");
    private static final Pattern DURATION_TOKEN = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\s*(?:ms|s|sec|seconds)\\b");
    private static final Pattern LINE_SUFFIX = Pattern.compile(":\\d+\\b");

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
        return extractInternal(workspace, checkSummary, rawOutput, exitCode, notBefore);
    }

    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode) {
        return extractForExitCode(workspace, rawOutput, exitCode, null);
    }

    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode, Instant notBefore) {
        return extractInternal(workspace, "", rawOutput, exitCode, notBefore);
    }

    /** 对失败输出进行根因分类（端口/已运行服务冲突、环境依赖、编译语法、超时或真实代码回归）。 */
    public static TestFailureClassifier.Classification classify(String checkSummary, String rawOutput) {
        return TestFailureClassifier.classify("", checkSummary, rawOutput, List.of());
    }

    private static FailureDigest extractInternal(Path workspace, String checkSummary, String rawOutput, int exitCode,
        Instant notBefore) {
        if (exitCode == 0) {
            return new FailureDigest("", List.of(), "", "");
        }
        String text = Copies.text(rawOutput).replace("\r\n", "\n").replace('\r', '\n');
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
        RustDiagnostics.collectTestPanics(text, collected, MAX_ITEMS * 2);
        collectSurefireConsoleFailures(checkSummary, text, collected);

        if (collected.isEmpty() && workspace != null && shouldInspectMavenSurefire(checkSummary, text)
            && new MavenSurefireAdapter().canVerifyWorkspace(workspace)) {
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
        String formatted = formatDigest(adapter, exitCode, deduped, checkSummary, text);
        return new FailureDigest(adapter, deduped, signature, formatted);
    }

    /** 仅在命令摘要明确为 Maven（或无摘要时输出包含 Maven 特征）时才扫描 Surefire XML，避免前端/脚本报错串台旧 Java 测试报告。 */
    private static boolean shouldInspectMavenSurefire(String checkSummary, String text) {
        if (checkSummary != null && !checkSummary.isBlank()) {
            return MAVEN_COMMAND_MARKER.matcher(checkSummary).find();
        }
        return MAVEN_OUTPUT_MARKER.matcher(text).find();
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

    private static void collectSurefireConsoleFailures(String checkSummary, String text,
        List<TestFailureDetail> target) {
        String suite = detectToolSuite(checkSummary, text);
        if (!"maven".equals(suite)) {
            collectTaggedErrorLines(text, suite, target);
            return;
        }
        Matcher matcher = SUREFIRE_ERROR_LINE.matcher(text);
        List<TestFailureDetail> details = new ArrayList<>();
        List<TestFailureDetail> headers = new ArrayList<>();
        while (matcher.find() && details.size() + headers.size() < MAX_ITEMS * 4) {
            String token = Copies.trimmed(matcher.group(1));
            String detail = Copies.trimmed(matcher.group(3));
            if (isMavenBoilerplateLine(token, detail)) {
                continue;
            }
            int line = parsePositiveLine(matcher.group(2));
            TestFailureDetail item = new TestFailureDetail("maven", token, "", line, detail);
            if (SUREFIRE_ELAPSED_FAILURE.matcher(detail).find()) {
                headers.add(item);
            } else {
                details.add(item);
            }
        }
        Set<String> coveredTargets = new LinkedHashSet<>();
        for (TestFailureDetail item : details) {
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            target.add(item);
            String covered = toMavenClassMethodTarget(item.testName());
            if (!covered.isEmpty()) {
                coveredTargets.add(covered);
            }
        }
        for (TestFailureDetail header : headers) {
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            String headerTarget = toMavenClassMethodTarget(header.testName());
            if (headerTarget.isEmpty() || !coveredTargets.contains(headerTarget)) {
                target.add(header);
            }
        }
    }

    private static void collectTaggedErrorLines(String text, String suite, List<TestFailureDetail> target) {
        for (String raw : text.lines().toList()) {
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            String trimmed = raw.strip();
            if (!trimmed.startsWith("[ERROR]")) {
                continue;
            }
            String body = trimmed.substring("[ERROR]".length()).strip();
            if (!body.isEmpty()) {
                target.add(new TestFailureDetail(suite, "", "", 0, body));
            }
        }
    }

    /** 按命令摘要与输出特征识别工具栈名，绝不对非 Maven 生态硬编码输出 maven#...。 */
    static String detectToolSuite(String checkSummary, String text) {
        String fromCommand = detectToolFromCommand(checkSummary);
        if (!fromCommand.isEmpty()) {
            return fromCommand;
        }
        String lower = Copies.text(text).toLowerCase(Locale.ROOT);
        if (containsAny(lower, List.of("pnpm install", "err_pnpm_", "pnpm-lock"))) {
            return "pnpm";
        }
        if (containsAny(lower, List.of("npm err!", "npm error"))) {
            return "npm";
        }
        if (containsAny(lower, List.of("yarn run", "yarnpkg"))) {
            return "yarn";
        }
        if (containsAny(lower, List.of("pytest", "short test summary info"))) {
            return "pytest";
        }
        if (containsAny(lower, List.of("cargo", "error[e"))) {
            return "cargo";
        }
        if (containsAny(lower, List.of("> task :", "gradle"))) {
            return "gradle";
        }
        if (containsAny(lower, List.of("maven-surefire-plugin", "maven-compiler-plugin", "surefire-reports",
            "failsafe-reports", "build failure", "<<< failure!", "<<< error!", "[info] --- "))) {
            return "maven";
        }
        return "command";
    }

    private static boolean containsAny(String haystack, List<String> markers) {
        for (String marker : markers) {
            if (haystack.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String detectToolFromCommand(String checkSummary) {
        if (checkSummary == null || checkSummary.isBlank()) {
            return "";
        }
        int arrow = checkSummary.indexOf('→');
        String cmd = (arrow >= 0 ? checkSummary.substring(0, arrow) : checkSummary).strip().toLowerCase(Locale.ROOT);
        if (cmd.isEmpty()) {
            return "";
        }
        String found = "";
        for (String raw : cmd.split("\\s+")) {
            String leaf = stripPathAndExe(raw);
            if ("pytest".equals(leaf)) {
                return "pytest";
            }
            if (found.isEmpty()) {
                found = mapToolLeaf(leaf);
            }
        }
        return found;
    }

    private static String mapToolLeaf(String leaf) {
        return switch (leaf) {
            case "mvn", "mvnw" -> "maven";
            case "gradle", "gradlew" -> "gradle";
            case "pnpm" -> "pnpm";
            case "npm", "npx" -> "npm";
            case "yarn" -> "yarn";
            case "bun" -> "bun";
            case "biome" -> "biome";
            case "tsc" -> "tsc";
            case "vitest" -> "vitest";
            case "jest" -> "jest";
            case "python", "python3", "uv", "poetry", "pip", "pip3" -> "python";
            case "cargo" -> "cargo";
            case "go" -> "go";
            default -> leaf.startsWith("python3.") ? "python" : "";
        };
    }

    private static String stripPathAndExe(String token) {
        String clean = token.replace("\"", "").replace("'", "").replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        String leaf = slash >= 0 && slash + 1 < clean.length() ? clean.substring(slash + 1) : clean;
        for (String ext : List.of(".exe", ".cmd", ".bat")) {
            if (leaf.endsWith(ext) && leaf.length() > ext.length()) {
                return leaf.substring(0, leaf.length() - ext.length());
            }
        }
        return leaf;
    }

    private static boolean isMavenBoilerplateLine(String token, String detail) {
        if (token.isEmpty() || detail.isEmpty() || MAVEN_BOILERPLATE_TOKENS.contains(token) || token.startsWith("[Help")
            || token.startsWith("->")) {
            return true;
        }
        String lowerDetail = detail.toLowerCase(Locale.ROOT);
        return lowerDetail.startsWith("-run maven") || lowerDetail.startsWith("for the individual test results")
            || lowerDetail.startsWith("dump files") || lowerDetail.startsWith("to execute goal");
    }

    private static int parsePositiveLine(String rawLine) {
        if (rawLine == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(rawLine));
        } catch (NumberFormatException ignored) {
            return 0;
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
            // run_command 的统一失败抬头对所有失败都相同，拿它兜底会让不同错误共享同一签名
            if (lower.startsWith(COMMAND_FAILURE_HEADER)) {
                continue;
            }
            if (!trimmed.isEmpty() && (lower.contains("error") || lower.contains("exception")
                || lower.contains("failed") || lower.contains("assertion") || hasSigkillOrOomMarker(lower))) {
                return trimmed.length() > 220 ? trimmed.substring(0, 220) + "…" : trimmed;
            }
        }
        return "命令退出码 " + exitCode;
    }

    private static String computeSignature(List<TestFailureDetail> failures) {
        StringBuilder raw = new StringBuilder();
        for (TestFailureDetail item : failures) {
            raw.append(normalizeForSignature(item)).append('\n');
        }
        return Sha256.hex(raw.toString()).substring(0, 12);
    }

    /** 归一化失败签名：剥离行号、路径分隔符差异、随机 ID、耗时与事件转储，避免编辑漂移或重跑时间差伪造「新错误」。 */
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
        msg = msg.replaceAll("\\s+", " ").strip();
        if (msg.length() > SIGNATURE_MSG_MAX_CHARS) {
            msg = msg.substring(0, SIGNATURE_MSG_MAX_CHARS);
        }
        return file + '|' + test + '|' + msg;
    }

    private static String formatDigest(String adapter, int exitCode, List<TestFailureDetail> failures,
        String checkSummary, String rawOutput) {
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
        if (hasSigkillOrOomSignal(exitCode, rawOutput)) {
            out.append("SIGKILL/OOM 信号：").append(SIGKILL_OOM_HINT).append('\n');
        }
        if (hasTimeoutOrNullPollSignal(rawOutput)) {
            out.append("超时/空等信号：检测到慢测或等待返回 null，请先排查预期事件为何未触发或重试退避是否超出等待窗口，勿盲目调大超时。\n");
        }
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

    private static boolean hasSigkillOrOomSignal(int exitCode, String text) {
        if (exitCode == EXIT_SIGKILL_POSIX || exitCode == EXIT_SIGKILL_NEGATIVE) {
            return true;
        }
        if (text == null || text.isBlank()) {
            return false;
        }
        return hasSigkillOrOomMarker(text.toLowerCase(Locale.ROOT));
    }

    private static boolean hasSigkillOrOomMarker(String lower) {
        return containsAny(lower, SIGKILL_OOM_MARKERS) || containsStandaloneToken(lower, "sigkill");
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
        boolean isJsRunner =
            lowerCmd.contains("vitest") || lowerCmd.contains("jest") || lowerCmd.contains("node --test");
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

    private static String toMavenClassMethodTarget(String testName) {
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
