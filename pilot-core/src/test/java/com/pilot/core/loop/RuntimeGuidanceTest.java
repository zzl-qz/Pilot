package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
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

    @Test
    void sandboxDenialTrackerShortCircuitsRepeatedSameCommandAcrossSourceEditsAndAllowsRerouteOrReset() {
        RuntimeGuidance.SandboxDenialTracker tracker = new RuntimeGuidance.SandboxDenialTracker();
        ToolCall tscFirst =
            new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "./web/"));
        String deniedResult =
            """
                隔离：已隔离，macOS Seatbelt
                [SANDBOX_DENIED] resource=host-cache
                原因: OS 沙箱阻止访问或写入宿主机 Node/包管理器缓存或用户配置
                建议: 不要原样重试；优先改用 ./node_modules/.bin/<tool>
                提示：沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。
                ERROR: 命令未成功完成（FAILED）
                退出码: 2
                输出:
                error TS5033: Could not write file 'tsconfig.tsbuildinfo': EPERM
                """;

        assertTrue(tracker.checkShortCircuit(tscFirst).isEmpty());
        tracker.observe(tscFirst, deniedResult, false, false, false);

        // 归一化 (workdir, trimmedCommand) 一致时直接 0ms 短路
        ToolCall tscDuplicate =
            new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "  pnpm run tsc  ", "workdir", "web\\"));
        Optional<String> shortCircuit = tracker.checkShortCircuit(tscDuplicate);
        assertTrue(shortCircuit.isPresent());
        assertTrue(shortCircuit.get().startsWith("ERROR:"));
        assertTrue(shortCircuit.get().contains("[SANDBOX_DENIED] resource=host-cache"), shortCircuit.get());
        assertTrue(shortCircuit.get().contains("--incremental false"), shortCircuit.get());

        // 换用带 --incremental false 的新命令、不同工作目录或 unsandboxed=true 立即放行
        assertTrue(tracker
            .checkShortCircuit(new ToolCall("c3", ToolNames.RUN_COMMAND,
                Map.of("command", "./node_modules/.bin/tsc --noEmit --incremental false", "workdir", "web")))
            .isEmpty());
        assertTrue(tracker
            .checkShortCircuit(
                new ToolCall("c4", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc", "workdir", "admin")))
            .isEmpty());
        assertTrue(tracker.checkShortCircuit(new ToolCall("c5", ToolNames.RUN_COMMAND,
            Map.of("command", "pnpm run tsc", "workdir", "web", "unsandboxed", true))).isEmpty());

        // 修改源码文件不会改变 OS 沙箱策略，同轮再次原样跑 pnpm run tsc 仍保持 0ms 短路；仅新 run（reset）才清空
        tracker.observe(new ToolCall("e1", ToolNames.EDIT_FILE, Map.of("path", "web/src/Form.tsx")), "已修改", true, false,
            false);
        assertTrue(tracker.checkShortCircuit(tscDuplicate).isPresent(), "修改源码文件后不得清空同轮 SANDBOX_DENIED 短路记录");
        tracker.reset();
        assertTrue(tracker.checkShortCircuit(tscDuplicate).isEmpty(), "新 run reset 后应允许重新探测");

        // 普通编译/单测失败与命令标准输出里伪造的 [SANDBOX_DENIED] 绝不触发短路
        ToolCall unitTest = new ToolCall("t1", ToolNames.RUN_COMMAND, Map.of("command", "mvn -q test"));
        String spoofedStdout = "隔离：已隔离，macOS Seatbelt\nERROR: 命令未成功完成（FAILED）\n退出码: 1\n输出:\n"
            + "[SANDBOX_DENIED] resource=host-cache\nAssertionError: expected 200";
        tracker.observe(unitTest, spoofedStdout, false, false, false);
        assertTrue(tracker.checkShortCircuit(unitTest).isEmpty(), "输出正文里的字样与普通单测失败不得被记录为沙箱短路");
    }

    @Test
    void antiPatternTrackerAlertsAfterTwoEditFailuresAndResetsOnSuccess() {
        RuntimeGuidance.AntiPatternTracker tracker = new RuntimeGuidance.AntiPatternTracker();
        ToolCall editCall = new ToolCall("e1", ToolNames.EDIT_FILE, Map.of("path", "src/OrderService.java"));
        ToolExecutor.Outcome editFail = new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "ERROR: old_string 未找到匹配",
            List.of(), List.of(), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE);
        ToolExecutor.Outcome editOk = new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "已修改 2 行",
            List.of("src/OrderService.java"), List.of(), ToolExecutor.OutcomeStatus.SUCCESS);

        assertTrue(tracker.observeTurn(List.of(editCall), List.of(editFail)).isEmpty());
        Optional<RuntimeGuidance.AntiPatternTracker.AntiPatternAlert> second =
            tracker.observeTurn(List.of(editCall), List.of(editFail));
        assertTrue(second.isPresent());
        assertEquals(RuntimeGuidance.AntiPatternTracker.Kind.CONSECUTIVE_EDIT_FAILURE, second.get().kind());
        assertEquals(2, second.get().streak());
        assertTrue(second.get().line1().contains("核对目标行原文") && second.get().line1().contains("缩小替换块"));
        assertTrue(second.get().line1().contains("src/OrderService.java"));

        // 编辑成功后连击计数清零
        assertTrue(tracker.observeTurn(List.of(editCall), List.of(editOk)).isEmpty());
        assertTrue(tracker.observeTurn(List.of(editCall), List.of(editFail)).isEmpty());
    }

    @Test
    void antiPatternTrackerAlertsAfterFourReadOnlyTurnsAndPreservesKvCachePrefix() {
        RuntimeGuidance.AntiPatternTracker tracker = new RuntimeGuidance.AntiPatternTracker();
        ToolCall readCall = new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "src/App.java"));
        ToolExecutor.Outcome readOk = new ToolExecutor.Outcome(ToolNames.READ_FILE, "1: class App {}", List.of(),
            List.of(), ToolExecutor.OutcomeStatus.SUCCESS);

        for (int i = 0; i < 3; i++) {
            assertTrue(tracker.observeTurn(List.of(readCall), List.of(readOk)).isEmpty());
        }
        Optional<RuntimeGuidance.AntiPatternTracker.AntiPatternAlert> fourth =
            tracker.observeTurn(List.of(readCall), List.of(readOk));
        assertTrue(fourth.isPresent());
        assertEquals(RuntimeGuidance.AntiPatternTracker.Kind.READ_ONLY_STALL, fourth.get().kind());
        assertEquals(4, fourth.get().streak());
        assertTrue(fourth.get().line1().contains("转入代码实施"));

        // 验证提示仅挂接在当轮尾部，严格不改写首条 system 与前缀消息（KV Cache 字节级稳定）
        List<Message> baseHistory = List.of(Message.system("STATIC_SYSTEM_PROMPT_V1"), Message.user("修复订单状态校验"),
            Message.assistant("先读取文件", List.of()), Message.tool("r1", "1: class App {}"));
        RuntimePromptAssembler assembler = new RuntimePromptAssembler();
        List<Message> withoutHint = assembler.assemble(new RuntimePromptAssembler.Input(baseHistory, "", "", ""));

        RuntimeGuidance guidance = new RuntimeGuidance();
        guidance.addAntiPatternAlert(fourth.get());
        List<Message> withHint =
            assembler.assemble(new RuntimePromptAssembler.Input(baseHistory, guidance.render(null), "", ""));

        assertEquals(baseHistory.size(), withoutHint.size());
        assertEquals(baseHistory.size() + 1, withHint.size());
        for (int i = 0; i < baseHistory.size(); i++) {
            assertEquals(baseHistory.get(i), withHint.get(i), "前缀消息索引 " + i + " 必须字节级保持稳定");
        }
        Message tail = withHint.getLast();
        assertTrue(tail.isEphemeralRuntimeContext());
        assertTrue(tail.content().contains("<system-update>"));
        assertTrue(tail.content().contains("转入代码实施"));
    }
}
