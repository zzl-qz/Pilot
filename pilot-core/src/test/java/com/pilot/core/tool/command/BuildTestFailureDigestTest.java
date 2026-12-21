package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.json.JsonMapper;

class BuildTestFailureDigestTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path workspace;

    @Test
    void extractsMavenTestAndCompilerFailures() {
        String mavenOut =
            """
                [INFO] Scanning for projects...
                [INFO] Running com.example.AuthControllerTest
                [ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.42 s <<< FAILURE! -- in com.example.AuthControllerTest
                [ERROR] com.example.AuthControllerTest.loginReturns200 -- Time elapsed: 0.12 s <<< FAILURE!
                org.opentest4j.AssertionFailedError: expected: <200> but was: <401>
                    at com.example.AuthControllerTest.loginReturns200(AuthControllerTest.java:42)
                [INFO] Results:
                [ERROR] Failures:
                [ERROR]   AuthControllerTest.loginReturns200:42 expected: <200> but was: <401>
                [ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0
                [INFO] BUILD FAILURE
                """;
        String digest = BuildTestFailureDigest.format("./mvnw -q -pl backend test", 1, mavenOut);
        assertTrue(digest.contains("[失败摘要]"), digest);
        assertTrue(digest.contains("AuthControllerTest.loginReturns200:42 expected: <200> but was: <401>"), digest);
        assertTrue(digest.contains("Tests run: 3, Failures: 1, Errors: 0, Skipped: 0"), digest);

        String javacOut = """
            [ERROR] COMPILATION ERROR :
            [ERROR] /repo/src/main/java/com/example/App.java:[18,22] cannot find symbol
              symbol:   method missingHelper()
              location: class com.example.App
            """;
        String compileDigest = BuildTestFailureDigest.format("mvn test-compile", 1, javacOut);
        assertTrue(compileDigest.contains("App.java:[18,22] cannot find symbol"), compileDigest);
        assertTrue(compileDigest.contains("symbol:   method missingHelper()"), compileDigest);
    }

    @Test
    void extractsNpmVitestJestAndTypeScriptFailuresWithAnsiStripped() {
        String vitestOut = "\u001B[31mFAIL\u001B[0m  src/auth.test.ts > Auth > rejects expired token\n"
            + "AssertionError: expected 403 to be 401\n" + "Expected: 401\n" + "Received: 403\n"
            + "Tests:       1 failed, 4 passed, 5 total\n";
        String digest = BuildTestFailureDigest.format("npm test", 1, vitestOut);
        assertTrue(digest.contains("FAIL  src/auth.test.ts > Auth > rejects expired token"), digest);
        assertTrue(digest.contains("AssertionError: expected 403 to be 401"), digest);
        assertTrue(digest.contains("Tests:       1 failed, 4 passed, 5 total"), digest);

        String tscOut = "src/api.ts(27,9): error TS2345: Argument of type 'number' is not assignable to 'string'.\n";
        String tsDigest = BuildTestFailureDigest.format("pnpm run typecheck", 2, tscOut);
        assertTrue(tsDigest.contains("error TS2345"), tsDigest);
    }

    @Test
    void extractsPytestCargoAndGoFailuresWithoutPassingLogNoise() {
        String pytestOut = """
            E       AssertionError: assert 401 == 200
            FAILED tests/test_auth.py::TestAuth::test_login - AssertionError: assert 401 == 200
            =========================== 1 failed, 8 passed in 0.85s ===========================
            """;
        String pyDigest = BuildTestFailureDigest.format("python3 -m pytest -q", 1, pytestOut);
        assertTrue(pyDigest.contains("FAILED tests/test_auth.py::TestAuth::test_login"), pyDigest);
        assertTrue(pyDigest.contains("1 failed, 8 passed"), pyDigest);

        for (String wrappedCmd : new String[] {"uv run pytest -q", "uv run --no-sync --with pytest pytest tests/",
            "poetry run pytest", "poetry run python -m pytest -q", ".venv/bin/pytest -q",
            ".venv\\Scripts\\pytest.exe -q", ".venv/bin/python -m pytest", "python3.12 -m pytest"}) {
            String wrappedDigest = BuildTestFailureDigest.format(wrappedCmd, 1, pytestOut);
            assertTrue(wrappedDigest.contains("FAILED tests/test_auth.py::TestAuth::test_login"),
                "应识别包装调用: " + wrappedCmd + " -> " + wrappedDigest);
        }
        assertEquals("", BuildTestFailureDigest.format("uv run --with pytest echo ok", 1, pytestOut),
            "非 pytest 目标的 uv run 不应误判为 PYTEST");

        String cargoOut = """
            test auth::tests::verify_cookie ... FAILED
            thread 'auth::tests::verify_cookie' panicked at src/auth.rs:51:9:
            assertion `left == right` failed
              left: 401
             right: 200
            test result: FAILED. 12 passed; 1 failed; 0 ignored
            """;
        String cargoDigest = BuildTestFailureDigest.format("cargo test --lib", 101, cargoOut);
        assertTrue(cargoDigest.contains("test auth::tests::verify_cookie ... FAILED"), cargoDigest);
        assertTrue(cargoDigest.contains("assertion `left == right` failed"), cargoDigest);
        assertTrue(cargoDigest.contains("test result: FAILED."), cargoDigest);

        String goOut =
            "=== RUN   TestHealthy\n" + "    health_test.go:10: debug passing log should not appear in digest\n"
                + "--- PASS: TestHealthy (0.00s)\n" + "=== RUN   TestLogin\n" + "--- FAIL: TestLogin (0.02s)\n"
                + "    auth_test.go:42: expected 200, got 401\n" + "FAIL\texample.com/app/auth\t0.021s\n";
        String goDigest = BuildTestFailureDigest.format("go test -v ./...", 1, goOut);
        assertTrue(goDigest.contains("--- FAIL: TestLogin (0.02s)"), goDigest);
        assertTrue(goDigest.contains("auth_test.go:42: expected 200, got 401"), goDigest);
        assertFalse(goDigest.contains("health_test.go:10"), "通过用例的调试日志不应混入失败摘要: " + goDigest);
    }

    @Test
    void ignoresSuccessOrNonTestCommandsAndScrubsSecrets() {
        assertEquals("", BuildTestFailureDigest.format("mvn test", 0, "[ERROR] FooTest.bar <<< FAILURE!"));
        assertEquals("", BuildTestFailureDigest.format("git status", 1, "FAIL something"));
        assertEquals("", BuildTestFailureDigest.format("mvn test", 1, "plain exit without test lines"));

        String leaky = "FAILED tests/test_secret.py::test_key - AssertionError: sk-secret1234567890 != ok\n";
        String scrubbed = BuildTestFailureDigest.format("pytest", 1, leaky);
        assertFalse(scrubbed.contains("sk-secret1234567890"), scrubbed);
        assertTrue(scrubbed.contains("***"), scrubbed);
    }

    @Test
    void preservesLongAssertionPathsWithoutTruncatingExpectedAndActualAt220Chars() {
        String expectedPath =
            "/private/var/folders/v3/fbb0zyg91pd0qyt0gp6fnqcc0000gn/T/junit-rover-gateway-config-expected/config/application-production.yaml";
        String actualPath =
            "/private/var/folders/v3/fbb0zyg91pd0qyt0gp6fnqcc0000gn/T/junit-rover-gateway-config-actual/config/application-staging.yaml";
        String out = "[ERROR] Failures:\n" + "[ERROR]   ConfigLoaderTest.loadsPath:88 expected: <" + expectedPath
            + "> but was: <" + actualPath + ">\n" + "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0\n";
        String digest = BuildTestFailureDigest.format("mvn test", 1, out);
        assertTrue(digest.contains(expectedPath), digest);
        assertTrue(digest.contains(actualPath), digest);
    }

    @Test
    void runCommandToolAppendsDigestOnFailingTestCommandForBothSyncAndManagedPaths() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Path fakeMvn = workspace.resolve("mvnw");
        Files.writeString(fakeMvn, """
            #!/bin/sh
            echo "[INFO] Running com.example.DemoTest"
            echo "[ERROR] com.example.DemoTest.fails -- Time elapsed: 0.01 s <<< FAILURE!"
            echo "org.opentest4j.AssertionFailedError: expected: <true> but was: <false>"
            echo "[ERROR] Failures:"
            echo "[ERROR]   DemoTest.fails:19 expected: <true> but was: <false>"
            echo "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
            exit 1
            """);

        RunCommandTool syncTool =
            new RunCommandTool(new PathValidator(workspace)).withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);
        String syncResult = syncTool.execute(Map.of("command", "./mvnw -q test"));
        assertTrue(syncResult.contains("[失败摘要]"), syncResult);
        assertTrue(syncResult.contains("DemoTest.fails:19 expected: <true> but was: <false>"), syncResult);
        assertTrue(syncResult.strip().endsWith("Shell: /bin/sh"), syncResult);

        Path dataDir = Files.createDirectories(workspace.resolve(".cmd-data"));
        try (CommandTaskManager tasks = new CommandTaskManager(dataDir, JsonMapper.builder().build())) {
            RunCommandTool managedTool = new RunCommandTool(new PathValidator(workspace), tasks, "s-digest")
                .withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);
            String managedResult = managedTool.execute(Map.of("command", "./mvnw -q test"));
            assertTrue(managedResult.contains("[失败摘要]"), managedResult);
            assertTrue(managedResult.contains("DemoTest.fails:19 expected: <true> but was: <false>"), managedResult);
            assertTrue(managedResult.strip().endsWith("Shell: /bin/sh"), managedResult);
        }
    }

    @Test
    void mavenDigestPrioritizesAssertionFailuresAndSummaryOverRepeatedTempDirCleanupErrors() {
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            log.append("[ERROR] GatewayRuntimeChangeTest.case").append(i)
                .append(" <<< ERROR!\njava.io.IOException: Failed to delete temp directory C:\\Temp\\junit").append(i)
                .append(" rollback.json.config-actions.db-wal\n");
        }
        log.append("[ERROR] Failures:\n");
        log.append(
            "[ERROR]   InstanceCircuitBreakerAbandonTest.abandonedProbeReturnsSlot:42 expected: <1> but was: <0>\n");
        log.append("[ERROR] Errors:\n");
        for (int i = 0; i < 8; i++) {
            log.append("[ERROR]   GatewayRuntimeChangeTest.case").append(i)
                .append(" » IO Failed to delete temp directory C:\\Temp\\junit").append(i).append("\n");
        }
        log.append("[ERROR] Tests run: 120, Failures: 1, Errors: 8, Skipped: 0\n");
        log.append("[INFO] rover-gateway-core ................................. FAILURE [02:01 min]\n");

        String digest = BuildTestFailureDigest.format("mvn -pl rover-gateway-core,rover-admin test", 1, log.toString());
        assertTrue(digest.contains("InstanceCircuitBreakerAbandonTest.abandonedProbeReturnsSlot:42"), digest);
        assertTrue(digest.contains("Tests run: 120, Failures: 1, Errors: 8, Skipped: 0"), digest);
        assertTrue(digest.contains("GatewayRuntimeChangeTest: 同类错误另省略 5 条"), digest);
        assertTrue(digest.contains("rover-gateway-core"), digest);
    }

    @Test
    void mavenDigestCapturesCheckstyleFileLengthAndSpotlessViolations() {
        String out = "[INFO] --- checkstyle:3.5.0:check ---\n"
            + "[ERROR] E:\\roverSuite\\rover-gateway-core\\src\\main\\java\\com\\rover\\GatewayRuntime.java:1: File length is 768 lines (max allowed is 750). [FileLength]\n"
            + "[ERROR] You have 1 Checkstyle violation.\n"
            + "[INFO] rover-gateway-core ................................. FAILURE [ 2.1 s]\n";
        String digest = BuildTestFailureDigest.format("mvn -pl rover-gateway-core test", 1, out);
        assertTrue(digest.contains("File length is 768 lines (max allowed is 750). [FileLength]"), digest);
        assertTrue(digest.contains("You have 1 Checkstyle violation."), digest);
    }

    @Test
    void jsDigestCoversNodeQualityGateVerifyAndPlaywrightFailures() {
        String gateOut = "Checking 3 files...\n" + "[quality-gate] src/App.tsx:120 violation: max-lines exceeded\n"
            + "Error: 质量门禁检查失败（1 项违规）\n";
        String gateDigest = BuildTestFailureDigest.format("node scripts/quality-gate.mjs --changed", 1, gateOut);
        assertTrue(gateDigest.contains("[quality-gate] src/App.tsx:120"), gateDigest);
        assertTrue(gateDigest.contains("Error: 质量门禁检查失败"), gateDigest);

        String pwOut = "Running 2 tests using 1 worker\n" + "not ok 1 - composer submits cleanly\n"
            + "TimeoutError: locator.click: Timeout 5000ms exceeded.\n";
        String pwDigest = BuildTestFailureDigest.format("npx playwright test", 1, pwOut);
        assertTrue(pwDigest.contains("not ok 1 - composer submits cleanly"), pwDigest);
        assertTrue(pwDigest.contains("TimeoutError: locator.click"), pwDigest);
    }

    @Test
    void appendsEnvConstraintFooterForOfflineMismatchSandboxAndNetworkFailures() {
        String offlineOut =
            "[ERROR] Failed to execute goal: The repository system is offline but the artifact demo:x:1.0 is not available in the local repository.\n";
        String offlineDigest = BuildTestFailureDigest.format("mvn -o test", 1, offlineOut);
        assertTrue(offlineDigest.contains("[ENV_CONSTRAINT] kind=offline-dependency"), offlineDigest);
        assertTrue(offlineDigest.contains("替代动作:"), offlineDigest);

        String versionOut = "npm error code EBADENGINE\nnpm error Unsupported engine wanted: node >= 22\n";
        String versionDigest = BuildTestFailureDigest.format("npm run build", 1, versionOut);
        assertTrue(versionDigest.contains("[ENV_CONSTRAINT] kind=runtime-version-mismatch"), versionDigest);

        String ptyOut = "Error: failed to allocate pty: Operation not permitted\n";
        String ptyDigest = BuildTestFailureDigest.format("python3 scripts/demo.py", 1, ptyOut);
        assertTrue(ptyDigest.contains("[ENV_CONSTRAINT] kind=nested-sandbox"), ptyDigest);

        String netOut =
            "fatal: unable to access 'https://github.com/demo/repo.git/': Could not resolve host: github.com\n";
        String netDigest = BuildTestFailureDigest.format("git fetch origin", 128, netOut);
        assertTrue(netDigest.contains("[ENV_CONSTRAINT] kind=network-isolation"), netDigest);

        // 普通测试断言失败不得误标 [ENV_CONSTRAINT]
        String normalBug = "[ERROR] Failures:\n[ERROR]   DemoTest.calc:10 expected: <1> but was: <2>\n";
        String normalDigest = BuildTestFailureDigest.format("mvn test", 1, normalBug);
        assertFalse(normalDigest.contains("[ENV_CONSTRAINT]"), normalDigest);
    }
}
