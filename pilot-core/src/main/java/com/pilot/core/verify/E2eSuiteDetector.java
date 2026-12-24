package com.pilot.core.verify;

import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 多层 E2E 套件探测与前端/API 运行态改动识别协作类（由 ProjectTestDetector 统一对外暴露）
 */
@Slf4j
final class E2eSuiteDetector {

    private static final int MAX_E2E_SUBDIR_DEPTH = 2; // 子项目目录递归探测最大深度
    private static final List<String> GRADLE_E2E_TASKS = List.of("e2eTest", "integrationTest"); // Gradle E2E 任务候选名
    private static final Pattern GRADLE_TASK_DECLARATION = Pattern.compile("\\b(e2eTest|integrationTest)\\b"); // Gradle 构建脚本任务声明
    private static final Pattern MAVEN_MODULE_PATTERN = Pattern.compile("[\\p{L}\\p{N}_.][\\p{L}\\p{N}_./-]*"); // 可安全拼入 -pl 的 Maven 模块名

    private E2eSuiteDetector() {
    }

    static List<ProjectTestDetector.DetectedTestSuite> detectE2eSuites(Path workspace, Collection<String> changedFiles,
                                                                       boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<ProjectTestDetector.DetectedTestSuite> suites = new ArrayList<>();

        // 1. 优先识别用户配置的自定义 E2E 命令与 .pilot/e2e/ 契约套件
        String configuredE2e = readConfiguredCommand(root, "e2eCommand");
        if (!configuredE2e.isBlank()) {
            suites.add(new ProjectTestDetector.DetectedTestSuite(
                    "e2e-custom", configuredE2e, true, "已从 .pilot/settings.json 读取自定义 E2E 测试命令", root));
        }
        int pilotSpecCount = countPilotE2eSpecs(root);
        if (pilotSpecCount > 0) {
            suites.add(new ProjectTestDetector.DetectedTestSuite(
                    "pilot-e2e", "run_e2e_spec", true,
                    "检测到 .pilot/e2e/ 下的 " + pilotSpecCount + " 个结构化 E2E 验收契约", root));
        }

        // 2. 扫描受影响项目与子项目目录，探测 Node / Maven / Gradle / Python E2E 套件
        Set<Path> candidateDirs = collectE2eCandidateDirs(root, changedFiles);
        Set<String> affectedMavenModules = collectAffectedMavenModules(root, changedFiles);
        boolean rootPom = Files.isRegularFile(root.resolve("pom.xml"));
        boolean mavenCheckedAtRoot = false;
        for (Path dir : candidateDirs) {
            E2eNodeSuiteDetector.detect(root, dir, windows, suites);
            mavenCheckedAtRoot = detectMavenForDir(
                    root, dir, rootPom, mavenCheckedAtRoot, affectedMavenModules, windows, suites);
            if (ProjectTestDetector.hasGradleManifest(dir)) detectGradleE2eSuites(root, dir, windows, suites);
            detectPythonE2eSuite(root, dir, windows, suites);
        }
        return suites.stream().distinct().toList();
    }

    private static boolean detectMavenForDir(Path root, Path dir, boolean rootPom, boolean mavenCheckedAtRoot,
                                             Set<String> affectedMavenModules, boolean windows,
                                             List<ProjectTestDetector.DetectedTestSuite> suites) {
        if (!Files.isRegularFile(dir.resolve("pom.xml"))) return mavenCheckedAtRoot;
        if (!rootPom) {
            detectMavenFailsafeSuite(dir, Set.of(), windows, suites);
            return mavenCheckedAtRoot;
        }
        if (mavenCheckedAtRoot) return true;
        detectMavenFailsafeSuite(root, affectedMavenModules, windows, suites);
        return true;
    }

    static boolean requiresLiveUiE2e(Collection<String> changedFiles) {
        return E2eLiveUiClassifier.requiresLiveUiE2e(changedFiles);
    }

    static String readConfiguredCommand(Path root, String key) {
        for (Path candidate : List.of(
                root.resolve(".pilot/settings.local.json"), root.resolve(".pilot/settings.json"))) {
            String configured = readConfiguredCommandFromFile(candidate, key);
            if (!configured.isBlank()) return configured;
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String readConfiguredCommandFromFile(Path candidate, String key) {
        if (!Files.isRegularFile(candidate)) return "";
        try {
            Map<String, Object> map = Jsons.mapper().readValue(
                    Files.readString(candidate, StandardCharsets.UTF_8), Map.class);
            String direct = nestedString(map, "verification", key);
            return !direct.isBlank() ? direct : nestedString(map, "quality", key);
        } catch (IOException | RuntimeException e) {
            log.debug("解析 {} 自定义 {} 失败: {}", candidate, key, e.getMessage());
            return "";
        }
    }

    static String scopePrefix(Path root, Path dir) {
        return dir.equals(root) ? "" : "在子项目 " + root.relativize(dir).toString().replace('\\', '/') + "/ 中";
    }

    private static int countPilotE2eSpecs(Path root) {
        Path e2eDir = root.resolve(".pilot/e2e");
        if (!Files.isDirectory(e2eDir) || Files.isSymbolicLink(e2eDir)) {
            return 0;
        }
        try {
            if (!e2eDir.toRealPath().startsWith(root.toRealPath())) {
                return 0;
            }
            try (Stream<Path> entries = Files.list(e2eDir)) {
                return (int) entries.filter(Files::isRegularFile)
                        .filter(p -> !Files.isSymbolicLink(p))
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                        .count();
            }
        } catch (IOException e) {
            log.debug("扫描 .pilot/e2e 目录失败 ({}): {}", e2eDir, e.getMessage());
            return 0;
        }
    }

    private static Set<Path> collectE2eCandidateDirs(Path root, Collection<String> changedFiles) {
        Set<Path> dirs = new LinkedHashSet<>();
        addChangedProjectDirs(root, changedFiles, dirs);
        dirs.add(root);
        collectSubprojectDirs(root, 0, dirs);
        return dirs;
    }

    private static void addChangedProjectDirs(Path root, Collection<String> changedFiles, Set<Path> dirs) {
        if (changedFiles == null) return;
        for (String raw : changedFiles) {
            Path project = ProjectTestDetector.projectForFile(root, raw);
            if (project != null) dirs.add(project);
        }
    }

    private static void collectSubprojectDirs(Path current, int depth, Set<Path> out) {
        if (depth >= MAX_E2E_SUBDIR_DEPTH) return;
        for (Path sub : listDirectSubdirs(current)) {
            if (hasE2eOrProjectMarker(sub)) out.add(sub);
            collectSubprojectDirs(sub, depth + 1, out);
        }
    }

    private static List<Path> listDirectSubdirs(Path current) {
        try (Stream<Path> children = Files.list(current)) {
            return children.filter(Files::isDirectory)
                    .filter(d -> !Files.isSymbolicLink(d))
                    .filter(d -> !ProjectTestDetector.isIgnoredDir(d.getFileName().toString()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.debug("扫描 E2E 子项目目录失败 ({}): {}", current, e.getMessage());
            return List.of();
        }
    }

    private static boolean hasE2eOrProjectMarker(Path dir) {
        return ProjectTestDetector.hasOwnProjectManifest(dir)
                || E2eNodeSuiteDetector.hasNodeE2eConfig(dir)
                || Files.isDirectory(dir.resolve("tests/e2e"))
                || Files.isDirectory(dir.resolve("test/e2e"));
    }

    private static Set<String> collectAffectedMavenModules(Path root, Collection<String> changedFiles) {
        if (!Files.isRegularFile(root.resolve("pom.xml")) || changedFiles == null || changedFiles.isEmpty()) {
            return Set.of();
        }
        Set<String> modules = new TreeSet<>();
        for (String raw : changedFiles) {
            Path project = ProjectTestDetector.projectForFile(root, raw);
            if (project == null || project.equals(root)
                    || !"maven".equals(ProjectTestDetector.affectedEcosystem(project, raw))) {
                continue;
            }
            String module = root.relativize(project).toString().replace('\\', '/');
            if (MAVEN_MODULE_PATTERN.matcher(module).matches()) {
                modules.add(module);
            }
        }
        return modules;
    }

    private static void detectMavenFailsafeSuite(Path mavenRoot, Set<String> affectedModules, boolean windows,
                                                 List<ProjectTestDetector.DetectedTestSuite> out) {
        String baseCmd = ProjectTestDetector.mavenGoalCommand(mavenRoot, "verify", windows);
        if (detectAffectedMavenFailsafe(mavenRoot, affectedModules, baseCmd, out)) return;

        boolean hasItFiles = ProjectTestDetector.hasMatchingFiles(mavenRoot, E2eSuiteDetector::isJvmIntegrationTestFile);
        boolean hasFailsafePlugin = ProjectTestDetector.fileContains(mavenRoot.resolve("pom.xml"), "maven-failsafe-plugin");
        if (!hasItFiles && !hasFailsafePlugin) return;
        out.add(new ProjectTestDetector.DetectedTestSuite(
                "maven-failsafe", baseCmd, hasItFiles,
                hasItFiles ? "检测到 Maven Failsafe *IT 集成测试" : "检测到 maven-failsafe-plugin 配置，尚无 *IT 测试文件",
                mavenRoot));
    }

    private static boolean detectAffectedMavenFailsafe(Path mavenRoot, Set<String> affectedModules, String baseCmd,
                                                       List<ProjectTestDetector.DetectedTestSuite> out) {
        if (affectedModules.isEmpty()) return false;
        Set<String> modulesWithIt = filterModulesWithFailsafe(mavenRoot, affectedModules);
        if (modulesWithIt.isEmpty()) return false;
        String moduleList = String.join(",", modulesWithIt);
        boolean hasSkipFrontend = ProjectTestDetector.fileContains(mavenRoot.resolve("pom.xml"), "<skipFrontend>")
                || modulesWithIt.stream().anyMatch(m -> ProjectTestDetector.fileContains(
                        mavenRoot.resolve(m).resolve("pom.xml"), "<skipFrontend>"));
        boolean skipFrontend = hasSkipFrontend && modulesWithIt.stream()
                .noneMatch(m -> Files.isRegularFile(mavenRoot.resolve(m).resolve("frontend/package.json")));
        String cmd = baseCmd + " -pl " + moduleList + " -am" + (skipFrontend ? " -DskipFrontend=true" : "");
        boolean hasTests = modulesWithIt.stream().anyMatch(m -> ProjectTestDetector.hasMatchingFiles(
                mavenRoot.resolve(m), E2eSuiteDetector::isJvmIntegrationTestFile));
        out.add(new ProjectTestDetector.DetectedTestSuite(
                "maven-failsafe", cmd, hasTests, "检测到 Maven Failsafe 集成测试模块（" + moduleList + "）",
                mavenRoot));
        return true;
    }

    private static Set<String> filterModulesWithFailsafe(Path mavenRoot, Set<String> affectedModules) {
        Set<String> modulesWithIt = new TreeSet<>();
        for (String module : affectedModules) {
            Path modDir = mavenRoot.resolve(module);
            if (ProjectTestDetector.hasMatchingFiles(modDir, E2eSuiteDetector::isJvmIntegrationTestFile)
                    || ProjectTestDetector.fileContains(modDir.resolve("pom.xml"), "maven-failsafe-plugin")) {
                modulesWithIt.add(module);
            }
        }
        return modulesWithIt;
    }

    private static void detectGradleE2eSuites(Path root, Path dir, boolean windows,
                                              List<ProjectTestDetector.DetectedTestSuite> out) {
        Set<String> foundTasks = new LinkedHashSet<>();
        for (String name : List.of("build.gradle", "build.gradle.kts")) {
            collectGradleTasksFromFile(dir.resolve(name), foundTasks);
        }

        String scopePrefix = scopePrefix(root, dir);
        for (String task : GRADLE_E2E_TASKS) {
            if (!foundTasks.contains(task)) continue;
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    "gradle-e2e", ProjectTestDetector.gradleTaskCommand(dir, task, windows), true,
                    scopePrefix + "检测到 Gradle " + task + " 任务", dir));
        }
    }

    private static void collectGradleTasksFromFile(Path file, Set<String> foundTasks) {
        if (!Files.isRegularFile(file)) return;
        try {
            Matcher matcher = GRADLE_TASK_DECLARATION.matcher(Files.readString(file, StandardCharsets.UTF_8));
            while (matcher.find()) {
                foundTasks.add(matcher.group(1));
            }
        } catch (IOException e) {
            log.debug("读取 Gradle 文件检测 E2E 任务失败 ({}): {}", file, e.getMessage());
        }
    }

    private static void detectPythonE2eSuite(Path root, Path dir, boolean windows,
                                             List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String rel : List.of("tests/e2e", "test/e2e")) {
            Path e2eDir = dir.resolve(rel);
            if (!Files.isDirectory(e2eDir) || Files.isSymbolicLink(e2eDir)
                    || !ProjectTestDetector.hasPythonTestFiles(e2eDir)) {
                continue;
            }
            Path venvPytest = windows ? dir.resolve(".venv/Scripts/pytest.exe") : dir.resolve(".venv/bin/pytest");
            String pytestBin = Files.isRegularFile(venvPytest)
                    ? (windows ? ".venv\\Scripts\\pytest.exe" : ".venv/bin/pytest")
                    : "pytest";
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    "python-e2e", pytestBin + " -q " + rel, true,
                    scopePrefix(root, dir) + "检测到 Python " + rel + "/ E2E 测试套件", dir));
        }
    }

    private static boolean isJvmIntegrationTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        String name = path.getFileName().toString();
        return norm.contains("/src/test/") && (name.endsWith("IT.java") || name.endsWith("ITCase.java")
                || (name.startsWith("IT") && name.endsWith(".java")) || name.endsWith("IT.kt"));
    }

    private static String nestedString(Map<?, ?> root, String section, String key) {
        if (root != null && root.get(section) instanceof Map<?, ?> nested) {
            Object val = nested.get(key);
            return val == null ? "" : String.valueOf(val).strip();
        }
        return "";
    }
}
