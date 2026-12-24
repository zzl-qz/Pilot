package com.pilot.core.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Node / 前端生态 E2E 套件探测器：识别 package.json 中的 Playwright、Cypress 及集成/冒烟脚本与独立配置文件
 */
final class E2eNodeSuiteDetector {

    private static final List<String> PLAYWRIGHT_CONFIGS = List.of(
            "playwright.config.ts", "playwright.config.js", "playwright.config.mjs", "playwright.config.cjs"); // Playwright 配置文件名
    private static final List<String> CYPRESS_CONFIGS = List.of(
            "cypress.config.ts", "cypress.config.js", "cypress.config.mjs", "cypress.config.cjs", "cypress.json"); // Cypress 配置文件名
    private static final List<String> NODE_E2E_SCRIPTS = List.of(
            "test:e2e", "e2e", "e2e:test", "test:playwright"); // 主 E2E 脚本候选名
    private static final List<String> NODE_CYPRESS_SCRIPTS = List.of(
            "cypress:run", "test:cypress"); // Cypress 专用脚本候选名
    private static final List<String> NODE_INTEGRATION_SCRIPTS = List.of(
            "test:integration", "test:smoke", "integration", "smoke"); // 集成与冒烟脚本候选名

    private E2eNodeSuiteDetector() {
    }

    static boolean hasNodeE2eConfig(Path dir) {
        return hasAnyFile(dir, PLAYWRIGHT_CONFIGS) || hasAnyFile(dir, CYPRESS_CONFIGS);
    }

    static void detect(Path root, Path dir, boolean windows, List<ProjectTestDetector.DetectedTestSuite> out) {
        Path packageJson = dir.resolve("package.json");
        boolean hasPlaywrightConfig = hasAnyFile(dir, PLAYWRIGHT_CONFIGS);
        boolean hasCypressConfig = hasAnyFile(dir, CYPRESS_CONFIGS);
        String runner = ProjectTestDetector.detectNodePackageManager(dir, windows);
        String scopePrefix = E2eSuiteDetector.scopePrefix(root, dir);

        // 优先匹配 package.json 声明的 E2E、Cypress 与集成/冒烟脚本
        ScriptMatches matches = detectPackageScripts(packageJson, dir, runner, scopePrefix, hasPlaywrightConfig, out);

        // 未配置脚本但存在独立配置文件时回退为 npx 探测
        detectConfigOnlyNodeE2e(
                dir, windows, scopePrefix, hasPlaywrightConfig && !matches.playwright,
                hasCypressConfig && !matches.cypress, out);
    }

    private static class ScriptMatches {

        private final boolean playwright;
        private final boolean cypress;

        private ScriptMatches(boolean playwright, boolean cypress) {
            this.playwright = playwright;
            this.cypress = cypress;
        }
    }

    private static ScriptMatches detectPackageScripts(Path packageJson, Path dir, String runner, String scopePrefix,
                                                      boolean hasPlaywrightConfig,
                                                      List<ProjectTestDetector.DetectedTestSuite> out) {
        if (!Files.isRegularFile(packageJson)) return new ScriptMatches(false, false);
        String primaryEco = detectPrimaryNodeE2eScript(
                packageJson, dir, runner, scopePrefix, hasPlaywrightConfig, out);
        boolean playwrightMatched = "playwright".equals(primaryEco);
        boolean cypressMatched = "cypress".equals(primaryEco)
                || detectCypressScript(packageJson, dir, runner, scopePrefix, out);
        detectNodeIntegrationScripts(packageJson, dir, runner, scopePrefix, out);
        return new ScriptMatches(playwrightMatched, cypressMatched);
    }

    private static String detectPrimaryNodeE2eScript(Path packageJson, Path dir, String runner, String scopePrefix,
                                                     boolean hasPlaywrightConfig,
                                                     List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String scriptName : NODE_E2E_SCRIPTS) {
            String script = ProjectTestDetector.readPackageJsonScript(packageJson, scriptName);
            if (script.isBlank() || ProjectTestDetector.isPlaceholderNpmTest(script)) {
                continue;
            }
            String eco = classifyNodeE2eEcosystem(script, hasPlaywrightConfig);
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    eco, runner + " run " + scriptName, true,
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
            if (script.isBlank() || ProjectTestDetector.isPlaceholderNpmTest(script)) continue;
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    "cypress", runner + " run " + scriptName, true,
                    scopePrefix + "已识别 Cypress 脚本 scripts." + scriptName, dir));
            return true;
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
            String eco = lower.contains("vitest")
                    ? "vitest-integration"
                    : lower.contains("jest") ? "jest-integration" : "node-integration";
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    eco, runner + " run " + scriptName, true,
                    scopePrefix + "已识别集成/冒烟脚本 scripts." + scriptName + ": " + script, dir));
        }
    }

    private static void detectConfigOnlyNodeE2e(Path dir, boolean windows, String scopePrefix, boolean needPlaywright,
                                                boolean needCypress, List<ProjectTestDetector.DetectedTestSuite> out) {
        String npx = windows ? "npx.cmd" : "npx";
        if (needPlaywright) {
            boolean hasTests = ProjectTestDetector.hasMatchingFiles(dir, E2eNodeSuiteDetector::isPlaywrightOrE2eTestFile);
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    "playwright", npx + " playwright test", hasTests,
                    scopePrefix + (hasTests ? "检测到 Playwright 配置与 E2E 用例" : "检测到 Playwright 配置文件，尚无 E2E 测试文件"),
                    dir));
        }
        if (!needCypress) return;
        boolean hasTests = Files.isDirectory(dir.resolve("cypress"))
                && ProjectTestDetector.hasMatchingFiles(dir.resolve("cypress"), E2eNodeSuiteDetector::isCypressTestFile);
        out.add(new ProjectTestDetector.DetectedTestSuite(
                "cypress", npx + " cypress run", hasTests,
                scopePrefix + (hasTests ? "检测到 Cypress 配置与 E2E 用例" : "检测到 Cypress 配置文件，尚无 E2E 测试文件"),
                dir));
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
}
