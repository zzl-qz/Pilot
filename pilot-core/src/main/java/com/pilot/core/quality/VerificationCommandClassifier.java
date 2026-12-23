package com.pilot.core.quality;

import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck.Kind;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 工程验证命令主分类器：解析 `&&` 串行链、过滤探针与跳测参数，并对 JVM、Python、Go、Rust、.NET 等工具链定级
 */
final class VerificationCommandClassifier {

    private static final Set<String> RUN_WRAPPERS = Set.of("uv", "poetry", "pipenv"); // 通过 `run` 转发的运行环境包装器
    private static final Set<String> INSPECTION_FLAGS = Set.of(
            "-v", "--version", "-version", "version", "-h", "--help", "help",
            "--dry-run", "--list-tests", "--listtests"); // 版本、帮助与仅列举探针选项
    private static final Set<String> DISCOVERY_FLAGS = Set.of(
            "--list", "--listtests", "--list-tests", "--collect-only", "--collectonly", "--co",
            "--no-run", "--dry-run", "--test-dry-run", "--showconfig"); // 仅发现不执行的测试标志
    private static final Set<String> MAVEN_BUILD_GOALS = Set.of("compile", "package", "install"); // Maven 构建类生命周期目标
    private static final Set<String> PYTHON_TEST_MODULES = Set.of("unittest", "doctest"); // Python 内置测试模块
    private static final Set<String> PYTHON_BUILD_MODULES = Set.of("compileall", "py_compile"); // Python 编译模块
    private static final Set<String> PYTHON_ANALYZER_MODULES = Set.of("mypy", "pyright", "ruff", "flake8", "pylint"); // Python 静态分析模块
    private static final List<String> GRADLE_TEST_PREFIXES = List.of("unit", "integration", "functional", "e2e", "smoke"); // Gradle 测试任务前缀
    private static final List<String> GRADLE_VARIANT_TEST_SUFFIXES = List.of(
            "unittest", "instrumentationtest", "connectedtest"); // Gradle 变体测试后缀

    private VerificationCommandClassifier() {
    }

    static Kind classifyCommand(String command, Path workingDir) {
        return classifyCommandInternal(command, workingDir, 0);
    }

    static Kind classifyCommandInternal(String command, Path workingDir, int depth) {
        if (command == null || command.isBlank()) {
            return Kind.OTHER;
        }
        String trimmed = command.strip();
        if (trimmed.contains("\n") || trimmed.contains("\r")) {
            return Kind.OTHER;
        }
        // 仅允许 && 串行链；管道、分号、|| 或后台 & 可能掩盖上游测试失败退出码，一律保守判 OTHER
        List<String> rawSegments = ShellCommandSupport.splitAndChain(trimmed).orElse(List.of());
        if (rawSegments.isEmpty()) {
            return Kind.OTHER;
        }
        Path currentDir = workingDir == null ? null : workingDir.toAbsolutePath().normalize();
        Kind best = Kind.OTHER;
        for (String rawSegment : rawSegments) {
            List<String> origTokens = ShellCommandSupport.tokenizeQuoted(rawSegment.replace('\\', '/'));
            List<String> lowerTokens = origTokens.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
            if (currentDir != null && lowerTokens.size() == 2
                    && "cd".equals(ShellCommandSupport.bare(lowerTokens.getFirst()))) {
                try {
                    currentDir = currentDir.resolve(origTokens.get(1)).toAbsolutePath().normalize();
                } catch (InvalidPathException ignored) {
                    currentDir = null;
                }
                continue;
            }
            Kind kind = classifyTokens(lowerTokens, origTokens, currentDir, depth);
            if (kind == Kind.TEST && doesNotExecuteTests(lowerTokens)) {
                continue;
            }
            if (priority(kind) > priority(best)) {
                best = kind;
            }
        }
        return best;
    }

    private static Kind classifyTokens(List<String> tokens) {
        return classifyTokens(tokens, tokens, null, 0);
    }

    private static Kind classifyTokens(List<String> tokens, List<String> origTokens, Path workingDir, int depth) {
        int rawSize = tokens.size();
        tokens = ShellCommandSupport.stripEnvPrefix(tokens);
        int strippedOffset = rawSize - tokens.size();
        List<String> origTrimmed = origTokens != null && origTokens.size() == rawSize
                ? origTokens.subList(strippedOffset, origTokens.size()) : tokens;
        if (tokens.isEmpty()) {
            return Kind.OTHER;
        }
        String executable = ShellCommandSupport.bare(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (hasInspectionProbe(executable, args)) {
            return Kind.OTHER;
        }
        if (ShellCommandSupport.isShellWrapper(executable)) {
            return classifyShellWrapper(args);
        }
        if (RUN_WRAPPERS.contains(executable)) {
            List<String> origArgs = origTrimmed.subList(1, origTrimmed.size());
            return args.size() >= 2 && "run".equals(args.getFirst())
                    ? classifyTokens(args.subList(1, args.size()), origArgs.subList(1, origArgs.size()),
                            workingDir, depth)
                    : Kind.OTHER;
        }
        if ("bundle".equals(executable)) {
            List<String> origArgs = origTrimmed.subList(1, origTrimmed.size());
            return args.size() >= 2 && "exec".equals(args.getFirst())
                    ? classifyTokens(args.subList(1, args.size()), origArgs.subList(1, origArgs.size()),
                            workingDir, depth)
                    : Kind.OTHER;
        }
        if (VerificationRunnerClassifier.isPackageManager(executable)) {
            return VerificationRunnerClassifier.classifyPackageManager(args, origTrimmed, workingDir, depth);
        }
        return classifyDirectExecutable(executable, tokens, args);
    }

    private static boolean doesNotExecuteTests(List<String> tokens) {
        List<String> invocation = ShellCommandSupport.stripEnvPrefix(tokens);
        if (invocation.isEmpty()) {
            return false;
        }
        String executable = ShellCommandSupport.bare(invocation.getFirst());
        if (invocation.stream().anyMatch(arg -> DISCOVERY_FLAGS.contains(arg)
                || (arg.endsWith("=true") && DISCOVERY_FLAGS.contains(arg.substring(0, arg.length() - 5)))
                || ShellCommandSupport.matchesSkipTestsPattern(arg))) {
            return true;
        }
        if ("go".equals(executable)
                && invocation.stream().anyMatch(a -> "-list".equals(a) || a.startsWith("-list=") || "-c".equals(a))) {
            return true;
        }
        if ("ctest".equals(executable) && invocation.contains("-n")) {
            return true;
        }
        for (int i = 1; i < invocation.size(); i++) {
            if ("vitest".equals(ShellCommandSupport.bare(invocation.get(i - 1))) && "list".equals(invocation.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasInspectionProbe(String executable, List<String> args) {
        boolean verboseTest = "pytest".equals(executable)
                || ("go".equals(executable) && args.contains("test"))
                || args.contains("pytest");
        return args.stream().anyMatch(arg -> INSPECTION_FLAGS.contains(arg) && !(verboseTest && "-v".equals(arg)));
    }

    /**
     * 仅放行直接调用仓库构建包装脚本（`mvnw`/`gradlew`）或 `bash -n` 语法检查；拒绝 `-c`/`-lc` 及任意脚本
     */
    private static Kind classifyShellWrapper(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        if ("-n".equals(args.getFirst()) && args.size() >= 2 && !args.get(1).startsWith("-")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (args.getFirst().startsWith("-")) {
            return Kind.OTHER;
        }
        String script = ShellCommandSupport.bare(args.getFirst());
        if (!ShellCommandSupport.isBuildWrapperScript(script)) {
            return Kind.OTHER;
        }
        return classifyTokens(args);
    }

    private static Kind classifyDirectExecutable(String executable, List<String> tokens, List<String> args) {
        if (ToolNames.RUN_E2E_SPEC.equals(executable)) {
            return Kind.TEST;
        }
        if ("mvn".equals(executable) || "mvnw".equals(executable)) {
            return classifyMaven(args);
        }
        if ("gradle".equals(executable) || "gradlew".equals(executable)) {
            return classifyGradle(args);
        }
        Kind runnerOrJs = VerificationRunnerClassifier.classifyDirectRunnerOrAnalyzer(executable, tokens, args);
        if (runnerOrJs != null) {
            return runnerOrJs;
        }
        if ("java".equals(executable)) {
            return args.stream().anyMatch(token -> token.contains("junit")) ? Kind.TEST : Kind.OTHER;
        }
        return classifyNativeAndMiscTools(executable, args);
    }

    private static Kind classifyNativeAndMiscTools(String executable, List<String> args) {
        return switch (executable) {
            case "pytest" -> ShellCommandSupport.hasAnyFlag(args, ShellCommandSupport.PYTEST_DRY_RUN_FLAGS)
                    ? Kind.OTHER : Kind.TEST;
            case "ctest" -> args.contains("--show-only") || args.contains("-n") ? Kind.OTHER : Kind.TEST;
            case "python", "python3" -> classifyPython(args);
            case "javac", "rustc" -> args.isEmpty() ? Kind.OTHER : Kind.BUILD;
            case "go" -> classifyGo(args);
            case "cargo" -> classifyCargo(args);
            case "dotnet" -> classifyDotnet(args);
            case "swift", "bazel", "bazelisk" -> firstArgKind(args, "test", "build");
            case "mix" -> firstArgKind(args, "test", "compile");
            case "cmake" -> args.contains("--build") ? Kind.BUILD : Kind.OTHER;
            case "deno" -> classifyDeno(args);
            case "make" -> classifyMake(args);
            case "git" -> args.size() >= 2 && "diff".equals(args.getFirst()) && args.contains("--check")
                    ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind firstArgKind(List<String> args, String testArg, String buildArg) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        if (testArg.equals(args.getFirst())) {
            return Kind.TEST;
        }
        return buildArg.equals(args.getFirst()) ? Kind.BUILD : Kind.OTHER;
    }

    private static Kind classifyMaven(List<String> args) {
        boolean testsSkipped = ShellCommandSupport.hasMavenSkipTestFlag(args);
        Kind best = Kind.OTHER;
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            String goal = ShellCommandSupport.lastSegment(arg);
            Kind candidate = Kind.OTHER;
            if ("test".equals(goal)) {
                candidate = testsSkipped ? Kind.OTHER : Kind.TEST;
            } else if ("verify".equals(goal)) {
                candidate = testsSkipped ? Kind.BUILD : Kind.TEST;
            } else if (MAVEN_BUILD_GOALS.contains(goal)) {
                candidate = Kind.BUILD;
            } else if ("check".equals(goal) || goal.endsWith("check")) {
                candidate = Kind.STATIC_ANALYSIS;
            }
            if (priority(candidate) > priority(best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static Kind classifyGradle(List<String> args) {
        if (args.contains("-m")) {
            return Kind.OTHER;
        }
        boolean testExcluded = isGradleTaskExcluded(args, "test");
        Kind best = Kind.OTHER;
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            String task = ShellCommandSupport.lastSegment(arg).replace("-", "").replace("_", "");
            Kind candidate = Kind.OTHER;
            if (isGradleTestTask(task)) {
                candidate = testExcluded && "test".equals(task) ? Kind.OTHER : Kind.TEST;
            } else if ("build".equals(task) || "assemble".equals(task) || task.startsWith("compile")) {
                candidate = Kind.BUILD;
            } else if ("check".equals(task) || task.contains("lint") || task.contains("check")
                    || task.contains("detekt")) {
                candidate = Kind.STATIC_ANALYSIS;
            }
            if (priority(candidate) > priority(best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean isGradleTaskExcluded(List<String> args, String targetTask) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (("-x".equals(arg) || "--exclude-task".equals(arg)) && i + 1 < args.size()
                    && targetTask.equals(ShellCommandSupport.lastSegment(args.get(i + 1)))) {
                return true;
            }
            if (arg.startsWith("-x") && arg.length() > 2
                    && targetTask.equals(ShellCommandSupport.lastSegment(arg.substring(2)))) {
                return true;
            }
            if (arg.startsWith("--exclude-task=")
                    && targetTask.equals(ShellCommandSupport.lastSegment(arg.substring("--exclude-task=".length())))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGradleTestTask(String task) {
        if ("test".equals(task)) {
            return true;
        }
        if (GRADLE_TEST_PREFIXES.stream().anyMatch(prefix -> task.equals(prefix + "test"))) {
            return true;
        }
        // Android 变体任务（如 testDebugUnitTest）须同时命中明确测试后缀，避免 testClasses/testResources 误判
        return task.startsWith("test") && GRADLE_VARIANT_TEST_SUFFIXES.stream().anyMatch(task::endsWith);
    }

    private static Kind classifyPython(List<String> args) {
        if (args.size() >= 2 && "-m".equals(args.getFirst())) {
            String module = args.get(1);
            List<String> rest = args.subList(2, args.size());
            if ("pytest".equals(module)) {
                return ShellCommandSupport.hasAnyFlag(rest, ShellCommandSupport.PYTEST_DRY_RUN_FLAGS)
                        ? Kind.OTHER : Kind.TEST;
            }
            if (PYTHON_TEST_MODULES.contains(module)) {
                return Kind.TEST;
            }
            if (PYTHON_BUILD_MODULES.contains(module)) {
                return Kind.BUILD;
            }
            if (PYTHON_ANALYZER_MODULES.contains(module)) {
                return Kind.STATIC_ANALYSIS;
            }
        }
        return Kind.OTHER;
    }

    private static Kind classifyDeno(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> Kind.TEST;
            case "compile" -> Kind.BUILD;
            case "check", "lint" -> Kind.STATIC_ANALYSIS;
            case "fmt" -> args.contains("--check") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyGo(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> isGoTestSkippedOrListed(args) ? Kind.OTHER : Kind.TEST;
            case "build" -> Kind.BUILD;
            case "vet" -> Kind.STATIC_ANALYSIS;
            default -> Kind.OTHER;
        };
    }

    private static boolean isGoTestSkippedOrListed(List<String> args) {
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if ("-list".equals(arg) || arg.startsWith("-list=") || "-run=^$".equals(arg)) {
                return true;
            }
            if ("-run".equals(arg) && i + 1 < args.size() && "^$".equals(args.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static Kind classifyCargo(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> args.contains("--list") ? Kind.OTHER : args.contains("--no-run") ? Kind.BUILD : Kind.TEST;
            case "build" -> Kind.BUILD;
            case "check", "clippy" -> Kind.STATIC_ANALYSIS;
            case "fmt" -> args.contains("--check") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyDotnet(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> Kind.TEST;
            case "build" -> Kind.BUILD;
            case "format" -> args.contains("--verify-no-changes") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyMake(List<String> args) {
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            Kind kind = VerificationRunnerClassifier.classifyMakeTarget(arg.split(":", 2)[0]);
            if (kind != Kind.OTHER) {
                return kind;
            }
        }
        return Kind.OTHER;
    }

    private static int priority(Kind kind) {
        return switch (kind) {
            case TEST -> 4;
            case BUILD -> 3;
            case STATIC_ANALYSIS -> 2;
            case FORMAT_CHECK -> 1;
            case OTHER -> 0;
        };
    }
}
