package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

/**
 * 跨平台项目测试命令自动探测器：根据仓库配置文件与改动文件自动识别测试生态、受影响模块、
 * 真实测试命令及是否存在可执行测试，避免依赖模型臆造测试命令或把未配置测试的仓库当作「已验证」。
 */
public final class ProjectTestDetector {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectTestDetector.class);
    private static final int MAX_SCAN_DEPTH = 16;
    private static final Set<String> IGNORED_DIRS = Set.of(".git", "node_modules", "target", "build", "dist", "out",
        ".idea", ".gradle", ".venv", "venv", "__pycache__", ".pilot");

    public record DetectedTestSuite(String ecosystem, String command, boolean hasExistingTests, String detail,
        Path workingDir) {
        public DetectedTestSuite(String ecosystem, String command, boolean hasExistingTests, String detail) {
            this(ecosystem, command, hasExistingTests, detail, null);
        }

        public boolean hasCommand() {
            return command != null && !command.isBlank();
        }
    }

    private ProjectTestDetector() {
    }

    public static DetectedTestSuite detect(Path workspace) {
        return detect(workspace, List.of(), HostOs.isWindows());
    }

    /** 支持指定 OS 形态的重载，便于跨平台单测同时覆盖 Windows 与 macOS/Linux 命令分支。 */
    public static DetectedTestSuite detect(Path workspace, boolean windows) {
        return detect(workspace, List.of(), windows);
    }

    /** 基于本轮实际改动文件优先探测受影响的子项目或 Maven 子模块，兼顾 monorepo 与前后端混合仓库。 */
    public static DetectedTestSuite detect(Path workspace, Collection<String> changedFiles) {
        return detect(workspace, changedFiles, HostOs.isWindows());
    }

    public static DetectedTestSuite detect(Path workspace, Collection<String> changedFiles, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return new DetectedTestSuite("unknown", "", false, "工作区目录不存在", null);
        }
        Path root = workspace.toAbsolutePath().normalize();
        String configured = readConfiguredTestCommand(root);
        if (!configured.isBlank()) {
            return new DetectedTestSuite("custom", configured, true, "已从 .pilot/settings.json 读取自定义测试命令", root);
        }
        DetectedTestSuite scoped = detectByChangedFiles(root, changedFiles, windows);
        if (scoped != null) {
            return scoped;
        }
        DetectedTestSuite direct = detectDirectory(root, windows);
        if (direct != null) {
            return direct;
        }
        return detectSingleSubproject(root, windows);
    }

    private static DetectedTestSuite detectByChangedFiles(Path root, Collection<String> changedFiles, boolean windows) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        Set<Path> subprojectDirs = new LinkedHashSet<>();
        Set<String> mavenModules = new LinkedHashSet<>();
        boolean hasRootPom = Files.isRegularFile(root.resolve("pom.xml"));
        for (String raw : changedFiles) {
            classifyChangedFileProject(root, raw, hasRootPom, subprojectDirs, mavenModules);
        }
        if (subprojectDirs.size() == 1 && mavenModules.isEmpty()) {
            Path sub = subprojectDirs.iterator().next();
            DetectedTestSuite nested = detectDirectory(sub, windows);
            if (nested != null && nested.hasCommand()) {
                String rel = root.relativize(sub).toString().replace('\\', '/');
                return new DetectedTestSuite(nested.ecosystem(), nested.command(), nested.hasExistingTests(),
                    "在受影响子项目 " + rel + "/ 中" + nested.detail(), sub);
            }
        }
        if (!mavenModules.isEmpty() && hasRootPom) {
            return buildScopedMavenSuite(root, mavenModules, windows);
        }
        return null;
    }

    private static void classifyChangedFileProject(Path root, String raw, boolean hasRootPom, Set<Path> subprojectDirs,
        Set<String> mavenModules) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        Path resolved = root.resolve(raw.strip().replace('\\', '/')).normalize();
        if (!resolved.startsWith(root)) {
            return;
        }
        Path cursor = Files.isDirectory(resolved) ? resolved : resolved.getParent();
        while (cursor != null && cursor.startsWith(root) && !cursor.equals(root)) {
            if (hasRootPom && Files.isRegularFile(cursor.resolve("pom.xml"))) {
                mavenModules.add(root.relativize(cursor).toString().replace('\\', '/'));
                return;
            }
            if (hasOwnProjectManifest(cursor)) {
                subprojectDirs.add(cursor);
                return;
            }
            cursor = cursor.getParent();
        }
    }

    private static DetectedTestSuite buildScopedMavenSuite(Path root, Set<String> mavenModules, boolean windows) {
        String baseCmd = mavenCommand(root, windows);
        String moduleList = String.join(",", mavenModules);
        boolean skipFrontend = fileContains(root.resolve("pom.xml"), "<skipFrontend>")
            && mavenModules.stream()
                .noneMatch(m -> Files.isRegularFile(root.resolve(m).resolve("frontend/package.json")));
        String cmd = baseCmd + " -pl " + moduleList + " -am" + (skipFrontend ? " -DskipFrontend=true" : "");
        boolean hasTests = mavenModules.stream()
            .anyMatch(mod -> hasMatchingFiles(root.resolve(mod), ProjectTestDetector::isJvmTestFile));
        return new DetectedTestSuite("maven", cmd, hasTests,
            hasTests ? "检测到受影响 Maven 模块（" + moduleList + "）与单元测试" : "检测到 Maven 模块（" + moduleList + "），但尚无单元测试文件", root);
    }

    private static boolean hasOwnProjectManifest(Path dir) {
        return Files.isRegularFile(dir.resolve("package.json")) || Files.isRegularFile(dir.resolve("go.mod"))
            || Files.isRegularFile(dir.resolve("Cargo.toml")) || Files.isRegularFile(dir.resolve("pyproject.toml"))
            || Files.isRegularFile(dir.resolve("pytest.ini")) || Files.isRegularFile(dir.resolve("build.gradle"))
            || Files.isRegularFile(dir.resolve("build.gradle.kts"))
            || Files.isRegularFile(dir.resolve("Package.swift"));
    }

    private static DetectedTestSuite detectDirectory(Path root, boolean windows) {
        DetectedTestSuite nodeFallback = null;
        if (Files.isRegularFile(root.resolve("package.json"))) {
            DetectedTestSuite node = detectNode(root, windows);
            if (node.hasExistingTests()) {
                return node;
            }
            // 若根目录存在无 scripts.test 的工具型 package.json（如 Prettier/Husky），继续探测后端/多语言构建文件避免误阻断
            nodeFallback = node;
        }
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            return detectMaven(root, windows);
        }
        if (Files.isRegularFile(root.resolve("build.gradle"))
            || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
            return detectGradle(root, windows);
        }
        if (Files.isRegularFile(root.resolve("go.mod"))) {
            return detectGo(root);
        }
        if (Files.isRegularFile(root.resolve("Cargo.toml"))) {
            return detectRust(root);
        }
        if (Files.isRegularFile(root.resolve("pyproject.toml")) || Files.isRegularFile(root.resolve("pytest.ini"))
            || Files.isRegularFile(root.resolve("setup.cfg"))
            || Files.isRegularFile(root.resolve("requirements.txt"))) {
            return detectPython(root, windows);
        }
        if (hasPythonTestFiles(root)) {
            String pyBin = windows ? "python" : "python3";
            return new DetectedTestSuite("python", pyBin + " -m unittest discover", true, "检测到 Python 测试文件", root);
        }
        if (hasDotnetProject(root)) {
            boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isDotnetTestFile);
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

    private static DetectedTestSuite detectNode(Path root, boolean windows) {
        String runner = detectNodePackageManager(root, windows);
        String testScript = readPackageJsonScript(root.resolve("package.json"), "test");
        if (testScript.isBlank()) {
            String fallbackScript = firstPresentScript(root.resolve("package.json"), List.of("test:unit", "check"));
            if (!fallbackScript.isBlank()) {
                return new DetectedTestSuite("node", runner + " run " + fallbackScript, true,
                    "已识别 package.json scripts." + fallbackScript, root);
            }
            boolean hasFiles = hasMatchingFiles(root, ProjectTestDetector::isNodeTestFile);
            return new DetectedTestSuite("node", runner + " test", false,
                hasFiles ? "package.json 未配置 scripts.test，请先配置测试脚本后再运行" : "package.json 未配置 scripts.test 且仓库中无测试文件",
                root);
        }
        if (isPlaceholderNpmTest(testScript)) {
            return new DetectedTestSuite("node", runner + " test", false,
                "package.json 的 scripts.test 为默认占位脚本（no test specified），请先编写测试并配置真实测试命令", root);
        }
        return new DetectedTestSuite("node", runner + " test", true, "已识别 package.json scripts.test: " + testScript,
            root);
    }

    private static String firstPresentScript(Path packageJson, List<String> names) {
        for (String name : names) {
            if (!readPackageJsonScript(packageJson, name).isBlank()) {
                return name;
            }
        }
        return "";
    }

    private static DetectedTestSuite detectMaven(Path root, boolean windows) {
        String cmd = mavenCommand(root, windows);
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isJvmTestFile);
        return new DetectedTestSuite("maven", cmd, hasTests,
            hasTests ? "检测到 Maven 工程与单元测试文件" : "检测到 pom.xml，但 src/test 下尚无单元测试文件", root);
    }

    private static DetectedTestSuite detectGradle(Path root, boolean windows) {
        String cmd = gradleCommand(root, windows);
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isJvmTestFile);
        return new DetectedTestSuite("gradle", cmd, hasTests,
            hasTests ? "检测到 Gradle 工程与单元测试文件" : "检测到 Gradle 构建文件，但 src/test 下尚无单元测试文件", root);
    }

    private static DetectedTestSuite detectGo(Path root) {
        boolean hasTests = hasMatchingFiles(root, path -> path.getFileName().toString().endsWith("_test.go"));
        return new DetectedTestSuite("go", "go test ./...", hasTests,
            hasTests ? "检测到 Go 模块与 *_test.go 测试文件" : "检测到 go.mod，但仓库中尚无 *_test.go 测试文件", root);
    }

    private static DetectedTestSuite detectRust(Path root) {
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isRustTestFile) || hasInlineRustTests(root);
        return new DetectedTestSuite("rust", "cargo test", hasTests,
            hasTests ? "检测到 Cargo 工程与 Rust 测试用例" : "检测到 Cargo.toml，但尚无 tests/ 或 #[test] 测试用例", root);
    }

    private static DetectedTestSuite detectPython(Path root, boolean windows) {
        boolean hasTests = hasPythonTestFiles(root);
        boolean pytestHint =
            Files.isRegularFile(root.resolve("pytest.ini")) || fileContains(root.resolve("pyproject.toml"), "pytest")
                || fileContains(root.resolve("setup.cfg"), "pytest")
                || fileContains(root.resolve("requirements.txt"), "pytest");
        String cmd = resolvePythonTestCommand(root, windows, pytestHint, hasTests);
        return new DetectedTestSuite("python", cmd, hasTests,
            hasTests ? "检测到 Python 工程与测试文件" : "检测到 Python 工程，但尚无 test_*.py / *_test.py 测试文件", root);
    }

    private static String resolvePythonTestCommand(Path root, boolean windows, boolean pytestHint, boolean hasTests) {
        Path venvPytest = windows ? root.resolve(".venv/Scripts/pytest.exe") : root.resolve(".venv/bin/pytest");
        if (Files.isRegularFile(venvPytest)) {
            return (windows ? ".venv\\Scripts\\pytest.exe" : ".venv/bin/pytest") + " -q";
        }
        if (!pytestHint && hasTests && !Files.isRegularFile(root.resolve("pyproject.toml"))) {
            return (windows ? "python" : "python3") + " -m unittest discover";
        }
        return "pytest -q";
    }

    private static DetectedTestSuite detectSingleSubproject(Path root, boolean windows) {
        try (Stream<Path> children = Files.list(root)) {
            List<Path> subdirs = children.filter(Files::isDirectory)
                .filter(dir -> !IGNORED_DIRS.contains(dir.getFileName().toString())).sorted().toList();
            for (Path sub : subdirs) {
                DetectedTestSuite nested = detectDirectory(sub, windows);
                if (nested != null && nested.hasCommand()) {
                    return new DetectedTestSuite(nested.ecosystem(), nested.command(), nested.hasExistingTests(),
                        "在子目录 " + sub.getFileName() + "/ 中" + nested.detail(), sub);
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描子目录测试配置失败 ({}): {}", root, e.getMessage());
        }
        return new DetectedTestSuite("unknown", "", false, "未识别到项目测试配置文件与现有测试，请先编写可运行的测试并配置测试入口", root);
    }

    private static String detectNodePackageManager(Path root, boolean windows) {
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

    private static String mavenCommand(Path root, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("mvnw.cmd"))) {
            return "mvnw.cmd test";
        }
        if (!windows && Files.isRegularFile(root.resolve("mvnw"))) {
            return "./mvnw test";
        }
        return "mvn test";
    }

    private static String gradleCommand(Path root, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("gradlew.bat"))) {
            return "gradlew.bat test";
        }
        if (!windows && Files.isRegularFile(root.resolve("gradlew"))) {
            return "./gradlew test";
        }
        return "gradle test";
    }

    private static boolean isPlaceholderNpmTest(String script) {
        String lower = script.toLowerCase(Locale.ROOT);
        return lower.contains("no test specified") || lower.equals("exit 1")
            || lower.equals("echo \"error\" && exit 1");
    }

    @SuppressWarnings("unchecked")
    private static String readPackageJsonScript(Path packageJson, String scriptName) {
        try {
            Map<String, Object> root =
                Jsons.mapper().readValue(Files.readString(packageJson, StandardCharsets.UTF_8), Map.class);
            Object scriptsObj = root == null ? null : root.get("scripts");
            if (scriptsObj instanceof Map<?, ?> scripts) {
                Object val = scripts.get(scriptName);
                return val == null ? "" : String.valueOf(val).strip();
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取 package.json 失败 ({}): {}", packageJson, e.getMessage());
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String readConfiguredTestCommand(Path root) {
        for (Path candidate : List.of(root.resolve(".pilot/settings.local.json"),
            root.resolve(".pilot/settings.json"))) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            try {
                Map<String, Object> map =
                    Jsons.mapper().readValue(Files.readString(candidate, StandardCharsets.UTF_8), Map.class);
                String direct = nestedString(map, "verification", "testCommand");
                if (!direct.isBlank()) {
                    return direct;
                }
                String fallback = nestedString(map, "quality", "testCommand");
                if (!fallback.isBlank()) {
                    return fallback;
                }
            } catch (IOException | RuntimeException e) {
                LOG.debug("解析 {} 自定义测试命令失败: {}", candidate, e.getMessage());
            }
        }
        return "";
    }

    private static String nestedString(Map<?, ?> root, String section, String key) {
        if (root == null) {
            return "";
        }
        Object sub = root.get(section);
        if (sub instanceof Map<?, ?> nested) {
            Object val = nested.get(key);
            return val == null ? "" : String.valueOf(val).strip();
        }
        return "";
    }

    private static boolean hasPythonTestFiles(Path root) {
        return hasMatchingFiles(root, path -> {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return name.endsWith(".py") && (name.startsWith("test_") || name.endsWith("_test.py"));
        });
    }

    private static boolean isNodeTestFile(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".test.") || name.contains(".spec.") || norm.contains("/__tests__/");
    }

    private static boolean isJvmTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        String name = path.getFileName().toString();
        boolean inTestDir = norm.contains("/src/test/");
        return inTestDir && (name.endsWith("Test.java") || name.endsWith("Tests.java") || name.endsWith("IT.java")
            || name.endsWith("Test.kt") || name.endsWith("Tests.kt") || name.endsWith("Spec.groovy"));
    }

    private static boolean isRustTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/tests/") && norm.endsWith(".rs");
    }

    private static boolean hasDotnetProject(Path root) {
        try (Stream<Path> children = Files.list(root)) {
            return children.filter(Files::isRegularFile).anyMatch(path -> {
                String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
                return lower.endsWith(".csproj") || lower.endsWith(".sln") || lower.endsWith(".fsproj");
            });
        } catch (IOException e) {
            LOG.debug("扫描 .NET 工程文件失败 ({}): {}", root, e.getMessage());
            return false;
        }
    }

    private static boolean isDotnetTestFile(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith("Tests.cs") || name.endsWith("Test.cs") || name.endsWith("Spec.cs");
    }

    private static boolean hasInlineRustTests(Path root) {
        Path srcDir = root.resolve("src");
        if (!Files.isDirectory(srcDir)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(srcDir, 4)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".rs"))
                .anyMatch(p -> fileContains(p, "#[test]") || fileContains(p, "#[cfg(test)]"));
        } catch (IOException e) {
            LOG.debug("扫描 Rust 内联测试失败 ({}): {}", srcDir, e.getMessage());
            return false;
        }
    }

    private static boolean hasMatchingFiles(Path root, Predicate<Path> matcher) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        boolean[] found = {false};
        try {
            Files.walkFileTree(root, Set.of(), MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (matcher.test(file)) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.debug("扫描测试文件失败 ({}): {}", root, e.getMessage());
        }
        return found[0];
    }

    private static boolean fileContains(Path file, String needle) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8).contains(needle);
        } catch (IOException e) {
            LOG.debug("读取文件检测测试标记失败 ({}): {}", file, e.getMessage());
            return false;
        }
    }
}
