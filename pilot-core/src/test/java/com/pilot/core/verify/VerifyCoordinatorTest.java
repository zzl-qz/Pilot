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
