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

    /** 检查目录下是否存在 Playwright 或 Cypress 的独立配置文件 */
    static boolean hasNodeE2eConfig(Path dir) {
        return hasAnyFile(dir, PLAYWRIGHT_CONFIGS) || hasAnyFile(dir, CYPRESS_CONFIGS);
    }

    /** 扫描指定 Node 目录下的 E2E 与集成脚本，必要时回退到配置文件直跑命令 */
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

    /** 记录 package.json 脚本是否已经覆盖 Playwright/Cypress，避免后面配置文件兜底重复上报 */
    private static class ScriptMatches {

        private final boolean playwright; // 已通过 scripts 识别出 Playwright
        private final boolean cypress; // 已通过 scripts 识别出 Cypress

        private ScriptMatches(boolean playwright, boolean cypress) {
            this.playwright = playwright;
            this.cypress = cypress;
        }
    }

    /** 按主 E2E -> Cypress 专用 -> 集成/冒烟的顺序扫描 package.json 脚本 */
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

    /** 命中第一个有效的 E2E 主脚本（test:e2e/e2e 等）即登记并返回所属生态名 */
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

    /** 根据脚本命令内容和配置文件线索归类 E2E 生态，顺序上先识别专用框架再落回通用 node-e2e */
    private static String classifyNodeE2eEcosystem(String script, boolean hasPlaywrightConfig) {
        // 先判断明确的浏览器 E2E 框架，有 playwright.config 时也直接归为 playwright
        String lower = script.toLowerCase(Locale.ROOT);
        if (lower.contains("cypress")) {
            return "cypress";
        }
        if (lower.contains("playwright") || hasPlaywrightConfig) {
            return "playwright";
        }

        // 其次识别用 Vitest/Jest 跑的 E2E，其余归入通用 node-e2e
        if (lower.contains("vitest")) {
            return "vitest-e2e";
        }
        if (lower.contains("jest")) {
            return "jest-e2e";
        }
        return "node-e2e";
    }

    /** 检查 package.json 中是否单独配置了 cypress:run 或 test:cypress 脚本 */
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

    /** 扫描所有非占位的集成与冒烟脚本，按命令关键词细分为 vitest/jest/node-integration */
    private static void detectNodeIntegrationScripts(Path packageJson, Path dir, String runner, String scopePrefix,
                                                     List<ProjectTestDetector.DetectedTestSuite> out) {
        for (String scriptName : NODE_INTEGRATION_SCRIPTS) {
            // 跳过没写或只是 npm init 默认占位报错的空脚本
            String script = ProjectTestDetector.readPackageJsonScript(packageJson, scriptName);
            if (script.isBlank() || ProjectTestDetector.isPlaceholderNpmTest(script)) {
                continue;
            }

            // 按脚本里出现的测试器名字打标，方便外层区分套件类型
            String lower = script.toLowerCase(Locale.ROOT);
            String eco = lower.contains("vitest")
                    ? "vitest-integration"
                    : lower.contains("jest") ? "jest-integration" : "node-integration";
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    eco, runner + " run " + scriptName, true,
                    scopePrefix + "已识别集成/冒烟脚本 scripts." + scriptName + ": " + script, dir));
        }
    }

    /** 没写 npm 脚本但放了 Playwright/Cypress 配置文件时，补出 npx 直跑命令并顺手看有没有用例文件 */
    private static void detectConfigOnlyNodeE2e(Path dir, boolean windows, String scopePrefix, boolean needPlaywright,
                                                boolean needCypress, List<ProjectTestDetector.DetectedTestSuite> out) {
        String npx = windows ? "npx.cmd" : "npx";
        // 有 Playwright 配置且未被脚本覆盖时，检查是否存在 .e2e./.spec. 用例文件
        if (needPlaywright) {
            boolean hasTests = ProjectTestDetector.hasMatchingFiles(dir, E2eNodeSuiteDetector::isPlaywrightOrE2eTestFile);
            out.add(new ProjectTestDetector.DetectedTestSuite(
                    "playwright", npx + " playwright test", hasTests,
                    scopePrefix + (hasTests ? "检测到 Playwright 配置与 E2E 用例" : "检测到 Playwright 配置文件，尚无 E2E 测试文件"),
                    dir));
        }

        // 有 Cypress 配置且未被脚本覆盖时，只在 cypress/ 子目录里找用例文件
        if (!needCypress) return;
        boolean hasTests = Files.isDirectory(dir.resolve("cypress"))
                && ProjectTestDetector.hasMatchingFiles(dir.resolve("cypress"), E2eNodeSuiteDetector::isCypressTestFile);
        out.add(new ProjectTestDetector.DetectedTestSuite(
                "cypress", npx + " cypress run", hasTests,
                scopePrefix + (hasTests ? "检测到 Cypress 配置与 E2E 用例" : "检测到 Cypress 配置文件，尚无 E2E 测试文件"),
                dir));
    }

    /** 目录下只要存在候选文件名里的任意一个普通文件就返回 true */
    private static boolean hasAnyFile(Path dir, List<String> names) {
        for (String name : names) {
            if (Files.isRegularFile(dir.resolve(name))) {
                return true;
            }
        }
        return false;
    }

    /** 判断文件是否像 Playwright 或通用前端 E2E 用例（含 .e2e./.spec. 或位于 /e2e/ 目录） */
    private static boolean isPlaywrightOrE2eTestFile(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".e2e.") || name.contains(".spec.")
                || (norm.contains("/e2e/") && ProjectTestDetector.isNodeTestFile(path));
    }

    /** 判断文件是否为 Cypress 用例（带 .cy. 后缀或常规 Node 测试文件） */
    private static boolean isCypressTestFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".cy.") || ProjectTestDetector.isNodeTestFile(path);
    }
}
