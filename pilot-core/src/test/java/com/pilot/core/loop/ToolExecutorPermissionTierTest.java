package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ToolRegistry;

/** 验证 ToolExecutor 发布 ApprovalRequired 时完整携带三层安全边界、可逆性说明与结构化参数。 */
class ToolExecutorPermissionTierTest {
    @Test
    void approvalRequiredCarriesTierAndReversibilityNoteForAllThreeTiers() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.writing("edit_file", "path", null));
        registry.register(FakeTool.counting("run_command", "ok", false));

        // 1. 沙箱内写文件
        ApprovalRequired inSandbox = captureApproval(registry, new PolicyPermissionGate(PermissionMode.ASK, () -> true),
            new ToolCall("c_in", "edit_file", Map.of("path", "src/App.java")));
        assertEquals(PermissionTier.IN_SANDBOX.name(), inSandbox.safetyTier());
        assertEquals(PermissionTier.IN_SANDBOX.reversibilityNote(), inSandbox.reversibilityNote());
        assertEquals("src/App.java", inSandbox.args().get("path"));
        assertEquals(PermissionTier.IN_SANDBOX.name(), inSandbox.args().get("safetyTier"));

        // 2. 沙箱外 · 可逆（未开启沙箱时的常规命令）
        ApprovalRequired reversible =
            captureApproval(registry, new PolicyPermissionGate(PermissionMode.ASK, () -> false),
                new ToolCall("c_rev", "run_command", Map.of("command", "mvn test")));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.name(), reversible.safetyTier());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.reversibilityNote(), reversible.reversibilityNote());
        assertEquals("mvn test", reversible.args().get("command"));

        // 3. 沙箱外 · 不可逆（AUTO_EDIT 仍强制弹审批；AUTO 才直接执行）
        ApprovalRequired irreversible =
            captureApproval(registry, new PolicyPermissionGate(PermissionMode.AUTO_EDIT, () -> true),
                new ToolCall("c_irr", "run_command", Map.of("command", "git push origin main")));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(), irreversible.safetyTier());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote(), irreversible.reversibilityNote());
        assertEquals("git push origin main", irreversible.args().get("command"));
    }

    @Test
    void customGateAllowWithIrreversibleTierStillForcesApproval() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.counting("run_command", "ok", false));
        PermissionGate overlyPermissive =
            (call, tool) -> PermissionResult.allow(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE);

        ApprovalRequired captured = captureApproval(registry, overlyPermissive,
            new ToolCall("c_guard", "run_command", Map.of("command", "mvn deploy")));

        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(), captured.safetyTier());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote(), captured.reversibilityNote());
    }

    @Test
    void autoExecutesConfirmingIrreversibleCommandWithoutApproval() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.confirming("run_command"));
        AtomicReference<ApprovalRequired> captured = new AtomicReference<>();
        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO, () -> true),
            (id, name, summary, structured) -> CompletableFuture.completedFuture(false));

        executor.execute(new ToolCall("c_push", "run_command", Map.of("command", "git push origin main")), event -> {
            if (event instanceof ApprovalRequired required) {
                captured.set(required);
            }
        });

        assertEquals(null, captured.get(), "AUTO 下 git push 不应再触发审批");
    }

    private static ApprovalRequired captureApproval(ToolRegistry registry, PermissionGate gate, ToolCall call) {
        AtomicReference<ApprovalRequired> captured = new AtomicReference<>();
        ToolExecutor executor = new ToolExecutor(registry, gate,
            (id, name, summary, structured) -> CompletableFuture.completedFuture(false));
        executor.execute(call, event -> {
            if (event instanceof ApprovalRequired required) {
                captured.set(required);
            }
        });
        assertNotNull(captured.get(), "预期触发 ApprovalRequired 事件: " + call);
        return captured.get();
    }
}
