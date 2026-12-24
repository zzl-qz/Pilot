package com.pilot.core.verify;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.HostOs;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台项目测试命令自动探测器：根据仓库配置文件与改动文件识别测试生态、受影响模块及真实测试命令
 */
@Slf4j
public final class ProjectTestDetector {

    public record DetectedTestSuite(String ecosystem, String command, boolean hasExistingTests, String detail,
            Path workingDir) {

        public DetectedTestSuite(String ecosystem, String command, boolean hasExistingTests, String detail) {
            this(ecosystem, command, hasExistingTests, detail, null);
        }

        public boolean hasCommand() {
            return command != null && !command.isBlank();
        }
    }

    @Getter
    private static class Project {

        private final Path directory; // 受影响的最近项目目录
        private final String ecosystem; // 命中的语言生态标识

        Project(Path directory, String ecosystem) {
            this.directory = directory;
            this.ecosystem = ecosystem;
        }

        DetectedTestSuite suite(Path workspaceRoot, Collection<String> changedFiles, boolean windows) {
            return switch (ecosystem) {
                case "node" -> EcosystemTestSuiteDetector.detectNode(directory, windows, changedFiles);
                case "maven" -> EcosystemTestSuiteDetector.detectMaven(directory, windows);
                case "gradle" -> EcosystemTestSuiteDetector.detectScopedGradle(workspaceRoot, directory, windows);
                case "go" -> EcosystemTestSuiteDetector.detectGo(directory);
                case "rust" -> EcosystemTestSuiteDetector.detectRust(directory);
                case "python" -> EcosystemTestSuiteDetector.detectPython(directory, windows);
                case "unscoped" -> new DetectedTestSuite(
                        "unknown", "", false, "改动文件所在目录未配置同语言测试入口，跳过跨语言全仓构建", directory);
                default -> EcosystemTestSuiteDetector.detectDirectory(directory, windows);
            };
        }
    }

    private ProjectTestDetector() {
    }

    public static DetectedTestSuite detect(Path workspace) {
        return detect(workspace, List.of(), HostOs.isWindows());
    }

    /**
     * 支持指定 OS 形态的重载，便于跨平台单测覆盖 Windows 与 macOS/Linux 命令分支
     */
    public static DetectedTestSuite detect(Path workspace, boolean windows) {
        return detect(workspace, List.of(), windows);
    }

    /**
     * 基于本轮实际改动文件优先探测受影响的子项目或 Maven 子模块，兼顾 monorepo 与前后端混合仓库
     */
    public static DetectedTestSuite detect(Path workspace, Collection<String> changedFiles) {
        return detect(workspace, changedFiles, HostOs.isWindows());
    }

    public static DetectedTestSuite detect(Path workspace, Collection<String> changedFiles, boolean windows) {
        return detectAll(workspace, changedFiles, windows).getFirst();
    }

    /**
     * 自动探测工作区与受影响模块中可用的端到端、集成或冒烟测试套件
     */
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

    /**
     * 判断本轮改动是否触及前端 UI 页面/组件/样式或 Web Controller / 路由 / API 端点
     */
    public static boolean requiresLiveUiE2e(Collection<String> changedFiles) {
        return E2eSuiteDetector.requiresLiveUiE2e(changedFiles);
    }

    /**
     * 按最近的项目清单归属改动并返回稳定顺序的测试套件；自定义测试命令由项目显式指定并覆盖整个工作区
     */
    public static List<DetectedTestSuite> detectAll(Path workspace, Collection<String> changedFiles, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of(new DetectedTestSuite("unknown", "", false, "工作区目录不存在", null));
        }
        Path root = workspace.toAbsolutePath().normalize();

        // 1. 优先读取 .pilot/settings.json 中的项目自定义测试命令
        String configured = E2eSuiteDetector.readConfiguredCommand(root, "testCommand");
        if (!configured.isBlank()) {
            return List.of(
                    new DetectedTestSuite("custom", configured, true, "已从 .pilot/settings.json 读取自定义测试命令", root));
        }

        // 2. 按改动文件归属受影响项目与 Maven 子模块（同一目录可能同时承载前后端，不可互相覆盖）
        Set<Project> projects = new TreeSet<>(
                Comparator.comparing(Project::getDirectory).thenComparing(Project::getEcosystem));
        Set<String> modules = new TreeSet<>();
        boolean rootMaven = collectAffectedTargets(root, changedFiles, projects, modules);

        // 3. 汇总受影响模块及各子项目的测试套件
        List<DetectedTestSuite> suites = new ArrayList<>();
        if (rootMaven) {
            suites.add(EcosystemTestSuiteDetector.detectMaven(root, windows));
        } else if (!modules.isEmpty()) {
            suites.add(EcosystemTestSuiteDetector.buildScopedMavenSuite(root, modules, windows));
        }
        for (Project target : projects) {
            Path project = target.getDirectory();
            DetectedTestSuite suite = target.suite(root, changedFiles, windows);
            if (suite == null) {
                suites.add(new DetectedTestSuite("unknown", "", false, "改动文件没有对应的项目测试入口", project));
                continue;
            }
            if (!project.equals(root) && (suite.workingDir() == null || !suite.workingDir().equals(root))) {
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

        // 4. 未提供改动文件时退化为根目录与单子目录自动探测
        DetectedTestSuite direct = EcosystemTestSuiteDetector.detectDirectory(root, windows);
        return List.of(direct != null ? direct : EcosystemTestSuiteDetector.detectSingleSubproject(root, windows));
    }

    private static boolean collectAffectedTargets(Path root, Collection<String> changedFiles, Set<Project> projects,
            Set<String> modules) {
        if (changedFiles == null) return false;
        boolean hasRootPom = Files.isRegularFile(root.resolve("pom.xml"));
        boolean rootMaven = false;
        for (String raw : changedFiles) {
            Path cursor = projectForFile(root, raw);
            if (cursor == null) continue;
            String ecosystem = affectedEcosystem(cursor, raw);
            if (!hasRootPom || !"maven".equals(ecosystem)) {
                projects.add(new Project(cursor, ecosystem));
                continue;
            }
            String module = root.relativize(cursor).toString().replace('\\', '/');
            // 模块名来自工作区，无法安全拼入 -pl 时回退到根构建
            if (module.matches("[\\p{L}\\p{N}_.][\\p{L}\\p{N}_./-]*")) {
                modules.add(module);
            } else {
                rootMaven = true;
            }
        }
        return rootMaven;
    }

    static boolean isIgnoredDir(String name) {
        return ProjectTestFileScanner.IGNORED_DIRS.contains(name);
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
            return EcosystemTestSuiteDetector.hasPythonManifest(directory) ? "python" : "unscoped";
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
            log.debug("无法确定受影响项目 {}", raw, invalid);
            return null;
        }
    }

    static boolean hasOwnProjectManifest(Path dir) {
        return Files.isRegularFile(dir.resolve("package.json")) || Files.isRegularFile(dir.resolve("go.mod"))
                || Files.isRegularFile(dir.resolve("pom.xml")) || Files.isRegularFile(dir.resolve("Gemfile"))
                || Files.isRegularFile(dir.resolve("Cargo.toml")) || EcosystemTestSuiteDetector.hasPythonManifest(dir)
                || hasGradleManifest(dir) || Files.isRegularFile(dir.resolve("Package.swift"));
    }

    static boolean hasGradleManifest(Path root) {
        return Files.isRegularFile(root.resolve("build.gradle"))
                || Files.isRegularFile(root.resolve("build.gradle.kts"));
    }

    static Path findGradleSettingsRoot(Path workspaceRoot, Path startDir) {
        Path cursor = startDir;
        while (cursor != null && (workspaceRoot == null || cursor.startsWith(workspaceRoot))) {
            if (Files.isRegularFile(cursor.resolve("settings.gradle.kts"))
                    || Files.isRegularFile(cursor.resolve("settings.gradle"))) {
                return cursor;
            }
            if (workspaceRoot != null && cursor.equals(workspaceRoot)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    static List<String> findTargetedNodeScripts(Path projectDir, Collection<String> changedFiles, boolean windows) {
        return ProjectTestFileScanner.findTargetedNodeScripts(projectDir, changedFiles, windows);
    }

    static String detectNodePackageManager(Path root, boolean windows) {
        return EcosystemTestSuiteDetector.detectNodePackageManager(root, windows);
    }

    static String mavenGoalCommand(Path root, String goal, boolean windows) {
        return EcosystemTestSuiteDetector.mavenGoalCommand(root, goal, windows);
    }

    static String gradleTaskCommand(Path root, String task, boolean windows) {
        return EcosystemTestSuiteDetector.gradleTaskCommand(root, task, windows);
    }

    static boolean runsPlaceholderScript(Path directory, String command) {
        return EcosystemTestSuiteDetector.runsPlaceholderScript(directory, command);
    }

    static boolean isPlaceholderNpmTest(String script) {
        return EcosystemTestSuiteDetector.isPlaceholderNpmTest(script);
    }

    static String readPackageJsonScript(Path packageJson, String scriptName) {
        return EcosystemTestSuiteDetector.readPackageJsonScript(packageJson, scriptName);
    }

    static boolean hasPythonTestFiles(Path root) {
        return ProjectTestFileScanner.hasPythonTestFiles(root);
    }

    static boolean isNodeTestFile(Path path) {
        return ProjectTestFileScanner.isNodeTestFile(path);
    }

    static boolean hasMatchingFiles(Path root, Predicate<Path> matcher) {
        return ProjectTestFileScanner.hasMatchingFiles(root, matcher);
    }

    static boolean fileContains(Path file, String needle) {
        return ProjectTestFileScanner.fileContains(file, needle);
    }
}
