package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * 跨平台项目测试命令自动探测器：根据仓库配置文件自动识别测试生态、真实测试命令及是否存在可执行测试，
 * 避免依赖模型臆造测试命令或把未配置测试的仓库当作「已验证」。
 */
public final class ProjectTestDetector {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectTestDetector.class);
    private static final int MAX_SCAN_DEPTH = 6;
    private static final Set<String> IGNORED_DIRS = Set.of(".git", "node_modules", "target", "build", "dist", "out",
        ".idea", ".gradle", ".venv", "venv", "__pycache__", ".pilot");

    public record DetectedTestSuite(String ecosystem, String command, boolean hasExistingTests, String detail) {
        public boolean hasCommand() {
            return command != null && !command.isBlank();
        }
    }

    private ProjectTestDetector() {
    }

    public static DetectedTestSuite detect(Path workspace) {
        return detect(workspace, HostOs.isWindows());
    }

    /** 支持指定 OS 形态的重载，便于跨平台单测同时覆盖 Windows 与 macOS/Linux 命令分支。 */
    public static DetectedTestSuite detect(Path workspace, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return new DetectedTestSuite("unknown", "", false, "工作区目录不存在");
        }
        Path root = workspace.toAbsolutePath().normalize();
        String configured = readConfiguredTestCommand(root);
        if (!configured.isBlank()) {
            return new DetectedTestSuite("custom", configured, true, "已从 .pilot/settings.json 读取自定义测试命令");
        }
        DetectedTestSuite direct = detectDirectory(root, windows);
        if (direct != null) {
            return direct;
        }
        return detectSingleSubproject(root, windows);
    }

    private static DetectedTestSuite detectDirectory(Path root, boolean windows) {
        if (Files.isRegularFile(root.resolve("package.json"))) {
            return detectNode(root, windows);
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
            return detectPython(root);
        }
        if (hasPythonTestFiles(root)) {
            return new DetectedTestSuite("python", "python -m unittest discover", true, "检测到 Python 测试文件");
        }
        return null;
    }

    private static DetectedTestSuite detectNode(Path root, boolean windows) {
        String runner = detectNodePackageManager(root, windows);
        String testScript = readPackageJsonScript(root.resolve("package.json"), "test");
        if (testScript.isBlank()) {
            boolean hasFiles = hasMatchingFiles(root, ProjectTestDetector::isNodeTestFile);
            return new DetectedTestSuite("node", runner + " test", false,
                hasFiles ? "package.json 未配置 scripts.test，请先配置测试脚本后再运行" : "package.json 未配置 scripts.test 且仓库中无测试文件");
        }
        if (isPlaceholderNpmTest(testScript)) {
            return new DetectedTestSuite("node", runner + " test", false,
                "package.json 的 scripts.test 为默认占位脚本（no test specified），请先编写测试并配置真实测试命令");
        }
        return new DetectedTestSuite("node", runner + " test", true, "已识别 package.json scripts.test: " + testScript);
    }

    private static DetectedTestSuite detectMaven(Path root, boolean windows) {
        String cmd = mavenCommand(root, windows);
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isJvmTestFile);
        return new DetectedTestSuite("maven", cmd, hasTests,
            hasTests ? "检测到 Maven 工程与单元测试文件" : "检测到 pom.xml，但 src/test 下尚无单元测试文件");
    }

    private static DetectedTestSuite detectGradle(Path root, boolean windows) {
        String cmd = gradleCommand(root, windows);
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isJvmTestFile);
        return new DetectedTestSuite("gradle", cmd, hasTests,
            hasTests ? "检测到 Gradle 工程与单元测试文件" : "检测到 Gradle 构建文件，但 src/test 下尚无单元测试文件");
    }

    private static DetectedTestSuite detectGo(Path root) {
        boolean hasTests = hasMatchingFiles(root, path -> path.getFileName().toString().endsWith("_test.go"));
        return new DetectedTestSuite("go", "go test ./...", hasTests,
            hasTests ? "检测到 Go 模块与 *_test.go 测试文件" : "检测到 go.mod，但仓库中尚无 *_test.go 测试文件");
    }

    private static DetectedTestSuite detectRust(Path root) {
        boolean hasTests = hasMatchingFiles(root, ProjectTestDetector::isRustTestFile) || hasInlineRustTests(root);
        return new DetectedTestSuite("rust", "cargo test", hasTests,
            hasTests ? "检测到 Cargo 工程与 Rust 测试用例" : "检测到 Cargo.toml，但尚无 tests/ 或 #[test] 测试用例");
    }

    private static DetectedTestSuite detectPython(Path root) {
        boolean hasTests = hasPythonTestFiles(root);
        boolean pytestHint =
            Files.isRegularFile(root.resolve("pytest.ini")) || fileContains(root.resolve("pyproject.toml"), "pytest")
                || fileContains(root.resolve("setup.cfg"), "pytest")
                || fileContains(root.resolve("requirements.txt"), "pytest");
        String cmd = "pytest -q";
        if (!pytestHint && hasTests && !Files.isRegularFile(root.resolve("pyproject.toml"))) {
            cmd = "python -m unittest discover";
        }
        return new DetectedTestSuite("python", cmd, hasTests,
            hasTests ? "检测到 Python 工程与测试文件" : "检测到 Python 工程，但尚无 test_*.py / *_test.py 测试文件");
    }

    private static DetectedTestSuite detectSingleSubproject(Path root, boolean windows) {
        try (Stream<Path> children = Files.list(root)) {
            List<Path> subdirs = children.filter(Files::isDirectory)
                .filter(dir -> !IGNORED_DIRS.contains(dir.getFileName().toString())).sorted().toList();
            for (Path sub : subdirs) {
                DetectedTestSuite nested = detectDirectory(sub, windows);
                if (nested != null && nested.hasCommand()) {
                    String prefix =
                        windows ? "cd /d \"" + sub.getFileName() + "\" && " : "cd \"" + sub.getFileName() + "\" && ";
                    return new DetectedTestSuite(nested.ecosystem(), prefix + nested.command(),
                        nested.hasExistingTests(), "在子目录 " + sub.getFileName() + "/ 中" + nested.detail());
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描子目录测试配置失败 ({}): {}", root, e.getMessage());
        }
        return new DetectedTestSuite("unknown", "", false, "未识别到项目测试配置文件与现有测试，请先编写可运行的测试并配置测试入口");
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
        try (Stream<Path> walk = Files.walk(root, MAX_SCAN_DEPTH)) {
            return walk.filter(Files::isRegularFile).filter(p -> !isInsideIgnoredDir(root, p)).anyMatch(matcher);
        } catch (IOException e) {
            LOG.debug("扫描测试文件失败 ({}): {}", root, e.getMessage());
            return false;
        }
    }

    private static boolean isInsideIgnoredDir(Path root, Path file) {
        Path rel = root.relativize(file);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (IGNORED_DIRS.contains(rel.getName(i).toString())) {
                return true;
            }
        }
        return false;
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
