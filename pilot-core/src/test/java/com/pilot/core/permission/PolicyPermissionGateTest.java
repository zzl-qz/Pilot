package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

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
    void autoStillAsksBeforeDangerousCommands() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO);
        Tool dangerous = FakeTool.confirming("run_command");

        assertEquals(PermissionDecision.ASK, gate.check(CALL, dangerous).decision());
        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, commandTool).decision());
    }

    @Test
    void autoAllowsRegisteredTools() {
        PolicyPermissionGate gate = new PolicyPermissionGate(PermissionMode.AUTO);

        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, writeTool).decision());
        assertEquals(PermissionDecision.ALLOW, gate.check(CALL, commandTool).decision());
    }
}
