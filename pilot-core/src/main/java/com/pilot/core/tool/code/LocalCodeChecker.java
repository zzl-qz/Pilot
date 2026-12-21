package com.pilot.core.tool.code;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.RealPaths;
import com.sun.source.util.JavacTask;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** 本机已安装的跨语言代码检查器（Maven/Gradle/TypeScript/Go/Python/Rust）。 */
public final class LocalCodeChecker {
    private static final boolean WINDOWS = HostOs.isWindows();
    private static final Pattern STANDARD_LINE = Pattern.compile("^(.+?):(\\d+)(?::(\\d+))?:\\s*(.+)$");
    private static final Pattern TSC_PAREN_LINE = Pattern.compile("^(.+?)\\((\\d+),(\\d+)\\):\\s*(.+)$");
    private static final Pattern MAVEN_ERROR_LINE = Pattern.compile("^\\[ERROR]\\s+(.+?):\\[(\\d+),(\\d+)]\\s*(.+)$");
    private static final Pattern PYRIGHT_LINE =
        Pattern.compile("^(.+?):(\\d+):(\\d+)\\s+-\\s+(error|warning|information):\\s*(.+)$");
    private static final Pattern NODE_CHECK_LOCATION = Pattern.compile("^(.+?):(\\d+)$");
    private static final Pattern NODE_CHECK_ERROR =
        Pattern.compile("^((?:Syntax|Reference|Type|Range|URI|Eval)?Error:\\s*.+)$");
    private static final Pattern RUFF_CODE = Pattern.compile("^([A-Z]{1,4}\\d{3,4})\\b.*");
    private static final Pattern PYTHON_COMPILE_FILE_LINE = Pattern.compile("^File\\s+\"(.+?)\",\\s*line\\s+(\\d+)");
    private static final Pattern PYTHON_COMPILE_SORRY =
        Pattern.compile("^Sorry:\\s*(.+?)\\s*\\(([^(),]+),\\s*line\\s+(\\d+)\\)$");
    private static final String MAVEN_PROC_FULL = "-Dmaven.compiler.proc=full";
    private static final int JDK_IMPLICIT_PROC_OFF_MAJOR = 23;
    private static final Pattern OUTLINE = Pattern.compile(
        "^\\s*(?:public\\s+|private\\s+|protected\\s+)?(?:class|interface|enum|func|function|def|type)\\s+(\\w+)");
    private static final int MAX_LINES = 50;
    private static final int MAX_STRUCTURED_ENTRIES = 200;
    private static final int OTHER_FILE_PREVIEW = 10;
    private static final int MAX_CAPTURE_BYTES = 512 * 1024;
    private static final long MAX_JSON_CHECK_BYTES = 2L * 1024 * 1024;
    private static final long MAX_BUILD_CONFIG_BYTES = 512L * 1024;
    private static final int MIN_JAVA_RELEASE = 8;
    private static final int JAVA_COMPACT_SOURCE_RELEASE = 25;
    private static final int MAX_JAVA_ANCESTOR_DEPTH = 24;
    private static final String COMPACT_SOURCE_PACKAGE_DIAG = "compact source file should not have package declaration";
    private static final List<String> MAVEN_JAVA_VERSION_TAGS =
        List.of("maven.compiler.release", "java.version", "maven.compiler.source", "release", "source");
    private static final List<Pattern> GRADLE_JAVA_VERSION_PATTERNS =
        List.of(Pattern.compile("JavaLanguageVersion\\s*\\.\\s*of\\s*\\(\\s*['\"]?([0-9]+(?:\\.[0-9]+)?)['\"]?\\s*\\)"),
            Pattern.compile("\\bjvmToolchain\\s*\\(\\s*([0-9]+)\\s*\\)"),
            Pattern.compile("\\boptions\\s*\\.\\s*release(?:\\s*\\.\\s*set\\s*\\(|\\s*=\\s*)([0-9]+)"), Pattern.compile(
                "\\bsourceCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_)?['\"]?([0-9]+(?:[._][0-9]+)?)['\"]?"));
    private static final ObjectMapper STRICT_JSON = JsonMapper.builder().build();
    private static final ObjectMapper LENIENT_JSONC =
        JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA).build();
    private static final long FAST_TIMEOUT_SECONDS = 25;
    private static final long BUILD_TIMEOUT_SECONDS = 60;
    private static final long TIMEOUT_DRAIN_JOIN_MILLIS = 50;
    private static final int INLINE_TS_MAX_SOURCE_FILES = 60;
    private static final int INLINE_TS_MAX_SCAN_DEPTH = 10;
    private static final List<String> PYTHON_VENV_DIRS = List.of(".venv", "venv");
    private static final List<String> WINDOWS_BIN_SUFFIXES = List.of(".exe", ".cmd", ".bat");
    private static final String TIMEOUT_SENTINEL = "__PILOT_CHECKER_TIMEOUT__";
    private static final Set<String> SKIPPED_DIRS =
        Set.of(".git", "node_modules", "target", "build", "dist", ".idea", ".gradle", ".venv", "venv");

    private final Path workspace;
    private final Path realWorkspace;
    private final Predicate<String> installed;
    private final BiFunction<Path, List<String>, String> runner;
    private final boolean customRunner;
    private final Set<Path> timedOutInlineTsProjects = ConcurrentHashMap.newKeySet();

    public LocalCodeChecker(Path workspace, Predicate<String> installed,
        BiFunction<Path, List<String>, String> runner) {
        this.workspace = workspace.toAbsolutePath().normalize();
        Path real = RealPaths.directory(this.workspace);
        this.realWorkspace = real == null ? this.workspace : real;
        this.installed = installed == null ? name -> false : installed;
        this.customRunner = runner != null;
        this.runner = runner == null ? (dir, cmd) -> runProcess(dir, cmd, FAST_TIMEOUT_SECONDS) : runner;
    }

    public static LocalCodeChecker installed(Path workspace) {
        return new LocalCodeChecker(workspace, LocalCodeChecker::onPath, null);
    }

    public boolean available() {
        return resolvePlan(null) != null;
    }

    public String diagnose(String relative) {
        return diagnoseStructured(relative).rawSummary();
    }

    /** 执行工作区或指定文件的本地检查，返回结构化诊断明细与耗时，供 IDE 编辑器波浪线与 Problems 面板消费。 */
    public StructuredResult diagnoseStructured(String relative) {
        long startedNanos = System.nanoTime();
        Path target = null;
        if (relative != null && !relative.isBlank()) {
            target = resolveWithinWorkspace(relative);
            if (target == null) {
                return new StructuredResult(List.of(), "", false, false, -1, elapsedMillis(startedNanos),
                    "ERROR: 路径超出工作区范围: " + relative);
            }
        }
        CheckPlan plan = resolvePlan(target);
        if (plan == null) {
            return new StructuredResult(List.of(), "", false, false, 0, elapsedMillis(startedNanos),
                "ERROR: 没有可用的代码检查器");
        }
        ProcessOutcome outcome = executePlan(plan);
        long durationMs = elapsedMillis(startedNanos);
        if (outcome.timedOut()) {
            return new StructuredResult(List.of(), plan.label, true, true, outcome.exitCode(), durationMs,
                "ERROR: 代码检查超时（" + plan.label + " 已中止，可传入更具体的子模块或文件路径）");
        }
        String output = outcome.output();
        if (output == null || output.isBlank()) {
            String summary =
                outcome.exitCode() == 0 ? "" : "ERROR: " + plan.label + " 检查失败（退出码 " + outcome.exitCode() + "）";
            return new StructuredResult(List.of(), plan.label, true, false, outcome.exitCode(), durationMs, summary);
        }
        List<DiagnosticEntry> parsed = parseDiagnostics(output, plan.workingDir, plan.kind);
        if (parsed.isEmpty()) {
            String summary = emptyParsedSummary(plan, outcome, output);
            return new StructuredResult(List.of(), plan.label, true, false, outcome.exitCode(), durationMs, summary);
        }
        return buildParsedStructuredResult(target, plan, outcome, durationMs, parsed, output);
    }

    private StructuredResult buildParsedStructuredResult(Path target, CheckPlan plan, ProcessOutcome outcome,
        long durationMs, List<DiagnosticEntry> parsed, String output) {
        String envNote = detectLombokJdkMismatchNotice(plan, parsed, output);
        if (target != null && Files.isRegularFile(target)) {
            String targetRel = toRelativeSlash(target);
            List<DiagnosticEntry> matched =
                parsed.stream().filter(entry -> samePath(entry.path, targetRel)).limit(MAX_STRUCTURED_ENTRIES).toList();
            if (!matched.isEmpty()) {
                String summary = prependNotice(envNote, formatEntries(matched.stream().limit(MAX_LINES).toList()));
                return new StructuredResult(matched, plan.label, true, false, outcome.exitCode(), durationMs, summary);
            }
            List<DiagnosticEntry> preview = parsed.stream().limit(OTHER_FILE_PREVIEW).toList();
            if (isJvmTestSource(targetRel) && mainCompileAbortedBeforeTestCompile(plan.kind, output, parsed)) {
                String summary = prependNotice(envNote,
                    "主源码编译失败，目标测试文件尚未编译校验（同项目主源码存在 " + parsed.size() + " 处诊断）：\n" + formatEntries(preview));
                int exitCode = outcome.exitCode() == 0 ? 1 : outcome.exitCode();
                return new StructuredResult(preview, plan.label, true, false, exitCode, durationMs, summary);
            }
            String summary =
                prependNotice(envNote, "当前文件无诊断错误（同项目其他文件存在 " + parsed.size() + " 处诊断）：\n" + formatEntries(preview));
            return new StructuredResult(List.of(), plan.label, true, false, outcome.exitCode(), durationMs, summary);
        }
        List<DiagnosticEntry> capped = parsed.stream().limit(MAX_STRUCTURED_ENTRIES).toList();
        String summary = prependNotice(envNote, formatEntries(capped.stream().limit(MAX_LINES).toList()));
        return new StructuredResult(capped, plan.label, true, false, outcome.exitCode(), durationMs, summary);
    }

    private static String prependNotice(String notice, String body) {
        return notice == null || notice.isBlank() ? body : notice + "\n" + body;
    }

    private static boolean isJvmTestSource(String relativeSlashPath) {
        String lower = relativeSlashPath.toLowerCase(Locale.ROOT);
        return lower.startsWith("src/test/") || lower.contains("/src/test/");
    }

    private static boolean mainCompileAbortedBeforeTestCompile(Kind kind, String output, List<DiagnosticEntry> parsed) {
        if (kind != Kind.MAVEN && kind != Kind.GRADLE) {
            return false;
        }
        boolean hasMainError = parsed.stream().anyMatch(e -> !isJvmTestSource(e.path()));
        if (!hasMainError) {
            return false;
        }
        String text = output == null ? "" : output;
        if (kind == Kind.MAVEN) {
            boolean ranTestCompile = text.contains("testCompile") || text.contains("default-testCompile")
                || text.contains("/test-classes") || text.contains("\\test-classes");
            return !ranTestCompile;
        }
        boolean ranTestCompile = text.contains("compileTestJava") || text.contains("compileTestKotlin");
        return !ranTestCompile || text.contains(":compileJava FAILED") || text.contains(":compileKotlin FAILED");
    }

    private String detectLombokJdkMismatchNotice(CheckPlan plan, List<DiagnosticEntry> parsed, String output) {
        if (plan.kind != Kind.MAVEN || plan.workingDir == null) {
            return "";
        }
        OptionalInt required = BuildToolEnvironment.detectProjectJavaMajor(plan.workingDir);
        if (required.isEmpty() || required.getAsInt() >= JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return "";
        }
        if (!hasLombokDependency(plan.workingDir, plan.command)) {
            return "";
        }
        boolean lombokSymptom = parsed.stream()
            .anyMatch(e -> e.message().contains("cannot find symbol") || e.message().contains("找不到符号")
                || e.message().contains("TypeTag"))
            || (output != null && (output.contains("TypeTag :: UNKNOWN") || output.contains("lombok")));
        if (!lombokSymptom) {
            return "";
        }
        int effective = BuildToolEnvironment.effectiveJavaMajor(System.getenv());
        if (effective < JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return "";
        }
        if (ProjectToolchainResolver.findInstalledJdk(required.getAsInt()).isPresent()) {
            return "";
        }
        return "WARNING: 项目声明 JDK " + required.getAsInt() + " 且依赖 Lombok，但本机未找到对应 JDK，当前以 JDK " + effective
            + " 运行（已自动尝试附加 " + MAVEN_PROC_FULL + "）；请安装 JDK " + required.getAsInt() + " 或升级 Lombok 版本。";
    }

    private String emptyParsedSummary(CheckPlan plan, ProcessOutcome outcome, String output) {
        if (plan.kind == Kind.MAVEN && output.contains("[ERROR]")) {
            String fallback = extractMavenSummaryError(output);
            if (!fallback.isEmpty()) {
                return fallback;
            }
        }
        if (outcome.exitCode() != 0) {
            String summary = summarizeFailureOutput(output);
            if (!summary.isEmpty()) {
                return "ERROR: " + plan.label + " 检查失败：\n" + summary;
            }
            return "ERROR: " + plan.label + " 检查失败（退出码 " + outcome.exitCode() + "）";
        }
        return "";
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    public String outline(String relative) {
        if (!available() || relative == null || relative.isBlank()) {
            return "";
        }
        Path file = resolveWithinWorkspace(relative);
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        try {
            List<String> source = Files.readAllLines(file);
            for (int index = 0; index < source.size() && lines.size() < MAX_LINES; index++) {
                var match = OUTLINE.matcher(source.get(index));
                if (match.find()) {
                    lines.add(relative + ":" + (index + 1) + ": " + match.group(1));
                }
            }
        } catch (IOException e) {
            return "";
        }
        return String.join("\n", lines);
    }

    /** 暴露给单测和排障：按给定相对路径解析将要执行的检查计划。 */
    CheckPlan resolvePlanForTest(String relative) {
        Path target = relative == null || relative.isBlank() ? null : resolveWithinWorkspace(relative);
        return resolvePlan(target);
    }

    /** 供内联编辑诊断复用：仅为已知后缀的工作区内普通源码文件解析检查计划，非代码文件或超大型 TS 工程直接返回 null。 */
    CheckPlan resolvePlanForFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        Path normalized = mapToWorkspacePath(file);
        if (normalized == null || !isKnownLanguageFile(normalized)) {
            return null;
        }
        Path startDir = normalized.getParent();
        if (startDir == null || !startDir.startsWith(workspace)) {
            startDir = workspace;
        }
        if (isTypeScriptFile(normalized)) {
            Path tsDir = findAncestorWith(startDir, "tsconfig.json");
            if (tsDir == null || isTooHeavyForInlineTypeScript(tsDir)) {
                return null;
            }
            return buildTypeScriptPlan(tsDir, normalized);
        }
        return resolveByFileHint(normalized, startDir);
    }

    private boolean isTooHeavyForInlineTypeScript(Path tsDir) {
        Path key = tsDir.toAbsolutePath().normalize();
        if (timedOutInlineTsProjects.contains(key)) {
            return true;
        }
        // 带 references 的 solution tsconfig 或源码文件数较大的 TS 工程，冷启动整包 tsc 必然超过 3s 内联预算，
        // 同步执行只会白烧 3s 且静默超时；改由后台热 LSP 与显式 code_diagnostics（25s 预算）负责。
        return hasTsProjectReferences(tsDir) || exceedsInlineTsFileLimit(tsDir);
    }

    /** 仅用于单测验证项目级超时熔断行为。 */
    void markInlineTypeScriptTimedOutForTest(Path projectDir) {
        if (projectDir != null) {
            timedOutInlineTsProjects.add(projectDir.toAbsolutePath().normalize());
        }
    }

    private static boolean isTypeScriptFile(Path file) {
        if (file == null || file.getFileName() == null) {
            return false;
        }
        String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts");
    }

    private static boolean exceedsInlineTsFileLimit(Path projectDir) {
        int[] count = {0};
        try {
            Files.walkFileTree(projectDir, Set.of(), INLINE_TS_MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(projectDir) && dir.getFileName() != null) {
                        String name = dir.getFileName().toString();
                        if (SKIPPED_DIRS.contains(name) || name.startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isTypeScriptFile(file) && ++count[0] > INLINE_TS_MAX_SOURCE_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            return false;
        }
        return count[0] > INLINE_TS_MAX_SOURCE_FILES;
    }

    static boolean isJsonFile(Path file) {
        return file != null && file.getFileName() != null
            && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json");
    }

    static boolean isJavaFile(Path file) {
        return file != null && file.getFileName() != null
            && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java");
    }

    /**
     * 进程内快速 Java 语法解析（仅运行 {@link JavacTask#parse()}，不启动 {@code mvn} 子进程、不写盘、不做跨模块符号解析），
     * 在多模块 Maven 仓库 LSP 尚未热启动或缺少 {@code jdtls} 时提供毫秒级语法错误反馈，绝不挂起也不盲掉兄弟模块。
     */
    static List<DiagnosticEntry> checkJavaSyntax(Path file, String displayPath) {
        if (file == null) {
            return List.of();
        }
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            return checkJavaSyntaxContent(file, displayPath, Files.readString(file));
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    /** 供 {@link com.pilot.core.tool.file.FastSyntaxDiagnostics} 与内联诊断共用的进程内 Java 语法检查（对齐 --release 并过滤 JEP 512 伪错）。 */
    public static List<DiagnosticEntry> checkJavaSyntaxContent(Path file, String displayPath, String content) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || file == null || content == null) {
            return List.of();
        }
        try {
            String text = content.startsWith("\uFEFF") ? content.substring(1) : content;
            DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
            JavaFileObject source = new InMemoryJavaSource(file, text);
            int projectRelease = detectProjectJavaRelease(file);
            try (StandardJavaFileManager fm =
                compiler.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8)) {
                JavaCompiler.CompilationTask task =
                    createJavaSyntaxTask(compiler, fm, collector, source, projectRelease);
                if (!(task instanceof JavacTask javacTask)) {
                    return List.of();
                }
                javacTask.parse();
            }
            List<DiagnosticEntry> errors = new ArrayList<>();
            for (Diagnostic<? extends JavaFileObject> diag : collector.getDiagnostics()) {
                if (diag.getKind() != Diagnostic.Kind.ERROR) {
                    continue;
                }
                int line = diag.getLineNumber() > 0 ? (int)diag.getLineNumber() : 1;
                int col = diag.getColumnNumber() > 0 ? (int)diag.getColumnNumber() : 0;
                String msg = diag.getMessage(Locale.ROOT);
                String summary = msg == null || msg.isBlank() ? "Java syntax error" : msg.replace('\n', ' ').strip();
                errors.add(new DiagnosticEntry(displayPath, line, col, Severity.ERROR, summary));
            }
            return filterJavaSyntaxDiagnostics(errors, projectRelease);
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    /** JDK 25 的 JavacParser 即使在 --release &lt; 25 下，遇到错位大括号也会附带第 1 行 JEP 512 级联假错，保留真实语法错并过滤该伪诊断。 */
    private static List<DiagnosticEntry> filterJavaSyntaxDiagnostics(List<DiagnosticEntry> errors, int projectRelease) {
        if (errors.isEmpty()) {
            return List.of();
        }
        if (projectRelease >= MIN_JAVA_RELEASE && projectRelease < JAVA_COMPACT_SOURCE_RELEASE && errors.size() > 1) {
            List<DiagnosticEntry> filtered = errors.stream()
                .filter(e -> !e.message().toLowerCase(Locale.ROOT).contains(COMPACT_SOURCE_PACKAGE_DIAG)).toList();
            if (!filtered.isEmpty()) {
                return filtered;
            }
        }
        return List.copyOf(errors);
    }

    private static JavaCompiler.CompilationTask createJavaSyntaxTask(JavaCompiler compiler, StandardJavaFileManager fm,
        DiagnosticCollector<JavaFileObject> collector, JavaFileObject source, int projectRelease) {
        int hostRelease = Runtime.version().feature();
        if (projectRelease >= MIN_JAVA_RELEASE && projectRelease <= hostRelease) {
            List<String> options = List.of("-proc:none", "--release", Integer.toString(projectRelease));
            try {
                return compiler.getTask(Writer.nullWriter(), fm, collector, options, null, List.of(source));
            } catch (IllegalArgumentException unsupportedRelease) {
                return compiler.getTask(Writer.nullWriter(), fm, collector, List.of("-proc:none"), null,
                    List.of(source));
            }
        }
        return compiler.getTask(Writer.nullWriter(), fm, collector, List.of("-proc:none"), null, List.of(source));
    }

    /** 沿源码目录向上探测最近的 Maven/Gradle 项目目标 Java 版本，供进程内 javac 传递 --release。 */
    static int detectProjectJavaRelease(Path javaFile) {
        if (javaFile == null) {
            return 0;
        }
        Path cursor = javaFile.toAbsolutePath().normalize().getParent();
        for (int depth = 0; cursor != null && depth < MAX_JAVA_ANCESTOR_DEPTH; depth++) {
            int release = detectJavaReleaseInDirectory(cursor);
            if (release >= MIN_JAVA_RELEASE) {
                return release;
            }
            cursor = cursor.getParent();
        }
        return 0;
    }

    private static int detectJavaReleaseInDirectory(Path dir) {
        int maven = readBuildFileRelease(dir.resolve("pom.xml"), true);
        if (maven >= MIN_JAVA_RELEASE) {
            return maven;
        }
        int gradleKts = readBuildFileRelease(dir.resolve("build.gradle.kts"), false);
        if (gradleKts >= MIN_JAVA_RELEASE) {
            return gradleKts;
        }
        return readBuildFileRelease(dir.resolve("build.gradle"), false);
    }

    private static int readBuildFileRelease(Path buildFile, boolean maven) {
        try {
            if (!Files.isRegularFile(buildFile) || Files.size(buildFile) > MAX_BUILD_CONFIG_BYTES) {
                return 0;
            }
            String content = Files.readString(buildFile);
            return maven ? extractMavenJavaRelease(content) : extractGradleJavaRelease(content);
        } catch (IOException | RuntimeException ignored) {
            return 0;
        }
    }

    private static int extractMavenJavaRelease(String xml) {
        String stripped = stripXmlComments(xml);
        for (String tag : MAVEN_JAVA_VERSION_TAGS) {
            int version = findMavenTagVersion(stripped, tag);
            if (version >= MIN_JAVA_RELEASE) {
                return version;
            }
        }
        return 0;
    }

    private static int findMavenTagVersion(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int pos = 0;
        while (pos < xml.length()) {
            int start = xml.indexOf(open, pos);
            if (start < 0) {
                return 0;
            }
            int valueStart = start + open.length();
            int end = xml.indexOf(close, valueStart);
            if (end < 0) {
                return 0;
            }
            int parsed = parseJavaReleaseVersion(xml.substring(valueStart, end));
            if (parsed >= MIN_JAVA_RELEASE) {
                return parsed;
            }
            pos = end + close.length();
        }
        return 0;
    }

    private static String stripXmlComments(String xml) {
        int start = xml.indexOf("<!--");
        if (start < 0) {
            return xml;
        }
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;
        while (start >= 0) {
            out.append(xml, pos, start);
            int end = xml.indexOf("-->", start + 4);
            if (end < 0) {
                return out.toString();
            }
            pos = end + 3;
            start = xml.indexOf("<!--", pos);
        }
        out.append(xml, pos, xml.length());
        return out.toString();
    }

    private static int extractGradleJavaRelease(String gradle) {
        StringBuilder uncommented = new StringBuilder(gradle.length());
        for (String line : gradle.lines().toList()) {
            String trimmed = line.stripLeading();
            if (!trimmed.startsWith("//")) {
                uncommented.append(line).append('\n');
            }
        }
        String text = uncommented.toString();
        for (Pattern pattern : GRADLE_JAVA_VERSION_PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                int parsed = parseJavaReleaseVersion(matcher.group(1));
                if (parsed >= MIN_JAVA_RELEASE) {
                    return parsed;
                }
            }
        }
        return 0;
    }

    private static int parseJavaReleaseVersion(String raw) {
        if (raw == null) {
            return 0;
        }
        String cleaned = raw.strip();
        if (cleaned.startsWith("1.") || cleaned.startsWith("1_")) {
            cleaned = cleaned.substring(2);
        }
        if (cleaned.isEmpty() || cleaned.length() > 3) {
            return 0;
        }
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c < '0' || c > '9') {
                return 0;
            }
        }
        int version = Integer.parseInt(cleaned);
        return version >= MIN_JAVA_RELEASE && version <= Runtime.version().feature() ? version : 0;
    }

    private static boolean isJsoncFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if ((name.startsWith("tsconfig") || name.startsWith("jsconfig")) && name.endsWith(".json")) {
            return true;
        }
        return file.toString().replace('\\', '/').toLowerCase(Locale.ROOT).contains("/.vscode/");
    }

    /** 进程内 Jackson JSON 语法校验（<1ms），tsconfig/jsconfig/.vscode 允许 JSONC 注释与尾逗号。 */
    static List<DiagnosticEntry> checkJsonSyntax(Path file, String displayPath) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            String text = Files.readString(file);
            if (text.isBlank()) {
                return List.of(
                    new DiagnosticEntry(displayPath, 1, 1, Severity.ERROR, "JSON syntax error: empty JSON document"));
            }
            (isJsoncFile(file) ? LENIENT_JSONC : STRICT_JSON).readTree(text);
            return List.of();
        } catch (JacksonException e) {
            TokenStreamLocation loc = e.getLocation();
            int line = loc != null && loc.getLineNr() > 0 ? loc.getLineNr() : 1;
            int col = loc != null && loc.getColumnNr() > 0 ? loc.getColumnNr() : 1;
            String msg = e.getOriginalMessage();
            String summary = msg == null || msg.isBlank() ? "invalid JSON syntax" : msg.strip();
            return List
                .of(new DiagnosticEntry(displayPath, line, col, Severity.ERROR, "JSON syntax error: " + summary));
        } catch (IOException ignored) {
            return List.of();
        }
    }

    /** 仅单文件/单包级快检查器允许走写盘内联子进程，避免在短超时内强杀 Maven/Gradle/Cargo 导致构建产物损坏或锁冲突。 */
    static boolean isFastInlineKind(Kind kind) {
        return kind == Kind.PYTHON || kind == Kind.GO || kind == Kind.TYPESCRIPT || kind == Kind.JAVASCRIPT;
    }

    /** 按严格毫秒超时执行指定检查计划并返回结构化诊断（保留列号与严重级别）。 */
    StructuredOutcome executeStructured(CheckPlan plan, long timeoutMillis) {
        if (plan == null) {
            return new StructuredOutcome(List.of(), false, 0);
        }
        ProcessOutcome outcome = executePlanMillis(plan, timeoutMillis);
        if (outcome.timedOut()) {
            if (!customRunner && plan.kind == Kind.TYPESCRIPT && plan.workingDir != null) {
                timedOutInlineTsProjects.add(plan.workingDir.toAbsolutePath().normalize());
            }
            return new StructuredOutcome(List.of(), true, outcome.exitCode());
        }
        String output = outcome.output();
        if (output == null || output.isBlank()) {
            return new StructuredOutcome(List.of(), false, outcome.exitCode());
        }
        return new StructuredOutcome(parseDiagnostics(output, plan.workingDir, plan.kind), false, outcome.exitCode());
    }

    private ProcessOutcome executePlan(CheckPlan plan) {
        return executePlanMillis(plan, TimeUnit.SECONDS.toMillis(plan.timeoutSeconds));
    }

    private ProcessOutcome executePlanMillis(CheckPlan plan, long timeoutMillis) {
        if (customRunner) {
            String output = runner.apply(plan.workingDir, plan.command);
            if (TIMEOUT_SENTINEL.equals(output)) {
                return new ProcessOutcome(-1, "", true);
            }
            String safe = output == null ? "" : output;
            int exitCode = safe.stripLeading().startsWith("ERROR:") ? -1 : 0;
            return new ProcessOutcome(exitCode, safe, false);
        }
        return runProcessOutcomeMillis(plan.workingDir, plan.command, timeoutMillis);
    }

    private CheckPlan resolvePlan(Path target) {
        if (target != null) {
            Path startDir = Files.isDirectory(target) ? target : target.getParent();
            if (startDir == null || !startDir.startsWith(workspace)) {
                startDir = workspace;
            }
            if (isKnownLanguageFile(target)) {
                // 明确后缀的源码文件只路由到同语言检查器，缺检查器时直接返回 null，绝不误路由到其它语言（例如用 mvn 去检查 .ts）
                return resolveByFileHint(target, startDir);
            }
            CheckPlan upward = findUpwardPlan(startDir, target);
            if (upward != null) {
                return upward;
            }
        }
        CheckPlan rootPlan = detectInDirectory(workspace, target);
        if (rootPlan != null) {
            return rootPlan;
        }
        return findNestedSubprojectPlan();
    }

    private static boolean isKnownLanguageFile(Path target) {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        String lower = target.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts")
            || lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")
            || lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts") || lower.endsWith(".go")
            || lower.endsWith(".py") || lower.endsWith(".rs");
    }

    private CheckPlan resolveByFileHint(Path target, Path startDir) {
        if (!Files.isRegularFile(target)) {
            return null;
        }
        String lower = target.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts")
            || lower.endsWith(".jsx")) {
            Path tsDir = findAncestorWith(startDir, "tsconfig.json");
            if (tsDir != null) {
                return buildTypeScriptPlan(tsDir, target);
            }
            return null;
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            Path jsDir = findAncestorWith(startDir, "package.json");
            return buildJavaScriptPlan(jsDir == null ? workspace : jsDir, target);
        }
        if (lower.endsWith(".java")) {
            CheckPlan javaPlan = findUpwardJavaPlan(startDir, target);
            if (javaPlan != null) {
                return javaPlan;
            }
        }
        if (lower.endsWith(".kt") || lower.endsWith(".kts")) {
            Path gradleDir = findAncestorWithAny(startDir, List.of("build.gradle.kts", "build.gradle"));
            if (gradleDir != null) {
                return buildGradlePlan(gradleDir, target);
            }
        }
        if (lower.endsWith(".go")) {
            Path goDir = findAncestorWith(startDir, "go.mod");
            if (goDir != null) {
                return buildGoPlan(goDir, target);
            }
        }
        if (lower.endsWith(".py")) {
            Path pyDir = findAncestorWithAny(startDir, List.of("pyproject.toml", "requirements.txt", "setup.py"));
            return buildPythonPlan(pyDir == null ? workspace : pyDir, target);
        }
        if (lower.endsWith(".rs")) {
            Path cargoDir = findAncestorWith(startDir, "Cargo.toml");
            if (cargoDir != null) {
                return buildRustPlan(cargoDir);
            }
        }
        return null;
    }

    private CheckPlan findUpwardPlan(Path startDir, Path target) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            CheckPlan plan = detectInDirectory(cursor, target);
            if (plan != null) {
                return plan;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private CheckPlan findUpwardJavaPlan(Path startDir, Path target) {
        Path pomDir = findAncestorWith(startDir, "pom.xml");
        if (pomDir != null) {
            return buildMavenPlan(pomDir);
        }
        Path gradleDir = findAncestorWithAny(startDir, List.of("build.gradle", "build.gradle.kts"));
        if (gradleDir != null) {
            return buildGradlePlan(gradleDir, target);
        }
        return null;
    }

    private CheckPlan detectInDirectory(Path dir, Path target) {
        if (Files.exists(dir.resolve("go.mod"))) {
            CheckPlan goPlan = buildGoPlan(dir, target);
            if (goPlan != null) {
                return goPlan;
            }
        }
        if (Files.exists(dir.resolve("tsconfig.json"))) {
            CheckPlan tsPlan = buildTypeScriptPlan(dir, target);
            if (tsPlan != null) {
                return tsPlan;
            }
        }
        if (Files.exists(dir.resolve("pyproject.toml")) || Files.exists(dir.resolve("requirements.txt"))) {
            CheckPlan pyPlan = buildPythonPlan(dir, target);
            if (pyPlan != null) {
                return pyPlan;
            }
        }
        if (Files.exists(dir.resolve("Cargo.toml"))) {
            CheckPlan rustPlan = buildRustPlan(dir);
            if (rustPlan != null) {
                return rustPlan;
            }
        }
        if (Files.exists(dir.resolve("pom.xml"))) {
            CheckPlan mavenPlan = buildMavenPlan(dir);
            if (mavenPlan != null) {
                return mavenPlan;
            }
        }
        if (Files.exists(dir.resolve("build.gradle")) || Files.exists(dir.resolve("build.gradle.kts"))) {
            CheckPlan gradlePlan = buildGradlePlan(dir, target);
            if (gradlePlan != null) {
                return gradlePlan;
            }
        }
        return null;
    }

    /** 根目录无配置时，向浅层子目录（如 monorepo 的 frontend/packages）扫描一次。 */
    private CheckPlan findNestedSubprojectPlan() {
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> level1 = Files.list(workspace)) {
            for (Path child : level1.filter(Files::isDirectory).sorted().toList()) {
                String name = child.getFileName().toString();
                if (SKIPPED_DIRS.contains(name) || name.startsWith(".")) {
                    continue;
                }
                candidates.add(child);
                try (Stream<Path> level2 = Files.list(child)) {
                    for (Path grand : level2.filter(Files::isDirectory).sorted().toList()) {
                        String gName = grand.getFileName().toString();
                        if (!SKIPPED_DIRS.contains(gName) && !gName.startsWith(".")) {
                            candidates.add(grand);
                        }
                    }
                } catch (IOException ignored) {
                    // 忽略无法读取的子目录
                }
            }
        } catch (IOException e) {
            return null;
        }
        for (Path dir : candidates) {
            CheckPlan plan = detectInDirectory(dir, null);
            if (plan != null) {
                return plan;
            }
        }
        return null;
    }

    private CheckPlan buildJavaScriptPlan(Path projectDir, Path target) {
        if (target == null || !Files.isRegularFile(target) || !installed.test("node")) {
            return null;
        }
        Path workingDir = target.startsWith(projectDir) ? projectDir : workspace;
        String fileArg = workingDir.relativize(target).toString().replace('\\', '/');
        return new CheckPlan(Kind.JAVASCRIPT, "node --check", workingDir,
            buildPathCommand("node", List.of("--check", fileArg)), FAST_TIMEOUT_SECONDS);
    }

    private CheckPlan buildTypeScriptPlan(Path projectDir, Path target) {
        List<String> args = typeScriptArgs(projectDir, target);
        Path localBin = NodeBinaries.find(projectDir, workspace, "tsc");
        if (localBin != null) {
            List<String> cmd = buildExecutableCommand(localBin, args);
            return new CheckPlan(Kind.TYPESCRIPT, "tsc", projectDir, cmd, FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("tsc")) {
            List<String> cmd = buildPathCommand("tsc", args);
            return new CheckPlan(Kind.TYPESCRIPT, "tsc", projectDir, cmd, FAST_TIMEOUT_SECONDS);
        }
        return null;
    }

    /**
     * 含非空 "references" 的 solution tsconfig.json：优先定位覆盖目标文件的具体引用配置走 {@code -p <ref> --noEmit}
     * （避免部分 TS 版本 {@code -b --noEmit} 报错或写 .tsbuildinfo），未命中具体存在配置时回退 {@code -b --noEmit}。
     */
    private static List<String> typeScriptArgs(Path projectDir, Path target) {
        List<Path> refs = resolveExistingTsReferences(projectDir);
        if (!refs.isEmpty()) {
            Path matched = selectReferencedTsConfig(projectDir, refs, target);
            if (matched != null) {
                String refArg = projectDir.relativize(matched).toString().replace('\\', '/');
                return List.of("-p", refArg, "--noEmit", "--pretty", "false");
            }
            return List.of("-b", "--noEmit", "--pretty", "false");
        }
        if (hasTsProjectReferences(projectDir)) {
            return List.of("-b", "--noEmit", "--pretty", "false");
        }
        return List.of("--noEmit", "--pretty", "false");
    }

    private static List<Path> resolveExistingTsReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return List.of();
        }
        try {
            if (Files.size(tsconfig) > MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            JsonNode root = LENIENT_JSONC.readTree(Files.readString(tsconfig));
            JsonNode references = root == null ? null : root.path("references");
            if (references == null || !references.isArray() || references.isEmpty()) {
                return List.of();
            }
            List<Path> existing = new ArrayList<>();
            for (JsonNode ref : references) {
                String rawPath = ref.path("path").asText("").strip();
                if (rawPath.isEmpty()) {
                    continue;
                }
                Path candidate = projectDir.resolve(rawPath).normalize();
                if (Files.isDirectory(candidate)) {
                    candidate = candidate.resolve("tsconfig.json");
                }
                if (Files.isRegularFile(candidate) && candidate.startsWith(projectDir)) {
                    existing.add(candidate);
                }
            }
            return existing;
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    private static Path selectReferencedTsConfig(Path projectDir, List<Path> refs, Path target) {
        if (refs.size() == 1) {
            return refs.getFirst();
        }
        if (target == null || !target.startsWith(projectDir)) {
            return null;
        }
        String relTarget = projectDir.relativize(target).toString().replace('\\', '/');
        for (Path refConfig : refs) {
            if (tsConfigIncludesTarget(projectDir, refConfig, relTarget)) {
                return refConfig;
            }
        }
        for (Path refConfig : refs) {
            String name = refConfig.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.contains("app")) {
                return refConfig;
            }
        }
        return null;
    }

    private static boolean tsConfigIncludesTarget(Path projectDir, Path refConfig, String relTarget) {
        try {
            if (Files.size(refConfig) > MAX_JSON_CHECK_BYTES) {
                return false;
            }
            JsonNode root = LENIENT_JSONC.readTree(Files.readString(refConfig));
            if (root == null || !root.isObject()) {
                return false;
            }
            Path baseDir = refConfig.getParent() == null ? projectDir : refConfig.getParent();
            String relFromConfig = baseDir.relativize(projectDir.resolve(relTarget)).toString().replace('\\', '/');
            if (matchesTsPatternList(root.path("exclude"), relFromConfig)) {
                return false;
            }
            JsonNode files = root.path("files");
            if (files.isArray() && !files.isEmpty() && matchesTsPatternList(files, relFromConfig)) {
                return true;
            }
            JsonNode include = root.path("include");
            if (include.isArray() && !include.isEmpty()) {
                return matchesTsPatternList(include, relFromConfig);
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static boolean matchesTsPatternList(JsonNode array, String relTarget) {
        if (array == null || !array.isArray()) {
            return false;
        }
        String cleanTarget = relTarget.startsWith("./") ? relTarget.substring(2) : relTarget;
        for (JsonNode item : array) {
            String raw = item.asText("").strip().replace('\\', '/');
            if (raw.startsWith("./")) {
                raw = raw.substring(2);
            }
            if (raw.isEmpty()) {
                continue;
            }
            if (cleanTarget.equals(raw) || cleanTarget.startsWith(raw + "/")) {
                return true;
            }
            int globIdx = raw.indexOf('*');
            if (globIdx >= 0) {
                String prefix = raw.substring(0, globIdx);
                if (prefix.isEmpty() || cleanTarget.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean hasTsProjectReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return false;
        }
        try {
            if (Files.size(tsconfig) > MAX_JSON_CHECK_BYTES) {
                return false;
            }
            JsonNode root = LENIENT_JSONC.readTree(Files.readString(tsconfig));
            JsonNode references = root == null ? null : root.path("references");
            return references != null && references.isArray() && !references.isEmpty();
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private CheckPlan buildGoPlan(Path moduleDir, Path target) {
        if (!installed.test("go")) {
            return null;
        }
        String pkg = "./...";
        if (target != null && target.startsWith(moduleDir)) {
            boolean isDir = Files.isDirectory(target);
            Path rel = isDir ? moduleDir.relativize(target) : moduleDir.relativize(target.getParent());
            String slash = rel.toString().replace('\\', '/');
            if (isDir) {
                pkg = slash.isEmpty() ? "./..." : "./" + slash + "/...";
            } else {
                pkg = slash.isEmpty() ? "." : "./" + slash;
            }
        }
        List<String> cmd = buildPathCommand("go", List.of("vet", pkg));
        return new CheckPlan(Kind.GO, "go vet", moduleDir, cmd, FAST_TIMEOUT_SECONDS);
    }

    private CheckPlan buildPythonPlan(Path projectDir, Path target) {
        String targetArg = null;
        if (target != null && Files.isRegularFile(target) && target.startsWith(projectDir)) {
            targetArg = projectDir.relativize(target).toString().replace('\\', '/');
        }
        List<String> pyrightArgs = targetArg == null ? List.of() : List.of(targetArg);
        List<String> ruffArgs = new ArrayList<>(List.of("check", "--output-format", "concise"));
        if (targetArg != null) {
            ruffArgs.add(targetArg);
        }
        List<String> mypyArgs =
            new ArrayList<>(List.of("--show-column-numbers", "--no-error-summary", "--no-color-output"));
        mypyArgs.add(targetArg != null ? targetArg : ".");

        CheckPlan local = resolveLocalPythonChecker(projectDir, pyrightArgs, ruffArgs, mypyArgs);
        if (local != null) {
            return local;
        }
        if (installed.test("basedpyright")) {
            return new CheckPlan(Kind.PYTHON, "basedpyright", projectDir, buildPathCommand("basedpyright", pyrightArgs),
                FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("pyright")) {
            return new CheckPlan(Kind.PYTHON, "pyright", projectDir, buildPathCommand("pyright", pyrightArgs),
                FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("ruff")) {
            return new CheckPlan(Kind.PYTHON, "ruff", projectDir, buildPathCommand("ruff", ruffArgs),
                FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("mypy")) {
            return new CheckPlan(Kind.PYTHON, "mypy", projectDir, buildPathCommand("mypy", mypyArgs),
                FAST_TIMEOUT_SECONDS);
        }
        return resolvePythonCompileFallback(projectDir, targetArg);
    }

    private CheckPlan resolveLocalPythonChecker(Path projectDir, List<String> pyrightArgs, List<String> ruffArgs,
        List<String> mypyArgs) {
        Path localBased = findLocalPythonBinary(projectDir, "basedpyright", WINDOWS);
        if (localBased != null) {
            return new CheckPlan(Kind.PYTHON, "basedpyright", projectDir,
                buildExecutableCommand(localBased, pyrightArgs), FAST_TIMEOUT_SECONDS);
        }
        Path localPyright = findLocalPythonBinary(projectDir, "pyright", WINDOWS);
        if (localPyright != null) {
            return new CheckPlan(Kind.PYTHON, "pyright", projectDir, buildExecutableCommand(localPyright, pyrightArgs),
                FAST_TIMEOUT_SECONDS);
        }
        Path localRuff = findLocalPythonBinary(projectDir, "ruff", WINDOWS);
        if (localRuff != null) {
            return new CheckPlan(Kind.PYTHON, "ruff", projectDir, buildExecutableCommand(localRuff, ruffArgs),
                FAST_TIMEOUT_SECONDS);
        }
        Path localMypy = findLocalPythonBinary(projectDir, "mypy", WINDOWS);
        if (localMypy != null) {
            return new CheckPlan(Kind.PYTHON, "mypy", projectDir, buildExecutableCommand(localMypy, mypyArgs),
                FAST_TIMEOUT_SECONDS);
        }
        return null;
    }

    private CheckPlan resolvePythonCompileFallback(Path projectDir, String targetArg) {
        if (targetArg == null) {
            return null;
        }
        List<String> compileArgs = List.of("-m", "py_compile", targetArg);
        for (String bin : WINDOWS ? List.of("python", "python3") : List.of("python3", "python")) {
            Path localPy = findLocalPythonBinary(projectDir, bin, WINDOWS);
            if (localPy != null) {
                return new CheckPlan(Kind.PYTHON, "py_compile", projectDir,
                    buildExecutableCommand(localPy, compileArgs), FAST_TIMEOUT_SECONDS);
            }
        }
        for (String bin : WINDOWS ? List.of("python", "python3") : List.of("python3", "python")) {
            if (installed.test(bin)) {
                return new CheckPlan(Kind.PYTHON, "py_compile", projectDir, buildPathCommand(bin, compileArgs),
                    FAST_TIMEOUT_SECONDS);
            }
        }
        return null;
    }

    /** 在工作区范围内优先查找 .venv / venv 内的工具可执行文件（支持 Windows Scripts/ 与 POSIX bin/）。 */
    Path findLocalPythonBinary(Path startDir, String binary, boolean windows) {
        Path cursor = startDir != null && startDir.startsWith(workspace) ? startDir : workspace;
        String binDirName = windows ? "Scripts" : "bin";
        while (cursor != null && cursor.startsWith(workspace)) {
            for (String venvName : PYTHON_VENV_DIRS) {
                Path binDir = cursor.resolve(venvName).resolve(binDirName);
                if (!Files.isDirectory(binDir)) {
                    continue;
                }
                if (windows) {
                    for (String suffix : WINDOWS_BIN_SUFFIXES) {
                        Path candidate = binDir.resolve(binary + suffix);
                        if (Files.isRegularFile(candidate)) {
                            return candidate;
                        }
                    }
                } else {
                    Path candidate = binDir.resolve(binary);
                    if (Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private CheckPlan buildRustPlan(Path cargoDir) {
        if (!installed.test("cargo")) {
            return null;
        }
        List<String> cmd = buildPathCommand("cargo", List.of("check", "--tests", "--message-format=short"));
        return new CheckPlan(Kind.RUST, "cargo check", cargoDir, cmd, BUILD_TIMEOUT_SECONDS);
    }

    private CheckPlan buildMavenPlan(Path moduleDir) {
        Path rootPomDir = findMavenAggregatorRoot(moduleDir);
        Path wrapper = findWrapper(rootPomDir, WINDOWS ? "mvnw.cmd" : "mvnw");
        if (wrapper == null && !installed.test("mvn")) {
            return null;
        }
        List<String> args = new ArrayList<>();
        args.add("test-compile");
        args.add("-B");
        if (!moduleDir.equals(rootPomDir) && moduleDir.startsWith(rootPomDir)) {
            String moduleRel = rootPomDir.relativize(moduleDir).toString().replace('\\', '/');
            args.add("-pl");
            args.add(moduleRel);
            args.add("-am");
        }
        List<String> cmd = wrapper != null ? buildWrapperCommand(wrapper, args) : buildPathCommand("mvn", args);
        return new CheckPlan(Kind.MAVEN, "maven", rootPomDir, cmd, BUILD_TIMEOUT_SECONDS);
    }

    /** 向上查找真正通过 {@code <modules>} 聚合当前模块的顶层父 POM，避免把无关祖先 POM 误当聚合根。 */
    private Path findMavenAggregatorRoot(Path moduleDir) {
        Path root = moduleDir;
        Path cursor = moduleDir.getParent();
        while (cursor != null && cursor.startsWith(workspace)) {
            Path pom = cursor.resolve("pom.xml");
            if (Files.isRegularFile(pom) && pomDeclaresModule(pom, cursor, root)) {
                root = cursor;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return root;
    }

    private static boolean pomDeclaresModule(Path pomFile, Path pomDir, Path childDir) {
        try {
            if (!Files.isRegularFile(pomFile) || Files.size(pomFile) > MAX_BUILD_CONFIG_BYTES) {
                return false;
            }
            String xml = stripXmlComments(Files.readString(pomFile));
            int modulesStart = xml.indexOf("<modules>");
            if (modulesStart < 0) {
                return false;
            }
            Path normalizedChild = childDir.toAbsolutePath().normalize();
            int pos = modulesStart;
            while (pos < xml.length()) {
                int open = xml.indexOf("<module>", pos);
                if (open < 0) {
                    break;
                }
                int valueStart = open + "<module>".length();
                int close = xml.indexOf("</module>", valueStart);
                if (close < 0) {
                    break;
                }
                String declared = xml.substring(valueStart, close).strip().replace('\\', '/');
                if (!declared.isEmpty()) {
                    Path candidate = pomDir.resolve(declared).toAbsolutePath().normalize();
                    if (normalizedChild.equals(candidate) || normalizedChild.startsWith(candidate)) {
                        return true;
                    }
                }
                pos = close + "</module>".length();
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private CheckPlan buildGradlePlan(Path moduleDir, Path target) {
        Path settingsDir = findAncestorWithAny(moduleDir, List.of("settings.gradle.kts", "settings.gradle"));
        Path rootDir = settingsDir != null ? settingsDir : moduleDir;
        Path wrapper = findWrapper(rootDir, WINDOWS ? "gradlew.bat" : "gradlew");
        if (wrapper == null && !installed.test("gradle")) {
            return null;
        }
        boolean kotlinTarget = target != null && target.getFileName() != null
            && (target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kt")
                || target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kts"));
        String baseTask = kotlinTarget ? "compileTestKotlin" : "compileTestJava";
        String task = baseTask;
        if (!moduleDir.equals(rootDir) && moduleDir.startsWith(rootDir)) {
            String rel = rootDir.relativize(moduleDir).toString().replace('\\', '/');
            if (!rel.isBlank()) {
                task = ":" + rel.replace('/', ':') + ":" + baseTask;
            }
        }
        List<String> args = List.of(task, "--console=plain");
        List<String> cmd = wrapper != null ? buildWrapperCommand(wrapper, args) : buildPathCommand("gradle", args);
        return new CheckPlan(Kind.GRADLE, "gradle", rootDir, cmd, BUILD_TIMEOUT_SECONDS);
    }

    private Path findWrapper(Path rootDir, String fileName) {
        Path candidate = rootDir.resolve(fileName);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    private List<String> buildWrapperCommand(Path wrapper, List<String> args) {
        if (WINDOWS) {
            List<String> cmd = new ArrayList<>();
            cmd.add("cmd");
            cmd.add("/c");
            cmd.add(wrapper.toAbsolutePath().toString());
            cmd.addAll(args);
            return List.copyOf(cmd);
        }
        List<String> cmd = new ArrayList<>();
        if (Files.isExecutable(wrapper)) {
            cmd.add(wrapper.toAbsolutePath().toString());
        } else {
            cmd.add("sh");
            cmd.add(wrapper.toAbsolutePath().toString());
        }
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    private List<String> buildExecutableCommand(Path executable, List<String> args) {
        String name = executable.getFileName().toString().toLowerCase(Locale.ROOT);
        if (WINDOWS && (name.endsWith(".cmd") || name.endsWith(".bat"))) {
            List<String> cmd = new ArrayList<>();
            cmd.add("cmd");
            cmd.add("/c");
            cmd.add(executable.toAbsolutePath().toString());
            cmd.addAll(args);
            return List.copyOf(cmd);
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(executable.toAbsolutePath().toString());
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    private List<String> buildPathCommand(String binary, List<String> args) {
        List<String> cmd = new ArrayList<>();
        if (WINDOWS && !customRunner) {
            Path resolved = resolveOnPath(binary);
            if (resolved != null) {
                return buildExecutableCommand(resolved, args);
            }
        }
        cmd.add(binary);
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    private Path findAncestorWith(Path startDir, String fileName) {
        return findAncestorWithAny(startDir, List.of(fileName));
    }

    private Path findAncestorWithAny(Path startDir, List<String> fileNames) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            for (String fileName : fileNames) {
                if (Files.exists(cursor.resolve(fileName))) {
                    return cursor;
                }
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private Path resolveWithinWorkspace(String relative) {
        try {
            Path resolved = workspace.resolve(relative).normalize();
            return mapToWorkspacePath(resolved);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 同时兼容原始工作区路径与 macOS {@code /var -> /private/var} 等真实路径前缀。 */
    private Path mapToWorkspacePath(Path candidate) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (normalized.startsWith(workspace)) {
            return normalized;
        }
        if (!realWorkspace.equals(workspace) && normalized.startsWith(realWorkspace)) {
            return workspace.resolve(realWorkspace.relativize(normalized)).normalize();
        }
        return null;
    }

    private List<DiagnosticEntry> parseDiagnostics(String output, Path workingDir, Kind kind) {
        if (kind == Kind.JAVASCRIPT) {
            List<DiagnosticEntry> jsEntries = parseNodeCheckDiagnostics(output, workingDir);
            if (!jsEntries.isEmpty()) {
                return jsEntries;
            }
        }
        List<DiagnosticEntry> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> rawLines = output.lines().toList();
        for (int i = 0; i < rawLines.size(); i++) {
            String stripped = rawLines.get(i).strip();
            if (stripped.isEmpty()) {
                continue;
            }
            DiagnosticEntry entry = parseSingleLine(stripped, workingDir, kind);
            if (entry == null) {
                continue;
            }
            // Maven javac 常在后续 1-2 行紧跟 symbol: 与 location: 说明，合并进来便于精准定位
            List<String> details = collectJavacContinuationDetails(rawLines, i + 1);
            if (!details.isEmpty()) {
                entry = new DiagnosticEntry(entry.path, entry.line, entry.column, entry.severity,
                    entry.message + " (" + String.join("; ", details) + ")");
            }
            String key = entry.formatWithColumn();
            if (seen.add(key)) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty() && kind == Kind.PYTHON) {
            return parsePythonCompileDiagnostics(rawLines, workingDir);
        }
        return entries;
    }

    private static List<String> collectJavacContinuationDetails(List<String> rawLines, int startIdx) {
        List<String> details = new ArrayList<>(2);
        int end = Math.min(rawLines.size(), startIdx + 2);
        for (int j = startIdx; j < end; j++) {
            String candidate = rawLines.get(j).strip();
            if (candidate.startsWith("[ERROR]")) {
                candidate = candidate.substring("[ERROR]".length()).strip();
            }
            if (candidate.startsWith("symbol:") || candidate.startsWith("符号:") || candidate.startsWith("location:")
                || candidate.startsWith("位置:")) {
                details.add(candidate);
            } else {
                break;
            }
        }
        return details;
    }

    private List<DiagnosticEntry> parsePythonCompileDiagnostics(List<String> rawLines, Path workingDir) {
        List<DiagnosticEntry> entries = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            String line = rawLines.get(i).strip();
            Matcher sorry = PYTHON_COMPILE_SORRY.matcher(line);
            if (sorry.matches()) {
                entries.add(new DiagnosticEntry(normalizeDiagnosticPath(sorry.group(2), workingDir, Kind.PYTHON),
                    parsePositiveInt(sorry.group(3)), 0, Severity.ERROR, sorry.group(1).strip()));
                continue;
            }
            Matcher fileLoc = PYTHON_COMPILE_FILE_LINE.matcher(line);
            if (!fileLoc.matches()) {
                continue;
            }
            String message = "SyntaxError";
            int lookahead = Math.min(rawLines.size(), i + 6);
            for (int j = i + 1; j < lookahead; j++) {
                String next = rawLines.get(j).strip();
                if (next.contains("Error:") || next.contains("SyntaxError") || next.contains("IndentationError")) {
                    message = next;
                    break;
                }
            }
            entries.add(new DiagnosticEntry(normalizeDiagnosticPath(fileLoc.group(1), workingDir, Kind.PYTHON),
                parsePositiveInt(fileLoc.group(2)), 0, Severity.ERROR, message));
        }
        return entries;
    }

    private List<DiagnosticEntry> parseNodeCheckDiagnostics(String output, Path workingDir) {
        List<String> rawLines = output.lines().toList();
        List<DiagnosticEntry> entries = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            Matcher loc = NODE_CHECK_LOCATION.matcher(rawLines.get(i).strip());
            if (!loc.matches()) {
                continue;
            }
            String rawPath = loc.group(1).strip();
            if (rawPath.startsWith("node:") || rawPath.startsWith("http://") || rawPath.startsWith("https://")) {
                continue;
            }
            int line = parsePositiveInt(loc.group(2));
            int col = 0;
            String message = "";
            int lookaheadEnd = Math.min(rawLines.size(), i + 8);
            for (int j = i + 1; j < lookaheadEnd; j++) {
                String candidate = rawLines.get(j);
                String trimmed = candidate.strip();
                if (col == 0 && !trimmed.isEmpty() && trimmed.chars().allMatch(c -> c == '^')) {
                    col = candidate.indexOf('^') + 1;
                    continue;
                }
                Matcher err = NODE_CHECK_ERROR.matcher(trimmed);
                if (err.matches()) {
                    message = err.group(1).strip();
                    break;
                }
            }
            if (!message.isEmpty()) {
                entries.add(new DiagnosticEntry(normalizeDiagnosticPath(rawPath, workingDir, Kind.JAVASCRIPT), line,
                    col, Severity.ERROR, message));
                break;
            }
        }
        return entries;
    }

    private DiagnosticEntry parseSingleLine(String line, Path workingDir, Kind kind) {
        Matcher maven = MAVEN_ERROR_LINE.matcher(line);
        if (maven.matches()) {
            String path = normalizeDiagnosticPath(maven.group(1), workingDir, kind);
            return new DiagnosticEntry(path, parsePositiveInt(maven.group(2)), parsePositiveInt(maven.group(3)),
                Severity.ERROR, maven.group(4).strip());
        }
        Matcher tsc = TSC_PAREN_LINE.matcher(line);
        if (tsc.matches()) {
            String path = normalizeDiagnosticPath(tsc.group(1), workingDir, kind);
            String message = tsc.group(4).strip();
            return new DiagnosticEntry(path, parsePositiveInt(tsc.group(2)), parsePositiveInt(tsc.group(3)),
                classifySeverity(Kind.TYPESCRIPT, message), message);
        }
        Matcher pyright = PYRIGHT_LINE.matcher(line);
        if (pyright.matches()) {
            String path = normalizeDiagnosticPath(pyright.group(1), workingDir, kind);
            String level = pyright.group(4);
            Severity severity =
                "error".equals(level) ? Severity.ERROR : ("warning".equals(level) ? Severity.WARNING : Severity.INFO);
            return new DiagnosticEntry(path, parsePositiveInt(pyright.group(2)), parsePositiveInt(pyright.group(3)),
                severity, level + ": " + pyright.group(5).strip());
        }
        Matcher std = STANDARD_LINE.matcher(line);
        if (std.matches()) {
            String rawPath = std.group(1).strip();
            if (rawPath.startsWith("http://") || rawPath.startsWith("https://") || rawPath.startsWith("[")) {
                return null;
            }
            String path = normalizeDiagnosticPath(rawPath, workingDir, kind);
            String message = std.group(4).strip();
            return new DiagnosticEntry(path, parsePositiveInt(std.group(2)), parsePositiveInt(std.group(3)),
                classifySeverity(kind, message), message);
        }
        return null;
    }

    private static int parsePositiveInt(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(text.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Severity classifySeverity(Kind kind, String message) {
        String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (lower.startsWith("warning:") || lower.startsWith("warning[") || lower.startsWith("warning ")) {
            return Severity.WARNING;
        }
        if (lower.startsWith("info:") || lower.startsWith("information:") || lower.startsWith("note:")
            || lower.startsWith("help:")) {
            return Severity.INFO;
        }
        if (kind == Kind.PYTHON) {
            if (lower.contains("syntaxerror") || lower.startsWith("error:")) {
                return Severity.ERROR;
            }
            Matcher ruff = RUFF_CODE.matcher(message);
            if (ruff.matches()) {
                String code = ruff.group(1);
                boolean blocking = code.startsWith("E9") || code.equals("F821") || code.equals("F822")
                    || code.equals("F823") || code.equals("F831") || code.startsWith("F63") || code.startsWith("F70")
                    || code.startsWith("PLE");
                return blocking ? Severity.ERROR : Severity.WARNING;
            }
        }
        return Severity.ERROR;
    }

    private String normalizeDiagnosticPath(String rawPath, Path workingDir, Kind kind) {
        String cleaned = rawPath.strip();
        // Windows Maven 偶尔输出 /C:/path/Foo.java
        if (cleaned.length() >= 3 && cleaned.charAt(0) == '/' && cleaned.charAt(2) == ':') {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.startsWith("./") || cleaned.startsWith(".\\")) {
            cleaned = cleaned.substring(2);
        }
        try {
            Path parsed = Path.of(cleaned);
            Path resolved = parsed.isAbsolute() ? parsed.normalize() : workingDir.resolve(parsed).normalize();
            // Cargo workspace 成员 crate 输出相对 workspace 根路径，若 workingDir 下不存在则回退按 Cargo workspace root 解析
            if (!parsed.isAbsolute() && kind == Kind.RUST && !Files.exists(resolved)) {
                Path cargoRoot = findCargoWorkspaceRoot(workingDir);
                if (cargoRoot != null) {
                    Path fromCargoRoot = cargoRoot.resolve(parsed).normalize();
                    if (Files.exists(fromCargoRoot) || mapToWorkspacePath(fromCargoRoot) != null) {
                        resolved = fromCargoRoot;
                    }
                }
            }
            Path mapped = mapToWorkspacePath(resolved);
            if (mapped != null) {
                return toRelativeSlash(mapped);
            }
        } catch (RuntimeException ignored) {
            // 保持原始规范化文本
        }
        return cleaned.replace('\\', '/');
    }

    private Path findCargoWorkspaceRoot(Path startDir) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            Path cargoToml = cursor.resolve("Cargo.toml");
            if (Files.isRegularFile(cargoToml) && fileContainsText(cargoToml, "[workspace]")) {
                return cursor;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static boolean fileContainsText(Path file, String needle) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_BUILD_CONFIG_BYTES) {
                return false;
            }
            return Files.readString(file).contains(needle);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private String extractMavenSummaryError(String output) {
        List<String> errors = output.lines().map(String::strip).filter(line -> line.startsWith("[ERROR]"))
            .map(line -> line.substring("[ERROR]".length()).strip())
            .filter(line -> !line.isEmpty() && !line.startsWith("->") && !line.startsWith("To see")
                && !line.startsWith("Re-run") && !line.startsWith("For more") && !line.startsWith("[Help"))
            .limit(8).toList();
        if (errors.isEmpty()) {
            return "";
        }
        return "ERROR: Maven 检查失败：\n" + String.join("\n", errors);
    }

    private String summarizeFailureOutput(String output) {
        List<String> lines = output.lines().map(String::strip).filter(line -> !line.isEmpty()).limit(8).toList();
        return String.join("\n", lines);
    }

    String toRelativeSlash(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.startsWith(workspace)) {
            return workspace.relativize(normalized).toString().replace('\\', '/');
        }
        if (!realWorkspace.equals(workspace) && normalized.startsWith(realWorkspace)) {
            return realWorkspace.relativize(normalized).toString().replace('\\', '/');
        }
        return normalized.toString().replace('\\', '/');
    }

    static boolean samePath(String a, String b) {
        String normA = a.replace('\\', '/');
        String normB = b.replace('\\', '/');
        return WINDOWS ? normA.equalsIgnoreCase(normB) : normA.equals(normB);
    }

    private static String formatEntries(List<DiagnosticEntry> entries) {
        return String.join("\n", entries.stream().map(DiagnosticEntry::format).toList());
    }

    private static boolean onPath(String name) {
        return resolveOnPath(name) != null;
    }

    private static Path resolveOnPath(String name) {
        String path = ExecutablePath.inherited(System.getenv());
        if (path == null || path.isBlank()) {
            return null;
        }
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), name, WINDOWS)
            .filter(Files::isRegularFile).findFirst().orElse(null);
    }

    private static String runProcess(Path directory, List<String> command, long timeoutSeconds) {
        ProcessOutcome outcome = runProcessOutcomeMillis(directory, command, TimeUnit.SECONDS.toMillis(timeoutSeconds));
        return outcome.timedOut() ? TIMEOUT_SENTINEL : outcome.output();
    }

    /** 启动检查器前对齐项目 JDK、防止自建覆盖 classpath，并在 JDK 23+ 遇无显式处理器路径的 Lombok Maven 工程时补 -Dmaven.compiler.proc=full。 */
    static List<String> prepareProcessEnvironmentAndCommand(Path directory, List<String> command,
        Map<String, String> environment) {
        BuildToolEnvironment.applyTo(environment, command, directory);
        BuildToolEnvironment.applyMavenIncrementalGuard(environment, command, directory);
        if (directory == null || command == null || command.isEmpty() || !isMavenCommand(command)) {
            return command;
        }
        int effectiveMajor = BuildToolEnvironment.effectiveJavaMajor(environment);
        if (effectiveMajor < JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return command;
        }
        if (command.stream().anyMatch(arg -> arg != null && arg.startsWith("-Dmaven.compiler.proc="))) {
            return command;
        }
        if (hasLombokDependency(directory, command) && !hasAnnotationProcessorPaths(directory, command)) {
            List<String> augmented = new ArrayList<>(command);
            augmented.add(MAVEN_PROC_FULL);
            return List.copyOf(augmented);
        }
        return command;
    }

    private static boolean isMavenCommand(List<String> command) {
        for (String token : command) {
            if (token == null) {
                continue;
            }
            String lower = token.replace('\\', '/').toLowerCase(Locale.ROOT);
            int slash = lower.lastIndexOf('/');
            String name = slash >= 0 ? lower.substring(slash + 1) : lower;
            if ("mvn".equals(name) || "mvn.cmd".equals(name) || "mvnw".equals(name) || "mvnw.cmd".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLombokDependency(Path directory, List<String> command) {
        for (Path pom : candidateMavenPoms(directory, command)) {
            String xml = readXmlWithoutComments(pom);
            if (xml.contains("org.projectlombok") || xml.contains("<artifactId>lombok</artifactId>")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnnotationProcessorPaths(Path directory, List<String> command) {
        for (Path pom : candidateMavenPoms(directory, command)) {
            if (readXmlWithoutComments(pom).contains("<annotationProcessorPaths>")) {
                return true;
            }
        }
        return false;
    }

    private static List<Path> candidateMavenPoms(Path directory, List<String> command) {
        List<Path> poms = new ArrayList<>();
        if (directory == null) {
            return poms;
        }
        Path rootPom = directory.resolve("pom.xml");
        if (Files.isRegularFile(rootPom)) {
            poms.add(rootPom);
        }
        if (command != null) {
            for (int i = 0; i < command.size(); i++) {
                String tok = command.get(i);
                String modArg = null;
                if (("-pl".equals(tok) || "--projects".equals(tok)) && i + 1 < command.size()) {
                    modArg = command.get(i + 1);
                } else if (tok != null && (tok.startsWith("-pl=") || tok.startsWith("--projects="))) {
                    modArg = tok.substring(tok.indexOf('=') + 1);
                }
                if (modArg != null) {
                    for (String mod : modArg.split(",")) {
                        String clean = mod.strip();
                        if (!clean.isEmpty()) {
                            Path subPom = directory.resolve(clean).resolve("pom.xml").normalize();
                            if (subPom.startsWith(directory) && Files.isRegularFile(subPom)) {
                                poms.add(subPom);
                            }
                        }
                    }
                }
            }
        }
        return poms;
    }

    private static String readXmlWithoutComments(Path pom) {
        try {
            if (!Files.isRegularFile(pom) || Files.size(pom) > MAX_BUILD_CONFIG_BYTES) {
                return "";
            }
            return stripXmlComments(Files.readString(pom));
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    private static ProcessOutcome runProcessOutcomeMillis(Path directory, List<String> command, long timeoutMillis) {
        Process process = null;
        try {
            ProcessBuilder builder =
                new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
            List<String> effective = prepareProcessEnvironmentAndCommand(directory, command, builder.environment());
            if (!effective.equals(command)) {
                builder.command(effective);
            }
            process = builder.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 进程可能已立即退出
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            InputStream stream = process.getInputStream();
            Thread drainer = Thread.ofVirtual().start(() -> drainBounded(stream, buffer));
            boolean finished = process.waitFor(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
            if (!finished) {
                terminateProcessSafely(process);
                drainer.join(TIMEOUT_DRAIN_JOIN_MILLIS);
                return new ProcessOutcome(-1, "", true);
            }
            drainer.join(5000);
            return new ProcessOutcome(process.exitValue(), ProcessSupport.decode(buffer.toByteArray()), false);
        } catch (IOException e) {
            return new ProcessOutcome(-1, "ERROR: 无法启动检查器进程: " + e.getMessage(), false);
        } catch (InterruptedException e) {
            if (process != null) {
                terminateProcessSafely(process);
            }
            Thread.currentThread().interrupt();
            return new ProcessOutcome(-1, "", false);
        }
    }

    /** 清理子进程树前临时清除中断位，避免 Windows taskkill / POSIX ps 清理命令被自身中断导致孤儿进程残留。 */
    private static void terminateProcessSafely(Process process) {
        boolean interrupted = Thread.interrupted();
        try {
            ProcessSupport.terminate(process);
            try {
                process.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void drainBounded(InputStream stream, ByteArrayOutputStream buffer) {
        try {
            byte[] bytes = ProcessSupport.readBoundedBytes(stream, MAX_CAPTURE_BYTES);
            buffer.write(bytes);
        } catch (IOException ignored) {
            // 进程被终止时流会关闭，忽略即可
        }
    }

    private static final class InMemoryJavaSource extends SimpleJavaFileObject {
        private final String code;

        private InMemoryJavaSource(Path file, String code) {
            super(toJavaUri(file), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }

        private static URI toJavaUri(Path file) {
            String name = file.getFileName() == null ? "Inline.java" : file.getFileName().toString();
            String safeName = name.endsWith(".java") ? name : name + ".java";
            return URI.create("string:///" + safeName.replaceAll("[^A-Za-z0-9._-]", "_"));
        }
    }

    enum Kind {
        TYPESCRIPT, JAVASCRIPT, MAVEN, GRADLE, GO, PYTHON, RUST
    }

    public enum Severity {
        ERROR, WARNING, INFO
    }

    record CheckPlan(Kind kind, String label, Path workingDir, List<String> command, long timeoutSeconds) {
    }

    record StructuredOutcome(List<DiagnosticEntry> entries, boolean timedOut, int exitCode) {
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

    private record ProcessOutcome(int exitCode, String output, boolean timedOut) {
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
