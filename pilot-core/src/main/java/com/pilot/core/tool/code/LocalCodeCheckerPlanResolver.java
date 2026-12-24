package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.pilot.core.tool.code.LocalCodeChecker.CheckPlan;
import com.pilot.core.tool.code.LocalCodeChecker.Kind;
import com.pilot.core.util.HostOs;

/**
 * 跨语言检查计划路由器：按文件后缀与工作区工程标识匹配 Go/TypeScript/JavaScript/Python/Rust/Maven/Gradle 检查计划
 */
class LocalCodeCheckerPlanResolver {

    static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", ".idea", ".gradle", ".venv", "venv"); // 扫描子工程时跳过的目录

    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    private static final List<String> PYTHON_VENV_DIRS = List.of(".venv", "venv"); // 优先探测的 Python 虚拟环境目录名
    private static final List<String> WINDOWS_BIN_SUFFIXES = List.of(".exe", ".cmd", ".bat"); // Windows 可执行后缀候选

    private final Path workspace; // 工作区根目录
    private final Predicate<String> installed; // 全局命令可用性探测函数
    private final boolean customRunner; // 是否使用自定义测试 runner
    private final LocalCodeCheckerTypeScript typeScript; // TypeScript 检查计划与熔断工具

    LocalCodeCheckerPlanResolver(Path workspace, Predicate<String> installed, boolean customRunner,
            LocalCodeCheckerTypeScript typeScript) {
        this.workspace = workspace;
        this.installed = installed;
        this.customRunner = customRunner;
        this.typeScript = typeScript;
    }

    /** 按目标路径决定检查计划：具体代码文件按后缀路由，目录或空路径则向上/根/两层子目录依次探测 */
    CheckPlan resolvePlan(Path target) {
        if (target != null && isKnownLanguageFile(target)) {
            // 明确后缀的源码文件只路由到同语言检查器，缺检查器时直接返回 null，避免误路由到无关构建工具
            return resolveByFileHint(target, startDirOf(target));
        }
        CheckPlan upward = target == null ? null : findUpwardPlan(startDirOf(target), target);
        if (upward != null) return upward;
        CheckPlan rootPlan = detectInDirectory(workspace, target);
        return rootPlan != null ? rootPlan : findNestedSubprojectPlan();
    }

    /**
     * 供写盘后内联诊断复用：仅针对已知源码后缀解析检查计划，并对超大型或带 references 的 TS 工程提前短路
     */
    CheckPlan resolvePlanForFile(Path normalizedFile) {
        if (normalizedFile == null || !isKnownLanguageFile(normalizedFile)) return null;
        Path startDir = startDirOf(normalizedFile);
        if (!LocalCodeCheckerTypeScript.isTypeScriptFile(normalizedFile)) {
            return resolveByFileHint(normalizedFile, startDir);
        }
        Path tsDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "tsconfig.json");
        return (tsDir == null || typeScript.isTooHeavyForInline(tsDir))
                ? null : typeScript.buildPlan(tsDir, normalizedFile);
    }

    /**
     * 在工作区范围内优先查找 .venv / venv 内的 Python 工具（支持 Windows Scripts/ 与 POSIX bin/）
     */
    Path findLocalPythonBinary(Path startDir, String binary, boolean windows) {
        Path cursor = startDir != null && startDir.startsWith(workspace) ? startDir : workspace;
        String binDirName = windows ? "Scripts" : "bin";
        while (cursor != null && cursor.startsWith(workspace)) {
            Path found = findBinaryInVenvs(cursor, binDirName, binary, windows);
            if (found != null) return found;
            if (cursor.equals(workspace)) break;
            cursor = cursor.getParent();
        }
        return null;
    }

    private Path startDirOf(Path target) {
        Path startDir = Files.isDirectory(target) ? target : target.getParent();
        return (startDir == null || !startDir.startsWith(workspace)) ? workspace : startDir;
    }

    private static Path findBinaryInVenvs(Path dir, String binDirName, String binary, boolean windows) {
        for (String venvName : PYTHON_VENV_DIRS) {
            Path found = findBinaryInDir(dir.resolve(venvName).resolve(binDirName), binary, windows);
            if (found != null) return found;
        }
        return null;
    }

    private static Path findBinaryInDir(Path binDir, String binary, boolean windows) {
        if (!Files.isDirectory(binDir)) return null;
        if (!windows) {
            Path candidate = binDir.resolve(binary);
            return Files.isRegularFile(candidate) ? candidate : null;
        }
        for (String suffix : WINDOWS_BIN_SUFFIXES) {
            Path candidate = binDir.resolve(binary + suffix);
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }

    static boolean isKnownLanguageFile(Path target) {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        String lower = target.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts")
                || lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")
                || lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts") || lower.endsWith(".go")
                || lower.endsWith(".py") || lower.endsWith(".rs");
    }

    /**
     * 仅单文件/单包级快检查器允许走写盘内联子进程，避免在短超时内强杀 Maven/Gradle/Cargo 导致锁冲突或产物损坏
     */
    static boolean isFastInlineKind(Kind kind) {
        return kind == Kind.PYTHON || kind == Kind.GO || kind == Kind.TYPESCRIPT || kind == Kind.JAVASCRIPT;
    }

    /** 根据文件扩展名精确匹配对应语言的工程根与检查计划，避免跨语言误触发无关构建工具 */
    private CheckPlan resolveByFileHint(Path target, Path startDir) {
        if (!Files.isRegularFile(target)) {
            return null;
        }
        String lower = target.getFileName().toString().toLowerCase(Locale.ROOT);

        // 前端 TS/JS：TS 必须向上找到 tsconfig.json，纯 JS 直接跑 node --check
        if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts")
                || lower.endsWith(".jsx")) {
            Path tsDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "tsconfig.json");
            return tsDir != null ? typeScript.buildPlan(tsDir, target) : null;
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            Path jsDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "package.json");
            return buildJavaScriptPlan(jsDir == null ? workspace : jsDir, target);
        }

        // JVM 语言：Java 先认 Maven 再认 Gradle，Kotlin 走 Gradle
        if (lower.endsWith(".java")) {
            return findUpwardJavaPlan(startDir, target);
        }
        if (lower.endsWith(".kt") || lower.endsWith(".kts")) {
            Path gradleDir = LocalCodeCheckerJvmSupport.findAncestorWithAny(
                    workspace, startDir, List.of("build.gradle.kts", "build.gradle"));
            return gradleDir != null
                    ? LocalCodeCheckerJvmSupport.buildGradlePlan(workspace, gradleDir, target, installed, customRunner)
                    : null;
        }

        // Go / Python / Rust 各自查找对应工程配置文件构造检查计划
        if (lower.endsWith(".go")) {
            Path goDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "go.mod");
            return goDir != null ? buildGoPlan(goDir, target) : null;
        }
        if (lower.endsWith(".py")) {
            Path pyDir = LocalCodeCheckerJvmSupport.findAncestorWithAny(
                    workspace, startDir, List.of("pyproject.toml", "requirements.txt", "setup.py"));
            return buildPythonPlan(pyDir == null ? workspace : pyDir, target);
        }
        if (lower.endsWith(".rs")) {
            Path cargoDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "Cargo.toml");
            return cargoDir != null ? buildRustPlan(cargoDir) : null;
        }
        return null;
    }

    /** 从起始目录逐级向上在工作区内查找任意受支持的工程配置 */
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

    /** Java 文件优先向上匹配 Maven pom.xml，找不到再回退 Gradle */
    private CheckPlan findUpwardJavaPlan(Path startDir, Path target) {
        Path pomDir = LocalCodeCheckerJvmSupport.findAncestorWith(workspace, startDir, "pom.xml");
        if (pomDir != null) {
            return LocalCodeCheckerJvmSupport.buildMavenPlan(workspace, pomDir, installed, customRunner);
        }
        Path gradleDir = LocalCodeCheckerJvmSupport.findAncestorWithAny(
                workspace, startDir, List.of("build.gradle", "build.gradle.kts"));
        if (gradleDir != null) {
            return LocalCodeCheckerJvmSupport.buildGradlePlan(workspace, gradleDir, target, installed, customRunner);
        }
        return null;
    }

    /** 检查单个目录里有哪些工程标识文件，按轻量快检查优先（Go/TS/Python）再到重构建（Rust/Maven/Gradle）的顺序命中 */
    private CheckPlan detectInDirectory(Path dir, Path target) {
        // 先试响应快的轻量检查器，再兜底 Cargo/Maven/Gradle 等重型构建器
        CheckPlan plan = Files.exists(dir.resolve("go.mod")) ? buildGoPlan(dir, target) : null;
        if (plan != null) return plan;
        plan = Files.exists(dir.resolve("tsconfig.json")) ? typeScript.buildPlan(dir, target) : null;
        if (plan != null) return plan;
        plan = hasAnyFile(dir, "pyproject.toml", "requirements.txt") ? buildPythonPlan(dir, target) : null;
        if (plan != null) return plan;
        plan = Files.exists(dir.resolve("Cargo.toml")) ? buildRustPlan(dir) : null;
        if (plan != null) return plan;
        plan = Files.exists(dir.resolve("pom.xml"))
                ? LocalCodeCheckerJvmSupport.buildMavenPlan(workspace, dir, installed, customRunner) : null;
        if (plan != null) return plan;
        if (!hasAnyFile(dir, "build.gradle", "build.gradle.kts")) return null;
        return LocalCodeCheckerJvmSupport.buildGradlePlan(workspace, dir, target, installed, customRunner);
    }

    private static boolean hasAnyFile(Path dir, String first, String second) {
        return Files.exists(dir.resolve(first)) || Files.exists(dir.resolve(second));
    }

    /**
     * 根目录无构建配置时，向浅层子目录（如 monorepo 的 frontend/packages）扫描两层
     */
    private CheckPlan findNestedSubprojectPlan() {
        List<Path> candidates = new ArrayList<>();
        for (Path child : listVisibleSubdirs(workspace)) {
            candidates.add(child);
            candidates.addAll(listVisibleSubdirs(child));
        }
        for (Path dir : candidates) {
            CheckPlan plan = detectInDirectory(dir, null);
            if (plan != null) return plan;
        }
        return null;
    }

    private static List<Path> listVisibleSubdirs(Path parent) {
        try (Stream<Path> entries = Files.list(parent)) {
            return entries.filter(Files::isDirectory)
                    .filter(dir -> {
                        String name = dir.getFileName().toString();
                        return !SKIPPED_DIRS.contains(name) && !name.startsWith(".");
                    })
                    .sorted()
                    .toList();
        } catch (IOException ignored) {
            return List.of();
        }
    }

    private CheckPlan buildJavaScriptPlan(Path projectDir, Path target) {
        if (target == null || !Files.isRegularFile(target) || !installed.test("node")) {
            return null;
        }
        Path workingDir = target.startsWith(projectDir) ? projectDir : workspace;
        String fileArg = workingDir.relativize(target).toString().replace('\\', '/');
        return new CheckPlan(Kind.JAVASCRIPT, "node --check", workingDir,
                LocalCodeCheckerProcess.buildPathCommand("node", List.of("--check", fileArg), customRunner),
                LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
    }

    private CheckPlan buildGoPlan(Path moduleDir, Path target) {
        if (!installed.test("go")) return null;
        String pkg = resolveGoPackage(moduleDir, target);
        List<String> cmd = LocalCodeCheckerProcess.buildPathCommand("go", List.of("vet", pkg), customRunner);
        return new CheckPlan(Kind.GO, "go vet", moduleDir, cmd, LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
    }

    private static String resolveGoPackage(Path moduleDir, Path target) {
        if (target == null || !target.startsWith(moduleDir)) return "./...";
        boolean isDir = Files.isDirectory(target);
        Path rel = isDir ? moduleDir.relativize(target) : moduleDir.relativize(target.getParent());
        String slash = rel.toString().replace('\\', '/');
        if (isDir) return slash.isEmpty() ? "./..." : "./" + slash + "/...";
        return slash.isEmpty() ? "." : "./" + slash;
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
        List<String> mypyArgs = new ArrayList<>(
                List.of("--show-column-numbers", "--no-error-summary", "--no-color-output"));
        mypyArgs.add(targetArg != null ? targetArg : ".");

        // 1. 优先使用项目 .venv / venv 内的静态检查工具
        CheckPlan local = resolveLocalPythonChecker(projectDir, pyrightArgs, ruffArgs, mypyArgs);
        if (local != null) {
            return local;
        }

        // 2. 回退到全局 PATH 中的 Python 类型检查器与 linter
        if (installed.test("basedpyright")) {
            return new CheckPlan(Kind.PYTHON, "basedpyright", projectDir,
                    LocalCodeCheckerProcess.buildPathCommand("basedpyright", pyrightArgs, customRunner),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("pyright")) {
            return new CheckPlan(Kind.PYTHON, "pyright", projectDir,
                    LocalCodeCheckerProcess.buildPathCommand("pyright", pyrightArgs, customRunner),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("ruff")) {
            return new CheckPlan(Kind.PYTHON, "ruff", projectDir,
                    LocalCodeCheckerProcess.buildPathCommand("ruff", ruffArgs, customRunner),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("mypy")) {
            return new CheckPlan(Kind.PYTHON, "mypy", projectDir,
                    LocalCodeCheckerProcess.buildPathCommand("mypy", mypyArgs, customRunner),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        return resolvePythonCompileFallback(projectDir, targetArg);
    }

    /** 按 basedpyright -> pyright -> ruff -> mypy 顺序在项目本地虚拟环境里挑第一个装好的检查器 */
    private CheckPlan resolveLocalPythonChecker(Path projectDir, List<String> pyrightArgs, List<String> ruffArgs,
            List<String> mypyArgs) {
        // 优先类型检查器（basedpyright/pyright），其次快速 linter（ruff），最后 mypy
        Path localBased = findLocalPythonBinary(projectDir, "basedpyright", WINDOWS);
        if (localBased != null) {
            return new CheckPlan(Kind.PYTHON, "basedpyright", projectDir,
                    LocalCodeCheckerProcess.buildExecutableCommand(localBased, pyrightArgs),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        Path localPyright = findLocalPythonBinary(projectDir, "pyright", WINDOWS);
        if (localPyright != null) {
            return new CheckPlan(Kind.PYTHON, "pyright", projectDir,
                    LocalCodeCheckerProcess.buildExecutableCommand(localPyright, pyrightArgs),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        Path localRuff = findLocalPythonBinary(projectDir, "ruff", WINDOWS);
        if (localRuff != null) {
            return new CheckPlan(Kind.PYTHON, "ruff", projectDir,
                    LocalCodeCheckerProcess.buildExecutableCommand(localRuff, ruffArgs),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        Path localMypy = findLocalPythonBinary(projectDir, "mypy", WINDOWS);
        if (localMypy != null) {
            return new CheckPlan(Kind.PYTHON, "mypy", projectDir,
                    LocalCodeCheckerProcess.buildExecutableCommand(localMypy, mypyArgs),
                    LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        return null;
    }

    /** 没装任何第三方 Python 检查器时，退回用 python -m py_compile 做单文件语法检查 */
    private CheckPlan resolvePythonCompileFallback(Path projectDir, String targetArg) {
        if (targetArg == null) {
            return null;
        }

        // 先试项目 .venv 里的解释器，再用系统 PATH 上的 python3/python（Windows 优先 python）
        List<String> compileArgs = List.of("-m", "py_compile", targetArg);
        List<String> candidates = WINDOWS ? List.of("python", "python3") : List.of("python3", "python");
        for (String bin : candidates) {
            Path localPy = findLocalPythonBinary(projectDir, bin, WINDOWS);
            if (localPy != null) {
                return new CheckPlan(Kind.PYTHON, "py_compile", projectDir,
                        LocalCodeCheckerProcess.buildExecutableCommand(localPy, compileArgs),
                        LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
            }
        }
        for (String bin : candidates) {
            if (installed.test(bin)) {
                return new CheckPlan(Kind.PYTHON, "py_compile", projectDir,
                        LocalCodeCheckerProcess.buildPathCommand(bin, compileArgs, customRunner),
                        LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
            }
        }
        return null;
    }

    private CheckPlan buildRustPlan(Path cargoDir) {
        if (!installed.test("cargo")) {
            return null;
        }
        List<String> cmd = LocalCodeCheckerProcess.buildPathCommand(
                "cargo", List.of("check", "--tests", "--message-format=short"), customRunner);
        return new CheckPlan(Kind.RUST, "cargo check", cargoDir, cmd, LocalCodeCheckerProcess.BUILD_TIMEOUT_SECONDS);
    }
}
