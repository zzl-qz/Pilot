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

    /** 按 && 拆开单行命令链，边跟踪前导 cd 切换的工作目录边给每段定级，取最高有效验证等级 */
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
                currentDir = resolveCdDir(currentDir, origTokens.get(1));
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

    /** 安全解析 cd 目标目录，路径语法非法时返回 null 表示不再追踪目录 */
    private static Path resolveCdDir(Path currentDir, String target) {
        try {
            return currentDir.resolve(target).toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static Kind classifyTokens(List<String> tokens) {
        return classifyTokens(tokens, tokens, null, 0);
    }

    /** 对单段命令分词定级：先剥环境变量前缀与版本/帮助探针，再剥 uv/bundle/shell 壳并分发到各工具链 */
    private static Kind classifyTokens(List<String> tokens, List<String> origTokens, Path workingDir, int depth) {
        // 剥掉前导 env 和 KEY=VAL 赋值，并同步裁剪保留大小写的 origTokens（给 package.json 查找用）
        int rawSize = tokens.size();
        tokens = ShellCommandSupport.stripEnvPrefix(tokens);
        int strippedOffset = rawSize - tokens.size();
        List<String> origTrimmed = origTokens != null && origTokens.size() == rawSize
                ? origTokens.subList(strippedOffset, origTokens.size()) : tokens;
        if (tokens.isEmpty()) {
            return Kind.OTHER;
        }
        // 版本/帮助等纯探测参数直接判 OTHER，防 `mvn --version` 蒙混过关
        String executable = ShellCommandSupport.bare(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (hasInspectionProbe(executable, args)) {
            return Kind.OTHER;
        }
        // 依次解开 bash/sh、uv/poetry/pipenv run、bundle exec 与 JS 包管理器，最后交给直连工具分类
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

    /** 二次兜底拦截：识别带 --list/--collect-only/--no-run/skipTests/vitest list 等“挂羊头不跑测试”的命令 */
    private static boolean doesNotExecuteTests(List<String> tokens) {
        List<String> invocation = ShellCommandSupport.stripEnvPrefix(tokens);
        if (invocation.isEmpty()) {
            return false;
        }
        // 先查通用只发现不执行的标志与 Maven 跳测标志
        String executable = ShellCommandSupport.bare(invocation.getFirst());
        if (invocation.stream().anyMatch(arg -> DISCOVERY_FLAGS.contains(arg)
                || (arg.endsWith("=true") && DISCOVERY_FLAGS.contains(arg.substring(0, arg.length() - 5)))
                || ShellCommandSupport.matchesSkipTestsPattern(arg))) {
            return true;
        }
        // 再补查 Go(-list/-c)、CTest(-n) 和 Vitest(list) 各自的特有空跑写法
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

    /** 检查是否带有 --version/--help 等探测参数（pytest 和 go test 的 -v 是详细输出，不能误伤） */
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
        // `bash -n script.sh` 只做语法检查不执行脚本，归入静态分析
        if ("-n".equals(args.getFirst()) && args.size() >= 2 && !args.get(1).startsWith("-")) {
            return Kind.STATIC_ANALYSIS;
        }
        // 拒绝 `-c` / `-lc` 和任意自定义脚本，只放行直接包装 mvnw/gradlew 的标准构建命令
        if (args.getFirst().startsWith("-")) {
            return Kind.OTHER;
        }
        String script = ShellCommandSupport.bare(args.getFirst());
        if (!ShellCommandSupport.isBuildWrapperScript(script)) {
            return Kind.OTHER;
        }
        return classifyTokens(args);
    }

    /** 分类直接调用的构建/测试工具：先认 E2E、Maven、Gradle、JS 运行器，再落到原生与杂项工具 */
    private static Kind classifyDirectExecutable(String executable, List<String> tokens, List<String> args) {
        // 先处理 E2E 工具、JVM 构建工具和独立 JS/测试分析器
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

    /** 分类 Python/Go/Rust/.NET/Swift/Bazel/CMake/Deno/Make/Git 等原生与多语言工具 */
    private static Kind classifyNativeAndMiscTools(String executable, List<String> args) {
        // 按可执行文件名精确分派到对应生态的子命令定级规则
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

    /** 通用首参二分助手：匹配 test 子命令判 TEST，匹配 build 子命令判 BUILD */
    private static Kind firstArgKind(List<String> args, String testArg, String buildArg) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        if (testArg.equals(args.getFirst())) {
            return Kind.TEST;
        }
        return buildArg.equals(args.getFirst()) ? Kind.BUILD : Kind.OTHER;
    }

    /** 分类 Maven 生命周期目标；带 -DskipTests 时把 test 降为 OTHER、verify 降为 BUILD */
    private static Kind classifyMaven(List<String> args) {
        // 先检查有没有跳测开关，再遍历所有非选项 goal 取最高验证等级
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

    /** 分类 Gradle 任务；-m(dry-run) 直接判 OTHER，-x test 时不把 test 算作真实测试 */
    private static Kind classifyGradle(List<String> args) {
        // -m 是 dry-run 直接拒绝；同时检查 test 是否被 -x 排除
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

    /** 检查 Gradle 命令里是否用 -x / --exclude-task 排除了指定任务（兼容紧贴和等号写法） */
    private static boolean isGradleTaskExcluded(List<String> args, String targetTask) {
        // 兼容 `-x test`、`-xtest`、`--exclude-task test`、`--exclude-task=test` 四种写法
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

    /** 判断归一化后的 Gradle 任务名是否属于测试任务（含常见前后缀与 Android 变体测试） */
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

    /** 分类 `python -m <module>` 调用，识别 pytest、unittest、编译和静态检查模块 */
    private static Kind classifyPython(List<String> args) {
        if (args.size() < 2 || !"-m".equals(args.getFirst())) return Kind.OTHER;
        String module = args.get(1);
        List<String> rest = args.subList(2, args.size());
        if ("pytest".equals(module)) {
            return ShellCommandSupport.hasAnyFlag(rest, ShellCommandSupport.PYTEST_DRY_RUN_FLAGS)
                    ? Kind.OTHER : Kind.TEST;
        }
        if (PYTHON_TEST_MODULES.contains(module)) return Kind.TEST;
        if (PYTHON_BUILD_MODULES.contains(module)) return Kind.BUILD;
        return PYTHON_ANALYZER_MODULES.contains(module) ? Kind.STATIC_ANALYSIS : Kind.OTHER;
    }

    /** 分类 deno test/compile/check/lint/fmt --check 子命令 */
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

    /** 分类 go test/build/vet；遇到 -list 或 -run ^$ 这种不跑用例的写法判 OTHER */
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

    /** 检查 go test 是否带了仅列举(-list)或跳过全部用例(-run ^$)的参数 */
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

    /** 分类 cargo test/build/check/clippy/fmt；cargo test --no-run 降级为 BUILD */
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

    /** 分类 dotnet test/build/format --verify-no-changes */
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

    /** 从 make 参数里找第一个可识别的目标名定级（如 test/build/lint） */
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

    /** 定义验证命令等级优先级：TEST(4) > BUILD(3) > STATIC_ANALYSIS(2) > FORMAT_CHECK(1) > OTHER(0) */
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
