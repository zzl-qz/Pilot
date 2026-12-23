package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.Tool;

class SessionPermissionMemoryTest {
    @Test
    void remembersSessionScopedRulesAndIsolatesBetweenSessions() {
        SessionPermissionMemory memory = new SessionPermissionMemory();
        String cmdRule = memory.remember("ses_a", "run_command", "mvn test");
        String dirRule = memory.remember("ses_a", "edit_file", "src/");

        assertEquals("run_command(mvn test:*)", cmdRule);
        assertEquals("edit_file(src/**)", dirRule);
        assertEquals(List.of("run_command(mvn test:*)", "edit_file(src/**)"), memory.list("ses_a"));
        assertEquals(List.of(), memory.list("ses_b"));

        ToolCall mvnCall = new ToolCall("c1", "run_command", Map.of("command", "mvn test -Dfoo=1"));
        ToolCall compoundCall = new ToolCall("c2", "run_command", Map.of("command", "mvn test && rm -rf ./dist"));
        ToolCall editSrc = new ToolCall("c3", "edit_file", Map.of("path", "src/Main.java"));
        ToolCall editDocs = new ToolCall("c4", "edit_file", Map.of("path", "docs/guide.md"));

        assertTrue(memory.isAllowed("ses_a", mvnCall));
        assertFalse(memory.isAllowed("ses_a", compoundCall), "复合命令不得被会话前缀规则放行");
        assertTrue(memory.isAllowed("ses_a", editSrc));
        assertFalse(memory.isAllowed("ses_a", editDocs));

        assertFalse(memory.isAllowed("ses_b", mvnCall), "不同会话之间必须严格隔离");
        assertFalse(memory.isAllowed("ses_b", editSrc));

        memory.forget("ses_a");
        assertFalse(memory.isAllowed("ses_a", mvnCall));
        assertTrue(memory.list("ses_a").isEmpty());
    }

    @Test
    void rejectsIrreversibleRulesAndCompoundShellPatterns() {
        SessionPermissionMemory memory = new SessionPermissionMemory();

        for (String[] forbidden : new String[][] {{"git_push", ""}, {"publish_release", ""}, {"run_command", ""},
            {"run_command", "git push"}, {"run_command", "rm -rf:*"}, {"run_command", "npm publish"},
            {"run_command", "mvn deploy"}, {"edit_file", ".env"}, {"browser", "upload:https://example.com"},
            {"run_command", "mvn test && echo bad"}}) {
            assertThrows(IllegalArgumentException.class, () -> memory.remember("ses_1", forbidden[0], forbidden[1]),
                "应拒绝记录不可逆或复合规则：" + forbidden[0] + "(" + forbidden[1] + ")");
        }

        assertThrows(IllegalArgumentException.class,
            () -> memory.remember("ses_1", "edit_file", "src/**", PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE));
        assertTrue(memory.list("ses_1").isEmpty());
    }

    @Test
    void wrapElevatesSafeAskButNeverOverridesDenyOrIrreversible() {
        SessionPermissionMemory memory = new SessionPermissionMemory();
        memory.remember("ses_1", "run_command", "mvn test:*");
        memory.remember("ses_1", "edit_file", "src/**");

        Tool cmdTool = FakeTool.counting("run_command", "ok", false);
        Tool writeTool = FakeTool.writing("edit_file", "path", null);
        Tool confirmingTool = FakeTool.confirming("edit_file");

        PermissionGate askWrapped = memory.wrap(new PolicyPermissionGate(PermissionMode.ASK, () -> true), "ses_1");
        assertEquals(PermissionDecision.ALLOW,
            askWrapped.check(new ToolCall("c1", "run_command", Map.of("command", "mvn test -q")), cmdTool).decision());
        assertEquals(PermissionDecision.ASK,
            askWrapped.check(new ToolCall("c2", "run_command", Map.of("command", "npm test")), cmdTool).decision());
        assertEquals(PermissionDecision.ASK, askWrapped
            .check(new ToolCall("c3", "run_command", Map.of("command", "git push origin main")), cmdTool).decision(),
            "不可逆操作即使会话有记忆也绝不能自动放行");
        assertEquals(
            PermissionDecision.ASK, askWrapped
                .check(new ToolCall("c4", "edit_file", Map.of("path", "src/secret.env")), confirmingTool).decision(),
            "confirm=true 的工具动作绝不能被会话记忆绕过");

        PermissionGate readOnlyWrapped =
            memory.wrap(new PolicyPermissionGate(PermissionMode.READ_ONLY, () -> true), "ses_1");
        assertEquals(
            PermissionDecision.DENY, readOnlyWrapped
                .check(new ToolCall("c5", "edit_file", Map.of("path", "src/App.java")), writeTool).decision(),
            "会话记忆不得覆盖 READ_ONLY 的 DENY");
        assertThrows(IllegalArgumentException.class, () -> memory.wrap(null, "ses_1"));
    }
}
