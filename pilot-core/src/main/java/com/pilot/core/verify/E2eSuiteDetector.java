package com.pilot.core.verify;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.kit.wire.Jsons;

/** 多层 E2E 套件探测与前端/API 运行态改动识别协作类（由 {@link ProjectTestDetector} 统一对外暴露）。 */
final class E2eSuiteDetector {
    private static final Logger LOG = LoggerFactory.getLogger(E2eSuiteDetector.class);
    private static final int MAX_E2E_SUBDIR_DEPTH = 2;
    private static final List<String> PLAYWRIGHT_CONFIGS =
        List.of("playwright.config.ts", "playwright.config.js", "playwright.config.mjs", "playwright.config.cjs");
    private static final List<String> CYPRESS_CONFIGS =
        List.of("cypress.config.ts", "cypress.config.js", "cypress.config.mjs", "cypress.config.cjs", "cypress.json");
    private static final List<String> NODE_E2E_SCRIPTS = List.of("test:e2e", "e2e", "e2e:test", "test:playwright");
    private static final List<String> NODE_CYPRESS_SCRIPTS = List.of("cypress:run", "test:cypress");
    private static final List<String> NODE_INTEGRATION_SCRIPTS =
        List.of("test:integration", "test:smoke", "integration", "smoke");
    private static final List<String> GRADLE_E2E_TASKS = List.of("e2eTest", "integrationTest");
    private static final Set<String> UI_EXTENSIONS = Set.of(".tsx", ".jsx", ".vue", ".svelte", ".astro", ".css",
        ".scss", ".sass", ".less", ".styl", ".html", ".htm");
    private static final Set<String> FRONTEND_SCRIPT_EXTENSIONS = Set.of(".ts", ".js", ".mjs", ".cjs");
    private static final Set<String> FRONTEND_PATH_SEGMENTS = Set.of("frontend", "web", "ui", "client", "pages",
        "components", "views", "layouts", "styles", "public", "webapp", "www");
    private static final Set<String> API_ROUTE_PATH_SEGMENTS = Set.of("controller", "controllers", "route", "routes",
        "router", "routers", "api", "endpoint", "endpoints", "rest", "web", "servlet", "handler", "handlers");
    private static final Pattern API_ROUTE_FILE_PATTERN = Pattern.compile(
        "(?i)(?:^|.*/)(?:[a-z0-9_$-]+(?:controller|resource|endpoint|router|routes|route|httphandler|apihandler|routehandler|servlet)\\.(?:java|kt|kts|cs|ts|js|mjs|cjs|go|py|rs|rb|php)|(?:views|urls|endpoints|routes|router|api)\\.py|(?:routes|router)\\.(?:ts|js|mjs|cjs))$");
    private static final Pattern UNIT_TEST_FILE_PATTERN = Pattern.compile(
        "(?i)(?:^|.*/)(?:__tests__/.*|.*\\.(?:test|spec)\\.[a-z0-9]+|.*(?:test|tests|it|itcase)\\.(?:java|kt|cs)|test_.*\\.py|.*_test\\.(?:py|go))$");
    private static final Pattern GRADLE_TASK_DECLARATION = Pattern.compile("\\b(e2eTest|integrationTest)\\b");

    private E2eSuiteDetector() {
    }

    static List<ProjectTestDetector.DetectedTestSuite> detectE2eSuites(Path workspace, Collection<String> changedFiles,
        boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<ProjectTestDetector.DetectedTestSuite> suites = new ArrayList<>();
        String configuredE2e = readConfiguredCommand(root, "e2eCommand");
        if (!configuredE2e.isBlank()) {
            suites.add(new ProjectTestDetector.DetectedTestSuite("e2e-custom", configuredE2e, true,
                "已从 .pilot/settings.json 读取自定义 E2E 测试命令", root));
        }
        int pilotSpecCount = countPilotE2eSpecs(root);
        if (pilotSpecCount > 0) {
            suites.add(new ProjectTestDetector.DetectedTestSuite("pilot-e2e", "run_e2e_spec", true,
                "检测到 .pilot/e2e/ 下的 " + pilotSpecCount + " 个结构化 E2E 验收契约", root));
        }

        Set<Path> candidateDirs = collectE2eCandidateDirs(root, changedFiles);
        Set<String> affectedMavenModules = collectAffectedMavenModules(root, changedFiles);
        boolean rootPom = Files.isRegularFile(root.resolve("pom.xml"));
        boolean mavenCheckedAtRoot = false;
        for (Path dir : candidateDirs) {
            detectNodeE2eSuites(root, dir, windows, suites);
            if (Files.isRegularFile(dir.resolve("pom.xml"))) {
                if (rootPom) {
                    if (!mavenCheckedAtRoot) {
                        mavenCheckedAtRoot = true;
                        detectMavenFailsafeSuite(root, affectedMavenModules, windows, suites);
                    }
                } else {
                    detectMavenFailsafeSuite(dir, Set.of(), windows, suites);
                }
            }
            if (ProjectTestDetector.hasGradleManifest(dir)) {
                detectGradleE2eSuites(root, dir, windows, suites);
            }
            detectPythonE2eSuite(root, dir, windows, suites);
        }
        return suites.stream().distinct().toList();
    }

    static boolean requiresLiveUiE2e(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        for (String raw : changedFiles) {
            if (isLiveUiOrApiFile(raw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLiveUiOrApiFile(String raw) {
        if (!VerificationCheck.isVerifiableFile(raw)) {
            return false;
        }
        String normalized = raw.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isEmpty() || UNIT_TEST_FILE_PATTERN.matcher(normalized).matches()) {
            return false;
        }
        if (UI_EXTENSIONS.stream().anyMatch(normalized::endsWith)
            || API_ROUTE_FILE_PATTERN.matcher(normalized).matches()) {
            return true;
        }
        String[] segments = normalized.split("/");
        boolean inFrontendDir = false;
        boolean inApiDir = false;
        for (int i = 0; i < segments.length - 1; i++) {
            inFrontendDir |= FRONTEND_PATH_SEGMENTS.contains(segments[i]);
            inApiDir |= API_ROUTE_PATH_SEGMENTS.contains(segments[i]);
        }
        if (inFrontendDir && FRONTEND_SCRIPT_EXTENSIONS.stream().anyMatch(normalized::endsWith)) {
            return true;
        }
        return inApiDir && isBackendOrWebCodeExtension(normalized);
    }

    private static boolean isBackendOrWebCodeExtension(String normalized) {
        return normalized.endsWith(".java") || normalized.endsWith(".kt") || normalized.endsWith(".kts")
            || normalized.endsWith(".cs") || normalized.endsWith(".go") || normalized.endsWith(".py")
            || normalized.endsWith(".rs") || normalized.endsWith(".rb") || normalized.endsWith(".php")
            || FRONTEND_SCRIPT_EXTENSIONS.stream().anyMatch(normalized::endsWith);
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
                return (int)entries.filter(Files::isRegularFile).filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")).count();
            }
        } catch (IOException e) {
            LOG.debug("扫描 .pilot/e2e 目录失败 ({}): {}", e2eDir, e.getMessage());
            return 0;
        }
    }

    private static Set<Path> collectE2eCandidateDirs(Path root, Collection<String> changedFiles) {
        Set<Path> dirs = new LinkedHashSet<>();
        if (changedFiles != null) {
            for (String raw : changedFiles) {
                Path project = ProjectTestDetector.projectForFile(root, raw);
                if (project != null) {
                    dirs.add(project);
                }
            }
        }
        dirs.add(root);
        collectSubprojectDirs(root, 0, dirs);
        return dirs;
    }

    private static void collectSubprojectDirs(Path current, int depth, Set<Path> out) {
        if (depth >= MAX_E2E_SUBDIR_DEPTH) {
            return;
        }
        try (Stream<Path> children = Files.list(current)) {
            List<Path> subdirs = children.filter(Files::isDirectory).filter(d -> !Files.isSymbolicLink(d))
                .filter(d -> !ProjectTestDetector.isIgnoredDir(d.getFileName().toString())).sorted().toList();
            for (Path sub : subdirs) {
                if (hasE2eOrProjectMarker(sub)) {
                    out.add(sub);
                }
                collectSubprojectDirs(sub, depth + 1, out);
            }
        } catch (IOException e) {
            LOG.debug("扫描 E2E 子项目目录失败 ({}): {}", current, e.getMessage());
        }
    }

    private static boolean hasE2eOrProjectMarker(Path dir) {
        return ProjectTestDetector.hasOwnProjectManifest(dir) || hasAnyFile(dir, PLAYWRIGHT_CONFIGS)
            || hasAnyFile(dir, CYPRESS_CONFIGS) || Files.isDirectory(dir.resolve("tests/e2e"))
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
            if (module.matches("[\\p{L}\\p{N}_.][\\p{L}\\p{N}_./-]*")) {
                modules.add(module);
            }
        }
        return modules;
    }

    private static void detectNodeE2eSuites(Path root, Path dir, boolean windows,
        List<ProjectTestDetector.DetectedTestSuite> out) {
        Path packageJson = dir.resolve("package.json");
        boolean hasPlaywrightConfig = hasAnyFile(dir, PLAYWRIGHT_CONFIGS);
        boolean hasCypressConfig = hasAnyFile(dir, CYPRESS_CONFIGS);
        String runner = ProjectTestDetector.detectNodePackageManager(dir, windows);
        String scopePrefix = scopePrefix(root, dir);

        boolean playwrightMatched = false;
        boolean cypressMatched = false;
        if (Files.isRegularFile(packageJson)) {
            String primaryEco =
                detectPrimaryNodeE2eScript(packageJson, dir, runner, scopePrefix, hasPlaywrightConfig, out);
            playwrightMatched = "playwright".equals(primaryEco);
            cypressMatched =
                "cypress".equals(primaryEco) || detectCypressScript(packageJson, dir, runner, scopePrefix, out);
            detectNodeIntegrationScripts(packageJson, dir, runner, scopePrefix, out);
        }
        detectConfigOnlyNodeE2e(dir, windows, scopePrefix, hasPlaywrightConfig && !playwrightMatched,
            hasCypressConfig && !cypressMatched, out);
    }

    private static String detectPrimaryNodeE2eScript(Path packageJson, Path dir, String runner, String scopePrefix,
        boolean hasPlaywrightConfig, List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String scriptName : NODE_E2E_SCRIPTS) {
            String script = ProjectTestDetector.readPackageJsonScript(packageJson, scriptName);
            if (script.isBlank() || ProjectTestDetector.isPlaceholderNpmTest(script)) {
                continue;
            }
            String eco = classifyNodeE2eEcosystem(script, hasPlaywrightConfig);
            out.add(new ProjectTestDetector.DetectedTestSuite(eco, runner + " run " + scriptName, true,
                scopePrefix + "已识别 package.json scripts." + scriptName + ": " + script, dir));
            return eco;
        }
        return "";
    }

    private static String classifyNodeE2eEcosystem(String script, boolean hasPlaywrightConfig) {
        String lower = script.toLowerCase(Locale.ROOT);
        if (lower.contains("cypress")) {
            return "cypress";
        }
        if (lower.contains("playwright") || hasPlaywrightConfig) {
            return "playwright";
        }
        if (lower.contains("vitest")) {
            return "vitest-e2e";
        }
        if (lower.contains("jest")) {
            return "jest-e2e";
        }
        return "node-e2e";
    }

    private static boolean detectCypressScript(Path packageJson, Path dir, String runner, String scopePrefix,
        List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String scriptName : NODE_CYPRESS_SCRIPTS) {
            String script = ProjectTestDetector.readPackageJsonScript(packageJson, scriptName);
            if (!script.isBlank() && !ProjectTestDetector.isPlaceholderNpmTest(script)) {
                out.add(new ProjectTestDetector.DetectedTestSuite("cypress", runner + " run " + scriptName, true,
                    scopePrefix + "已识别 Cypress 脚本 scripts." + scriptName, dir));
                return true;
            }
        }
        return false;
    }

    private static void detectNodeIntegrationScripts(Path packageJson, Path dir, String runner, String scopePrefix,
        List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String scriptName : NODE_INTEGRATION_SCRIPTS) {
            String script = ProjectTestDetector.readPackageJsonScript(packageJson, scriptName);
            if (script.isBlank() || ProjectTestDetector.isPlaceholderNpmTest(script)) {
                continue;
            }
            String lower = script.toLowerCase(Locale.ROOT);
            String eco = lower.contains("vitest") ? "vitest-integration"
                : lower.contains("jest") ? "jest-integration" : "node-integration";
            out.add(new ProjectTestDetector.DetectedTestSuite(eco, runner + " run " + scriptName, true,
                scopePrefix + "已识别集成/冒烟脚本 scripts." + scriptName + ": " + script, dir));
        }
    }

    private static void detectConfigOnlyNodeE2e(Path dir, boolean windows, String scopePrefix, boolean needPlaywright,
        boolean needCypress, List<ProjectTestDetector.DetectedTestSuite> out) {
        String npx = windows ? "npx.cmd" : "npx";
        if (needPlaywright) {
            boolean hasTests = ProjectTestDetector.hasMatchingFiles(dir, E2eSuiteDetector::isPlaywrightOrE2eTestFile);
            out.add(new ProjectTestDetector.DetectedTestSuite("playwright", npx + " playwright test", hasTests,
                scopePrefix + (hasTests ? "检测到 Playwright 配置与 E2E 用例" : "检测到 Playwright 配置文件，尚无 E2E 测试文件"), dir));
        }
        if (needCypress) {
            boolean hasTests = Files.isDirectory(dir.resolve("cypress"))
                && ProjectTestDetector.hasMatchingFiles(dir.resolve("cypress"), E2eSuiteDetector::isCypressTestFile);
            out.add(new ProjectTestDetector.DetectedTestSuite("cypress", npx + " cypress run", hasTests,
                scopePrefix + (hasTests ? "检测到 Cypress 配置与 E2E 用例" : "检测到 Cypress 配置文件，尚无 E2E 测试文件"), dir));
        }
    }

    private static void detectMavenFailsafeSuite(Path mavenRoot, Set<String> affectedModules, boolean windows,
        List<ProjectTestDetector.DetectedTestSuite> out) {
        String baseCmd = ProjectTestDetector.mavenGoalCommand(mavenRoot, "verify", windows);
        if (!affectedModules.isEmpty()) {
            Set<String> modulesWithIt = new TreeSet<>();
            for (String module : affectedModules) {
                Path modDir = mavenRoot.resolve(module);
                if (ProjectTestDetector.hasMatchingFiles(modDir, E2eSuiteDetector::isJvmIntegrationTestFile)
                    || ProjectTestDetector.fileContains(modDir.resolve("pom.xml"), "maven-failsafe-plugin")) {
                    modulesWithIt.add(module);
                }
            }
            if (!modulesWithIt.isEmpty()) {
                String moduleList = String.join(",", modulesWithIt);
                boolean hasSkipFrontend =
                    ProjectTestDetector.fileContains(mavenRoot.resolve("pom.xml"), "<skipFrontend>")
                        || modulesWithIt.stream().anyMatch(m -> ProjectTestDetector
                            .fileContains(mavenRoot.resolve(m).resolve("pom.xml"), "<skipFrontend>"));
                boolean skipFrontend = hasSkipFrontend && modulesWithIt.stream()
                    .noneMatch(m -> Files.isRegularFile(mavenRoot.resolve(m).resolve("frontend/package.json")));
                String cmd = baseCmd + " -pl " + moduleList + " -am" + (skipFrontend ? " -DskipFrontend=true" : "");
                boolean hasTests = modulesWithIt.stream().anyMatch(m -> ProjectTestDetector
                    .hasMatchingFiles(mavenRoot.resolve(m), E2eSuiteDetector::isJvmIntegrationTestFile));
                out.add(new ProjectTestDetector.DetectedTestSuite("maven-failsafe", cmd, hasTests,
                    "检测到 Maven Failsafe 集成测试模块（" + moduleList + "）", mavenRoot));
                return;
            }
        }
        boolean hasItFiles =
            ProjectTestDetector.hasMatchingFiles(mavenRoot, E2eSuiteDetector::isJvmIntegrationTestFile);
        boolean hasFailsafePlugin =
            ProjectTestDetector.fileContains(mavenRoot.resolve("pom.xml"), "maven-failsafe-plugin");
        if (hasItFiles || hasFailsafePlugin) {
            out.add(new ProjectTestDetector.DetectedTestSuite("maven-failsafe", baseCmd, hasItFiles,
                hasItFiles ? "检测到 Maven Failsafe *IT 集成测试" : "检测到 maven-failsafe-plugin 配置，尚无 *IT 测试文件", mavenRoot));
        }
    }

    private static void detectGradleE2eSuites(Path root, Path dir, boolean windows,
        List<ProjectTestDetector.DetectedTestSuite> out) {
        Set<String> foundTasks = new LinkedHashSet<>();
        for (String name : List.of("build.gradle", "build.gradle.kts")) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                Matcher matcher = GRADLE_TASK_DECLARATION.matcher(Files.readString(file, StandardCharsets.UTF_8));
                while (matcher.find()) {
                    foundTasks.add(matcher.group(1));
                }
            } catch (IOException e) {
                LOG.debug("读取 Gradle 文件检测 E2E 任务失败 ({}): {}", file, e.getMessage());
            }
        }
        String scopePrefix = scopePrefix(root, dir);
        for (String task : GRADLE_E2E_TASKS) {
            if (foundTasks.contains(task)) {
                out.add(new ProjectTestDetector.DetectedTestSuite("gradle-e2e",
                    ProjectTestDetector.gradleTaskCommand(dir, task, windows), true,
                    scopePrefix + "检测到 Gradle " + task + " 任务", dir));
            }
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
                ? (windows ? ".venv\\Scripts\\pytest.exe" : ".venv/bin/pytest") : "pytest";
            out.add(new ProjectTestDetector.DetectedTestSuite("python-e2e", pytestBin + " -q " + rel, true,
                scopePrefix(root, dir) + "检测到 Python " + rel + "/ E2E 测试套件", dir));
        }
    }

    private static String scopePrefix(Path root, Path dir) {
        return dir.equals(root) ? "" : "在子项目 " + root.relativize(dir).toString().replace('\\', '/') + "/ 中";
    }

    private static boolean hasAnyFile(Path dir, List<String> names) {
        for (String name : names) {
            if (Files.isRegularFile(dir.resolve(name))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPlaywrightOrE2eTestFile(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".e2e.") || name.contains(".spec.")
            || (norm.contains("/e2e/") && ProjectTestDetector.isNodeTestFile(path));
    }

    private static boolean isCypressTestFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".cy.") || ProjectTestDetector.isNodeTestFile(path);
    }

    private static boolean isJvmIntegrationTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        String name = path.getFileName().toString();
        return norm.contains("/src/test/") && (name.endsWith("IT.java") || name.endsWith("ITCase.java")
            || (name.startsWith("IT") && name.endsWith(".java")) || name.endsWith("IT.kt"));
    }

    @SuppressWarnings("unchecked")
    static String readConfiguredCommand(Path root, String key) {
        for (Path candidate : List.of(root.resolve(".pilot/settings.local.json"),
            root.resolve(".pilot/settings.json"))) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            try {
                Map<String, Object> map =
                    Jsons.mapper().readValue(Files.readString(candidate, StandardCharsets.UTF_8), Map.class);
                String direct = nestedString(map, "verification", key);
                if (!direct.isBlank()) {
                    return direct;
                }
                String fallback = nestedString(map, "quality", key);
                if (!fallback.isBlank()) {
                    return fallback;
                }
            } catch (IOException | RuntimeException e) {
                LOG.debug("解析 {} 自定义 {} 失败: {}", candidate, key, e.getMessage());
            }
        }
        return "";
    }

    private static String nestedString(Map<?, ?> root, String section, String key) {
        if (root != null && root.get(section) instanceof Map<?, ?> nested) {
            Object val = nested.get(key);
            return val == null ? "" : String.valueOf(val).strip();
        }
        return "";
    }
}
