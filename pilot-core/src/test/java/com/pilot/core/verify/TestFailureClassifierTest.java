package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class TestFailureClassifierTest {

    @Test
    void detectsBindAddressInUseAndExtractsConflictingPorts() {
        String output = """
            [ERROR] GatewayStartupTest.bindsPort80  Time elapsed: 0.42 s  <<< ERROR!
            java.net.BindException: Address already in use
            Web server failed to start. Port 80 was already in use.
            """;

        TestFailureClassifier.Classification c =
            TestFailureClassifier.classify("maven-surefire", "mvn -pl rover-admin test → exit 1", output, List.of());

        assertEquals(TestFailureClassifier.Category.PORT_OR_SERVICE_COLLISION, c.category());
        assertTrue(c.isPortCollision());
        assertTrue(c.isEnvironmentConflict());
        assertEquals(List.of(80), c.conflictingPorts());
        assertTrue(c.guidance().contains("严禁仅跑单个无关用例而静默跳过整模块回归"), c.guidance());

        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extract(null, "mvn -pl rover-admin test → exit 1", output);
        assertTrue(digest.formatted().contains("PORT_OR_SERVICE_COLLISION"), digest.formatted());
        assertTrue(digest.formatted().contains("环境冲突警告"), digest.formatted());
        assertTrue(digest.formatted().contains(":80"), digest.formatted());
    }

    @Test
    void detectsLiveGatewayProbeCollisionEvenWithoutBindException() {
        String output = """
            [ERROR] GatewayHealthTest.reportsUnavailableWhenGatewayStopped
            org.opentest4j.AssertionFailedError: http://127.0.0.1:80/health ==> expected: <503> but was: <200>
            """;

        TestFailureClassifier.Classification c =
            VerificationFailureExtractor.classify("mvn -pl rover-admin test → exit 1", output);

        assertEquals(TestFailureClassifier.Category.PORT_OR_SERVICE_COLLISION, c.category());
        assertEquals(List.of(80), c.conflictingPorts());
    }

    @Test
    void distinguishesCompilationEnvTimeoutAndRealCodeRegression() {
        var compile = VerificationFailureExtractor.classify("mvn test → exit 1",
            "[ERROR] COMPILATION ERROR :\n/repo/App.java:[12,5] cannot find symbol");
        assertEquals(TestFailureClassifier.Category.COMPILATION_OR_SYNTAX, compile.category());
        assertFalse(compile.isEnvironmentConflict());

        var env = VerificationFailureExtractor.classify("mvn test → exit 1",
            "Could not resolve dependencies for project demo:app:jar:1.0");
        assertEquals(TestFailureClassifier.Category.ENVIRONMENT_OR_DEPENDENCY, env.category());
        assertTrue(env.isEnvironmentConflict());

        var timeout = VerificationFailureExtractor.classify("mvn test → exit 1",
            "org.awaitility.core.ConditionTimeoutException: Condition with lambda was not fulfilled");
        assertEquals(TestFailureClassifier.Category.TIMEOUT_OR_FLAKY_ASYNC, timeout.category());

        var regression = VerificationFailureExtractor.classify("mvn -pl rover-admin test → exit 1",
            "[ERROR] RuntimeSummaryTest.returnsCount expected: <3> but was: <2>");
        assertEquals(TestFailureClassifier.Category.CODE_REGRESSION, regression.category());
        assertFalse(regression.isEnvironmentConflict());
        assertTrue(regression.guidance().contains("完整模块测试"), regression.guidance());

        var zhCompile = VerificationFailureExtractor.classify("mvn -pl rover-admin test → exit 1",
            "[ERROR] /ws/AdminRouteHealthDigestTest.java:[50,31] 找不到符号\n[ERROR] 符号: 变量 digest");
        assertEquals(TestFailureClassifier.Category.COMPILATION_OR_SYNTAX, zhCompile.category());
    }
}
