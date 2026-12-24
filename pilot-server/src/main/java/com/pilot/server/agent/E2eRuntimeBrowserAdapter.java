package com.pilot.server.agent;

import static com.pilot.server.agent.E2eRuntimeBrowserActions.failedResult;
import static com.pilot.server.agent.E2eRuntimeBrowserActions.isBlockedOrErrorHealth;
import static com.pilot.server.agent.E2eRuntimeBrowserActions.isToolError;
import static com.pilot.server.agent.E2eRuntimeBrowserActions.nonBlankOr;
import static com.pilot.server.agent.E2eRuntimeBrowserActions.validateLoopbackUrl;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.agent.E2eRuntimeBrowserActions.ActionSequenceResult;
import com.pilot.server.agent.E2eRuntimeBrowserActions.RuntimeCounts;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * {@code run_e2e_spec} 的真实浏览器断言运行适配器：在隔离会话中执行导航、
 * {@code snapshot}/{@code inspect(layout=true)} 采样与刷新持久化复核，交互动作序列委托给 {@link E2eRuntimeBrowserActions}。
 */
@Slf4j
final class E2eRuntimeBrowserAdapter {

    private E2eRuntimeBrowserAdapter() {
    }

    @Getter
    private static class BrowserContext {

        private final BrowserBackend backend; // 底层浏览器驱动后端
        private final String sessionId; // 所属业务会话 ID
        private final String runId; // 所属运行 ID
        private final PathValidator paths; // 工作区路径边界校验器
        private final BrowserEvidenceRecorder evidenceRecorder; // 浏览器证据落盘器
        private final Consumer<BrowserTool.BrowserRuntimeHealth> healthListener; // 运行态健康回调

        BrowserContext(BrowserBackend backend, String sessionId, String runId, PathValidator paths,
            BrowserEvidenceRecorder evidenceRecorder, Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
            this.backend = backend;
            this.sessionId = sessionId;
            this.runId = runId;
            this.paths = paths;
            this.evidenceRecorder = evidenceRecorder;
            this.healthListener = healthListener;
        }
    }

    @Getter
    private static class PageSnapshot {

        private final boolean reachable; // 页面是否可达
        private final String pageText; // 页面快照文本
        private final RuntimeCounts counts; // 合并后的运行态错误计数
        private final boolean layoutPassed; // 布局审计是否通过
        private final String detail; // 采样诊断详情
        private final String unavailableReason; // 浏览器不可用原因（可用时为 null）

        PageSnapshot(boolean reachable, String pageText, RuntimeCounts counts, boolean layoutPassed, String detail,
            String unavailableReason) {
            this.reachable = reachable;
            this.pageText = pageText;
            this.counts = counts;
            this.layoutPassed = layoutPassed;
            this.detail = detail;
            this.unavailableReason = unavailableReason;
        }

        static PageSnapshot unavailable(String reason) {
            return new PageSnapshot(false, "", RuntimeCounts.ZERO, false, "", reason);
        }

        static PageSnapshot unreachable(RuntimeCounts counts, String reason) {
            return new PageSnapshot(false, "", counts, false, reason, null);
        }
    }

    static E2eSpecRunner.BrowserAssertionExecutor browserAssertionExecutor(BrowserBackend backend, String sessionId,
        String runId, PathValidator paths, BrowserEvidenceRecorder evidenceRecorder,
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
        BrowserContext ctx = new BrowserContext(backend, sessionId, runId, paths, evidenceRecorder, healthListener);
        return (check, timeout) -> executeBrowserAssertion(ctx, check);
    }

    private static E2eSpecRunner.BrowserAssertionResult executeBrowserAssertion(BrowserContext ctx,
        E2eAcceptanceSpec.BrowserAssertionCheck check) {
        String unavailableReason = checkBackendAvailability(ctx.getBackend());
        if (unavailableReason != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(unavailableReason);
        }
        String browserSessionId = ctx.getSessionId() + "::e2e::" + UUID.randomUUID().toString().substring(0, 8);
        BrowserTool browser = new BrowserTool(ctx.getBackend(), browserSessionId, ctx.getPaths())
            .withRunContext(ctx.getSessionId(), ctx.getRunId(), "e2e").withAllowEvaluate(false)
            .withAutonomousLocalFence(() -> true).withEvidenceRecorder(ctx.getEvidenceRecorder())
            .withRuntimeHealthListener(ctx.getHealthListener());
        try {
            return runBrowserScenario(browser, check);
        } catch (RuntimeException e) {
            log.debug("执行 E2E 浏览器断言异常 url={}: {}", check.url(), e.getMessage());
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return GoalE2eEvidence.isBrowserUnavailableText(msg) ? E2eSpecRunner.BrowserAssertionResult.unavailable(msg)
                : failedResult(RuntimeCounts.ZERO, msg);
        } finally {
            closeBrowserSessionQuietly(ctx.getBackend(), browserSessionId);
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
            return failedResult(RuntimeCounts.ZERO, mainUrlError);
        }
        ToolResult nav = browser.executeResult(Map.of("action", "navigate", "url", check.url()));
        if (isToolError(nav)) {
            return GoalE2eEvidence.isBrowserUnavailableText(nav.text())
                ? E2eSpecRunner.BrowserAssertionResult.unavailable(nav.text())
                : failedResult(RuntimeCounts.ZERO, nav.text());
        }
        BrowserTool.BrowserRuntimeHealth navHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts accumulated = RuntimeCounts.of(navHealth);
        if (isBlockedOrErrorHealth(navHealth)) {
            return failedResult(accumulated, nonBlankOr(nav.text(), "页面导航被拦截或出错"));
        }
        ActionSequenceResult actionOutcome =
            E2eRuntimeBrowserActions.executeActions(browser, check.actions(), accumulated);
        if (actionOutcome.getFailure() != null) {
            return actionOutcome.getFailure();
        }
        PageSnapshot first = capturePageSnapshot(browser, actionOutcome.getCounts());
        if (first.getUnavailableReason() != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(first.getUnavailableReason());
        }
        if (!first.isReachable()) {
            return failedResult(first.getCounts(), first.getDetail());
        }
        if (!check.checkReloadPersistence()) {
            return reachableResult(first.getPageText(), first.getCounts(), first.isLayoutPassed(), true,
                first.getDetail());
        }
        return verifyReloadPersistence(browser, check, first);
    }

    private static E2eSpecRunner.BrowserAssertionResult verifyReloadPersistence(BrowserTool browser,
        E2eAcceptanceSpec.BrowserAssertionCheck check, PageSnapshot first) {
        ToolResult reload = browser.executeResult(Map.of("action", "reload"));
        BrowserTool.BrowserRuntimeHealth reloadHealth = browser.lastRuntimeHealth().orElse(null);
        RuntimeCounts afterReloadCounts = first.getCounts().maxWith(RuntimeCounts.of(reloadHealth));
        if (isToolError(reload) || isBlockedOrErrorHealth(reloadHealth)) {
            return reachableResult(first.getPageText(), afterReloadCounts, first.isLayoutPassed(), false,
                appendDetail(first.getDetail(),
                    "刷新页面失败: " + nonBlankOr(reload == null ? "" : reload.text(), "刷新被拦截或出错")));
        }
        PageSnapshot after = capturePageSnapshot(browser, RuntimeCounts.ZERO);
        if (after.getUnavailableReason() != null) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(after.getUnavailableReason());
        }
        RuntimeCounts merged = afterReloadCounts.maxWith(after.getCounts());
        if (!after.isReachable()) {
            return reachableResult(first.getPageText(), merged, false, false,
                appendDetail(first.getDetail(), "刷新后页面采样失败: " + after.getDetail()));
        }
        boolean layoutPassed = first.isLayoutPassed() && after.isLayoutPassed();
        boolean persisted = reloadSatisfiesCheck(after, check);
        String detail = persisted ? first.getDetail() : appendDetail(first.getDetail(), "刷新后页面状态/文本未满足持久化断言");
        return reachableResult(first.getPageText(), merged, layoutPassed, persisted, detail);
    }

    private static boolean reloadSatisfiesCheck(PageSnapshot after, E2eAcceptanceSpec.BrowserAssertionCheck check) {
        RuntimeCounts c = after.getCounts();
        return after.isReachable()
            && matchesTextExpectations(after.getPageText(), check.expectVisibleText(), check.expectAbsentText())
            && (!check.checkZeroConsoleErrors() || c.getConsoleErrors() == 0)
            && (!check.checkZeroPageErrors() || c.getPageErrors() == 0)
            && (!check.checkZeroFailedRequests() || c.getFailedRequests() == 0)
            && (!check.checkLayoutPassed() || after.isLayoutPassed());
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
        String detail = "consoleErrors=" + counts.getConsoleErrors() + ", pageErrors=" + counts.getPageErrors()
            + ", failedRequests=" + counts.getFailedRequests() + ", layoutPassed=" + layoutPassed;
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
            JsonNode counts = Jsons.mapper().readTree(firstLine).path("layoutAudit").path("counts");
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

    private static E2eSpecRunner.BrowserAssertionResult reachableResult(String pageText, RuntimeCounts counts,
        boolean layoutPassed, boolean persisted, String detail) {
        return new E2eSpecRunner.BrowserAssertionResult(true, true, pageText, counts.getConsoleErrors(),
            counts.getPageErrors(), counts.getFailedRequests(), layoutPassed, persisted, detail);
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

    private static String appendDetail(String base, String extra) {
        if (extra == null || extra.isBlank()) {
            return base == null ? "" : base;
        }
        return base == null || base.isBlank() ? extra : base + "；" + extra;
    }

    private static void closeBrowserSessionQuietly(BrowserBackend backend, String browserSessionId) {
        try {
            backend.closeSession(browserSessionId);
        } catch (RuntimeException e) {
            log.debug("关闭 E2E 隔离浏览器会话 {} 失败: {}", browserSessionId, e.getMessage());
        }
    }
}
