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
}
