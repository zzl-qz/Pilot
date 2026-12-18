package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

/**
 * 跨平台项目测试命令自动探测器：根据仓库配置文件与改动文件自动识别测试生态、受影响模块、
 * 真实测试命令及是否存在可执行测试，避免依赖模型臆造测试命令或把未配置测试的仓库当作「已验证」。
 */
public final class ProjectTestDetector {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectTestDetector.class);
    private static final Pattern PACKAGE_SCRIPT = Pattern
        .compile("(?i)^(?:npm|pnpm|yarn|bun)(?:\\.cmd|\\.exe)?\\s+(?:run(?:-script)?\\s+)?([\\w:.-]+)(?:\\s+.*)?$");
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
        return detectAll(workspace, changedFiles, windows).getFirst();
    }

    /** 自动探测工作区与受影响模块中可用的端到端 / 集成 / 冒烟测试套件。 */
    public static List<DetectedTestSuite> detectE2eSuites(Path workspace) {
        return detectE2eSuites(workspace, List.of(), HostOs.isWindows());
    }

    public static List<DetectedTestSuite> detectE2eSuites(Path workspace, Collection<String> changedFiles) {
        return detectE2eSuites(workspace, changedFiles, HostOs.isWindows());
    }

    public static List<DetectedTestSuite> detectE2eSuites(Path workspace, Collection<String> changedFiles,
        boolean windows) {
        return E2eSuiteDetector.detectE2eSuites(workspace, changedFiles, windows);
    }

    /** 判断本轮改动是否触及前端 UI 页面/组件/样式或 Web Controller / 路由 / API 端点。 */
    public static boolean requiresLiveUiE2e(Collection<String> changedFiles) {
        return E2eSuiteDetector.requiresLiveUiE2e(changedFiles);
    }

    /** 按最近的项目清单归属改动，顺序稳定。自定义命令由项目明确指定，覆盖整个工作区。 */
    public static List<DetectedTestSuite> detectAll(Path workspace, Collection<String> changedFiles, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of(new DetectedTestSuite("unknown", "", false, "工作区目录不存在", null));
        }
        Path root = workspace.toAbsolutePath().normalize();
        String configured = readConfiguredTestCommand(root);
        if (!configured.isBlank()) {
            return List
                .of(new DetectedTestSuite("custom", configured, true, "已从 .pilot/settings.json 读取自定义测试命令", root));
        }
        // 同一目录可以同时承载前端和后端。不能让其中一个入口覆盖其他受影响的测试。
        Set<Project> projects =
            new TreeSet<>(Comparator.comparing(Project::directory).thenComparing(Project::ecosystem));
        Set<String> modules = new TreeSet<>();
        boolean rootMaven = false;
        boolean hasRootPom = Files.isRegularFile(root.resolve("pom.xml"));
        for (String raw : changedFiles == null ? List.<String>of() : changedFiles) {
            Path cursor = projectForFile(root, raw);
            if (cursor == null) {
                continue;
            }
            String ecosystem = affectedEcosystem(cursor, raw);
            if (!hasRootPom || !"maven".equals(ecosystem)) {
                projects.add(new Project(cursor, ecosystem));
                continue;
            }
            String module = root.relativize(cursor).toString().replace('\\', '/');
            // 模块名来自工作区，无法安全拼入 -pl 时回退到根构建。
            if (module.matches("[\\p{L}\\p{N}_.][\\p{L}\\p{N}_./-]*")) {
                modules.add(module);
            } else {
                rootMaven = true;
            }
        }
        List<DetectedTestSuite> suites = new ArrayList<>();
        if (rootMaven) {
            suites.add(detectMaven(root, windows));
        } else if (!modules.isEmpty()) {
            suites.add(buildScopedMavenSuite(root, modules, windows));
        }
        for (Project target : projects) {
            Path project = target.directory();
            DetectedTestSuite suite = target.suite(windows);
            if (suite == null) {
                suites.add(new DetectedTestSuite("unknown", "", false, "改动文件没有对应的项目测试入口", project));
                continue;
            }
            if (!project.equals(root)) {
                String rel = root.relativize(project).toString().replace('\\', '/');
                suite = new DetectedTestSuite(suite.ecosystem(), suite.command(), suite.hasExistingTests(),
                    "在受影响子项目 " + rel + "/ 中" + suite.detail(), project);
            }
            suites.add(suite);
        }
        if (!suites.isEmpty()) {
            return suites.stream().distinct().toList();
        }
        if (changedFiles != null && !changedFiles.isEmpty()) {
            return List.of(new DetectedTestSuite("unknown", "", false, "本次改动未涉及可构建测试的源码模块，跳过全仓测试", root));
        }
        DetectedTestSuite direct = detectDirectory(root, windows);
        return List.of(direct != null ? direct : detectSingleSubproject(root, windows));
    }

    private record Project(Path directory, String ecosystem) {
        DetectedTestSuite suite(boolean windows) {
            return switch (ecosystem) {
                case "node" -> detectNode(directory, windows);
                case "maven" -> detectMaven(directory, windows);
                case "gradle" -> detectGradle(directory, windows);
                case "go" -> detectGo(directory);
                case "rust" -> detectRust(directory);
                case "python" -> detectPython(directory, windows);
                case "unscoped" ->
                    new DetectedTestSuite("unknown", "", false, "改动文件所在目录未配置同语言测试入口，跳过跨语言全仓构建", directory);
                default -> detectDirectory(directory, windows);
            };
        }
    }

    static boolean isIgnoredDir(String name) {
        return IGNORED_DIRS.contains(name);
    }

    static String affectedEcosystem(Path directory, String path) {
        String normalized = path.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        String file = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (file.matches(
            ".*\\.(?:[cm]?[jt]sx?|vue|svelte|css|scss|sass|less|styl|html?)|package(?:-lock)?\\.json|pnpm-lock\\.yaml|yarn\\.lock|tsconfig.*\\.json|vite\\.config\\..*")) {
            return Files.isRegularFile(directory.resolve("package.json")) ? "node" : "unscoped";
        }
        if (file.matches(".*\\.go|go\\.(?:mod|sum)")) {
            return Files.isRegularFile(directory.resolve("go.mod")) ? "go" : "unscoped";
        }
        if (file.matches(".*\\.rs|cargo\\.(?:toml|lock)")) {
            return Files.isRegularFile(directory.resolve("Cargo.toml")) ? "rust" : "unscoped";
        }
        if (file.matches(".*\\.py|pyproject\\.toml|pytest\\.ini|setup\\.cfg|requirements\\.txt")) {
            return hasPythonManifest(directory) ? "python" : "unscoped";
        }
        if (Files.isRegularFile(directory.resolve("pom.xml"))) {
            return "maven";
        }
        if (file.matches(".*\\.(?:java|kts?|groovy|scala|gradle)") && hasGradleManifest(directory)) {
            return "gradle";
        }
        return "auto";
    }

    static Path projectForFile(Path root, String raw) {
        if (!VerificationCheck.isVerifiableFile(raw)) {
            return null;
        }
        try {
            Path resolved = root.resolve(raw.strip().replace('\\', '/')).normalize();
            if (!resolved.startsWith(root)) {
                return null;
            }
            Path cursor = Files.isDirectory(resolved) ? resolved : resolved.getParent();
            while (cursor != null && cursor.startsWith(root) && !cursor.equals(root)
                && !hasOwnProjectManifest(cursor)) {
                cursor = cursor.getParent();
            }
            if (cursor == null || !cursor.startsWith(root) || !cursor.toRealPath().startsWith(root.toRealPath())) {
                return null;
            }
            return cursor;
        } catch (InvalidPathException | IOException invalid) {
            LOG.debug("无法确定受影响项目 {}", raw, invalid);
            return null;
        }
    }

    private static DetectedTestSuite buildScopedMavenSuite(Path root, Set<String> mavenModules, boolean windows) {
        String moduleList = String.join(",", mavenModules);
        boolean hasSkipFrontend = fileContains(root.resolve("pom.xml"), "<skipFrontend>")
            || mavenModules.stream().anyMatch(m -> fileContains(root.resolve(m).resolve("pom.xml"), "<skipFrontend>"));
        boolean skipFrontend = hasSkipFrontend && mavenModules.stream()
            .noneMatch(m -> Files.isRegularFile(root.resolve(m).resolve("frontend/package.json")));
        boolean hasTests = mavenModules.stream()
            .anyMatch(mod -> hasMatchingFiles(root.resolve(mod), ProjectTestDetector::isJvmTestFile));
        String suffix = skipFrontend ? " -DskipFrontend=true" : "";
        // 避免直接跑 `-pl <mod> -am test` 触发全上游模块单测：先跳过测试安装上游依赖，再仅执行目标模块单测；
        // 若受影响模块尚无单元测试，则只编译校验（test-compile）。
        String cmd = hasTests
            ? mavenGoalCommand(root, "-pl " + moduleList + " -am -DskipTests install" + suffix, windows) + " && "
                + mavenGoalCommand(root, "-pl " + moduleList + " test" + suffix, windows)
            : mavenGoalCommand(root, "-pl " + moduleList + " -am test-compile" + suffix, windows);
        return new DetectedTestSuite("maven", cmd, hasTests,
            hasTests ? "检测到受影响 Maven 模块（" + moduleList + "）与单元测试" : "检测到 Maven 模块（" + moduleList + "），但尚无单元测试文件", root);
    }

    static boolean hasOwnProjectManifest(Path dir) {
        return Files.isRegularFile(dir.resolve("package.json")) || Files.isRegularFile(dir.resolve("go.mod"))
            || Files.isRegularFile(dir.resolve("pom.xml")) || Files.isRegularFile(dir.resolve("Gemfile"))
            || Files.isRegularFile(dir.resolve("Cargo.toml")) || hasPythonManifest(dir) || hasGradleManifest(dir)
            || Files.isRegularFile(dir.resolve("Package.swift"));
    }

    static boolean hasGradleManifest(Path root) {
        return Files.isRegularFile(root.resolve("build.gradle"))
            || Files.isRegularFile(root.resolve("build.gradle.kts"));
    }

    private static boolean hasPythonManifest(Path root) {
        return Files.isRegularFile(root.resolve("pyproject.toml")) || Files.isRegularFile(root.resolve("pytest.ini"))
            || Files.isRegularFile(root.resolve("setup.cfg")) || Files.isRegularFile(root.resolve("requirements.txt"));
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
        if (hasGradleManifest(root)) {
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
        String fallbackScript = "";
        if (testScript.isBlank() || isPlaceholderNpmTest(testScript)) {
            Path manifest = root.resolve("package.json");
            for (String name : List.of("test:unit", "test:ci", "check")) {
                String script = readPackageJsonScript(manifest, name);
                if (!script.isBlank() && !isPlaceholderNpmTest(script) && (!name.equals("check")
                    || VerificationCheck.classifyCommand(script) == VerificationCheck.Kind.TEST)) {
                    fallbackScript = name;
                    break;
                }
            }
            if (!fallbackScript.isBlank()) {
                return new DetectedTestSuite("node", runner + " run " + fallbackScript, true,
                    "已识别 package.json scripts." + fallbackScript, root);
            }
            if (isPlaceholderNpmTest(testScript)) {
                return new DetectedTestSuite("node", runner + " test", false,
                    "package.json 的 scripts.test 未执行测试，请核对测试入口与筛选参数", root);
            }
            boolean hasFiles = hasMatchingFiles(root, ProjectTestDetector::isNodeTestFile);
            return new DetectedTestSuite("node", runner + " test", false,
                hasFiles ? "package.json 未配置 scripts.test，请先配置测试脚本后再运行" : "package.json 未配置 scripts.test 且仓库中无测试文件",
                root);
        }
        return new DetectedTestSuite("node", runner + " test", true, "已识别 package.json scripts.test: " + testScript,
            root);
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
        boolean workspace = hasCargoWorkspaceSection(root.resolve("Cargo.toml"));
        boolean hasTests =
            hasMatchingFiles(root, ProjectTestDetector::isRustTestFile) || hasInlineRustTests(root, workspace);
        String cmd = workspace ? "cargo test --workspace" : "cargo test";
        return new DetectedTestSuite("rust", cmd, hasTests,
            hasTests ? "检测到 Cargo 工程与 Rust 测试用例" : "检测到 Cargo.toml，但尚无 tests/ 或 #[test] 测试用例", root);
    }

    private static boolean hasCargoWorkspaceSection(Path cargoToml) {
        if (!Files.isRegularFile(cargoToml)) {
            return false;
        }
        try {
            for (String line : Files.readString(cargoToml, StandardCharsets.UTF_8).lines().toList()) {
                String stripped = line.strip();
                if (stripped.equals("[workspace]") || stripped.startsWith("[workspace.")
                    || stripped.startsWith("[workspace ")) {
                    return true;
                }
            }
        } catch (IOException e) {
            LOG.debug("读取 Cargo.toml 失败 ({}): {}", cargoToml, e.getMessage());
        }
        return false;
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

    private static DetectedTestSuite detectSingleSubproject(Path root, boolean windows) {
        try (Stream<Path> children = Files.list(root)) {
            List<Path> subdirs = children.filter(Files::isDirectory).filter(dir -> !Files.isSymbolicLink(dir))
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

    private static String mavenCommand(Path root, boolean windows) {
        return mavenGoalCommand(root, "test", windows);
    }

    static String mavenGoalCommand(Path root, String goal, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("mvnw.cmd"))) {
            return "mvnw.cmd " + goal;
        }
        return (!windows && Files.isRegularFile(root.resolve("mvnw")) ? "./mvnw " : "mvn ") + goal;
    }

    private static String gradleCommand(Path root, boolean windows) {
        return gradleTaskCommand(root, "test", windows);
    }

    static String gradleTaskCommand(Path root, String task, boolean windows) {
        if (windows && Files.isRegularFile(root.resolve("gradlew.bat"))) {
            return "gradlew.bat " + task;
        }
        return (!windows && Files.isRegularFile(root.resolve("gradlew")) ? "./gradlew " : "gradle ") + task;
    }

    /** 仅在命令直接使用当前项目脚本时核对脚本内容，不推断组合命令或读取工作区外的文件。 */
    static boolean runsPlaceholderScript(Path directory, String command) {
        if (directory == null || command == null || command.contains("&&")) {
            return false;
        }
        var script = PACKAGE_SCRIPT.matcher(command.strip());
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
        var kind = VerificationCheck.classifyCommand(script);
        // Node 包装脚本的 verify-/check- 文件名前缀不能证明它只做静态分析。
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
            LOG.debug("读取 package.json 失败 ({}): {}", packageJson, e.getMessage());
        }
        return "";
    }

    private static String readConfiguredTestCommand(Path root) {
        return E2eSuiteDetector.readConfiguredCommand(root, "testCommand");
    }

    static boolean hasPythonTestFiles(Path root) {
        return hasMatchingFiles(root, path -> {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return name.endsWith(".py") && (name.startsWith("test_") || name.endsWith("_test.py"));
        });
    }

    static boolean isNodeTestFile(Path path) {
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

    private static boolean hasInlineRustTests(Path root, boolean workspace) {
        Path srcDir = root.resolve("src");
        if (Files.isDirectory(srcDir)) {
            try (Stream<Path> walk = Files.walk(srcDir, 4)) {
                if (walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".rs"))
                    .anyMatch(p -> fileContains(p, "#[test]") || fileContains(p, "#[cfg(test)]"))) {
                    return true;
                }
            } catch (IOException e) {
                LOG.debug("扫描 Rust 内联测试失败 ({}): {}", srcDir, e.getMessage());
            }
        }
        if (!workspace) {
            return false;
        }
        return hasMatchingFiles(root, path -> path.toString().endsWith(".rs")
            && (fileContains(path, "#[test]") || fileContains(path, "#[cfg(test)]")));
    }

    static boolean hasMatchingFiles(Path root, Predicate<Path> matcher) {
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

    static boolean fileContains(Path file, String needle) {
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
