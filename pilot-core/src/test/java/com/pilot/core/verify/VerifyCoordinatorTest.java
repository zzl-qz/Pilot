// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.ledger.RunLedger;

class VerifyCoordinatorTest {
    @TempDir
    Path workspace;

    @Test
    void parsesMultiModuleSurefireXmlAndAvoidsConsoleDoubleCounting() throws IOException {
        seedSubmoduleSurefireXml();
        VerifyCoordinator coordinator = VerifyCoordinator.createDefault();
        VerifyReport xmlReport = coordinator.parseOutput(workspace, null, "", 1);
        RunLedger ledger = new RunLedger();
        coordinator.recordReport(xmlReport, "rev-1", ledger);

        assertEquals("maven-surefire", xmlReport.adapterName());
        assertFalse(xmlReport.isPassed());
        assertEquals(1, xmlReport.passedCount());
        assertEquals(1, xmlReport.failedCount());
        assertFalse(ledger.hasFreshPassingVerification("rev-1"));

        String consoleLog = "[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0 -- in demo.ATest\n"
            + "[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0\n";
        VerifyReport consoleReport = new MavenSurefireAdapter().parseOutput(null, consoleLog, 0);
        assertTrue(consoleReport.isPassed());
        assertEquals(5, consoleReport.passedCount());
    }

    @Test
    void rejectsDtdAndCorruptCountsAndUnknownAdapter() throws IOException {
        Path reportsDir = workspace.resolve("target/surefire-reports");
        Files.createDirectories(reportsDir);
        Files.writeString(reportsDir.resolve("TEST-evil.xml"),
            "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><testsuite/>", StandardCharsets.UTF_8);
        Files.writeString(reportsDir.resolve("TEST-badnum.xml"),
            "<testsuite tests=\"-5\" failures=\"0\" errors=\"0\" skipped=\"0\"/>", StandardCharsets.UTF_8);

        VerifyReport report = new MavenSurefireAdapter().parseOutput(workspace, "", 0);
        assertFalse(report.isPassed());
        assertEquals(2, report.failedCount());
        assertThrows(IllegalArgumentException.class,
            () -> VerifyCoordinator.createDefault().parseOutput(workspace, "pytest", "", 0));
    }

    @Test
    void skippedOnlyRunsAndLaterFailingSummariesAreNotPassingTests() {
        var node = new NodeTestAdapter();
        assertFalse(node.parseOutput(workspace, "# pass 0\n# fail 0\n# skipped 6", 0).isPassed());
        assertFalse(node.parseOutput(workspace, "{\"numPassedTests\":0,\"numPendingTests\":2}", 0).isPassed());
        assertFalse(node.parseOutput(workspace, "# pass 1\n# fail 0\n# pass 3\n# fail 1", 0).isPassed());
        assertTrue(node.parseOutput(workspace, "# pass 1\n# fail 0\n# skipped 1", 0).isPassed());
        var maven = new MavenSurefireAdapter();
        assertFalse(maven.parseOutput(null, "Tests run: 2, Failures: 0, Errors: 0, Skipped: 2", 0).isPassed());
    }

    @Test
    void zeroCasesAreNotFailedAssertionsAndMixedFormatsCannotHideFailure() {
        String json = "{\"numPassedTests\":0,\"numFailedTests\":0}";
        for (String output : List.of("# pass 0\n# fail 0", json, "Tests run: 0, Failures: 0, Errors: 0, Skipped: 0",
            "0 passed, 6 skipped in 0.03s")) {
            String check = VerifyCoordinator.testCheck("npm test", 0, output);
            assertTrue(check.contains(" → NO_TESTS"), check);
        }
        String mixed = "# pass 0\n# fail 1\n{\"numPassedTests\":2,\"numFailedTests\":0}";
        assertTrue(VerifyCoordinator.testCheck("npm test", 0, mixed).contains(" → TEST_REPORT_FAILED"));
        assertTrue(VerifyCoordinator.testCheck("npm test", 0, "2 passed, 6 skipped in 0.03s").endsWith("exit 0"));
    }

    @Test
    void staleXmlCannotOverrideAnExplicitCurrentMavenFailure() throws IOException {
        Path report = Files.createDirectories(workspace.resolve("target/surefire-reports")).resolve("TEST-Old.xml");
        Files.writeString(report, "<testsuite tests='1' failures='0' errors='0' skipped='0'/>");
        var maven = new MavenSurefireAdapter();
        assertFalse(maven.parseOutput(workspace, "", 0).isPassed(), "没有运行归属的历史 XML 不能证明本次通过");
        assertFalse(maven.parseOutput(workspace, "Tests run: 1, Failures: 1, Errors: 0, Skipped: 0", 0).isPassed());
        assertFalse(maven.parseOutput(workspace, "Tests run: 0, Failures: 0, Errors: 0, Skipped: 0", 0).isPassed());
    }

    @Test
    void parsesIndentedTapFailuresAndFailsClosedOnZeroTestOutput() {
        NodeTestAdapter adapter = new NodeTestAdapter();
        VerifyReport indentedTap =
            adapter.parseOutput(workspace, "    not ok 1 - nested assertion\n# pass 3\n# fail 1\n# skipped 0\n", 1);
        assertFalse(indentedTap.isPassed());
        assertEquals("nested assertion", indentedTap.failures().getFirst().testName());

        VerifyReport emptyTap = adapter.parseOutput(workspace, "", 0);
        assertFalse(emptyTap.isPassed());

        VerifyReport jsonSuiteFail =
            adapter.parseOutput(workspace, "{\"numPassedTests\": 0, \"numFailedTests\": 0}", 1);
        assertFalse(jsonSuiteFail.isPassed());
        assertEquals(1, jsonSuiteFail.failedCount());
    }

    @Test
    void parsesWindowsCompilerPathsAndPlansIncrementalTests() throws IOException {
        VerifyReport compilerReport = new GenericCompilerAdapter().parseOutput(workspace,
            "E:\\Pilot\\src\\App.java:14: error: cannot find symbol\n", 1);
        assertFalse(compilerReport.isPassed());
        assertEquals("E:/Pilot/src/App.java", compilerReport.failures().getFirst().filePath());
        assertEquals(14, compilerReport.failures().getFirst().lineNumber());

        Path source = workspace.resolve("src/Calc.java");
        Path testFile = workspace.resolve("src/CalcTest.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "public class Calc { int add(int a, int b) { return a + b; } }\n");
        Files.writeString(testFile, "class CalcTest { void run() { new Calc().add(1, 2); } }\n");
        CodeIndex index = new CodeIndex(workspace);
        index.refreshWorkspace();

        List<String> planned =
            VerifyCoordinator.createDefault().planIncrementalTests(new CodeGraph(index), List.of("src/Calc.java"));
        assertEquals(List.of("src/CalcTest.java"), planned);
    }

    @Test
    void ignoresStaleSurefireXmlBeforeCommandStartAndParsesVitestJestMochaText() throws IOException {
        Path reportsDir = workspace.resolve("target/surefire-reports");
        Files.createDirectories(reportsDir);
        Path staleXml = reportsDir.resolve("TEST-demo.StaleTest.xml");
        Files.writeString(staleXml,
            "<testsuite name=\"demo.StaleTest\" tests=\"5\" failures=\"0\" errors=\"0\" skipped=\"0\"/>",
            StandardCharsets.UTF_8);
        Instant now = Instant.now();
        Files.setLastModifiedTime(staleXml, FileTime.from(now.minusSeconds(60)));

        MavenSurefireAdapter maven = new MavenSurefireAdapter();
        VerifyReport filteredOut =
            maven.parseOutput(workspace, "[INFO] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0\n", 1, now);
        assertFalse(filteredOut.isPassed());
        assertEquals(1, filteredOut.failedCount(), "陈旧 XML 不应覆盖本次控制台真实失败");

        NodeTestAdapter node = new NodeTestAdapter();
        VerifyReport vitestPass = node.parseOutput(workspace,
            "\u001B[32m Test Files  2 passed (2)\u001B[39m\n\u001B[32m      Tests  7 passed (7)\u001B[39m\n", 0);
        assertTrue(vitestPass.isPassed());
        assertEquals(7, vitestPass.passedCount());

        VerifyReport jestFail =
            node.parseOutput(workspace, "  ● Math › adds\nTests:       1 failed, 3 passed, 4 total\n", 1);
        assertFalse(jestFail.isPassed());
        assertEquals(3, jestFail.passedCount());
        assertEquals(1, jestFail.failedCount());
        assertEquals("Math › adds", jestFail.failures().getFirst().testName());

        VerifyReport mochaPass = node.parseOutput(workspace, "  4 passing (9ms)\n  1 pending\n", 0);
        assertTrue(mochaPass.isPassed());
        assertEquals(4, mochaPass.passedCount());
        assertEquals(1, mochaPass.skippedCount());
    }

    @Test
    void suggestsBoundedIncrementalTestsAndFailsOpenOnInvalidWorkspace() throws IOException {
        Path source = workspace.resolve("src/PricingService.java");
        Path directTest = workspace.resolve("src/PricingServiceTest.java");
        Path callerTest = workspace.resolve("src/CheckoutFlowTest.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "public class PricingService { int quotePrice() { return 42; } }\n");
        Files.writeString(directTest, "class PricingServiceTest { void check() { new PricingService(); } }\n");
        Files.writeString(callerTest,
            "class CheckoutFlowTest { void check() { new PricingService().quotePrice(); } }\n");

        VerifyCoordinator coordinator = VerifyCoordinator.createDefault();
        List<String> all = coordinator.suggestIncrementalTests(workspace, List.of("src/PricingService.java"), 6);
        assertEquals(List.of("src/CheckoutFlowTest.java", "src/PricingServiceTest.java"), all);
        assertEquals(1, coordinator.suggestIncrementalTests(workspace, List.of("src/PricingService.java"), 1).size());
        assertTrue(VerifyCoordinator.formatIncrementalTestHint(all).contains("src/PricingServiceTest.java"));
        assertEquals("", VerifyCoordinator.formatIncrementalTestHint(List.of()));

        assertTrue(coordinator.suggestIncrementalTests(null, List.of("src/PricingService.java"), 6).isEmpty());
        assertTrue(coordinator
            .suggestIncrementalTests(workspace.resolve("missing"), List.of("src/PricingService.java"), 6).isEmpty());
        assertTrue(coordinator.suggestIncrementalTests(workspace, List.of(), 6).isEmpty());
    }

    @Test
    void scopesDetectedAdaptersToModifiedLanguageWithoutSelectingMavenForFrontendCss() throws IOException {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Path fe = Files.createDirectories(workspace.resolve("pilot-web/frontend/src"));
        Files.writeString(workspace.resolve("pilot-web/frontend/package.json"),
            "{\"scripts\":{\"test\":\"node --test\"}}", StandardCharsets.UTF_8);
        Files.writeString(fe.resolve("layout.css"), ".main { margin: 0; }\n", StandardCharsets.UTF_8);

        VerifyCoordinator coordinator = VerifyCoordinator.createDefault();
        List<String> cssAdapters = coordinator.detectAdapters(workspace, List.of("pilot-web/frontend/src/layout.css"))
            .stream().map(VerifyAdapter::getAdapterName).toList();
        assertTrue(cssAdapters.contains("node-test"), cssAdapters.toString());
        assertFalse(cssAdapters.contains("maven-surefire"), cssAdapters.toString());

        List<String> javaAdapters = coordinator.detectAdapters(workspace, List.of("src/main/java/App.java")).stream()
            .map(VerifyAdapter::getAdapterName).toList();
        assertTrue(javaAdapters.contains("maven-surefire"), javaAdapters.toString());
    }

    @Test
    void testCheckInterceptsJestVitestMochaZeroExitFailuresAndScansNestedSurefireXml() throws IOException {
        // 1. Jest / Vitest / Mocha 退出码 0 但文本含 failed -> TEST_REPORT_FAILED
        assertTrue(VerifyCoordinator.testCheck("npx jest", 0, "Tests: 1 failed, 2 passed, 3 total")
            .contains(" → TEST_REPORT_FAILED"));
        assertTrue(VerifyCoordinator.testCheck("npx vitest run", 0, " Tests  1 failed | 4 passed (5)")
            .contains(" → TEST_REPORT_FAILED"));
        assertTrue(VerifyCoordinator.testCheck("npx mocha", 0, "  2 passing\n  1 failing\n")
            .contains(" → TEST_REPORT_FAILED"));
        assertTrue(VerifyCoordinator.testCheck("npx vitest run", 0, " Tests  4 passed (4)").endsWith("exit 0"));

        // 2. 二级嵌套 Maven 模块 Surefire XML 递归发现
        Files.writeString(workspace.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Path nestedReports = Files.createDirectories(workspace.resolve("services/billing/target/surefire-reports"));
        Files.writeString(nestedReports.resolve("TEST-billing.BillTest.xml"),
            "<testsuite name=\"billing.BillTest\" tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">"
                + "<testcase classname=\"billing.BillTest\" name=\"charge\"><failure message=\"boom\"/></testcase>"
                + "</testsuite>",
            StandardCharsets.UTF_8);
        VerifyReport nested = new MavenSurefireAdapter().parseOutput(workspace, "", 1, Instant.now().minusSeconds(1));
        assertFalse(nested.isPassed());
        assertEquals(1, nested.failedCount());
    }

    @Test
    void recommendsTargetedCommandsAcrossEcosystemsAndMatchesDomainCheckScripts() throws IOException {
        VerifyCoordinator coordinator = VerifyCoordinator.createDefault();
        // 1. Node 定向脚本优先（改动 mail 相关文件优先推荐 pnpm run check:mail）
        Path web = Files.createDirectories(workspace.resolve("apps/crm"));
        Files.writeString(web.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(web.resolve("package.json"), """
            {
              "name": "crm",
              "scripts": {
                "test": "jest --runInBand",
                "check:mail": "node scripts/check-mail.cjs",
                "check:types": "tsc --noEmit"
              }
            }
            """);
        Files.createDirectories(web.resolve("scripts"));
        Files.writeString(web.resolve("scripts/check-mail.cjs"), "console.log('ok');\n");
        Files.createDirectories(web.resolve("src/mail"));
        Files.writeString(web.resolve("src/mail/sender.ts"), "export const send = () => true;\n");

        List<String> nodeRecs =
            coordinator.recommendTargetedCommands(workspace, List.of("apps/crm/src/mail/sender.ts"), false);
        assertTrue(nodeRecs.stream().anyMatch(c -> c.contains("pnpm run check:mail")), nodeRecs.toString());
        assertTrue(CodeGraph.isTestPath("apps/crm/scripts/check-mail.cjs"));
        assertTrue(CodeGraph.isTestPath("src/auth/login.test.cjs"));
        assertTrue(CodeGraph.isTestPath("tests/auth_test.py"));
        assertTrue(CodeGraph.isTestPath("src/test/java/OrderIT.java"));
        assertTrue(CodeGraph.isTestPath("src/test/kotlin/OrderTest.kt"));

        // 2. Maven / Gradle / Vitest / Jest / Cargo / Pytest / Go 单文件精准命令翻译
        Path mvnWs = Files.createDirectories(workspace.resolve("mvn-app"));
        Files.writeString(mvnWs.resolve("pom.xml"), "<project/>");
        Files.createDirectories(mvnWs.resolve("core/src/test/java/demo"));
        Files.writeString(mvnWs.resolve("core/pom.xml"), "<project/>");
        Files.writeString(mvnWs.resolve("core/src/test/java/demo/FooTest.java"), "class FooTest {}");
        assertEquals("mvn -pl core -Dtest=FooTest test",
            VerifyCoordinator.buildTargetedCommandForTestFile(mvnWs, "core/src/test/java/demo/FooTest.java", false));

        Path gradleWs = Files.createDirectories(workspace.resolve("gradle-app"));
        Files.writeString(gradleWs.resolve("settings.gradle.kts"), "include(\":app\")");
        Files.createDirectories(gradleWs.resolve("app/src/test/kotlin"));
        Files.writeString(gradleWs.resolve("app/build.gradle.kts"), "");
        Files.writeString(gradleWs.resolve("app/src/test/kotlin/BarTest.kt"), "class BarTest");
        assertEquals("gradle :app:test --tests BarTest",
            VerifyCoordinator.buildTargetedCommandForTestFile(gradleWs, "app/src/test/kotlin/BarTest.kt", false));

        Path vitestWs = Files.createDirectories(workspace.resolve("vitest-app"));
        Files.writeString(vitestWs.resolve("package.json"), "{\"devDependencies\":{\"vitest\":\"^2.0.0\"}}");
        Files.createDirectories(vitestWs.resolve("src"));
        Files.writeString(vitestWs.resolve("src/app.test.ts"), "");
        assertEquals("npx vitest run src/app.test.ts",
            VerifyCoordinator.buildTargetedCommandForTestFile(vitestWs, "src/app.test.ts", false));

        Path cargoWs = Files.createDirectories(workspace.resolve("cargo-app"));
        Files.writeString(cargoWs.resolve("Cargo.toml"), "[workspace]\nmembers=[\"crates/core\"]\n");
        Files.createDirectories(cargoWs.resolve("crates/core/tests"));
        Files.writeString(cargoWs.resolve("crates/core/Cargo.toml"), "[package]\nname = \"pilot_core\"\n");
        Files.writeString(cargoWs.resolve("crates/core/tests/smoke.rs"), "");
        assertEquals("cargo test -p pilot_core --test smoke",
            VerifyCoordinator.buildTargetedCommandForTestFile(cargoWs, "crates/core/tests/smoke.rs", false));

        Path pyWs = Files.createDirectories(workspace.resolve("py-app"));
        Files.writeString(pyWs.resolve("pyproject.toml"), "[project]\nname='x'\n");
        Files.createDirectories(pyWs.resolve("tests"));
        Files.writeString(pyWs.resolve("tests/test_auth.py"), "");
        assertEquals("pytest -q tests/test_auth.py",
            VerifyCoordinator.buildTargetedCommandForTestFile(pyWs, "tests/test_auth.py", false));

        Path goWs = Files.createDirectories(workspace.resolve("go-app"));
        Files.writeString(goWs.resolve("go.mod"), "module example.com/app\n");
        Files.createDirectories(goWs.resolve("pkg/auth"));
        Files.writeString(goWs.resolve("pkg/auth/login_test.go"), "");
        assertEquals("go test ./pkg/auth",
            VerifyCoordinator.buildTargetedCommandForTestFile(goWs, "pkg/auth/login_test.go", false));
    }

    private void seedSubmoduleSurefireXml() throws IOException {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Path reportsDir = workspace.resolve("module-a/target/surefire-reports");
        Files.createDirectories(reportsDir);
        Files.writeString(reportsDir.resolve("TEST-demo.SampleTest.xml"),
            "<testsuite name=\"demo.SampleTest\" tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">"
                + "<testcase classname=\"demo.SampleTest\" name=\"passes\"/>"
                + "<testcase classname=\"demo.SampleTest\" name=\"fails\">"
                + "<failure message=\"expected 2 but was 1\"/></testcase></testsuite>",
            StandardCharsets.UTF_8);
    }
}
