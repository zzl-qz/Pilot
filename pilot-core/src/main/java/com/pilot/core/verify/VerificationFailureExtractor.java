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

import com.pilot.kit.util.Copies;

/**
 * 构建与测试失败错误流结构化提取器：将 javac、tsc、Maven Surefire、Node、pytest、go test 与 cargo 等长输出
 * 收敛为带位置和归一化失败签名的紧凑摘要
 */
public final class VerificationFailureExtractor {

    private static final int MAX_ITEMS = 6; // 摘要最多保留的去重失败明细条数
    private static final String COMMAND_FAILURE_HEADER = "error: 命令未成功完成"; // 命令工具统一失败抬头（兜底提取时跳过）
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile("exit\\s+(-?\\d+)"); // 校验摘要中的退出码正则
    private static final Pattern PYTEST_FAILED_PATTERN = Pattern.compile(
            "(?m)^FAILED[ \\t]+([^\\s:]++(?:::\\S++)?)(?:[ \\t]+-[ \\t]+(.+))?$"); // pytest 失败用例行
    private static final Pattern GO_FAIL_PATTERN = Pattern.compile(
            "(?m)^---[ \\t]+FAIL:[ \\t]+(\\S+)[ \\t]+\\(([^)]+)\\)$"); // go test 失败用例行
    private static final Pattern SUREFIRE_ERROR_LINE = Pattern.compile(
            "(?m)^\\[ERROR\\][ \\t]+([A-Za-z0-9_$.#]+)(?::(\\d+))?[ \\t]*(?:»|->|:)?[ \\t]*(.+)$"); // Maven Surefire 错误行
    private static final Pattern MAVEN_COMMAND_MARKER = Pattern.compile(
            "(?i)(?:^|[\\s/\\\\\"'])mvnw?(?:\\.cmd|\\.bat)?\\b"); // 命令摘要中的 Maven 入口特征
    private static final Pattern MAVEN_OUTPUT_MARKER = Pattern.compile(
            "(?m)(?:^\\[(?:INFO|ERROR|WARNING)\\]\\s|surefire-reports|failsafe-reports|BUILD FAILURE|T E S T S)"); // 输出中的 Maven 特征
    private static final Set<String> MAVEN_BOILERPLATE_TOKENS = Set.of(
            "Failures", "Errors", "Tests", "To", "Re", "Re-run", "For", "Failed", "See", "BUILD", "COMPILATION",
            "After", "mvn", "Please", "There", "Total", "Finished", "Final"); // 需过滤的 Maven 样板行首词

    /** 单次失败输出的提取结果：包含命中适配器、去重后的明细、归一化签名与可读摘要 */
    public record FailureDigest(String adapter, List<TestFailureDetail> failures, String signature, String formatted) {

        public boolean hasDetails() {
            return !failures.isEmpty() && !formatted.isBlank();
        }
    }

    private VerificationFailureExtractor() {
    }

    /** 从检查摘要与原始输出提取失败明细（不限定 Surefire XML 时间起点） */
    public static FailureDigest extract(Path workspace, String checkSummary, String rawOutput) {
        return extract(workspace, checkSummary, rawOutput, null);
    }

    /** 从检查摘要解析退出码后提取结构化失败摘要；指定 notBefore 时跳过本轮之前的陈旧 Surefire XML */
    public static FailureDigest extract(Path workspace, String checkSummary, String rawOutput, Instant notBefore) {
        int exitCode = parseExitCode(checkSummary);
        if (exitCode == 0) {
            return new FailureDigest("", List.of(), "", "");
        }
        return extractInternal(workspace, checkSummary, rawOutput, exitCode, notBefore);
    }

    /** 已知非零退出码时直接提取失败明细（无 checkSummary 场景，不限定 XML 时间起点） */
    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode) {
        return extractForExitCode(workspace, rawOutput, exitCode, null);
    }

    /** 已知非零退出码与启动时间起点时提取结构化失败摘要 */
    public static FailureDigest extractForExitCode(Path workspace, String rawOutput, int exitCode, Instant notBefore) {
        return extractInternal(workspace, "", rawOutput, exitCode, notBefore);
    }

    /**
     * 对失败输出进行根因分类（端口/已运行服务冲突、环境依赖、编译语法、超时或真实代码回归）
     */
    public static TestFailureClassifier.Classification classify(String checkSummary, String rawOutput) {
        return TestFailureClassifier.classify("", checkSummary, rawOutput, List.of());
    }

    /** 核心提取流水线：先跑各语言控制台适配器，再按需兜底读新鲜 Surefire XML，最后去重截断并算归一化签名 */
    private static FailureDigest extractInternal(Path workspace, String checkSummary, String rawOutput, int exitCode,
            Instant notBefore) {
        if (exitCode == 0) {
            return new FailureDigest("", List.of(), "", "");
        }
        String text = Copies.text(rawOutput).replace("\r\n", "\n").replace('\r', '\n');
        List<TestFailureDetail> collected = new ArrayList<>();
        String adapter = "generic-compiler";

        // 1. 依次运行编译器与 Node 测试适配器，并补充 pytest / go test / rust / Surefire 控制台提取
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
            adapter = realCompiler.isEmpty() ? node.adapterName() : adapter;
        }

        collectRegexFailures(PYTEST_FAILED_PATTERN, text, "pytest", collected);
        collectRegexFailures(GO_FAIL_PATTERN, text, "go-test", collected);
        RustDiagnostics.collectTestPanics(text, collected, MAX_ITEMS * 2);
        collectSurefireConsoleFailures(checkSummary, text, collected);

        // 2. 控制台无明细且确认属于 Maven 调用时，再读取新鲜 Surefire XML
        if (collected.isEmpty() && workspace != null && shouldInspectMavenSurefire(checkSummary, text)
                && new MavenSurefireAdapter().canVerifyWorkspace(workspace)) {
            VerifyReport maven = new MavenSurefireAdapter().parseOutput(workspace, text, exitCode, notBefore);
            collected.addAll(filterRealDetails(maven.failures()));
            adapter = maven.adapterName();
        }

        // 3. 去重截断、提取兜底错误行并生成归一化签名与结构化摘要
        List<TestFailureDetail> deduped = deduplicate(collected, MAX_ITEMS);
        if (deduped.isEmpty()) {
            String fallbackLine = extractFirstErrorLine(text, exitCode);
            deduped = List.of(new TestFailureDetail("verify", "", "", 0, fallbackLine));
        }
        String signature = VerificationFailureFormatter.computeSignature(deduped);
        String formatted = VerificationFailureFormatter.formatDigest(adapter, exitCode, deduped, checkSummary, text);
        return new FailureDigest(adapter, deduped, signature, formatted);
    }

    // 仅在命令摘要明确为 Maven（或无摘要时输出包含 Maven 特征）时才扫描 Surefire XML，避免非 Java 报错串读旧报告
    private static boolean shouldInspectMavenSurefire(String checkSummary, String text) {
        if (checkSummary != null && !checkSummary.isBlank()) {
            return MAVEN_COMMAND_MARKER.matcher(checkSummary).find();
        }
        return MAVEN_OUTPUT_MARKER.matcher(text).find();
    }

    /** 剔除适配器补出的通用“进程退出码/无测试结果”占位项，只保留真实报错明细 */
    private static List<TestFailureDetail> filterRealDetails(List<TestFailureDetail> items) {
        return items.stream().filter(item -> {
            String msg = item.message().toLowerCase(Locale.ROOT);
            return !msg.startsWith("command exited with code") && !msg.startsWith("maven exited with code")
                    && !msg.startsWith("node test runner exited") && !msg.startsWith("node test suite exited")
                    && !msg.contains("no maven test results") && !msg.contains("no test results detected");
        }).toList();
    }

    /** 按给定正则抓取 pytest / go test 等单行失败用例，最多采集 2*MAX_ITEMS 条待后续去重 */
    private static void collectRegexFailures(Pattern pattern, String text, String suite,
            List<TestFailureDetail> target) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find() && target.size() < MAX_ITEMS * 2) {
            String test = Copies.trimmed(matcher.group(1));
            String msg = matcher.groupCount() >= 2 ? Copies.trimmed(matcher.group(2)) : "";
            target.add(new TestFailureDetail(suite, test, "", 0, msg.isEmpty() ? "Test failed" : msg));
        }
    }

    /** 提取控制台 [ERROR] 失败行：非 Maven 工具走通用提取，Maven 则过滤样板行并优先保留断言明细再补耗时标题行 */
    private static void collectSurefireConsoleFailures(String checkSummary, String text,
            List<TestFailureDetail> target) {
        String suite = detectToolSuite(checkSummary, text);
        if (!"maven".equals(suite)) {
            collectTaggedErrorLines(text, suite, target);
            return;
        }

        // Surefire 常把同一次失败打印两遍，先把只写耗时的标题和具体报错分开。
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
            if (VerificationFailureFormatter.isSurefireElapsedFailure(detail)) {
                headers.add(item);
            } else {
                details.add(item);
            }
        }

        // 同一个测试优先给出断言失败的原因，只有找不到详情时才补上标题。
        Set<String> coveredTargets = new LinkedHashSet<>();
        for (TestFailureDetail item : details) {
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            target.add(item);
            String covered = VerificationFailureFormatter.toMavenClassMethodTarget(item.testName());
            if (!covered.isEmpty()) {
                coveredTargets.add(covered);
            }
        }
        for (TestFailureDetail header : headers) {
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            String headerTarget = VerificationFailureFormatter.toMavenClassMethodTarget(header.testName());
            if (headerTarget.isEmpty() || !coveredTargets.contains(headerTarget)) {
                target.add(header);
            }
        }
    }

    /** 非 Maven 工具链输出带 `[ERROR]` 前缀时，把正文收集为对应工具栈的失败条目 */
    private static void collectTaggedErrorLines(String text, String suite, List<TestFailureDetail> target) {
        for (String raw : text.lines().toList()) {
            // 达到单次采集上限立即停扫，避免超长日志无限堆积
            if (target.size() >= MAX_ITEMS * 2) {
                break;
            }
            String trimmed = raw.strip();
            if (!trimmed.startsWith("[ERROR]")) {
                continue;
            }

            // 剥掉 [ERROR] 前缀，保留有内容的错误正文
            String body = trimmed.substring("[ERROR]".length()).strip();
            if (!body.isEmpty()) {
                target.add(new TestFailureDetail(suite, "", "", 0, body));
            }
        }
    }

    /**
     * 按命令摘要与输出特征识别工具栈名，避免对非 Maven 生态硬编码输出 maven 标签
     */
    static String detectToolSuite(String checkSummary, String text) {
        // 先从命令摘要里直接认可执行文件名，命中就不必猜输出日志
        String fromCommand = detectToolFromCommand(checkSummary);
        if (!fromCommand.isEmpty()) {
            return fromCommand;
        }

        // 无命令摘要或没认出时，按输出特有报错关键字顺位反推工具栈
        String lower = Copies.text(text).toLowerCase(Locale.ROOT);
        if (VerificationFailureFormatter.containsAny(lower, List.of("pnpm install", "err_pnpm_", "pnpm-lock"))) {
            return "pnpm";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("npm err!", "npm error"))) {
            return "npm";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("yarn run", "yarnpkg"))) {
            return "yarn";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("pytest", "short test summary info"))) {
            return "pytest";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("cargo", "error[e"))) {
            return "cargo";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("> task :", "gradle"))) {
            return "gradle";
        }
        if (VerificationFailureFormatter.containsAny(lower, List.of("maven-surefire-plugin", "maven-compiler-plugin",
                "surefire-reports", "failsafe-reports", "build failure", "<<< failure!", "<<< error!",
                "[info] --- "))) {
            return "maven";
        }
        return "command";
    }

    /** 拆分命令摘要里的可执行 token 识别工具名；遇到 `uv run pytest` 等复合命令时优先认 pytest */
    private static String detectToolFromCommand(String checkSummary) {
        if (checkSummary == null || checkSummary.isBlank()) {
            return "";
        }

        // 截掉末尾 `→ exit N` 结果段，只看前面真正执行的命令部分
        int arrow = checkSummary.indexOf('→');
        String cmd = (arrow >= 0 ? checkSummary.substring(0, arrow) : checkSummary).strip().toLowerCase(Locale.ROOT);
        if (cmd.isEmpty()) {
            return "";
        }

        // 扫描命令各词：pytest 优先级最高，否则取最先命中的外层工具名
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

    /** 把去掉路径和扩展名后的命令叶名映射为统一工具栈标识 */
    private static String mapToolLeaf(String leaf) {
        // 统一将包装脚本（mvnw/gradlew）与多版本 Python 归并到规范工具名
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

    /** 去掉引号、目录路径和 Windows 可执行后缀（.exe/.cmd/.bat），只留裸命令名 */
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

    /** 过滤 Maven 末尾的 Help/Re-run/Total 等固定样板行，避免它们挤占真实报错名额 */
    private static boolean isMavenBoilerplateLine(String token, String detail) {
        if (token.isEmpty() || detail.isEmpty() || MAVEN_BOILERPLATE_TOKENS.contains(token) || token.startsWith("[Help")
                || token.startsWith("->")) {
            return true;
        }
        String lowerDetail = detail.toLowerCase(Locale.ROOT);
        return lowerDetail.startsWith("-run maven") || lowerDetail.startsWith("for the individual test results")
                || lowerDetail.startsWith("dump files") || lowerDetail.startsWith("to execute goal");
    }

    /** 安全解析非负行号，为空或溢出时回退 0 */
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

    /** 按单行摘要保序去重，并截断到最多 limit 条 */
    private static List<TestFailureDetail> deduplicate(List<TestFailureDetail> items, int limit) {
        Set<String> seen = new LinkedHashSet<>();
        List<TestFailureDetail> unique = new ArrayList<>();
        for (TestFailureDetail item : items) {
            String summary = item.formatSummary();
            if (summary.isBlank() || !seen.add(summary)) continue;
            unique.add(item);
            if (unique.size() >= limit) break;
        }
        return List.copyOf(unique);
    }

    /** 各适配器都没抓到结构化明细时，扫描日志抽出第一条带错误关键字的有效行作兜底 */
    private static String extractFirstErrorLine(String text, int exitCode) {
        for (String line : text.lines().toList()) {
            String trimmed = line.strip();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            // run_command 的统一失败抬头对所有失败都相同，拿它兜底会让不同错误共享同一签名
            if (lower.startsWith(COMMAND_FAILURE_HEADER)) {
                continue;
            }
            if (!trimmed.isEmpty() && (lower.contains("error") || lower.contains("exception")
                    || lower.contains("failed") || lower.contains("assertion")
                    || VerificationFailureFormatter.hasSigkillOrOomMarker(lower))) {
                return trimmed.length() > 220 ? trimmed.substring(0, 220) + "…" : trimmed;
            }
        }
        return "命令退出码 " + exitCode;
    }

    /** 从检查摘要中提取最后一个 `exit N` 退出码，溢出时按非零失败（1）兜底 */
    private static int parseExitCode(String checkSummary) {
        if (checkSummary == null || checkSummary.isBlank()) {
            return 0;
        }

        // 一条摘要里可能嵌套子命令退出码，循环取最后一个匹配作为最终退出码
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
