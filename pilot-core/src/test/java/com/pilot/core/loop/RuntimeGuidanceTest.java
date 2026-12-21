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
    void seatbeltCommandStatusHeaderOnFailedUnitTestNeverTriggersExternalBlockerWhileRealDenialsStillMatch() {
        String compactSeatbeltUnitFail =
            "退出码：1\n隔离：已隔离，macOS Seatbelt (pilot-exec)\nAssertionError: expected <200> but was <500>";
        assertFalse(
            RuntimeGuidance.isExternalBlocker(new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, compactSeatbeltUnitFail,
                List.of(), List.of("pnpm test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)),
            "macOS Seatbelt 元数据横幅叠加普通单测失败不得误判为外部阻塞");

        String managedSeatbeltUnitFail = """
            隔离：已隔离，macOS Seatbelt（工作区可写，构建缓存可写，.git/.pilot 只读，敏感凭据拒读，网络允许）
            ERROR: 命令未成功完成（FAILED）
            任务ID: cmd_42
            状态: FAILED
            命令: vitest run src/sandbox.test.ts
            工作目录: /Users/dev/rst_frontend
            退出码: 1
            耗时: 420 ms
            输出:
            FAIL src/sandbox.test.ts
            AssertionError: expected sandbox banner mode to be active (seatbelt profile mismatch)
            """;
        assertFalse(
            RuntimeGuidance
                .isExternalBlocker(new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, managedSeatbeltUnitFail, List.of(),
                    List.of("vitest run src/sandbox.test.ts → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)),
            "命令头与普通断言中泛提 sandbox/seatbelt 不得触发外部阻塞");

        for (String realDenial : List.of(
            "隔离：已隔离，macOS Seatbelt (pilot-exec)\nERROR: 命令未成功完成\n[SANDBOX_DENIED] resource=host-cache",
            "隔离：已隔离，macOS Seatbelt (pilot-exec)\nERROR: 命令未成功完成\n输出:\nsandbox-exec: Operation not permitted",
            "隔离：已隔离，macOS Seatbelt (pilot-exec)\nERROR: 命令未成功完成\n输出:\n沙箱拒绝访问宿主机目录",
            "隔离：已隔离，macOS Seatbelt (pilot-exec)\nERROR: 命令未成功完成\n输出:\nseatbelt violation: file-write-data",
            "ERROR: 隔离：命令未启动（严格沙箱模式下找不到 bwrap，请先安装 bubblewrap）", "ERROR: 隔离：命令未启动（Windows 写入限制运行器缺失，沙箱未能建立）")) {
            assertTrue(
                RuntimeGuidance.isExternalBlocker(new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, realDenial, List.of(),
                    List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE)),
                "真实沙箱拒绝仍必须识别为外部阻塞: " + realDenial);
        }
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
