package com.pilot.core.tool.command;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.util.SecretScrubber;
import com.pilot.core.verify.TestFailureClassifier;

/**
 * 构建/测试失败高信号摘要提取器：当 {@code mvn test}、{@code npm test}、{@code pytest}、{@code cargo test}、
 * {@code go test} 等命令失败时，在线性扫描全量或尾部日志后提取精确失败用例、断言与编译错误行，
 * 附在命令输出底部，避免模型再花多轮去翻长日志。
 */
final class BuildTestFailureDigest {
    static final String HEADER = "[失败摘要]";
    private static final int MAX_ITEMS = 24;
    private static final int MAX_ERRORS_PER_CLASS = 3;
    private static final int MAX_LINE_CHARS = 480;
    private static final int MAX_DIGEST_CHARS = 3_600;
    private static final int MAX_LOG_WINDOW_CHARS = 65_536;

    enum Kind {
        NONE, MAVEN, JS, PYTEST, CARGO, GO
    }

    private static final Set<String> MAVEN_GOALS =
        Set.of("test", "verify", "compile", "test-compile", "package", "install", "check", "build", "integration-test");
    private static final Set<String> JS_DIRECT_TOOLS = Set.of("vitest", "jest", "mocha", "tsc", "playwright", "tsx");
    private static final Set<String> CARGO_SUBCOMMANDS = Set.of("test", "check", "build", "clippy");
    private static final Set<String> GO_SUBCOMMANDS = Set.of("test", "build", "vet");
    private static final Set<String> PYTHON_WRAPPER_TOOLS = Set.of("uv", "poetry", "pipenv", "pdm");
    private static final Set<String> PYTHON_WRAPPER_VALUED_FLAGS = Set.of("--with", "--without", "--python", "-p",
        "--directory", "--project", "-c", "--group", "--extra", "--env-file");

    private BuildTestFailureDigest() {
    }

    /** 命令是否属于需要生成结构化失败摘要的构建或测试命令。 */
    static boolean supportsCommand(String command) {
        return detectKind(command) != Kind.NONE;
    }

    /** 识别构建/测试生态类型；串联或带环境变量前缀的命令按全部命令段线性检测。 */
    static Kind detectKind(String command) {
        if (command == null || command.isBlank()) {
            return Kind.NONE;
        }
        CommandChain.Parsed parsed = CommandChain.parse(command.strip());
        if (parsed.error() == null && !parsed.segments().isEmpty()) {
            for (CommandChain.Segment segment : parsed.segments()) {
                Kind kind = detectSegmentKind(segment.tokens());
                if (kind != Kind.NONE) {
                    return kind;
                }
            }
            return Kind.NONE;
        }
        return detectSegmentKind(List.of(command.strip().split("\\s+")));
    }

    /** 从失败命令输出提取结构化失败摘要与确定性环境约束标签；退出码为 0 或无有效失败特征时返回空串。 */
    static String format(String command, Integer exitCode, String output) {
        if (exitCode == null || exitCode == 0 || output == null || output.isBlank()) {
            return "";
        }
        String cleanOutput = stripAnsi(output);
        String constraintBlock = TestFailureClassifier.detectEnvironmentConstraint(cleanOutput)
            .map(constraint -> "\n" + constraint.formatBlock()).orElse("");
        Kind kind = detectKind(command);
        List<String> items = kind == Kind.NONE ? List.of() : extractItems(kind, cleanOutput);
        if (items.isEmpty() && constraintBlock.isEmpty()) {
            return "";
        }
        int maxSummaryChars = Math.max(0, MAX_DIGEST_CHARS - constraintBlock.length());
        StringBuilder out = new StringBuilder();
        if (!items.isEmpty() && maxSummaryChars > HEADER.length() + 1) {
            out.append('\n').append(HEADER);
            for (String item : items) {
                String safe = SecretScrubber.scrub(trimLine(item));
                if (out.length() + safe.length() + 3 > maxSummaryChars) {
                    break;
                }
                out.append("\n- ").append(safe);
            }
        }
        return out.append(constraintBlock).toString();
    }

    /** 为托管命令任务的失败日志提取结构化摘要与环境约束标签（非 0 退出时读取日志尾部）。 */
    static String formatForTask(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || CommandToolSupport.running(task) || task.exitCode() == null
            || task.exitCode() == 0) {
            return "";
        }
        String session = ownerSessionId == null ? task.sessionId() : ownerSessionId;
        long total = tasks.logLength(session, task.taskId());
        if (total <= 0L) {
            return "";
        }
        long offset = Math.max(0L, total - MAX_LOG_WINDOW_CHARS);
        CommandTaskManager.LogChunk chunk = tasks.logs(session, task.taskId(), offset, MAX_LOG_WINDOW_CHARS + 256);
        return chunk == null || chunk.text() == null || chunk.text().isBlank() ? ""
            : format(task.command(), task.exitCode(), chunk.text());
    }

    private static Kind detectSegmentKind(List<String> rawTokens) {
        if (rawTokens == null || rawTokens.isEmpty()) {
            return Kind.NONE;
        }
        List<String> tokens = unwrapEffectiveTokens(rawTokens);
        if (tokens.isEmpty()) {
            return Kind.NONE;
        }
        String exec = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (isPythonExecutable(exec)) {
            return isPythonTestModule(tokens) ? Kind.PYTEST : Kind.NONE;
        }
        if (PYTHON_WRAPPER_TOOLS.contains(exec)) {
            return isWrappedPytestCommand(tokens) ? Kind.PYTEST : Kind.NONE;
        }
        return switch (exec) {
            case "mvn", "mvnw", "gradle", "gradlew" -> hasAnyToken(tokens, MAVEN_GOALS) ? Kind.MAVEN : Kind.NONE;
            case "vitest", "jest", "mocha", "tsc", "playwright" -> Kind.JS;
            case "npm", "pnpm", "yarn", "bun", "npx", "tsx" -> isJsTestOrBuild(tokens) ? Kind.JS : Kind.NONE;
            case "node" -> isNodeTestOrGateScript(tokens) ? Kind.JS : Kind.NONE;
            case "pytest" -> Kind.PYTEST;
            case "cargo" -> hasAnyToken(tokens, CARGO_SUBCOMMANDS) ? Kind.CARGO : Kind.NONE;
            case "go" -> hasAnyToken(tokens, GO_SUBCOMMANDS) ? Kind.GO : Kind.NONE;
            default -> Kind.NONE;
        };
    }

    private static boolean isPythonExecutable(String exec) {
        return "python".equals(exec) || "python3".equals(exec) || "py".equals(exec) || exec.startsWith("python3.");
    }

    private static boolean isWrappedPytestCommand(List<String> tokens) {
        int runIdx = -1;
        for (int i = 1; i < tokens.size(); i++) {
            if ("run".equalsIgnoreCase(tokens.get(i))) {
                runIdx = i;
                break;
            }
        }
        if (runIdx < 0 || runIdx + 1 >= tokens.size()) {
            return false;
        }
        for (int i = runIdx + 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--".equals(token)) {
                continue;
            }
            if (PYTHON_WRAPPER_VALUED_FLAGS.contains(token.toLowerCase(Locale.ROOT))) {
                i++;
                continue;
            }
            if (token.startsWith("-")) {
                continue;
            }
            String leaf = CommandPolicy.leaf(token);
            if ("pytest".equals(leaf)) {
                return true;
            }
            return isPythonExecutable(leaf) && isPythonTestModule(tokens.subList(i, tokens.size()));
        }
        return false;
    }

    private static List<String> unwrapEffectiveTokens(List<String> rawTokens) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(rawTokens);
        List<String> stripped = prefix.error() == null && !prefix.tokens().isEmpty() ? prefix.tokens() : rawTokens;
        return CommandPolicy.unwrapWrappers(stripped).tokens();
    }

    private static boolean hasAnyToken(List<String> tokens, Set<String> targets) {
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            int colon = lower.lastIndexOf(':');
            if (targets.contains(lower) || (colon >= 0 && targets.contains(lower.substring(colon + 1)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJsTestOrBuild(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (!lower.startsWith("-") && (lower.equals("test") || lower.startsWith("test:")
                || lower.startsWith("test-") || lower.equals("build") || lower.equals("typecheck")
                || lower.equals("check") || JS_DIRECT_TOOLS.contains(lower) || isJsScriptTarget(lower))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNodeTestOrGateScript(List<String> tokens) {
        return tokens.contains("--test") || tokens.stream().skip(1).map(t -> t.toLowerCase(Locale.ROOT))
            .anyMatch(lower -> !lower.startsWith("-") && isJsScriptTarget(lower));
    }

    private static boolean isJsScriptTarget(String lower) {
        boolean isScript = lower.endsWith(".mjs") || lower.endsWith(".cjs") || lower.endsWith(".js")
            || lower.endsWith(".ts") || lower.endsWith(".tsx");
        return isScript && (lower.contains(".test.") || lower.contains(".spec.") || lower.contains("smoke")
            || lower.contains("verify") || lower.contains("quality-gate") || lower.contains("e2e"));
    }

    private static boolean isPythonTestModule(List<String> tokens) {
        for (int i = 1; i < tokens.size() - 1; i++) {
            if ("-m".equals(tokens.get(i))) {
                String mod = tokens.get(i + 1).toLowerCase(Locale.ROOT);
                return "pytest".equals(mod) || "unittest".equals(mod);
            }
        }
        return false;
    }

    private static List<String> extractItems(Kind kind, String cleanOutput) {
        List<String> lines = splitLines(cleanOutput);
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

    private static void extractMaven(List<String> lines, Set<String> items) {
        // 三级优先级线性收集，绝不在扫到底部 Failures:/Errors:/Tests run: 汇总前因超条数提前中断，
        // 避免大量同类 @TempDir 清理 IOException 把真实断言失败与模块汇总挤出摘要。
        Set<String> critical = new LinkedHashSet<>();
        List<String> errors = new ArrayList<>();
        Set<String> inline = new LinkedHashSet<>();
        int summaryKind = 0; // 0=none, 1=Failures, 2=Errors
        int followDetails = 0;
        for (String raw : lines) {
            String trimmed = raw.strip();
            String body = stripMavenPrefix(trimmed);
            if (trimmed.isEmpty() || trimmed.startsWith("[INFO]")) {
                summaryKind = 0;
                followDetails = 0;
                if (isMavenReactorFailureLine(trimmed)) {
                    critical.add(trimmed.substring("[INFO]".length()).strip());
                }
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
            if (followDetails > 0) {
                if (isJavaDetailLine(body)) {
                    (summaryKind == 0 && !critical.isEmpty() && isJavaSymbolDetail(body) ? critical : inline).add(body);
                    followDetails--;
                } else {
                    followDetails = 0;
                }
            }
        }
        appendBounded(items, critical);
        appendPerClassCapped(items, errors);
        appendBounded(items, inline);
    }

    private static void appendBounded(Set<String> target, Iterable<String> source) {
        for (String entry : source) {
            if (target.size() >= MAX_ITEMS) {
                return;
            }
            target.add(entry);
        }
    }

    /** 同一测试类下同类错误最多保留 3 条并折叠计数，防止单类批量清理异常挤掉其他类真实失败。 */
    private static void appendPerClassCapped(Set<String> target, List<String> errors) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> omitted = new LinkedHashMap<>();
        for (String entry : errors) {
            String key = mavenErrorClassKey(entry);
            int seen = counts.merge(key, 1, Integer::sum);
            if (seen <= MAX_ERRORS_PER_CLASS) {
                if (target.size() < MAX_ITEMS) {
                    target.add(entry);
                }
            } else {
                omitted.merge(key, 1, Integer::sum);
            }
        }
        for (var pair : omitted.entrySet()) {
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
            boolean indented = !raw.isEmpty() && Character.isWhitespace(raw.charAt(0));
            if (isGoCompilerOrTestLine(trimmed)) {
                if (!indented) {
                    items.add(trimmed);
                } else if (inFailedTest && testDetailRemaining > 0) {
                    items.add(trimmed);
                    testDetailRemaining--;
                }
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

    /** 线性去除 ANSI 转义序列（O(n) 时间，无正则回溯）。 */
    static String stripAnsi(String text) {
        if (text == null || text.indexOf('\u001B') < 0) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\u001B' && i + 1 < len && text.charAt(i + 1) == '[') {
                i += 2;
                while (i < len) {
                    char code = text.charAt(i);
                    if (code >= '@' && code <= '~') {
                        break;
                    }
                    i++;
                }
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int len = text.length();
        int start = 0;
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '\r') {
                lines.add(text.substring(start, i));
                if (ch == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        if (start < len) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static String trimLine(String line) {
        String single = line.strip();
        return single.length() <= MAX_LINE_CHARS ? single : single.substring(0, MAX_LINE_CHARS - 1) + "…";
    }
}
