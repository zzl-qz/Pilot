package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.tool.code.LocalCodeCheckerProcess.ProcessOutcome;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 本机已安装的跨语言代码检查入口（Maven/Gradle/TypeScript/JavaScript/Go/Python/Rust）
 */
public class LocalCodeChecker {

    private static final Pattern OUTLINE = Pattern.compile(
            "^\\s*(?:public\\s+|private\\s+|protected\\s+)?(?:class|interface|enum|func|function|def|type)\\s+(\\w+)"); // 轻量符号大纲提取正则
    private static final int MAX_LINES = 50; // 文本摘要与符号大纲最多返回行数
    private static final int MAX_STRUCTURED_ENTRIES = 200; // 结构化诊断最多保留条目数
    private static final int OTHER_FILE_PREVIEW = 10; // 同项目其他文件诊断预览条数上限

    private final Path workspace; // 规范化后的工作区根目录
    private final Path realWorkspace; // 展开符号链接后的工作区真实根目录
    private final BiFunction<Path, List<String>, String> runner; // 子进程执行函数（单测可注入桩实现）
    private final boolean customRunner; // 是否使用外部注入的自定义执行器
    private final LocalCodeCheckerTypeScript typeScript; // TypeScript 检查计划与内联熔断器
    private final LocalCodeCheckerPlanResolver planResolver; // 跨语言检查计划路由器
    private final LocalCodeCheckerParser parser; // 诊断输出解析与路径规范化器

    /** 构造本地检查器：解析工作区真实路径（兼容软链），组装子进程执行器、TS 熔断、计划路由与输出解析 */
    public LocalCodeChecker(Path workspace, Predicate<String> installed,
            BiFunction<Path, List<String>, String> runner) {
        // 先算好原始工作区和展开软链后的真实路径，后面做诊断路径归属比对要同时认这两套前缀
        Checks.isNotNull(workspace, "工作区目录不能为空");
        this.workspace = workspace.toAbsolutePath().normalize();
        Path real = RealPaths.directory(this.workspace);
        this.realWorkspace = real == null ? this.workspace : real;

        // 外部没传 runner 时走默认子进程执行；传入自定义 runner 时保留原样方便单测桩校验
        Predicate<String> effectiveInstalled = installed == null ? name -> false : installed;
        this.customRunner = runner != null;
        this.runner = runner == null
                ? (dir, cmd) -> LocalCodeCheckerProcess.runProcess(
                        dir, cmd, LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS)
                : runner;
        this.typeScript = new LocalCodeCheckerTypeScript(this.workspace, effectiveInstalled, this.customRunner);
        this.planResolver = new LocalCodeCheckerPlanResolver(
                this.workspace, effectiveInstalled, this.customRunner, this.typeScript);
        this.parser = new LocalCodeCheckerParser(this.workspace, this.realWorkspace);
    }

    public static LocalCodeChecker installed(Path workspace) {
        return new LocalCodeChecker(workspace, LocalCodeCheckerProcess::onPath, null);
    }

    public boolean available() {
        return planResolver.resolvePlan(null) != null;
    }

    public String diagnose(String relative) {
        return diagnoseStructured(relative).rawSummary();
    }

    /**
     * 执行工作区或指定文件的本地检查，返回结构化诊断明细与耗时，供编辑器波浪线与 Problems 面板消费
     */
    public StructuredResult diagnoseStructured(String relative) {
        long startedNanos = System.nanoTime();
        boolean hasRelative = relative != null && !relative.isBlank();
        Path target = hasRelative ? parser.resolveWithinWorkspace(relative) : null;
        if (hasRelative && target == null) {
            return new StructuredResult(List.of(), "", false, false, -1, elapsedMillis(startedNanos),
                    "ERROR: 路径超出工作区范围: " + relative);
        }
        CheckPlan plan = planResolver.resolvePlan(target);
        if (plan == null) {
            return new StructuredResult(List.of(), "", false, false, 0, elapsedMillis(startedNanos),
                    "ERROR: 没有可用的代码检查器");
        }

        // 1. 执行本地检查子进程并处理超时或空输出场景
        ProcessOutcome outcome = executePlan(plan);
        long durationMs = elapsedMillis(startedNanos);
        if (outcome.isTimedOut()) {
            return new StructuredResult(List.of(), plan.getLabel(), true, true, outcome.getExitCode(), durationMs,
                    "ERROR: 代码检查超时（" + plan.getLabel() + " 已中止，可传入更具体的子模块或文件路径）");
        }
        String output = outcome.getOutput();
        if (output == null || output.isBlank()) {
            String summary = outcome.getExitCode() == 0 ? ""
                    : "ERROR: " + plan.getLabel() + " 检查失败（退出码 " + outcome.getExitCode() + "）";
            return new StructuredResult(List.of(), plan.getLabel(), true, false, outcome.getExitCode(), durationMs,
                    summary);
        }

        // 2. 解析结构化诊断并按单文件/项目范围组装结果摘要
        List<DiagnosticEntry> parsed = parser.parseDiagnostics(output, plan.getWorkingDir(), plan.getKind());
        if (parsed.isEmpty()) {
            String summary = emptyParsedSummary(plan, outcome, output);
            return new StructuredResult(List.of(), plan.getLabel(), true, false, outcome.getExitCode(), durationMs,
                    summary);
        }
        return buildParsedStructuredResult(target, plan, outcome, durationMs, parsed, output);
    }

    /** 极简正则提取单文件前 50 个顶层符号行，仅在有本地检查器时作为轻量兜底大纲使用 */
    public String outline(String relative) {
        // 校验检查器可用且目标文件落在工作区内
        if (!available() || relative == null || relative.isBlank()) {
            return "";
        }
        Path file = parser.resolveWithinWorkspace(relative);
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }

        // 逐行匹配常见类型/函数关键字，最多攒 MAX_LINES 条
        List<String> source = readLinesOrEmpty(file);
        if (source.isEmpty()) return "";
        List<String> lines = new ArrayList<>();
        for (int index = 0; index < source.size() && lines.size() < MAX_LINES; index++) {
            Matcher match = OUTLINE.matcher(source.get(index));
            if (match.find()) lines.add(relative + ":" + (index + 1) + ": " + match.group(1));
        }
        return String.join("\n", lines);
    }

    private static List<String> readLinesOrEmpty(Path file) {
        try {
            return Files.readAllLines(file);
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * 供内联诊断共用的进程内 Java 语法检查（委托 JavaSyntaxChecker 对齐 --release 并过滤 JEP 512 伪错）
     */
    public static List<DiagnosticEntry> checkJavaSyntaxContent(Path file, String displayPath, String content) {
        return LocalCodeCheckerSyntax.checkJavaSyntaxContent(file, displayPath, content);
    }

    /**
     * 暴露给单测和排障：按给定相对路径解析将要执行的检查计划
     */
    CheckPlan resolvePlanForTest(String relative) {
        Path target = relative == null || relative.isBlank() ? null : parser.resolveWithinWorkspace(relative);
        return planResolver.resolvePlan(target);
    }

    /**
     * 供内联编辑诊断复用：仅为已知后缀的工作区内普通源码文件解析检查计划，非代码文件或超大型 TS 工程返回 null
     */
    CheckPlan resolvePlanForFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        Path normalized = parser.mapToWorkspacePath(file);
        return planResolver.resolvePlanForFile(normalized);
    }

    /**
     * 仅用于单测验证项目级 TS 超时熔断行为
     */
    void markInlineTypeScriptTimedOutForTest(Path projectDir) {
        typeScript.markInlineTimedOut(projectDir);
    }

    Path findLocalPythonBinary(Path startDir, String binary, boolean windows) {
        return planResolver.findLocalPythonBinary(startDir, binary, windows);
    }

    /**
     * 按严格毫秒超时执行指定检查计划并返回结构化诊断（保留列号与严重级别）
     */
    StructuredOutcome executeStructured(CheckPlan plan, long timeoutMillis) {
        if (plan == null) {
            return new StructuredOutcome(List.of(), false, 0);
        }

        // 跑完后若发现真实 TypeScript 工程超时，立刻给该工程挂上内联熔断标记，后续写盘不再反复超时
        ProcessOutcome outcome = executePlanMillis(plan, timeoutMillis);
        if (outcome.isTimedOut()) {
            if (!customRunner && plan.getKind() == Kind.TYPESCRIPT && plan.getWorkingDir() != null) {
                typeScript.markInlineTimedOut(plan.getWorkingDir());
            }
            return new StructuredOutcome(List.of(), true, outcome.getExitCode());
        }

        // 空输出直接返回，否则把 stdout/stderr 解析成统一结构化诊断条目
        String output = outcome.getOutput();
        if (output == null || output.isBlank()) {
            return new StructuredOutcome(List.of(), false, outcome.getExitCode());
        }
        return new StructuredOutcome(parser.parseDiagnostics(output, plan.getWorkingDir(), plan.getKind()), false,
                outcome.getExitCode());
    }

    String toRelativeSlash(Path path) {
        return parser.toRelativeSlash(path);
    }

    static boolean isJsonFile(Path file) {
        return LocalCodeCheckerSyntax.isJsonFile(file);
    }

    static boolean isJavaFile(Path file) {
        return LocalCodeCheckerSyntax.isJavaFile(file);
    }

    static List<DiagnosticEntry> checkJavaSyntax(Path file, String displayPath) {
        return LocalCodeCheckerSyntax.checkJavaSyntax(file, displayPath);
    }

    static int detectProjectJavaRelease(Path javaFile) {
        return LocalCodeCheckerSyntax.detectProjectJavaRelease(javaFile);
    }

    static List<DiagnosticEntry> checkJsonSyntax(Path file, String displayPath) {
        return LocalCodeCheckerSyntax.checkJsonSyntax(file, displayPath);
    }

    static boolean isFastInlineKind(Kind kind) {
        return LocalCodeCheckerPlanResolver.isFastInlineKind(kind);
    }

    static boolean hasTsProjectReferences(Path projectDir) {
        return LocalCodeCheckerTypeScript.hasProjectReferences(projectDir);
    }

    static boolean samePath(String a, String b) {
        return LocalCodeCheckerParser.samePath(a, b);
    }

    static List<String> prepareProcessEnvironmentAndCommand(Path directory, List<String> command,
            Map<String, String> environment) {
        return LocalCodeCheckerJvmSupport.prepareProcessEnvironmentAndCommand(directory, command, environment);
    }

    /** 按“指定单文件 vs 整个项目”组装最终结构化结果，并区分测试文件被主源码编译失败拦住的特殊场景 */
    private StructuredResult buildParsedStructuredResult(Path target, CheckPlan plan, ProcessOutcome outcome,
            long durationMs, List<DiagnosticEntry> parsed, String output) {
        // 先检测是不是 JDK 23+ + 老版 Lombok 导致的误报，有的话把提示顶在摘要最前面
        String envNote = LocalCodeCheckerJvmSupport.detectLombokJdkMismatchNotice(plan, parsed, output);

        // 传入了具体单文件时，优先只回报该文件的报错；该文件本身没错时，还要区分“主源码挂了导致测试根本没编译”
        if (target != null && Files.isRegularFile(target)) {
            String targetRel = parser.toRelativeSlash(target);
            List<DiagnosticEntry> matched = parsed.stream().filter(entry -> samePath(entry.path(), targetRel))
                    .limit(MAX_STRUCTURED_ENTRIES).toList();
            if (!matched.isEmpty()) {
                String summary = prependNotice(envNote,
                        LocalCodeCheckerParser.formatEntries(matched.stream().limit(MAX_LINES).toList()));
                return new StructuredResult(matched, plan.getLabel(), true, false, outcome.getExitCode(), durationMs,
                        summary);
            }
            List<DiagnosticEntry> preview = parsed.stream().limit(OTHER_FILE_PREVIEW).toList();
            if (LocalCodeCheckerJvmSupport.isJvmTestSource(targetRel)
                    && LocalCodeCheckerJvmSupport.mainCompileAbortedBeforeTestCompile(plan.getKind(), output, parsed)) {
                String summary = prependNotice(envNote,
                        "主源码编译失败，目标测试文件尚未编译校验（同项目主源码存在 " + parsed.size() + " 处诊断）：\n"
                                + LocalCodeCheckerParser.formatEntries(preview));
                int exitCode = outcome.getExitCode() == 0 ? 1 : outcome.getExitCode();
                return new StructuredResult(preview, plan.getLabel(), true, false, exitCode, durationMs, summary);
            }
            String summary = prependNotice(envNote,
                    "当前文件无诊断错误（同项目其他文件存在 " + parsed.size() + " 处诊断）：\n"
                            + LocalCodeCheckerParser.formatEntries(preview));
            return new StructuredResult(List.of(), plan.getLabel(), true, false, outcome.getExitCode(), durationMs,
                    summary);
        }

        // 未指定单文件时返回整个模块/项目的截断诊断列表
        List<DiagnosticEntry> capped = parsed.stream().limit(MAX_STRUCTURED_ENTRIES).toList();
        String summary = prependNotice(envNote,
                LocalCodeCheckerParser.formatEntries(capped.stream().limit(MAX_LINES).toList()));
        return new StructuredResult(capped, plan.getLabel(), true, false, outcome.getExitCode(), durationMs, summary);
    }

    /** 没解析出任何文件:行号条目时的兜底摘要：优先抽 Maven [ERROR] 行，再按退出码决定是否摘取失败前几行 */
    private String emptyParsedSummary(CheckPlan plan, ProcessOutcome outcome, String output) {
        String mavenFallback = plan.getKind() == Kind.MAVEN && output.contains("[ERROR]")
                ? parser.extractMavenSummaryError(output) : "";
        if (!mavenFallback.isEmpty()) return mavenFallback;
        if (outcome.getExitCode() == 0) return "";
        String summary = parser.summarizeFailureOutput(output);
        if (!summary.isEmpty()) return "ERROR: " + plan.getLabel() + " 检查失败：\n" + summary;
        return "ERROR: " + plan.getLabel() + " 检查失败（退出码 " + outcome.getExitCode() + "）";
    }

    private ProcessOutcome executePlan(CheckPlan plan) {
        return executePlanMillis(plan, TimeUnit.SECONDS.toMillis(plan.getTimeoutSeconds()));
    }

    /** 执行检查命令：生产环境走带毫秒超时的真实子进程，单测自定义 runner 时把哨兵文本还原为 ProcessOutcome */
    private ProcessOutcome executePlanMillis(CheckPlan plan, long timeoutMillis) {
        if (!customRunner) {
            return LocalCodeCheckerProcess.runProcessOutcomeMillis(
                    plan.getWorkingDir(), plan.getCommand(), timeoutMillis);
        }
        String output = runner.apply(plan.getWorkingDir(), plan.getCommand());
        if (LocalCodeCheckerProcess.TIMEOUT_SENTINEL.equals(output)) return new ProcessOutcome(-1, "", true);
        String safe = output == null ? "" : output;
        int exitCode = safe.stripLeading().startsWith("ERROR:") ? -1 : 0;
        return new ProcessOutcome(exitCode, safe, false);
    }

    private static String prependNotice(String notice, String body) {
        return notice == null || notice.isBlank() ? body : notice + "\n" + body;
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    enum Kind {
        TYPESCRIPT, JAVASCRIPT, MAVEN, GRADLE, GO, PYTHON, RUST
    }

    public enum Severity {
        ERROR, WARNING, INFO
    }

    /**
     * 解析后的本地检查执行计划
     */
    @Getter
    static class CheckPlan {

        private final Kind kind; // 检查器语言类别
        private final String label; // 展示用检查器名称
        private final Path workingDir; // 执行目录
        private final List<String> command; // 完整命令行参数列表
        private final long timeoutSeconds; // 默认超时秒数

        CheckPlan(Kind kind, String label, Path workingDir, List<String> command, long timeoutSeconds) {
            this.kind = kind;
            this.label = label;
            this.workingDir = workingDir;
            this.command = command;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    /**
     * 内联快检查结构化返回结果
     */
    @Getter
    static class StructuredOutcome {

        private final List<DiagnosticEntry> entries; // 解析出的诊断条目
        private final boolean timedOut; // 是否因超时中止
        private final int exitCode; // 子进程退出码

        StructuredOutcome(List<DiagnosticEntry> entries, boolean timedOut, int exitCode) {
            this.entries = entries;
            this.timedOut = timedOut;
            this.exitCode = exitCode;
        }
    }

    public record StructuredResult(List<DiagnosticEntry> entries, String checker, boolean available, boolean timedOut,
            int exitCode, long durationMs, String rawSummary) {
        public StructuredResult {
            entries = entries == null ? List.of() : List.copyOf(entries);
            checker = checker == null ? "" : checker;
            rawSummary = rawSummary == null ? "" : rawSummary;
            durationMs = Math.max(0L, durationMs);
        }
    }

    public record DiagnosticEntry(String path, int line, int column, Severity severity, String message) {
        public String format() {
            return path + ":" + line + ": " + message;
        }

        public String formatWithColumn() {
            return column > 0 ? path + ":" + line + ":" + column + ": " + message : format();
        }
    }
}
