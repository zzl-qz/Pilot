package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;

class RuntimeGuidanceTest {

    @Test
    void ordinaryEditAndCompileErrorsNeverInvitePrematureSurrender() {
        RuntimeGuidance.FailureCircuitBreaker breaker = new RuntimeGuidance.FailureCircuitBreaker();
        ToolCall call = new ToolCall("e1", ToolNames.EDIT_FILE, Map.of("path", "src/App.java"));
        ToolExecutor.Outcome compileErr = new ToolExecutor.Outcome(ToolNames.EDIT_FILE,
            "ERROR: old_string 未找到匹配项，请重新读取上下文", List.of(), List.of(), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE);

        assertTrue(breaker.observeBatch(List.of(call), List.of(compileErr)).isEmpty());
        assertTrue(breaker.observeBatch(List.of(call), List.of(compileErr)).isEmpty());
        Optional<RuntimeGuidance.FailureCircuitBreaker.StrikeAlert> alert =
            breaker.observeBatch(List.of(call), List.of(compileErr));

        assertTrue(alert.isPresent());
        assertFalse(alert.get().externalBlocker());
        assertEquals(3, alert.get().count());
        assertFalse(alert.get().line2().contains("向用户说明阻塞点"), alert.get().line2());
        assertTrue(alert.get().line2().contains("重读相关源码"), alert.get().line2());
    }

    @Test
    void realPermissionSandboxAndMissingBinaryErrorsAreClassifiedAsExternalBlockers() {
        assertTrue(RuntimeGuidance.isExternalBlocker(new ToolExecutor.Outcome(ToolNames.EDIT_FILE,
            ToolResults.PERMISSION_DENIED + ": 只读模式", List.of(), List.of(), ToolExecutor.OutcomeStatus.DENIED)));
        assertTrue(RuntimeGuidance.isExternalBlocker(
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, ToolResults.NESTED_SANDBOX_HINT_PREFIX + "\nERROR: 命令未成功完成",
                List.of(), List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)));
        assertTrue(RuntimeGuidance
            .isExternalBlocker(new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: sh: cargo: command not found",
                List.of(), List.of(), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)));
        assertTrue(RuntimeGuidance.isExternalBlocker(new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
            "ERROR: 'cargo' is not recognized as an internal or external command", List.of(), List.of(),
            ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)));
        assertTrue(RuntimeGuidance.isExternalBlocker(
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: curl: (7) Failed to connect: Connection refused",
                List.of(), List.of(), ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE)));

        assertFalse(RuntimeGuidance.isExternalBlocker(
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: AssertionError: expected <200> but was <500>",
                List.of(), List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)));
        assertFalse(RuntimeGuidance.isExternalBlocker(new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "ERROR: hunk 匹配到多处",
            List.of(), List.of(), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)));

        RuntimeGuidance.FailureCircuitBreaker breaker = new RuntimeGuidance.FailureCircuitBreaker();
        ToolCall cmd = new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "cargo test"));
        ToolExecutor.Outcome denied =
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: Permission denied (os error 13)", List.of(),
                List.of(), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE);
        breaker.observeBatch(List.of(cmd), List.of(denied));
        breaker.observeBatch(List.of(cmd), List.of(denied));
        Optional<RuntimeGuidance.FailureCircuitBreaker.StrikeAlert> alert =
            breaker.observeBatch(List.of(cmd), List.of(denied));
        assertTrue(alert.isPresent());
        assertTrue(alert.get().externalBlocker());
        assertTrue(alert.get().line2().contains("环境限制") || alert.get().line2().contains("阻塞点"), alert.get().line2());
    }

    @Test
    void failureCircuitBreakerIgnoresQualifyingVerificationOutcomesSoVerificationTrackerOwnsThem() {
        RuntimeGuidance.FailureCircuitBreaker breaker = new RuntimeGuidance.FailureCircuitBreaker();
        ToolCall cmd = new ToolCall("v1", ToolNames.RUN_COMMAND, Map.of("command", "mvn test"));
        ToolExecutor.Outcome verifyFail = new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
            "ERROR: AssertionError: expected <200> but was <500>", List.of(), List.of("mvn test → exit 1"),
            ToolExecutor.OutcomeStatus.PERMANENT_FAILURE, List.of(), "AssertionError: expected 200", "sig:200");

        for (int i = 0; i < 6; i++) {
            assertTrue(breaker.observeBatch(List.of(cmd), List.of(verifyFail)).isEmpty(),
                "合格验证失败连击由 VerificationLoopTracker 独占追踪，FailureCircuitBreaker 不得重复触发第 " + (i + 1) + " 次");
        }
    }
}
