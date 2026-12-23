package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.verify.ProjectTestDetector.DetectedTestSuite;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;

/**
 * 各语言生态（Node、Maven、Gradle、Go、Rust、Python、.NET、Swift、Ruby）测试入口探测与命令构造辅助
 */
@Slf4j
final class EcosystemTestSuiteDetector {

    private static final Pattern PACKAGE_SCRIPT = Pattern.compile(
            "(?i)^(?:npm|pnpm|yarn|bun)(?:\\.cmd|\\.exe)?\\s+(?:run(?:-script)?\\s+)?([\\w:.-]+)(?:\\s+.*)?$"); // 包管理器脚本调用正则

    private EcosystemTestSuiteDetector() {
    }

    static DetectedTestSuite detectDirectory(Path root, boolean windows) {
        DetectedTestSuite nodeFallback = null;
        if (Files.isRegularFile(root.resolve("package.json"))) {
            DetectedTestSuite node = detectNode(root, windows, List.of());
            if (node.hasExistingTests()) {
                return node;
            }
            // 根目录存在无 scripts.test 的工具型 package.json（如 Prettier/Husky）时继续探测后端构建文件，避免误阻断
            nodeFallback = node;
        }
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            return detectMaven(root, windows);
        }
        if (ProjectTestDetector.hasGradleManifest(root)) {
            return detectGradle(root, windows);
        }
        if (Files.isRegularFile(root.resolve("go.mod"))) {
            return detectGo(root);
        }
        if (Files.isRegularFile(root.resolve("Cargo.toml"))) {
            return detectRust(root);
        }
        if (hasPythonManifest(root)) {
            return detectPython(root, windows);
        }
        if (ProjectTestFileScanner.hasPythonTestFiles(root)) {
            String pyBin = windows ? "python" : "python3";
            return new DetectedTestSuite("python", pyBin + " -m unittest discover", true, "检测到 Python 测试文件", root);
        }
        if (ProjectTestFileScanner.hasDotnetProject(root)) {
            boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(root, ProjectTestFileScanner::isDotnetTestFile);
            return new DetectedTestSuite("dotnet", "dotnet test", hasTests,
                    hasTests ? "检测到 .NET 工程与测试文件" : "检测到 .NET 工程，但尚无测试文件", root);
        }
        if (Files.isRegularFile(root.resolve("Package.swift"))) {
            boolean hasTests = Files.isDirectory(root.resolve("Tests"));
            return new DetectedTestSuite("swift", "swift test", hasTests,
                    hasTests ? "检测到 Swift Package 与 Tests/" : "检测到 Package.swift，但尚无 Tests/ 目录", root);
        }
        if (Files.isRegularFile(root.resolve("Gemfile"))) {
            boolean hasTests = Files.isDirectory(root.resolve("spec"));
            return new DetectedTestSuite("ruby", "bundle exec rspec", hasTests,
                    hasTests ? "检测到 Ruby 工程与 spec/ 测试" : "检测到 Gemfile，但尚无 spec/ 测试目录", root);
        }
        return nodeFallback;
    }

    static DetectedTestSuite detectSingleSubproject(Path root, boolean windows) {
        try (Stream<Path> children = Files.list(root)) {
            List<Path> subdirs = children.filter(Files::isDirectory).filter(dir -> !Files.isSymbolicLink(dir))
                    .filter(dir -> !ProjectTestFileScanner.IGNORED_DIRS.contains(dir.getFileName().toString()))
                    .sorted().toList();
            for (Path sub : subdirs) {
                DetectedTestSuite nested = detectDirectory(sub, windows);
                if (nested != null && nested.hasCommand()) {
                    return new DetectedTestSuite(nested.ecosystem(), nested.command(), nested.hasExistingTests(),
                            "在子目录 " + sub.getFileName() + "/ 中" + nested.detail(), sub);
                }
            }
        } catch (IOException e) {
            log.debug("扫描子目录测试配置失败 ({}): {}", root, e.getMessage());
        }
        return new DetectedTestSuite("unknown", "", false, "未识别到项目测试配置文件与现有测试，请先编写可运行的测试并配置测试入口", root);
    }

    static DetectedTestSuite buildScopedMavenSuite(Path root, Set<String> mavenModules, boolean windows) {
        String moduleList = String.join(",", mavenModules);
        boolean hasSkipFrontend = ProjectTestFileScanner.fileContains(root.resolve("pom.xml"), "<skipFrontend>")
                || mavenModules.stream()
                        .anyMatch(m -> ProjectTestFileScanner.fileContains(root.resolve(m).resolve("pom.xml"),
                                "<skipFrontend>"));
        boolean skipFrontend = hasSkipFrontend && mavenModules.stream()
                .noneMatch(m -> Files.isRegularFile(root.resolve(m).resolve("frontend/package.json")));
        boolean hasTests = mavenModules.stream()
                .anyMatch(mod -> ProjectTestFileScanner.hasMatchingFiles(root.resolve(mod),
                        ProjectTestFileScanner::isJvmTestFile));
        String suffix = skipFrontend ? " -DskipFrontend=true" : "";
        // 避免直接跑 `-pl <mod> -am test` 触发全上游单测：先跳测安装上游依赖，再仅跑目标模块单测；无单测时仅编译校验
        String cmd = hasTests
                ? mavenGoalCommand(root, "-pl " + moduleList + " -am -DskipTests install" + suffix, windows) + " && "
                        + mavenGoalCommand(root, "-pl " + moduleList + " test" + suffix, windows)
                : mavenGoalCommand(root, "-pl " + moduleList + " -am test-compile" + suffix, windows);
        return new DetectedTestSuite("maven", cmd, hasTests,
                hasTests ? "检测到受影响 Maven 模块（" + moduleList + "）与单元测试" : "检测到 Maven 模块（" + moduleList + "），但尚无单元测试文件",
                root);
    }

    static DetectedTestSuite detectNode(Path root, boolean windows, Collection<String> changedFiles) {
        // 1. 优先命中与改动域匹配的定向脚本
        String runner = detectNodePackageManager(root, windows);
        List<String> targeted = ProjectTestFileScanner.findTargetedNodeScripts(root, changedFiles, windows);
        if (!targeted.isEmpty()) {
            return new DetectedTestSuite("node", targeted.getFirst(), true, "按改动域命中定向检查脚本: " + targeted.getFirst(),
                    root);
        }

        // 2. 读取 scripts.test，缺失或占位时依次回退到 test:unit / test:ci / check
        Path manifest = root.resolve("package.json");
        String testScript = readPackageJsonScript(manifest, "test");
        if (testScript.isBlank() || isPlaceholderNpmTest(testScript)) {
            String fallbackScript = findFallbackNodeScript(manifest);
            if (!fallbackScript.isBlank()) {
                return new DetectedTestSuite("node", runner + " run " + fallbackScript, true,
                        "已识别 package.json scripts." + fallbackScript, root);
            }
            if (isPlaceholderNpmTest(testScript)) {
                return new DetectedTestSuite("node", runner + " test", false,
                        "package.json 的 scripts.test 未执行测试，请核对测试入口与筛选参数", root);
            }
            boolean hasFiles = ProjectTestFileScanner.hasMatchingFiles(root, ProjectTestFileScanner::isNodeTestFile);
            return new DetectedTestSuite("node", runner + " test", false,
                    hasFiles ? "package.json 未配置 scripts.test，请先配置测试脚本后再运行" : "package.json 未配置 scripts.test 且仓库中无测试文件",
                    root);
        }
        return new DetectedTestSuite("node", runner + " test", true, "已识别 package.json scripts.test: " + testScript,
                root);
    }

    static DetectedTestSuite detectMaven(Path root, boolean windows) {
        String cmd = mavenGoalCommand(root, "test", windows);
        boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(root, ProjectTestFileScanner::isJvmTestFile);
        return new DetectedTestSuite("maven", cmd, hasTests,
                hasTests ? "检测到 Maven 工程与单元测试文件" : "检测到 pom.xml，但 src/test 下尚无单元测试文件", root);
    }

    static DetectedTestSuite detectGradle(Path root, boolean windows) {
        String cmd = gradleTaskCommand(root, "test", windows);
        boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(root, ProjectTestFileScanner::isJvmTestFile);
        return new DetectedTestSuite("gradle", cmd, hasTests,
                hasTests ? "检测到 Gradle 工程与单元测试文件" : "检测到 Gradle 构建文件，但 src/test 下尚无单元测试文件", root);
    }

    static DetectedTestSuite detectScopedGradle(Path workspaceRoot, Path moduleDir, boolean windows) {
        Path settingsRoot = ProjectTestDetector.findGradleSettingsRoot(workspaceRoot, moduleDir);
        if (settingsRoot == null || settingsRoot.equals(moduleDir)) {
            return detectGradle(moduleDir, windows);
        }
        String rel = settingsRoot.relativize(moduleDir).toString().replace('\\', '/');
        String task = ":" + rel.replace('/', ':') + ":test";
        boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(moduleDir, ProjectTestFileScanner::isJvmTestFile);
        return new DetectedTestSuite("gradle", gradleTaskCommand(settingsRoot, task, windows), hasTests,
                hasTests ? "检测到受影响 Gradle 子模块（" + rel + "）与单元测试" : "检测到 Gradle 子模块（" + rel + "），但尚无单元测试文件",
                settingsRoot);
    }

    static DetectedTestSuite detectGo(Path root) {
        boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(root,
                path -> path.getFileName().toString().endsWith("_test.go"));
        return new DetectedTestSuite("go", "go test ./...", hasTests,
                hasTests ? "检测到 Go 模块与 *_test.go 测试文件" : "检测到 go.mod，但仓库中尚无 *_test.go 测试文件", root);
    }

    static DetectedTestSuite detectRust(Path root) {
        boolean workspace = ProjectTestFileScanner.hasCargoWorkspaceSection(root.resolve("Cargo.toml"));
        boolean hasTests = ProjectTestFileScanner.hasMatchingFiles(root, ProjectTestFileScanner::isRustTestFile)
                || ProjectTestFileScanner.hasInlineRustTests(root, workspace);
        String cmd = workspace ? "cargo test --workspace" : "cargo test";
        return new DetectedTestSuite("rust", cmd, hasTests,
                hasTests ? "检测到 Cargo 工程与 Rust 测试用例" : "检测到 Cargo.toml，但尚无 tests/ 或 #[test] 测试用例", root);
    }

    static DetectedTestSuite detectPython(Path root, boolean windows) {
        boolean hasTests = ProjectTestFileScanner.hasPythonTestFiles(root);
        boolean pytestHint = Files.isRegularFile(root.resolve("pytest.ini"))
                || ProjectTestFileScanner.fileContains(root.resolve("pyproject.toml"), "pytest")
                || ProjectTestFileScanner.fileContains(root.resolve("setup.cfg"), "pytest")
                || ProjectTestFileScanner.fileContains(root.resolve("requirements.txt"), "pytest");
        String cmd = resolvePythonTestCommand(root, windows, pytestHint, hasTests);
        return new DetectedTestSuite("python", cmd, hasTests,
                hasTests ? "检测到 Python 工程与测试文件" : "检测到 Python 工程，但尚无 test_*.py / *_test.py 测试文件", root);
    }

    static boolean hasPythonManifest(Path root) {
        return Files.isRegularFile(root.resolve("pyproject.toml")) || Files.isRegularFile(root.resolve("pytest.ini"))
                || Files.isRegularFile(root.resolve("setup.cfg"))
                || Files.isRegularFile(root.resolve("requirements.txt"));
    }

    static String detectNodePackageManager(Path root, boolean windows) {
        if (Files.isRegularFile(root.resolve("pnpm-lock.yaml"))) {
            return windows ? "pnpm.cmd" : "pnpm";
        }
        if (Files.isRegularFile(root.resolve("yarn.lock"))) {
            return windows ? "yarn.cmd" : "yarn";
        }
        if (Files.isRegularFile(root.resolve("bun.lock")) || Files.isRegularFile(root.resolve("bun.lockb"))) {
            return "bun";
        }
        return windows ? "npm.cmd" : "npm";
    }

    static String mavenGoalCommand(Path root, String goal, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("mvnw.cmd"))) {
            return "mvnw.cmd " + goal;
        }
        return (!windows && Files.isRegularFile(root.resolve("mvnw")) ? "./mvnw " : "mvn ") + goal;
    }

    static String gradleTaskCommand(Path root, String task, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("gradlew.bat"))) {
            return "gradlew.bat " + task;
        }
        return (!windows && Files.isRegularFile(root.resolve("gradlew")) ? "./gradlew " : "gradle ") + task;
    }

    /**
     * 仅在命令直接使用当前项目脚本时核对脚本内容，不推断组合命令或读取工作区外的文件
     */
    static boolean runsPlaceholderScript(Path directory, String command) {
        if (directory == null || command == null || command.contains("&&")) {
            return false;
        }
        Matcher script = PACKAGE_SCRIPT.matcher(command.strip());
        if (!script.matches()) {
            return false;
        }
        Path manifest = directory.resolve("package.json");
        if (!Files.isRegularFile(manifest) || Files.isSymbolicLink(manifest)) {
            return false;
        }
        return isPlaceholderNpmTest(readPackageJsonScript(manifest, script.group(1)));
    }

    static boolean isPlaceholderNpmTest(String script) {
        String lower = script.strip().toLowerCase(Locale.ROOT);
        if (lower.contains("no test specified") || lower.matches("(?:true|false|exit [01]|echo(?: [^&|;]*)?)")) {
            return true;
        }
        VerificationCheck.Kind kind = VerificationCheck.classifyCommand(script);
        // Node 包装脚本的 verify-/check- 文件名前缀不能证明它只做静态分析
        boolean wrapper = lower.matches("node(?:\\.exe)?\\s+[^-].*") && !lower.contains(" --check");
        return kind != VerificationCheck.Kind.TEST && ((!wrapper && kind.qualifies())
                || lower.matches(".*\\s(?:--list(?:tests|-tests)?|--collect-only|--dry-run)(?:\\s.*)?")
                || lower.matches("(?:npx )?vitest list(?:\\s.*)?"));
    }

    @SuppressWarnings("unchecked")
    static String readPackageJsonScript(Path packageJson, String scriptName) {
        try {
            Map<String, Object> root =
                    Jsons.mapper().readValue(Files.readString(packageJson, StandardCharsets.UTF_8), Map.class);
            Object scriptsObj = root == null ? null : root.get("scripts");
            if (scriptsObj instanceof Map<?, ?> scripts) {
                Object val = scripts.get(scriptName);
                return val == null ? "" : String.valueOf(val).strip();
            }
        } catch (IOException | RuntimeException e) {
            log.debug("读取 package.json 失败 ({}): {}", packageJson, e.getMessage());
        }
        return "";
    }

    private static String findFallbackNodeScript(Path manifest) {
        for (String name : List.of("test:unit", "test:ci", "check")) {
            String script = readPackageJsonScript(manifest, name);
            if (!script.isBlank() && !isPlaceholderNpmTest(script) && (!"check".equals(name)
                    || VerificationCheck.classifyCommand(script) == VerificationCheck.Kind.TEST)) {
                return name;
            }
        }
        return "";
    }

    private static String resolvePythonTestCommand(Path root, boolean windows, boolean pytestHint, boolean hasTests) {
        for (String venvName : List.of(".venv", "venv")) {
            Path venvPytest = windows ? root.resolve(venvName).resolve("Scripts").resolve("pytest.exe")
                    : root.resolve(venvName).resolve("bin").resolve("pytest");
            if (Files.isRegularFile(venvPytest)) {
                return (windows ? venvName + "\\Scripts\\pytest.exe" : venvName + "/bin/pytest") + " -q";
            }
        }
        if (Files.isRegularFile(root.resolve("uv.lock"))) {
            return "uv run pytest -q";
        }
        if (Files.isRegularFile(root.resolve("poetry.lock"))) {
            return "poetry run pytest -q";
        }
        if (!pytestHint && hasTests && !Files.isRegularFile(root.resolve("pyproject.toml"))) {
            return (windows ? "python" : "python3") + " -m unittest discover";
        }
        return "pytest -q";
    }
}
