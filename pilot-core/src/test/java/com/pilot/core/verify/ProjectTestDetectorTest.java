package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectTestDetectorTest {
    @TempDir
    Path workspace;

    @Test
    void detectsPlaywrightCypressAndIntegrationScriptsCrossPlatform() throws IOException {
        Path frontend = Files.createDirectories(workspace.resolve("frontend"));
        Files.writeString(frontend.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(frontend.resolve("playwright.config.ts"), "export default {};\n");
        Files.writeString(frontend.resolve("package.json"), """
            {
              "scripts": {
                "test": "vitest run",
                "test:e2e": "playwright test",
                "test:integration": "vitest run --config vitest.int.config.ts",
                "test:smoke": "jest --testMatch='**/*.smoke.test.ts'"
              }
            }
            """);

        List<ProjectTestDetector.DetectedTestSuite> posix =
            ProjectTestDetector.detectE2eSuites(workspace, List.of("frontend/src/App.tsx"), false);
        assertTrue(
            posix.stream().anyMatch(s -> "playwright".equals(s.ecosystem()) && "pnpm run test:e2e".equals(s.command())),
            posix.toString());
        assertTrue(
            posix.stream().anyMatch(
                s -> "vitest-integration".equals(s.ecosystem()) && "pnpm run test:integration".equals(s.command())),
            posix.toString());
        assertTrue(
            posix.stream()
                .anyMatch(s -> "jest-integration".equals(s.ecosystem()) && "pnpm run test:smoke".equals(s.command())),
            posix.toString());

        List<ProjectTestDetector.DetectedTestSuite> win =
            ProjectTestDetector.detectE2eSuites(workspace, List.of("frontend/src/App.tsx"), true);
        assertTrue(
            win.stream()
                .anyMatch(s -> "playwright".equals(s.ecosystem()) && "pnpm.cmd run test:e2e".equals(s.command())),
            win.toString());
    }

    @Test
    void detectsPlaywrightAndCypressConfigWithoutScripts() throws IOException {
        Path pw = Files.createDirectories(workspace.resolve("web-pw"));
        Files.writeString(pw.resolve("playwright.config.mjs"), "export default {};\n");
        Files.createDirectories(pw.resolve("e2e"));
        Files.writeString(pw.resolve("e2e/home.spec.ts"), "test('home', async () => {});\n");

        Path cy = Files.createDirectories(workspace.resolve("web-cy"));
        Files.writeString(cy.resolve("cypress.config.ts"), "export default {};\n");
        Files.createDirectories(cy.resolve("cypress/e2e"));
        Files.writeString(cy.resolve("cypress/e2e/login.cy.ts"), "describe('login', () => {});\n");

        List<ProjectTestDetector.DetectedTestSuite> posix =
            ProjectTestDetector.detectE2eSuites(workspace, List.of(), false);
        assertTrue(posix.stream().anyMatch(s -> "playwright".equals(s.ecosystem())
            && "npx playwright test".equals(s.command()) && s.hasExistingTests()), posix.toString());
        assertTrue(
            posix.stream().anyMatch(
                s -> "cypress".equals(s.ecosystem()) && "npx cypress run".equals(s.command()) && s.hasExistingTests()),
            posix.toString());

        List<ProjectTestDetector.DetectedTestSuite> win =
            ProjectTestDetector.detectE2eSuites(workspace, List.of(), true);
        assertTrue(win.stream().anyMatch(s -> "npx.cmd playwright test".equals(s.command())), win.toString());
        assertTrue(win.stream().anyMatch(s -> "npx.cmd cypress run".equals(s.command())), win.toString());
    }

    @Test
    void detectsMavenFailsafeGradleAndPythonE2eSuites() throws IOException {
        Path mavenRoot = Files.createDirectories(workspace.resolve("jvm-app"));
        Files.writeString(mavenRoot.resolve("pom.xml"), "<project><artifactId>root</artifactId></project>\n");
        Files.writeString(mavenRoot.resolve("mvnw"), "#!/bin/sh\n");
        Files.writeString(mavenRoot.resolve("mvnw.cmd"), "@echo off\n");
        Path apiMod = Files.createDirectories(mavenRoot.resolve("api"));
        Files.writeString(apiMod.resolve("pom.xml"), "<project><artifactId>api</artifactId></project>\n");
        Path itFile = apiMod.resolve("src/test/java/demo/OrderIT.java");
        Files.createDirectories(itFile.getParent());
        Files.writeString(itFile, "class OrderIT {}\n");

        List<ProjectTestDetector.DetectedTestSuite> mavenPosix = ProjectTestDetector.detectE2eSuites(mavenRoot,
            List.of("api/src/main/java/demo/OrderController.java"), false);
        assertTrue(mavenPosix.stream().anyMatch(s -> "maven-failsafe".equals(s.ecosystem())
            && "./mvnw verify -pl api -am".equals(s.command()) && s.hasExistingTests()), mavenPosix.toString());

        List<ProjectTestDetector.DetectedTestSuite> mavenWin = ProjectTestDetector.detectE2eSuites(mavenRoot,
            List.of("api/src/main/java/demo/OrderController.java"), true);
        assertTrue(mavenWin.stream().anyMatch(s -> "mvnw.cmd verify -pl api -am".equals(s.command())),
            mavenWin.toString());

        Path gradleRoot = Files.createDirectories(workspace.resolve("gradle-app"));
        Files.writeString(gradleRoot.resolve("gradlew"), "#!/bin/sh\n");
        Files.writeString(gradleRoot.resolve("build.gradle.kts"), """
            tasks.register<Test>("integrationTest") {}
            tasks.register<Test>("e2eTest") {}
            """);
        List<ProjectTestDetector.DetectedTestSuite> gradleSuites =
            ProjectTestDetector.detectE2eSuites(gradleRoot, List.of(), false);
        assertTrue(
            gradleSuites.stream()
                .anyMatch(s -> "gradle-e2e".equals(s.ecosystem()) && "./gradlew e2eTest".equals(s.command())),
            gradleSuites.toString());
        assertTrue(
            gradleSuites.stream()
                .anyMatch(s -> "gradle-e2e".equals(s.ecosystem()) && "./gradlew integrationTest".equals(s.command())),
            gradleSuites.toString());

        Path pyRoot = Files.createDirectories(workspace.resolve("py-app"));
        Files.createDirectories(pyRoot.resolve("tests/e2e"));
        Files.writeString(pyRoot.resolve("tests/e2e/test_flow.py"), "def test_ok(): assert True\n");
        List<ProjectTestDetector.DetectedTestSuite> pySuites =
            ProjectTestDetector.detectE2eSuites(pyRoot, List.of(), false);
        assertTrue(pySuites.stream().anyMatch(s -> "python-e2e".equals(s.ecosystem())
            && "pytest -q tests/e2e".equals(s.command()) && s.hasExistingTests()), pySuites.toString());
    }

    @Test
    void detectsPilotE2eSpecsAndCustomSettingsCommand() throws IOException {
        Files.createDirectories(workspace.resolve(".pilot/e2e"));
        Files.writeString(workspace.resolve(".pilot/e2e/smoke.json"), "{\"name\":\"smoke\",\"scenarios\":[]}\n");
        Files.writeString(workspace.resolve(".pilot/settings.json"), """
            {
              "verification": {
                "e2eCommand": "npm run e2e:ci"
              }
            }
            """);

        List<ProjectTestDetector.DetectedTestSuite> suites =
            ProjectTestDetector.detectE2eSuites(workspace, List.of(), false);
        assertEquals(2, suites.size(), suites.toString());
        assertEquals("e2e-custom", suites.get(0).ecosystem());
        assertEquals("npm run e2e:ci", suites.get(0).command());
        assertEquals("pilot-e2e", suites.get(1).ecosystem());
        assertEquals("run_e2e_spec", suites.get(1).command());
    }

    @Test
    void requiresLiveUiE2eDistinguishesUiAndApiRoutesFromCoreLogicAndDocs() {
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("frontend/src/pages/LoginPage.tsx")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("src\\components\\Button.css")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("web/src/App.vue")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("frontend/src/api/client.ts")));
        assertTrue(ProjectTestDetector
            .requiresLiveUiE2e(List.of("pilot-server/src/main/java/com/pilot/SessionController.java")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("server/routes/orders.ts")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("backend/api/endpoints.py")));
        assertTrue(ProjectTestDetector.requiresLiveUiE2e(List.of("index.html")));

        assertFalse(ProjectTestDetector.requiresLiveUiE2e(null));
        assertFalse(ProjectTestDetector.requiresLiveUiE2e(List.of()));
        assertFalse(ProjectTestDetector.requiresLiveUiE2e(List.of("README.md", "docs/report.html")));
        assertFalse(
            ProjectTestDetector.requiresLiveUiE2e(List.of("pilot-core/src/main/java/com/pilot/core/util/Texts.java")));
        assertFalse(ProjectTestDetector.requiresLiveUiE2e(List.of("frontend/src/components/Button.test.tsx")));
        assertFalse(ProjectTestDetector
            .requiresLiveUiE2e(List.of("pilot-server/src/test/java/com/pilot/SessionControllerTest.java")));
        assertFalse(ProjectTestDetector.requiresLiveUiE2e(List.of(".pilot/workflows/s1/e2e-report.md")));
    }

    @Test
    void scopesFrontendCssAndDocsChangesAwayFromFullRepoMavenTest() throws IOException {
        Files.writeString(workspace.resolve("pom.xml"), "<project><artifactId>root</artifactId></project>\n");
        Files.writeString(workspace.resolve("mvnw"), "#!/bin/sh\n");
        Path coreTest = workspace.resolve("pilot-core/src/test/java/DemoTest.java");
        Files.createDirectories(coreTest.getParent());
        Files.writeString(workspace.resolve("pilot-core/pom.xml"), "<project/>\n");
        Files.writeString(coreTest, "class DemoTest {}\n");
        Path fe = Files.createDirectories(workspace.resolve("pilot-web/frontend/src"));
        Files.writeString(workspace.resolve("pilot-web/pom.xml"), "<project/>\n");
        Files.writeString(workspace.resolve("pilot-web/frontend/package.json"),
            "{\"scripts\":{\"test:unit\":\"node --test\"}}");
        Files.writeString(fe.resolve("App.css"), ".box { display: flex; }\n");

        // 仅改前端 CSS：只跑前端单测，绝不触发 ./mvnw test
        var cssSuites = ProjectTestDetector.detectAll(workspace, List.of("pilot-web/frontend/src/App.css"), false);
        assertEquals(1, cssSuites.size(), cssSuites.toString());
        assertEquals("node", cssSuites.getFirst().ecosystem());
        assertEquals("npm run test:unit", cssSuites.getFirst().command());
        assertFalse(cssSuites.stream().anyMatch(s -> s.command().contains("mvnw")), cssSuites.toString());

        // 仅改根目录或资源目录的样式/脚本且无 package.json：不得退化为全仓 ./mvnw test
        var looseCss = ProjectTestDetector.detectAll(workspace, List.of("pilot-web/src/main/resources/app.css"), false);
        assertTrue(looseCss.stream().noneMatch(s -> "maven".equals(s.ecosystem())), looseCss.toString());

        // 仅改文档文件：不得退化为全仓 ./mvnw test
        var docOnly = ProjectTestDetector.detectAll(workspace, List.of("README.md"), false);
        assertTrue(docOnly.stream().noneMatch(s -> "maven".equals(s.ecosystem())), docOnly.toString());
    }
}
