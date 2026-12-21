package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;

class ToolExecutorSandboxRerouteTest {

    @Test
    void shortCircuitsRepeatedSandboxDeniedCommandWithoutSpawningSubprocessAndAllowsReroute() {
        AtomicInteger commandInvocations = new AtomicInteger();
        ToolExecutor executor = sandboxHostCacheExecutor(commandInvocations);

        // 1) 首次 pnpm run tsc 真实执行并撞 [SANDBOX_DENIED] resource=host-cache
        ToolExecutor.Outcome first = executor.execute(
            new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(1, commandInvocations.get());
        assertTrue(first.result().contains("[SANDBOX_DENIED] resource=host-cache"), first.result());
        assertTrue(first.result().contains("--incremental false"), first.result());

        // 2) 同 (workdir, command) 第二次发起调用：0ms 短路拦截，不启动子进程
        ToolExecutor.Outcome second = executor.execute(
            new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "  pnpm run tsc ", "workdir", "./frontend/")),
            ignored -> {
            });
        assertEquals(1, commandInvocations.get(), "重复撞已知 SANDBOX_DENIED 命令不得再次启动子进程");
        assertEquals(ToolExecutor.OutcomeStatus.PERMANENT_FAILURE, second.status());
        assertTrue(second.checks().isEmpty(), "0ms 短路不应伪造验证检查记录");
        assertTrue(second.result().startsWith("ERROR:"), second.result());
        assertTrue(second.result().contains("[SANDBOX_DENIED] resource=host-cache"), second.result());
        assertTrue(second.result().contains("--incremental false"), second.result());

        // 3) 改用带 --incremental false 的新命令立即正常放行执行
        ToolExecutor.Outcome rerouted = executor.execute(
            new ToolCall("c3", ToolNames.RUN_COMMAND,
                Map.of("command", "./node_modules/.bin/tsc --noEmit --incremental false", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(2, commandInvocations.get());
        assertEquals(ToolExecutor.OutcomeStatus.SUCCESS, rerouted.status());
        assertTrue(rerouted.result().contains("退出码: 0"), rerouted.result());

        // 4) 显式申请 unsandboxed=true 绕过沙箱限制时也不被误短路
        ToolExecutor.Outcome unsandboxed = executor.execute(new ToolCall("c4", ToolNames.RUN_COMMAND,
            Map.of("command", "pnpm run tsc", "workdir", "frontend", "unsandboxed", true)), ignored -> {
            });
        assertEquals(3, commandInvocations.get());
        assertEquals(ToolExecutor.OutcomeStatus.SUCCESS, unsandboxed.status());
    }

    @Test
    void keepsSandboxDenialShortCircuitAcrossSourceEditsUntilRerouteOrReset() {
        AtomicInteger commandInvocations = new AtomicInteger();
        ToolExecutor executor = sandboxHostCacheExecutor(commandInvocations);

        executor.execute(
            new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(1, commandInvocations.get());

        // 修改普通源码文件（如 .tsx）不会改变 OS 沙箱策略，同轮再次原样跑 pnpm run tsc 仍 0ms 短路不启动子进程
        executor.execute(new ToolCall("w1", ToolNames.EDIT_FILE, Map.of("path", "frontend/src/LeadForm.tsx")),
            ignored -> {
            });
        ToolExecutor.Outcome afterEditDuplicate = executor.execute(
            new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(1, commandInvocations.get(), "修改源码文件后原样重试 SANDBOX_DENIED 命令仍必须 0ms 短路");
        assertEquals(ToolExecutor.OutcomeStatus.PERMANENT_FAILURE, afterEditDuplicate.status());
        assertTrue(afterEditDuplicate.result().contains(RuntimeGuidance.SandboxDenialTracker.SHORT_CIRCUIT_MARKER));
        assertTrue(afterEditDuplicate.result().contains("--incremental false"));

        // 修改源码后改用绕过缓存参数的新命令正常放行执行
        ToolExecutor.Outcome afterEditRerouted = executor.execute(
            new ToolCall("c3", ToolNames.RUN_COMMAND,
                Map.of("command", "./node_modules/.bin/tsc --noEmit --incremental false", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(2, commandInvocations.get(), "换用规避缓存的新命令应立即放行执行");
        assertEquals(ToolExecutor.OutcomeStatus.SUCCESS, afterEditRerouted.status());

        // 新 run resetSandboxDenials 后允许重新执行原命令
        executor.resetSandboxDenials();
        executor.execute(
            new ToolCall("c4", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "frontend")),
            ignored -> {
            });
        assertEquals(3, commandInvocations.get(), "新 run 重置后应允许重新探测原命令");
    }

    private static ToolExecutor sandboxHostCacheExecutor(AtomicInteger commandInvocations) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new StubCommandTool(commandInvocations, args -> {
            String cmd = String.valueOf(args.getOrDefault("command", ""));
            if (cmd.contains("--incremental false") || Boolean.TRUE.equals(args.get("unsandboxed"))) {
                return "隔离：已隔离，macOS Seatbelt\n命令: " + cmd + "\n退出码: 0\n输出:\nOK";
            }
            return """
                隔离：已隔离，macOS Seatbelt
                [SANDBOX_DENIED] resource=host-cache
                原因: OS 沙箱阻止访问或写入宿主机 Node/包管理器缓存或用户配置（如 ~/.npmrc、~/.npm、pnpm store）
                建议: 不要原样重试；优先改用 ./node_modules/.bin/<tool>
                提示：沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。
                ERROR: 命令未成功完成（FAILED）
                退出码: 2
                输出:
                error TS5033: Could not write file 'node_modules/.tmp/tsconfig.tsbuildinfo': EPERM
                """;
        }));
        registry.register(new StubWriteTool());
        return new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true));
    }

    @Test
    void ordinaryCompileAndTestFailuresAreNeverShortCircuitedBeforeOrAfterCodeEdit() {
        AtomicInteger commandInvocations = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new StubCommandTool(commandInvocations, args -> {
            int attempt = commandInvocations.get();
            if (attempt <= 2) {
                return "隔离：已隔离，macOS Seatbelt\nERROR: 命令未成功完成（FAILED）\n命令: pnpm run tsc\n退出码: 2\n输出:\n"
                    + "src/App.tsx(12,5): error TS2322: Type 'string' is not assignable to type 'number'.";
            }
            return "隔离：已隔离，macOS Seatbelt\n命令: pnpm run tsc\n退出码: 0\n输出:\nOK";
        }));
        registry.register(new StubWriteTool());

        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true));
        ToolCall call1 = new ToolCall("t1", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc"));
        ToolCall call2 = new ToolCall("t2", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc"));
        ToolCall call3 = new ToolCall("t3", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc"));

        ToolExecutor.Outcome fail1 = executor.execute(call1, ignored -> {
        });
        ToolExecutor.Outcome fail2 = executor.execute(call2, ignored -> {
        });
        assertEquals(2, commandInvocations.get(), "普通编译失败绝不能被误短路");
        assertFalse(fail1.result().contains(RuntimeGuidance.SandboxDenialTracker.SHORT_CIRCUIT_MARKER));
        assertFalse(fail2.result().contains(RuntimeGuidance.SandboxDenialTracker.SHORT_CIRCUIT_MARKER));

        // 改完代码后重跑同命令正常执行并通过
        executor.execute(new ToolCall("w1", ToolNames.EDIT_FILE, Map.of("path", "src/App.tsx")), ignored -> {
        });
        ToolExecutor.Outcome pass = executor.execute(call3, ignored -> {
        });
        assertEquals(3, commandInvocations.get());
        assertEquals(ToolExecutor.OutcomeStatus.SUCCESS, pass.status());
        assertTrue(pass.result().contains("退出码: 0"), pass.result());
    }

    private static final class StubCommandTool implements Tool, ProducesCheck {
        private final AtomicInteger counter;
        private final java.util.function.Function<Map<String, Object>, String> handler;

        private StubCommandTool(AtomicInteger counter,
            java.util.function.Function<Map<String, Object>, String> handler) {
            this.counter = counter;
            this.handler = handler;
        }

        @Override
        public String name() {
            return ToolNames.RUN_COMMAND;
        }

        @Override
        public String description() {
            return "stub run_command";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public String execute(Map<String, Object> args) {
            counter.incrementAndGet();
            return handler.apply(args);
        }

        @Override
        public String checkSummary(ToolCall call, String result) {
            String cmd = String.valueOf(call.args().getOrDefault("command", ""));
            if (result.contains("退出码: 0")) {
                return cmd + " → exit 0";
            }
            if (result.contains("退出码: 2")) {
                return cmd + " → exit 2";
            }
            return cmd + " → exit 1";
        }
    }

    private static final class StubWriteTool implements Tool, WritesFiles {
        @Override
        public String name() {
            return ToolNames.EDIT_FILE;
        }

        @Override
        public String description() {
            return "stub edit_file";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public String execute(Map<String, Object> args) {
            return "OK";
        }

        @Override
        public ToolResult executeResult(Map<String, Object> args) {
            String path = String.valueOf(args.getOrDefault("path", "src/App.tsx"));
            return new ToolResult("已修改 " + path, List.of(path), List.of());
        }

        @Override
        public String changedPath(ToolCall call) {
            return String.valueOf(call.args().getOrDefault("path", "src/App.tsx"));
        }
    }
}
