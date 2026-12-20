package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerificationFailureExtractorTest {

    @Test
    void extractsCompilerAndTypeScriptDiagnosticsWithStableSignature() {
        String output =
            """
                src/AuthService.java:42:10: error: cannot find symbol variable token
                pilot-web/frontend/src/api.ts(18,5): error TS2345: Argument of type 'number' is not assignable to parameter of type 'string'.
                """;
        VerificationFailureExtractor.FailureDigest first =
            VerificationFailureExtractor.extract(null, "mvn test → exit 1", output);
        VerificationFailureExtractor.FailureDigest second =
            VerificationFailureExtractor.extract(null, "mvn test → exit 1", output);

        assertTrue(first.hasDetails());
        assertEquals(2, first.failures().size());
        assertEquals(first.signature(), second.signature(), "相同失败应产生一致签名以便停滞检测");
        assertTrue(first.formatted().contains("src/AuthService.java:42"));
        assertTrue(first.formatted().contains("pilot-web/frontend/src/api.ts:18"));
        assertTrue(first.formatted().contains("Argument of type 'number'"));
    }

    @Test
    void extractsPytestAndGoTestFailuresAndIgnoresPassingChecks() {
        VerificationFailureExtractor.FailureDigest passed =
            VerificationFailureExtractor.extract(null, "pytest -q → exit 0", "3 passed");
        assertFalse(passed.hasDetails());

        VerificationFailureExtractor.FailureDigest pytest = VerificationFailureExtractor.extract(null,
            "pytest -q → exit 1", "FAILED tests/test_auth.py::test_login - AssertionError: expected 200\n");
        assertTrue(pytest.hasDetails());
        assertTrue(pytest.formatted().contains("tests/test_auth.py::test_login"));

        VerificationFailureExtractor.FailureDigest goTest = VerificationFailureExtractor.extract(null,
            "go test ./... → exit 1", "--- FAIL: TestTokenRefresh (0.02s)\n");
        assertTrue(goTest.hasDetails());
        assertTrue(goTest.formatted().contains("TestTokenRefresh"));
        assertNotEquals(pytest.signature(), goTest.signature());
    }

    @Test
    void normalizesLineShiftDurationsIdsAndFlagsTimeoutAndNarrowRerun() {
        String runA =
            "[ERROR] com.pilot.server.agent.AgentRunServiceTest.autoReconnects  Time elapsed: 35.03 s  <<< FAILURE!\r\n"
                + "[ERROR]   expected: <FAILED> but was: <null> 已发事件：[RunFailed@1a2b3c, 2026-12-14T10:00:00Z]\r\n"
                + "src\\AuthService.java:42:10: error: run_123e4567-e89b-12d3-a456-426614174000 mismatch";
        String runB =
            "[ERROR] com.pilot.server.agent.AgentRunServiceTest.autoReconnects  Time elapsed: 48.91 s  <<< FAILURE!\n"
                + "[ERROR]   expected: <FAILED> but was: <null> 已发事件：[OtherEvent@deadbeef]\n"
                + "src/AuthService.java:77:10: error: run_999e4567-e89b-12d3-a456-426614174999 mismatch";

        VerificationFailureExtractor.FailureDigest a =
            VerificationFailureExtractor.extract(null, "sh mvnw -Dtest=AgentRunServiceTest test → exit 1", runA);
        VerificationFailureExtractor.FailureDigest b =
            VerificationFailureExtractor.extract(null, "sh mvnw -Dtest=AgentRunServiceTest test → exit 1", runB);

        assertEquals(a.signature(), b.signature(), "行号漂移、耗时差异、随机 ID 与事件转储不应破坏同一错误签名");
        assertTrue(a.formatted().contains("超时/空等信号"), a.formatted());
        assertTrue(a.formatted().contains("-Dtest=AgentRunServiceTest#autoReconnects"), a.formatted());

        VerificationFailureExtractor.FailureDigest pytestNarrow = VerificationFailureExtractor.extract(null,
            "pytest -q tests/test_auth.py → exit 1", "FAILED tests/test_auth.py::test_login - AssertionError: 500\n");
        assertTrue(pytestNarrow.formatted().contains("pytest tests/test_auth.py::test_login"),
            pytestNarrow.formatted());
    }

    @Test
    void extractsSurefireFailureLinesWithoutSwallowingFirstFailureOrMavenBoilerplate() {
        String quietOutput =
            """
                [ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.363 s <<< FAILURE! -- in com.pilot.core.model.ProviderSwitchReplayTest
                [ERROR] com.pilot.core.model.ProviderSwitchReplayTest.switchesProtocolsAndCredentialsThenResumesAfterPersistenceAndCompaction -- Time elapsed: 0.299 s <<< FAILURE!
                org.opentest4j.AssertionFailedError: private-final ==> expected: <true> but was: <false>
                [ERROR] Failures:\s
                [ERROR]   ProviderSwitchReplayTest.switchesProtocolsAndCredentialsThenResumesAfterPersistenceAndCompaction:113->assertPrivateData:182 private-final ==> expected: <true> but was: <false>
                [ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test (default-test) on project pilot-core: There are test failures.
                [ERROR]\s
                [ERROR] See /Users/smt/Desktop/pilot/pilot-core/target/surefire-reports for the individual test results.
                [ERROR] See dump files (if any exist) [date].dump, [date]-jvmRun[N].dump and [date].dumpstream.
                [ERROR] To see the full stack trace of the errors, re-run Maven with the -e switch.
                [ERROR] Re-run Maven using the -X switch to enable full debug logging.
                """;
        String fullOutput = quietOutput + "\n[ERROR] BUILD FAILURE\n[ERROR] Total time:  2.345 s\n";

        VerificationFailureExtractor.FailureDigest quiet =
            VerificationFailureExtractor.extract(null, "mvnw -o -q -pl pilot-core test → exit 1", quietOutput);
        VerificationFailureExtractor.FailureDigest full =
            VerificationFailureExtractor.extract(null, "mvnw -o -pl pilot-core test → exit 1", fullOutput);

        assertTrue(quiet.hasDetails());
        assertTrue(
            quiet.failures().getFirst().formatSummary().contains(
                "ProviderSwitchReplayTest.switchesProtocolsAndCredentialsThenResumesAfterPersistenceAndCompaction"),
            quiet.formatted());
        assertTrue(quiet.failures().getFirst().formatSummary().contains("private-final ==> expected: <true>"),
            quiet.formatted());
        assertFalse(quiet.formatted().contains("maven#See"), quiet.formatted());
        assertFalse(quiet.formatted().contains("maven#Re"), quiet.formatted());
        assertFalse(full.formatted().contains("maven#BUILD"), full.formatted());
        assertEquals(quiet.signature(), full.signature(), "-q 与非 -q 的 Maven 样板行差异不应改变同一失败签名");

        VerificationFailureExtractor.FailureDigest javac =
            VerificationFailureExtractor.extract(null, "mvnw -o -pl pilot-core test → exit 1",
                "[ERROR] COMPILATION ERROR :\n[ERROR] /repo/src/Foo.java:[42,10] cannot find symbol\n");
        assertTrue(javac.hasDetails());
        assertTrue(javac.formatted().contains("(/repo/src/Foo.java:42): cannot find symbol"), javac.formatted());
        assertFalse(javac.formatted().contains("maven#COMPILATION"), javac.formatted());
    }

    @Test
    void nonMavenFailuresNeverLeakStaleSurefireXmlReportsFromMonorepo(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Path reports = Files.createDirectories(workspace.resolve("pilot-core/target/surefire-reports"));
        Files.writeString(reports.resolve("TEST-com.pilot.core.tool.command.CommandPtyTest.xml"), """
            <testsuite name="com.pilot.core.tool.command.CommandPtyTest" tests="1" failures="1" errors="0" skipped="0">
              <testcase classname="com.pilot.core.tool.command.CommandPtyTest" name="ptyTimeout">
                <failure message="OSError: out of pty devices">stack</failure>
              </testcase>
            </testsuite>
            """);

        String viteOutput =
            "error during build:\n[vite:build-import-analysis] Failed to parse source for import analysis";
        VerificationFailureExtractor.FailureDigest nodeFail = VerificationFailureExtractor.extract(workspace,
            "node scripts/user-message-time-smoke.mjs 2>&1 → exit 1", viteOutput);
        assertFalse(nodeFail.formatted().contains("out of pty devices"),
            "Node/Vite 脚本失败绝不能串读仓库里遗留的 Surefire XML 报错: " + nodeFail.formatted());
        assertFalse(nodeFail.formatted().contains("CommandPtyTest"), nodeFail.formatted());

        VerificationFailureExtractor.FailureDigest untaggedFail =
            VerificationFailureExtractor.extractForExitCode(workspace, viteOutput, 1);
        assertFalse(untaggedFail.formatted().contains("out of pty devices"),
            "无命令摘要的非 Maven 输出也不应扫描 Surefire XML: " + untaggedFail.formatted());

        // 真正的 Maven 命令仍能读取新鲜 Surefire XML；若 XML 早于本次命令启动则忽略
        VerificationFailureExtractor.FailureDigest freshMaven = VerificationFailureExtractor.extract(workspace,
            "mvnw -pl pilot-core test → exit 1", "[INFO] Running tests...", Instant.now().minusSeconds(5));
        assertTrue(freshMaven.formatted().contains("out of pty devices"), freshMaven.formatted());

        VerificationFailureExtractor.FailureDigest staleMaven = VerificationFailureExtractor.extract(workspace,
            "mvnw -pl pilot-core test → exit 1", "[INFO] Running tests...", Instant.now().plusSeconds(30));
        assertFalse(staleMaven.formatted().contains("out of pty devices"), staleMaven.formatted());
    }

    @Test
    void classifiesMissingExecutableErrorsAsEnvironmentDependencyAcrossPlatforms() {
        var macSeatbeltEnoent = VerificationFailureExtractor.classify("uv run pytest → exit 71",
            "sandbox-exec: execvp() of 'uv' failed: No such file or directory");
        assertEquals(TestFailureClassifier.Category.ENVIRONMENT_OR_DEPENDENCY, macSeatbeltEnoent.category());
        assertTrue(macSeatbeltEnoent.guidance().contains(".venv"), macSeatbeltEnoent.guidance());

        var posixExit127 = VerificationFailureExtractor.classify("pytest → exit 127", "/bin/sh: pytest: not found");
        assertEquals(TestFailureClassifier.Category.ENVIRONMENT_OR_DEPENDENCY, posixExit127.category());

        var winCmd = VerificationFailureExtractor.classify("uv run pytest → exit 1",
            "'uv' is not recognized as an internal or external command");
        assertEquals(TestFailureClassifier.Category.ENVIRONMENT_OR_DEPENDENCY, winCmd.category());

        var winPwsh = VerificationFailureExtractor.classify("uv run pytest → exit 1",
            "uv : The term 'uv' is not recognized as the name of a cmdlet, function, script file");
        assertEquals(TestFailureClassifier.Category.ENVIRONMENT_OR_DEPENDENCY, winPwsh.category());
    }

    @Test
    void labelsTaggedErrorsWithActualToolchainInsteadOfHardcodedMaven() {
        String pnpmOutput = """
            [WARN] Issue while reading "/Users/smt/.npmrc". EPERM: operation not permitted
            [ERROR] Command failed with exit code 255: pnpm install
            """;
        VerificationFailureExtractor.FailureDigest pnpm =
            VerificationFailureExtractor.extract(null, "pnpm exec biome check src/App.tsx → exit 1", pnpmOutput);
        assertTrue(pnpm.hasDetails());
        assertFalse(pnpm.formatted().contains("maven#"), "非 Maven 命令绝不能硬编码 maven# 标签: " + pnpm.formatted());
        assertTrue(pnpm.formatted().contains("pnpm: Command failed with exit code 255: pnpm install"),
            pnpm.formatted());

        // 无命令摘要时按输出特征识别 pnpm 而非 maven
        VerificationFailureExtractor.FailureDigest pnpmNoSummary =
            VerificationFailureExtractor.extractForExitCode(null, pnpmOutput, 1);
        assertFalse(pnpmNoSummary.formatted().contains("maven#"), pnpmNoSummary.formatted());
        assertTrue(pnpmNoSummary.formatted().contains("pnpm:"), pnpmNoSummary.formatted());

        VerificationFailureExtractor.FailureDigest rust = VerificationFailureExtractor.extract(null,
            "cargo test → exit 101", "[ERROR] workspace metadata mismatch\n");
        assertFalse(rust.formatted().contains("maven#"), rust.formatted());
        assertTrue(rust.formatted().contains("cargo: workspace metadata mismatch"), rust.formatted());

        VerificationFailureExtractor.FailureDigest generic =
            VerificationFailureExtractor.extract(null, "custom-tool --check → exit 2", "[ERROR] invalid config\n");
        assertFalse(generic.formatted().contains("maven#"), generic.formatted());
        assertTrue(generic.formatted().contains("command: invalid config"), generic.formatted());
    }

    @Test
    void doesNotEmitSpuriousTimeoutSignalForSynchronousAssertionWithSleepInflatedElapsedTime() {
        String sleepInflatedAssertion =
            """
                [ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 910.8 s <<< FAILURE! -- in com.srm.AuthFilterTest
                [ERROR] com.srm.AuthFilterTest.rejectsInvalidToken -- Time elapsed: 910.8 s <<< FAILURE!
                org.opentest4j.AssertionFailedError: expected: <401> but was: <200>
                [ERROR] Failures:
                [ERROR]   AuthFilterTest.rejectsInvalidToken:48 expected: <401> but was: <200>
                """;
        VerificationFailureExtractor.FailureDigest syncAssertion = VerificationFailureExtractor.extract(null,
            "mvnw -Dtest=AuthFilterTest test → exit 1", sleepInflatedAssertion);
        assertTrue(syncAssertion.hasDetails());
        assertFalse(syncAssertion.formatted().contains("超时/空等信号"),
            "同步 AssertionFailedError 不应因休眠拉长墙钟耗时而误报超时/空等信号：\n" + syncAssertion.formatted());

        String sleepInflatedNpe = """
            [ERROR] com.srm.OrderServiceTest.createsOrder -- Time elapsed: 320.5 s <<< ERROR!
            java.lang.NullPointerException: Cannot invoke "User.id()" because "user" is null
            """;
        VerificationFailureExtractor.FailureDigest syncNpe =
            VerificationFailureExtractor.extract(null, "mvnw -Dtest=OrderServiceTest test → exit 1", sleepInflatedNpe);
        assertFalse(syncNpe.formatted().contains("超时/空等信号"),
            "同步 NullPointerException 不应误报超时/空等信号：\n" + syncNpe.formatted());

        // 真实超时异常（即使嵌套在断言/Awaitility 中）必须继续触发超时/空等信号
        String realTimeout = """
            [ERROR] com.srm.AsyncQueueTest.drainsEvents -- Time elapsed: 10.2 s <<< ERROR!
            java.util.concurrent.TimeoutException: timed out waiting for event
            """;
        VerificationFailureExtractor.FailureDigest timeoutDigest =
            VerificationFailureExtractor.extract(null, "mvnw -Dtest=AsyncQueueTest test → exit 1", realTimeout);
        assertTrue(timeoutDigest.formatted().contains("超时/空等信号"),
            "真实 TimeoutException 必须触发超时/空等信号：\n" + timeoutDigest.formatted());

        String awaitilityTimeout =
            """
                [ERROR] com.srm.AsyncQueueTest.eventuallyConsistent -- Time elapsed: 12.1 s <<< FAILURE!
                org.awaitility.core.ConditionTimeoutException: Assertion condition defined as a lambda expression expected: <true> but was: <false> within 10 seconds.
                """;
        VerificationFailureExtractor.FailureDigest awaitilityDigest =
            VerificationFailureExtractor.extract(null, "mvnw -Dtest=AsyncQueueTest test → exit 1", awaitilityTimeout);
        assertTrue(awaitilityDigest.formatted().contains("超时/空等信号"),
            "真实 Awaitility ConditionTimeoutException 必须触发超时/空等信号：\n" + awaitilityDigest.formatted());
    }

    @Test
    void emitsActionableHintForSigkillAndHeapOomFailures() {
        String expectedHint =
            "进程被系统 SIGKILL/OOM 终止（常见于内存溢出或将大型 DOM/循环引用对象直接传入断言序列化），请先定位导致内存暴涨的用例或断言写法（如避免对大型对象直接 assert.equal），切勿盲目重复执行。";

        // 1. exitCode=137 且 stdout/stderr 为空
        VerificationFailureExtractor.FailureDigest emptyExit137 =
            VerificationFailureExtractor.extract(null, "node --test test/dom.test.mjs → exit 137", "");
        assertTrue(emptyExit137.hasDetails());
        assertTrue(emptyExit137.formatted().contains(expectedHint), emptyExit137.formatted());

        // 2. exitCode=-9 且输出为空
        VerificationFailureExtractor.FailureDigest negativeNine =
            VerificationFailureExtractor.extractForExitCode(null, "", -9);
        assertTrue(negativeNine.hasDetails());
        assertTrue(negativeNine.formatted().contains(expectedHint), negativeNine.formatted());

        // 3. 输出包含 Killed: 9
        VerificationFailureExtractor.FailureDigest killedNine =
            VerificationFailureExtractor.extract(null, "node --test test/dom.test.mjs → exit 1", "Killed: 9\n");
        assertTrue(killedNine.hasDetails());
        assertTrue(killedNine.formatted().contains("Killed: 9"), killedNine.formatted());
        assertTrue(killedNine.formatted().contains(expectedHint), killedNine.formatted());

        // 4. 输出包含独立 SIGKILL 信号
        VerificationFailureExtractor.FailureDigest sigkillSignal = VerificationFailureExtractor.extract(null,
            "vitest run → exit 1", "Worker exited unexpectedly with signal SIGKILL\n");
        assertTrue(sigkillSignal.formatted().contains(expectedHint), sigkillSignal.formatted());

        // 5. V8 / Node JavaScript heap out of memory（常以 exit 134 退出）
        VerificationFailureExtractor.FailureDigest jsHeapOom =
            VerificationFailureExtractor.extract(null, "node --test test/dom.test.mjs → exit 134",
                "FATAL ERROR: Reached heap limit Allocation failed - JavaScript heap out of memory\n");
        assertTrue(jsHeapOom.hasDetails());
        assertTrue(jsHeapOom.formatted().contains(expectedHint), jsHeapOom.formatted());

        // 6. 普通断言失败（即使测试名含 Sigkill 驼峰子串）绝不误报 SIGKILL/OOM
        VerificationFailureExtractor.FailureDigest normalFail =
            VerificationFailureExtractor.extract(null, "mvnw -Dtest=SelfProtectionTest test → exit 1",
                "[ERROR] SelfProtectionTest.rejectsSigkillCommand:42 expected: <true> but was: <false>\n");
        assertFalse(normalFail.formatted().contains("SIGKILL/OOM"),
            "普通断言失败不应误报 SIGKILL/OOM：\n" + normalFail.formatted());
    }
}
