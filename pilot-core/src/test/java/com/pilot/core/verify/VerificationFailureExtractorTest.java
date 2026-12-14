package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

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
}
