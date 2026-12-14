package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.Tool;

class PolicyPermissionGateTest {
    private static final ToolCall CALL = new ToolCall("call_1", "tool", Map.of());

    private final Tool readTool = FakeTool.readOnly("read_file", "");
    private final Tool writeTool = FakeTool.writing("edit_file", "path", null);
    private final Tool commandTool = FakeTool.counting("run_command", "", false);

    @Test
    void readOnlyDeniesEverythingThatHasSideEffects() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.READ_ONLY);

        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, readTool).decision());
        assertEquals(PermissionDecision.DENY, gate.check(CALL, writeTool).decision());
        assertEquals(PermissionDecision.DENY, gate.check(CALL, commandTool).decision());
    }

    @Test
    void askRequiresApprovalForWritesAndCommands() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.ASK);

        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, readTool).decision());
        assertEquals(PermissionDecision.ASK, gate.check(CALL, writeTool).decision());
        assertEquals(PermissionDecision.ASK, gate.check(CALL, commandTool).decision());
    }

    /** 像 Codex 一样改文件不再逐次打断，但命令有快照无法回滚的副作用，仍需确认。 */
    @Test
    void autoEditAppliesWritesButStillAsksForCommands() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO_EDIT);

        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, readTool).decision());
        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, writeTool).decision());
        assertEquals(PermissionDecision.ASK, gate.check(CALL, commandTool).decision());
    }

    @Test
    void autoAllowsDangerousCommandsAfterRiskAcceptance() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO);
        Tool dangerous = FakeTool.confirming("run_command");

        PermissionResult dangerousResult = gate.check(CALL, dangerous);
        assertEquals(PermissionDecision.ALLOW, dangerousResult.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, dangerousResult.tier());
        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, commandTool).decision());
    }

    @Test
    void autoAllowsRegisteredTools() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO);

        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, writeTool).decision());
        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, commandTool).decision());
    }

    @Test
    void sandboxSupplierSwitchesCommandTierDynamically() {
        AtomicBoolean sandbox = new AtomicBoolean(true);
        PolicyPermissionGate gate = new PolicyPermissionGate(() -> PermissionMode.ASK, sandbox::get);
        ToolCall mvnTest = new ToolCall("call_cmd", "run_command", Map.of("command", "mvn test"));

        PermissionResult inside = gate.check(mvnTest, commandTool);
        assertEquals(PermissionDecision.ASK, inside.decision());
        assertEquals(PermissionTier.IN_SANDBOX, inside.tier());

        sandbox.set(false);
        PermissionResult outside = gate.check(mvnTest, commandTool);
        assertEquals(PermissionDecision.ASK, outside.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE, outside.tier());
    }

    @Test
    void irreversibleRunsInAutoAndDeniesInReadOnly() {
        ToolCall gitPush = new ToolCall("call_push", "run_command", Map.of("command", "git push origin main"));
        ToolCall rmRf = new ToolCall("call_rm", "run_command", Map.of("command", "rm -rf ./dist"));
        Tool gitPushTool = FakeTool.counting("git_push", "", false);

        PolicyPermissionGate autoSandboxed = new PolicyPermissionGate(PermissionMode.AUTO, () -> true);
        for (ToolCall call : new ToolCall[] {gitPush, rmRf}) {
            PermissionResult result = autoSandboxed.check(call, commandTool);
            assertEquals(PermissionDecision.ALLOW, result.decision(), "AUTO 已是完全权限，不可逆操作直接执行");
            assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, result.tier());
        }
        PermissionResult directPush = autoSandboxed.check(new ToolCall("call_p2", "git_push", Map.of()), gitPushTool);
        assertEquals(PermissionDecision.ALLOW, directPush.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, directPush.tier());

        PolicyPermissionGate readOnly = new PolicyPermissionGate(PermissionMode.READ_ONLY, () -> true);
        PermissionResult denied = readOnly.check(gitPush, commandTool);
        assertEquals(PermissionDecision.DENY, denied.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, denied.tier());
    }

    @Test
    void unsandboxedSafeCommandIsReversibleWhileUnsandboxedDestructiveIsIrreversible() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO, () -> true);
        Tool confirmingCmd = FakeTool.confirming("run_command");

        PermissionResult safeUnsandboxed =
            gate.check(new ToolCall("c_unsandbox", "run_command", Map.of("command", "echo hi", "unsandboxed", true)),
                confirmingCmd);
        assertEquals(PermissionDecision.ALLOW, safeUnsandboxed.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE, safeUnsandboxed.tier());

        PermissionResult dangerousUnsandboxed =
            gate.check(new ToolCall("c_danger", "run_command", Map.of("command", "rm -rf /tmp/x", "unsandboxed", true)),
                confirmingCmd);
        assertEquals(PermissionDecision.ALLOW, dangerousUnsandboxed.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, dangerousUnsandboxed.tier());
    }
}
