package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.workspace.PathValidator;

import lombok.extern.slf4j.Slf4j;

/**
 * {@code run_e2e_spec} 的生产运行适配器：
 * <ul>
 *   <li>受限命令执行器：复用 {@link RunCommandTool#prepareDirectArgv} 与 {@link CommandTaskManager}，
 *       严格遵守 {@code CommandPolicy}、工作区边界、OS 沙箱与超时进程树回收；</li>
 *   <li>真实浏览器断言执行器：在隔离会话中通过 {@link BrowserTool} 执行导航、{@code observe}、
 *       {@code inspect(layout=true)} 与可选刷新持久化复核，浏览器不可用时优雅降级不空转。</li>
 * </ul>
 */
@Slf4j
final class E2eRuntimeAdapters {
    private static final long POLL_INTERVAL_MS = 25L;
    private static final int LOG_CHUNK_LIMIT = 32_000;
    private static final int MAX_CAPTURED_OUTPUT_CHARS = 256 * 1024;

    private record CommandContext(CommandTaskManager taskManager, String sessionId, PathValidator paths,
        BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
    }

    private record BrowserContext(BrowserBackend backend, String sessionId, String runId, PathValidator paths,
        BrowserEvidenceRecorder evidenceRecorder, Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
    }

    private record RuntimeCounts(int consoleErrors, int pageErrors, int failedRequests) {
        static final RuntimeCounts ZERO = new RuntimeCounts(0, 0, 0);

        static RuntimeCounts of(BrowserTool.BrowserRuntimeHealth health) {
            return health == null ? ZERO
                : new RuntimeCounts(health.consoleErrors(), health.pageErrors(), health.failedRequests());
        }

        RuntimeCounts maxWith(RuntimeCounts other) {
            return new RuntimeCounts(Math.max(consoleErrors, other.consoleErrors),
                Math.max(pageErrors, other.pageErrors), Math.max(failedRequests, other.failedRequests));
        }
    }

    private record PageSnapshot(boolean reachable, String pageText, RuntimeCounts counts, boolean layoutPassed,
        String detail, String unavailableReason) {
        static PageSnapshot unavailable(String reason) {
            return new PageSnapshot(false, "", RuntimeCounts.ZERO, false, "", reason);
        }

        static PageSnapshot unreachable(RuntimeCounts counts, String reason) {
            return new PageSnapshot(false, "", counts, false, reason, null);
        }
    }

    private E2eRuntimeAdapters() {
    }

    static E2eSpecRunner.CommandExecutor commandExecutor(CommandTaskManager taskManager, String sessionId,
        PathValidator paths, BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
        CommandContext ctx = new CommandContext(taskManager, sessionId, paths, sandboxEnabled, sandboxMode);
        return (workingDir, argv, timeout) -> executeCommand(ctx, workingDir, argv, timeout);
    }

    static E2eSpecRunner.BrowserAssertionExecutor browserAssertionExecutor(BrowserBackend backend, String sessionId,
        String runId, PathValidator paths, BrowserEvidenceRecorder evidenceRecorder,
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
        BrowserContext ctx = new BrowserContext(backend, sessionId, runId, paths, evidenceRecorder, healthListener);
        return (check, timeout) -> executeBrowserAssertion(ctx, check);
    }

    private static E2eSpecRunner.CommandExecutionResult executeCommand(CommandContext ctx, Path workingDir,
        List<String> argv, Duration timeout) {
        RunCommandTool.DirectArgvLaunch launch = RunCommandTool.prepareDirectArgv(ctx.paths(), workingDir, argv,
            ctx.sandboxEnabled(), ctx.sandboxMode());
        if (launch.error() != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, launch.error());
        }
        if (ctx.taskManager() == null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, "命令任务管理器不可用");
        }
        long timeoutMs = Math.max(100L, timeout == null ? E2eAcceptanceSpec.DEFAULT_STEP_TIMEOUT_MS : timeout.toMillis());
        CommandTaskManager.Task started;
        try {
            started = ctx.taskManager().start(ctx.sessionId(), launch.displayCommand(), launch.builder(), false,
                timeoutMs, null, false, null);
        } catch (RuntimeException e) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false,
                "启动受限命令失败: " + SecretScrubber.scrub(String.valueOf(e.getMessage())));
        }
        return awaitCommand(ctx.taskManager(), ctx.sessionId(), started, timeoutMs);
    }

    private static E2eSpecRunner.CommandExecutionResult awaitCommand(CommandTaskManager taskManager, String sessionId,
        CommandTaskManager.Task started, long timeoutMs) {
        String taskId = started.taskId();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        CommandTaskManager.Task current = started;
        while (isActive(current)) {
            if (Thread.currentThread().isInterrupted()) {
                stopQuietly(taskManager, sessionId, taskId);
                Thread.currentThread().interrupt();
                return new E2eSpecRunner.CommandExecutionResult(-1, readAllLogs(taskManager, sessionId, taskId), "",
                    false, "命令执行被中断");
            }
            if (System.nanoTime() >= deadlineNanos) {
                stopQuietly(taskManager, sessionId, taskId);
                return new E2eSpecRunner.CommandExecutionResult(-1, readAllLogs(taskManager, sessionId, taskId), "",
                    true, "");
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                stopQuietly(taskManager, sessionId, taskId);
                Thread.currentThread().interrupt();
                return new E2eSpecRunner.CommandExecutionResult(-1, readAllLogs(taskManager, sessionId, taskId), "",
                    false, "命令执行被中断");
            }
            CommandTaskManager.Task next = taskManager.get(sessionId, taskId);
            if (next == null) {
                break;
            }
            current = next;
        }
        String output = readAllLogs(taskManager, sessionId, taskId);
        if (current != null && CommandTaskStatus.TIMED_OUT.is(current.status())) {
            return new E2eSpecRunner.CommandExecutionResult(-1, output, "", true, "");
        }
        int exitCode = current != null && current.exitCode() != null ? current.exitCode() : -1;
        String error = current != null && CommandTaskStatus.CANCELLED.is(current.status())
            ? (current.reason().isBlank() ? "命令已取消" : current.reason()) : "";
        return new E2eSpecRunner.CommandExecutionResult(exitCode, output, "", false, error);
    }

    private static E2eSpecRunner.BrowserAssertionResult executeBrowserAssertion(BrowserContext ctx,
        E2eAcceptanceSpec.BrowserAssertionCheck check) {
        String unavailableReason = checkBackendAvailability(ctx.backend());
        if (unavailableReason != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(unavailableReason);
        }
        String browserSessionId = ctx.sessionId() + "::e2e::" + UUID.randomUUID().toString().substring(0, 8);
        BrowserTool browser = new BrowserTool(ctx.backend(), browserSessionId, ctx.paths())
            .withRunContext(ctx.sessionId(), ctx.runId(), "e2e").withAllowEvaluate(false)
            .withAutonomousLocalFence(() -> true).withEvidenceRecorder(ctx.evidenceRecorder())
            .withRuntimeHealthListener(ctx.healthListener());
        try {
            return runBrowserScenario(browser, check);
        } catch (RuntimeException e) {
            log.debug("执行 E2E 浏览器断言异常 url={}: {}", check.url(), e.getMessage());
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return GoalE2eEvidence.isBrowserUnavailableText(msg)
                ? E2eSpecRunner.BrowserAssertionResult.unavailable(msg)
                : new E2eSpecRunner.BrowserAssertionResult(true, false, "", 0, 0, 0, false, false, msg);
        } finally {
            closeBrowserSessionQuietly(ctx.backend(), browserSessionId);
        }
    }

    private static String checkBackendAvailability(BrowserBackend backend) {
        if (backend == null) {
            return "浏览器运行时未启用";
        }
        try {
            Availability availability = backend.availability();
            if (availability == null || !availability.available()) {
                return availability == null || availability.reason().isBlank() ? "浏览器当前不可用" : availability.reason();
            }
            return null;
        } catch (RuntimeException e) {
            return "浏览器能力探测失败: " + e.getMessage();
        }
    }

    private static E2eSpecRunner.BrowserAssertionResult runBrowserScenario(BrowserTool browser,
        E2eAcceptanceSpec.BrowserAssertionCheck check) {
        ToolResult nav = browser.executeResult(Map.of("action", "navigate", "url", check.url()));
        if (isToolError(nav)) {
            return GoalE2eEvidence.isBrowserUnavailableText(nav.text())
                ? E2eSpecRunner.BrowserAssertionResult.unavailable(nav.text())
                : new E2eSpecRunner.BrowserAssertionResult(true, false, "", 0, 0, 0, false, false, nav.text());
        }
        BrowserTool.BrowserRuntimeHealth navHealth = browser.lastRuntimeHealth().orElse(null);
        if (isBlockedOrErrorHealth(navHealth)) {
            return new E2eSpecRunner.BrowserAssertionResult(true, false, "", 0, 0, 0, false, false,
                nonBlankOr(nav.text(), "页面导航被拦截或出错"));
        }
        PageSnapshot first = capturePageSnapshot(browser);
        if (first.unavailableReason() != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(first.unavailableReason());
        }
        if (!first.reachable()) {
            RuntimeCounts c = first.counts();
            return new E2eSpecRunner.BrowserAssertionResult(true, false, "", c.consoleErrors(), c.pageErrors(),
                c.failedRequests(), false, false, first.detail());
        }
        if (!check.checkReloadPersistence()) {
            RuntimeCounts c = first.counts();
            return new E2eSpecRunner.BrowserAssertionResult(true, true, first.pageText(), c.consoleErrors(),
                c.pageErrors(), c.failedRequests(), first.layoutPassed(), true, first.detail());
        }
        return verifyReloadPersistence(browser, check, first);
    }

    private static E2eSpecRunner.BrowserAssertionResult verifyReloadPersistence(BrowserTool browser,
        E2eAcceptanceSpec.BrowserAssertionCheck check, PageSnapshot first) {
        RuntimeCounts firstCounts = first.counts();
        ToolResult reload = browser.executeResult(Map.of("action", "reload"));
        if (isToolError(reload)) {
            return new E2eSpecRunner.BrowserAssertionResult(true, true, first.pageText(), firstCounts.consoleErrors(),
                firstCounts.pageErrors(), firstCounts.failedRequests(), first.layoutPassed(), false,
                appendDetail(first.detail(), "刷新页面失败: " + reload.text()));
        }
        PageSnapshot after = capturePageSnapshot(browser);
        if (after.unavailableReason() != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(after.unavailableReason());
        }
        RuntimeCounts merged = firstCounts.maxWith(after.counts());
        if (!after.reachable()) {
            return new E2eSpecRunner.BrowserAssertionResult(true, true, first.pageText(), merged.consoleErrors(),
                merged.pageErrors(), merged.failedRequests(), false, false,
                appendDetail(first.detail(), "刷新后页面采样失败: " + after.detail()));
        }
        boolean layoutPassed = first.layoutPassed() && after.layoutPassed();
        boolean persisted = reloadSatisfiesCheck(after, check);
        String detail = persisted ? first.detail() : appendDetail(first.detail(), "刷新后页面状态/文本未满足持久化断言");
        return new E2eSpecRunner.BrowserAssertionResult(true, true, first.pageText(), merged.consoleErrors(),
            merged.pageErrors(), merged.failedRequests(), layoutPassed, persisted, detail);
    }

    private static boolean reloadSatisfiesCheck(PageSnapshot after, E2eAcceptanceSpec.BrowserAssertionCheck check) {
        RuntimeCounts c = after.counts();
        return after.reachable()
            && matchesTextExpectations(after.pageText(), check.expectVisibleText(), check.expectAbsentText())
            && (!check.checkZeroConsoleErrors() || c.consoleErrors() == 0)
            && (!check.checkZeroPageErrors() || c.pageErrors() == 0)
            && (!check.checkZeroFailedRequests() || c.failedRequests() == 0)
            && (!check.checkLayoutPassed() || after.layoutPassed());
    }

    private static PageSnapshot capturePageSnapshot(BrowserTool browser) {
        ToolResult snapshot = browser.executeResult(Map.of("action", "snapshot"));
        BrowserTool.BrowserRuntimeHealth snapHealth = browser.lastRuntimeHealth().orElse(null);
        if (isToolError(snapshot)) {
            return GoalE2eEvidence.isBrowserUnavailableText(snapshot.text())
                ? PageSnapshot.unavailable(snapshot.text())
                : PageSnapshot.unreachable(RuntimeCounts.of(snapHealth), nonBlankOr(snapshot.text(), "页面快照采集失败"));
        }
        if (isBlockedOrErrorHealth(snapHealth)) {
            return PageSnapshot.unreachable(RuntimeCounts.of(snapHealth),
                nonBlankOr(snapshot.text(), "页面快照被拦截或异常: " + snapHealth.status()));
        }
        ToolResult inspect = browser.executeResult(Map.of("action", "inspect", "layout", true));
        if (isToolError(inspect) && GoalE2eEvidence.isBrowserUnavailableText(inspect.text())) {
            return PageSnapshot.unavailable(inspect.text());
        }
        BrowserTool.BrowserRuntimeHealth inspHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts counts = RuntimeCounts.of(snapHealth).maxWith(RuntimeCounts.of(inspHealth));
        boolean inspectHealthy = !isToolError(inspect) && !isBlockedOrErrorHealth(inspHealth);
        boolean layoutPassed = inspectHealthy && inspHealth != null && Boolean.TRUE.equals(inspHealth.layoutPass());
        String pageText = snapshot.text() == null ? "" : snapshot.text();
        String detail = "consoleErrors=" + counts.consoleErrors() + ", pageErrors=" + counts.pageErrors()
            + ", failedRequests=" + counts.failedRequests() + ", layoutPassed=" + layoutPassed;
        if (!inspectHealthy) {
            detail = appendDetail(detail, nonBlankOr(inspect.text(), "inspect 布局检查失败或被拦截"));
        }
        return new PageSnapshot(true, pageText, counts, layoutPassed, detail, null);
    }

    private static boolean isBlockedOrErrorHealth(BrowserTool.BrowserRuntimeHealth health) {
        if (health == null) {
            return false;
        }
        return health.observationFailed() || "blocked".equals(health.status()) || "error".equals(health.status());
    }

    private static String nonBlankOr(String text, String fallback) {
        return text == null || text.isBlank() ? fallback : text.strip();
    }

    private static boolean matchesTextExpectations(String text, List<String> expected, List<String> absent) {
        String content = text == null ? "" : text;
        for (String needle : expected) {
            if (needle != null && !needle.isEmpty() && !content.contains(needle)) {
                return false;
            }
        }
        for (String forbidden : absent) {
            if (forbidden != null && !forbidden.isEmpty() && content.contains(forbidden)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isToolError(ToolResult result) {
        return result == null || result.text() == null || result.text().startsWith("ERROR:");
    }

    private static String appendDetail(String base, String extra) {
        if (extra == null || extra.isBlank()) {
            return base == null ? "" : base;
        }
        return base == null || base.isBlank() ? extra : base + "；" + extra;
    }

    private static boolean isActive(CommandTaskManager.Task task) {
        return task != null
            && (CommandTaskStatus.RUNNING.is(task.status()) || CommandTaskStatus.STOPPING.is(task.status()));
    }

    private static void stopQuietly(CommandTaskManager taskManager, String sessionId, String taskId) {
        try {
            taskManager.stop(sessionId, taskId);
        } catch (RuntimeException e) {
            log.debug("停止超时 E2E 命令任务 {} 失败: {}", taskId, e.getMessage());
        }
    }

    private static void closeBrowserSessionQuietly(BrowserBackend backend, String browserSessionId) {
        try {
            backend.closeSession(browserSessionId);
        } catch (RuntimeException e) {
            log.debug("关闭 E2E 隔离浏览器会话 {} 失败: {}", browserSessionId, e.getMessage());
        }
    }

    private static String readAllLogs(CommandTaskManager taskManager, String sessionId, String taskId) {
        StringBuilder out = new StringBuilder();
        long offset = 0L;
        while (out.length() < MAX_CAPTURED_OUTPUT_CHARS) {
            CommandTaskManager.LogChunk chunk = taskManager.logs(sessionId, taskId, offset, LOG_CHUNK_LIMIT);
            if (chunk == null) {
                break;
            }
            if (chunk.text() != null && !chunk.text().isEmpty()) {
                out.append(chunk.text());
            }
            if (chunk.eof() || chunk.nextOffset() <= offset) {
                break;
            }
            offset = chunk.nextOffset();
        }
        return out.toString();
    }
}
