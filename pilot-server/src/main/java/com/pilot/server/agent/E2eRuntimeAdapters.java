package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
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
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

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

    private record ActionSequenceResult(RuntimeCounts counts, E2eSpecRunner.BrowserAssertionResult failure) {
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
        RunCommandTool.DirectArgvLaunch launch =
            RunCommandTool.prepareDirectArgv(ctx.paths(), workingDir, argv, ctx.sandboxEnabled(), ctx.sandboxMode());
        if (launch.error() != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, launch.error());
        }
        if (ctx.taskManager() == null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, "命令任务管理器不可用");
        }
        long timeoutMs =
            Math.max(100L, timeout == null ? E2eAcceptanceSpec.DEFAULT_STEP_TIMEOUT_MS : timeout.toMillis());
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
            return GoalE2eEvidence.isBrowserUnavailableText(msg) ? E2eSpecRunner.BrowserAssertionResult.unavailable(msg)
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
        String mainUrlError = validateLoopbackUrl(check.url());
        if (mainUrlError != null) {
            return new E2eSpecRunner.BrowserAssertionResult(true, false, "", 0, 0, 0, false, false, mainUrlError);
        }
        ToolResult nav = browser.executeResult(Map.of("action", "navigate", "url", check.url()));
        if (isToolError(nav)) {
            return GoalE2eEvidence.isBrowserUnavailableText(nav.text())
                ? E2eSpecRunner.BrowserAssertionResult.unavailable(nav.text())
                : new E2eSpecRunner.BrowserAssertionResult(true, false, "", 0, 0, 0, false, false, nav.text());
        }
        BrowserTool.BrowserRuntimeHealth navHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts accumulated = RuntimeCounts.of(navHealth);
        if (isBlockedOrErrorHealth(navHealth)) {
            return new E2eSpecRunner.BrowserAssertionResult(true, false, "", accumulated.consoleErrors(),
                accumulated.pageErrors(), accumulated.failedRequests(), false, false,
                nonBlankOr(nav.text(), "页面导航被拦截或出错"));
        }
        ActionSequenceResult actionOutcome = executeBrowserActions(browser, check.actions(), accumulated);
        if (actionOutcome.failure() != null) {
            return actionOutcome.failure();
        }
        PageSnapshot first = capturePageSnapshot(browser, actionOutcome.counts());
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

    private static ActionSequenceResult executeBrowserActions(BrowserTool browser,
        List<E2eAcceptanceSpec.BrowserAction> actions, RuntimeCounts initialCounts) {
        RuntimeCounts accumulated = initialCounts == null ? RuntimeCounts.ZERO : initialCounts;
        if (actions == null || actions.isEmpty()) {
            return new ActionSequenceResult(accumulated, null);
        }
        if (actions.size() > E2eAcceptanceSpec.MAX_BROWSER_ACTIONS) {
            String msg = "浏览器交互步数超过硬上限（" + actions.size() + " > " + E2eAcceptanceSpec.MAX_BROWSER_ACTIONS + "）";
            return new ActionSequenceResult(accumulated,
                new E2eSpecRunner.BrowserAssertionResult(true, false, "", accumulated.consoleErrors(),
                    accumulated.pageErrors(), accumulated.failedRequests(), false, false, msg));
        }
        for (int i = 0; i < actions.size(); i++) {
            int stepNo = i + 1;
            E2eAcceptanceSpec.BrowserAction action = actions.get(i);
            String validationError = validateActionBeforeRun(action);
            if (validationError != null) {
                String actionName = action == null ? "null" : nonBlankOr(action.action(), "unknown");
                return new ActionSequenceResult(accumulated,
                    actionFailure(accumulated, stepNo, actionName, validationError));
            }
            Map<String, Object> args = buildBrowserActionArgs(action);
            ToolResult result = browser.executeResult(args);
            BrowserTool.BrowserRuntimeHealth health = browser.lastRuntimeHealth().orElse(null);
            accumulated = accumulated.maxWith(RuntimeCounts.of(health));
            if (isToolError(result)) {
                String errText = result == null || result.text() == null ? "动作执行返回空结果" : result.text();
                E2eSpecRunner.BrowserAssertionResult failure = GoalE2eEvidence.isBrowserUnavailableText(errText)
                    ? E2eSpecRunner.BrowserAssertionResult.unavailable(errText)
                    : actionFailure(accumulated, stepNo, action.action(), errText);
                return new ActionSequenceResult(accumulated, failure);
            }
            if (isBlockedOrErrorHealth(health)) {
                String reason = nonBlankOr(result.text(), "动作被拦截或运行态异常: " + health.status());
                return new ActionSequenceResult(accumulated,
                    actionFailure(accumulated, stepNo, action.action(), reason));
            }
        }
        return new ActionSequenceResult(accumulated, null);
    }

    private static String validateActionBeforeRun(E2eAcceptanceSpec.BrowserAction action) {
        if (action == null) {
            return "交互动作不能为空";
        }
        if (!E2eAcceptanceSpec.ALLOWED_BROWSER_ACTIONS.contains(action.action())) {
            return "不支持的浏览器交互动作（仅允许 fill/click/press/select/wait/navigate）: " + action.action();
        }
        if ("navigate".equals(action.action())) {
            return validateLoopbackUrl(action.url());
        }
        return null;
    }

    private static String validateLoopbackUrl(String url) {
        try {
            E2eSpecRunner.validateLoopbackUri(url);
            return null;
        } catch (IllegalArgumentException | SecurityException e) {
            return e.getMessage() == null || e.getMessage().isBlank() ? "非法的本机回环 URL: " + url : e.getMessage();
        }
    }

    private static Map<String, Object> buildBrowserActionArgs(E2eAcceptanceSpec.BrowserAction action) {
        Map<String, Object> args = new LinkedHashMap<>();
        String type = action.action();
        args.put("action", type);
        switch (type) {
            case "fill" -> {
                putLocatorArgs(args, action);
                if (action.text() != null) {
                    args.put("text", action.text());
                }
            }
            case "click" -> putLocatorArgs(args, action);
            case "press" -> putIfNotBlank(args, "key", action.key());
            case "select" -> {
                putLocatorArgs(args, action);
                if (action.values() != null) {
                    args.put("values", action.values());
                }
            }
            case "wait" -> putWaitArgs(args, action);
            case "navigate" -> putIfNotBlank(args, "url", action.url());
            default -> throw new IllegalArgumentException("不支持的浏览器交互动作: " + type);
        }
        return args;
    }

    private static void putLocatorArgs(Map<String, Object> args, E2eAcceptanceSpec.BrowserAction action) {
        putIfNotBlank(args, "selector", action.selector());
        putIfNotBlank(args, "targetText", action.targetText());
        putIfNotBlank(args, "role", action.role());
        if (action.exact() != null) {
            args.put("exact", action.exact());
        }
    }

    private static void putWaitArgs(Map<String, Object> args, E2eAcceptanceSpec.BrowserAction action) {
        boolean hasCondition = false;
        if (action.text() != null && !action.text().isBlank()) {
            args.put("text", action.text());
            hasCondition = true;
        } else if (action.targetText() != null && !action.targetText().isBlank()) {
            args.put("text", action.targetText());
            hasCondition = true;
        }
        if (action.selector() != null && !action.selector().isBlank()) {
            args.put("selector", action.selector());
            hasCondition = true;
        }
        if (action.url() != null && !action.url().isBlank()) {
            args.put("url", action.url());
            hasCondition = true;
        }
        putIfNotBlank(args, "state", action.state());
        if (action.ms() != null) {
            args.put("ms", action.ms());
        } else if (!hasCondition) {
            args.put("ms", action.effectiveWaitMs());
        }
    }

    private static void putIfNotBlank(Map<String, Object> args, String key, String value) {
        if (value != null && !value.isBlank()) {
            args.put(key, value);
        }
    }

    private static E2eSpecRunner.BrowserAssertionResult actionFailure(RuntimeCounts counts, int stepNo, String action,
        String reason) {
        String detail = "浏览器交互步骤 #" + stepNo + "（" + action + "）失败: " + nonBlankOr(reason, "未知错误");
        return new E2eSpecRunner.BrowserAssertionResult(true, false, "", counts.consoleErrors(), counts.pageErrors(),
            counts.failedRequests(), false, false, detail);
    }

    private static E2eSpecRunner.BrowserAssertionResult verifyReloadPersistence(BrowserTool browser,
        E2eAcceptanceSpec.BrowserAssertionCheck check, PageSnapshot first) {
        RuntimeCounts firstCounts = first.counts();
        ToolResult reload = browser.executeResult(Map.of("action", "reload"));
        BrowserTool.BrowserRuntimeHealth reloadHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts afterReloadCounts = firstCounts.maxWith(RuntimeCounts.of(reloadHealth));
        if (isToolError(reload) || isBlockedOrErrorHealth(reloadHealth)) {
            return new E2eSpecRunner.BrowserAssertionResult(true, true, first.pageText(),
                afterReloadCounts.consoleErrors(), afterReloadCounts.pageErrors(), afterReloadCounts.failedRequests(),
                first.layoutPassed(), false,
                appendDetail(first.detail(), "刷新页面失败: " + nonBlankOr(reload == null ? "" : reload.text(), "刷新被拦截或出错")));
        }
        PageSnapshot after = capturePageSnapshot(browser, RuntimeCounts.ZERO);
        if (after.unavailableReason() != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(after.unavailableReason());
        }
        RuntimeCounts merged = afterReloadCounts.maxWith(after.counts());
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

    private static PageSnapshot capturePageSnapshot(BrowserTool browser, RuntimeCounts priorCounts) {
        RuntimeCounts baseCounts = priorCounts == null ? RuntimeCounts.ZERO : priorCounts;
        ToolResult snapshot = browser.executeResult(Map.of("action", "snapshot"));
        BrowserTool.BrowserRuntimeHealth snapHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts snapCounts = baseCounts.maxWith(RuntimeCounts.of(snapHealth));
        if (isToolError(snapshot)) {
            return GoalE2eEvidence.isBrowserUnavailableText(snapshot.text()) ? PageSnapshot.unavailable(snapshot.text())
                : PageSnapshot.unreachable(snapCounts, nonBlankOr(snapshot.text(), "页面快照采集失败"));
        }
        if (isBlockedOrErrorHealth(snapHealth)) {
            return PageSnapshot.unreachable(snapCounts,
                nonBlankOr(snapshot.text(), "页面快照被拦截或异常: " + snapHealth.status()));
        }
        ToolResult inspect = browser.executeResult(Map.of("action", "inspect", "layout", true));
        if (isToolError(inspect) && GoalE2eEvidence.isBrowserUnavailableText(inspect.text())) {
            return PageSnapshot.unavailable(inspect.text());
        }
        BrowserTool.BrowserRuntimeHealth inspHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts inspectJsonCounts = parseInspectRuntimeCounts(inspect == null ? null : inspect.text());
        RuntimeCounts counts = snapCounts.maxWith(RuntimeCounts.of(inspHealth)).maxWith(inspectJsonCounts);
        boolean inspectHealthy = !isToolError(inspect) && !isBlockedOrErrorHealth(inspHealth);
        boolean layoutPassed = inspectHealthy && inspHealth != null && Boolean.TRUE.equals(inspHealth.layoutPass());
        String pageText = snapshot.text() == null ? "" : snapshot.text();
        String detail = "consoleErrors=" + counts.consoleErrors() + ", pageErrors=" + counts.pageErrors()
            + ", failedRequests=" + counts.failedRequests() + ", layoutPassed=" + layoutPassed;
        if (!inspectHealthy) {
            detail = appendDetail(detail, nonBlankOr(inspect == null ? "" : inspect.text(), "inspect 布局检查失败或被拦截"));
        }
        return new PageSnapshot(true, pageText, counts, layoutPassed, detail, null);
    }

    private static RuntimeCounts parseInspectRuntimeCounts(String text) {
        if (text == null || text.isBlank()) {
            return RuntimeCounts.ZERO;
        }
        String firstLine = text.strip().lines().findFirst().orElse("").strip();
        if (!firstLine.startsWith("{")) {
            return RuntimeCounts.ZERO;
        }
        try {
            JsonNode root = Jsons.mapper().readTree(firstLine);
            JsonNode counts = root.path("layoutAudit").path("counts");
            if (!counts.isObject()) {
                return RuntimeCounts.ZERO;
            }
            return new RuntimeCounts(Math.max(0, counts.path("consoleErrors").asInt(0)),
                Math.max(0, counts.path("pageErrors").asInt(0)), Math.max(0, counts.path("failedRequests").asInt(0)));
        } catch (RuntimeException e) {
            log.debug("解析 inspect 布局审计 JSON 运行态计数失败: {}", e.getMessage());
            return RuntimeCounts.ZERO;
        }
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
