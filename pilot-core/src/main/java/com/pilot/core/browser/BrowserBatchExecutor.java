package com.pilot.core.browser;

import com.pilot.core.browser.BrowserBatchReport.RunState;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 确定性多步浏览器批量执行器（Turbo Batch）
 * <p>
 * 在单次工具调用内串行执行导航、填表、等待、点击、断言与诊断，
 * 严守同源/外网/支付/接管边界并自动脱敏密码字段，失败时立即短路并附带轨迹与视口观测。
 */
@Slf4j
final class BrowserBatchExecutor {

    private static final Set<String> INTERACTIVE_OPS = Set.of("click", "dblclick", "right_click", "hover", "fill",
            "fill_form", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "emulate",
            "upload", "switch_tab");
    private static final Set<String> PAUSE_BLOCKED_OPS = Set.of("navigate", "reload", "back", "forward", "resize",
            "click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press", "paste", "select",
            "check", "uncheck", "scroll", "drag", "dialog", "emulate", "upload", "switch_tab");

    @FunctionalInterface
    interface BatchFinalizer {
        ToolResult finish(String status, String text, String screenshotPath, Map<String, Object> metadata,
                String gateKind);
    }

    @Getter
    static class Context {
        private final BrowserBackend backend;
        private final String sessionId;
        private final PathValidator paths;
        private final Supplier<Path> nextScreenshot;
        private final BatchFinalizer finalizer;

        Context(BrowserBackend backend, String sessionId, PathValidator paths, Supplier<Path> nextScreenshot,
                BatchFinalizer finalizer) {
            this.backend = backend;
            this.sessionId = sessionId;
            this.paths = paths;
            this.nextScreenshot = nextScreenshot;
            this.finalizer = finalizer;
        }
    }

    @Getter
    private static class StepScope {
        private final boolean approvedExternal;
        private final String approvedHost;
        private final String expectedUrl;
        private final boolean fastStep;

        StepScope(boolean approvedExternal, String approvedHost, String expectedUrl, boolean fastStep) {
            this.approvedExternal = approvedExternal;
            this.approvedHost = approvedHost;
            this.expectedUrl = expectedUrl;
            this.fastStep = fastStep;
        }
    }

    private BrowserBatchExecutor() {
    }

    static ToolResult execute(Context ctx, Map<String, Object> command) {
        List<Map<String, Object>> steps = extractSteps(command);
        boolean stopOnError = !Boolean.FALSE.equals(command.get("stopOnError"));
        int delayMs = command.get("delayMs") instanceof Number n ? Math.clamp(n.intValue(), 0, 1000) : 0;
        boolean approvedExternal = Boolean.TRUE.equals(command.get("approvedExternal"));
        String approvedHost = BrowserBatchReport.str(command.get("approvedHost"));
        String expectedUrl = BrowserBatchReport.str(command.get("expected_url"));
        boolean observeAfter = Boolean.TRUE.equals(command.get("observeAfter"));

        RunState state = new RunState();
        state.setLastUrl(Copies.firstNonBlank(ctx.getBackend().currentUrl(ctx.getSessionId()), expectedUrl));
        BrowserBatchReport.collectSensitiveValues(steps, state.getSecrets());

        ctx.getBackend().setAgentControl(ctx.getSessionId(), true, "批量执行 " + steps.size() + " 步");
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = steps.get(i);
            int stepNo = i + 1;
            String op = BrowserBatchReport.str(step.get("op")).toLowerCase(Locale.ROOT);
            ToolResult guardBlocked = checkStepSafety(ctx, state, stepNo, steps.size(), op, approvedExternal,
                    approvedHost);
            if (guardBlocked != null) {
                return guardBlocked;
            }
            boolean fastStep = i + 1 < steps.size() && INTERACTIVE_OPS.contains(op);
            ToolResult failed = executeSingleStep(ctx, state, step, stepNo, steps.size(), op,
                    new StepScope(approvedExternal, approvedHost, expectedUrl, fastStep), stopOnError);
            if (failed != null) return failed;
            if (delayMs > 0 && i + 1 < steps.size()) sleepDelay(delayMs);
        }
        String freshObservation = "";
        if (observeAfter && !"observe".equals(state.getLastExecutedOp())
                && !"screenshot".equals(state.getLastExecutedOp())) {
            freshObservation = captureFreshObservation(ctx, state);
        }
        String body = BrowserBatchReport.buildSuccessText(state, steps.size(), freshObservation);
        String status = state.getFailedSteps() > 0 ? "error" : "ok";
        return ctx.getFinalizer().finish(status, body, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    static String maskSecrets(String text, List<String> secrets) {
        return BrowserBatchReport.maskSecrets(text, secrets);
    }

    private static ToolResult checkStepSafety(Context ctx, RunState state, int stepNo, int total, String op,
            boolean approvedExternal, String approvedHost) {
        if (ctx.getBackend().interactionsPaused(ctx.getSessionId()) && PAUSE_BLOCKED_OPS.contains(op)) {
            state.getTrace().add(stepNo + ". [PAUSED] " + op + ": 用户已接管浏览器");
            String text = "用户已接管浏览器并暂停了批量操作（停在第 " + stepNo + "/" + total + " 步 " + op
                    + " 前）。登录、验证码或 MFA 请由用户在当前页面完成；恢复后先重新 snapshot 验证状态。\n已完成轨迹：\n"
                    + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "manual");
        }
        String liveUrl = Copies.firstNonBlank(ctx.getBackend().currentUrl(ctx.getSessionId()), state.getLastUrl());
        if (INTERACTIVE_OPS.contains(op) && BrowserCommand.isPaymentUrl(liveUrl)) {
            state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 敏感支付页面");
            String text = "已拦截敏感支付或结账页面上的自动操作（" + liveUrl + "，批量第 " + stepNo + "/" + total
                    + " 步）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。\n已完成轨迹：\n"
                    + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "payment");
        }
        if (!approvedExternal && BrowserCommand.isExternalUrl(liveUrl)) {
            state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 未审批外网页面 " + liveUrl);
            String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步前检测到页面已跳转至未审批外网地址（" + liveUrl
                    + "），已中止后续步骤。\n已完成轨迹：\n" + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "");
        }
        if (!approvedExternal || approvedHost.isEmpty() || liveUrl.isBlank()
                || BrowserCommand.sameBatchExternalHost(BrowserCommand.hostOf(liveUrl), approvedHost)) {
            return null;
        }
        state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 越过已审批站点边界 " + liveUrl);
        String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步越过已审批外网站点边界（当前：" + liveUrl + "，预期域名："
                + approvedHost + "），已中止。\n已完成轨迹：\n" + String.join("\n", state.getTrace());
        return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    private static ToolResult executeSingleStep(Context ctx, RunState state, Map<String, Object> step, int stepNo,
            int total, String op, StepScope scope, boolean stopOnError) {
        try {
            BrowserBackend.Reply reply = runScopedStep(ctx, state, step, op, scope);
            BrowserBatchReport.recordStepSuccess(state, stepNo, op, reply);
            return null;
        } catch (BrowserBackend.BrowserException failure) {
            state.setFailedSteps(state.getFailedSteps() + 1);
            String reason = BrowserBatchReport.maskSecrets(
                    BrowserBatchReport.firstLine(failure.getMessage(), "步骤执行失败"), state.getSecrets());
            state.getTrace().add(stepNo + ". [FAIL] " + op + ": " + reason);
            if (stopOnError) return failFastResult(ctx, state, stepNo, total, op, reason);
            return null;
        }
    }

    private static BrowserBackend.Reply runScopedStep(Context ctx, RunState state, Map<String, Object> step, String op,
            StepScope scope) {
        if ("assert_text".equals(op)) {
            return BrowserBatchAssertions.executeAssertText(ctx, step);
        }
        if ("assert_url".equals(op)) {
            return BrowserBatchAssertions.executeAssertUrl(ctx, state, step);
        }
        if ("assert_no_errors".equals(op)) {
            return BrowserBatchAssertions.executeAssertNoErrors(ctx, state, step);
        }
        Map<String, Object> stepCmd = new LinkedHashMap<>(step);
        if (scope.isFastStep()) stepCmd.put("_fastBatch", true);
        Path workspaceOutput = resolveStepScreenshotOutput(ctx, op, step, stepCmd);
        if ("observe".equals(op) || "screenshot".equals(op)) {
            stepCmd.put("path", ctx.getNextScreenshot().get().toString());
        }
        applyApprovedExternalScope(stepCmd, scope);
        Duration stepTimeout = BrowserTool.timeout(op, step);
        BrowserBackend.Reply reply = ctx.getBackend().execute(ctx.getSessionId(), stepCmd, stepTimeout);
        if (workspaceOutput != null) return finalizeWorkspaceScreenshot(ctx, reply, workspaceOutput);
        return reply;
    }

    private static Path resolveStepScreenshotOutput(Context ctx, String op, Map<String, Object> step,
            Map<String, Object> stepCmd) {
        if (!"screenshot".equals(op)) return null;
        stepCmd.remove("outputPath");
        BrowserCommand.OutputPathResolution res = BrowserCommand.resolveScreenshotOutputPath(step, ctx.getPaths());
        if (res.error() != null) throw new BrowserBackend.BrowserException(res.error());
        return res.target();
    }

    private static void applyApprovedExternalScope(Map<String, Object> stepCmd, StepScope scope) {
        if (!scope.isApprovedExternal()) return;
        stepCmd.put("approvedExternal", true);
        if (!scope.getApprovedHost().isEmpty()) stepCmd.put("approvedHost", scope.getApprovedHost());
        if (!scope.getExpectedUrl().isEmpty()) stepCmd.put("expected_url", scope.getExpectedUrl());
    }

    private static BrowserBackend.Reply finalizeWorkspaceScreenshot(Context ctx, BrowserBackend.Reply reply,
            Path workspaceOutput) {
        String saveError = BrowserTool.validateAndSaveWorkspaceScreenshot(reply.screenshot(), workspaceOutput);
        if (saveError != null) {
            throw new BrowserBackend.BrowserException(saveError);
        }
        String displayPath = ctx.getPaths() != null ? ctx.getPaths().display(workspaceOutput)
                : workspaceOutput.toAbsolutePath().normalize().toString();
        Map<String, Object> enrichedMeta = new LinkedHashMap<>(reply.metadata());
        enrichedMeta.put("outputPath", displayPath);
        String baseText = reply.text() == null ? "已截图" : reply.text();
        return new BrowserBackend.Reply(baseText + "\n工作区截图: " + displayPath, reply.screenshot(), enrichedMeta);
    }

    private static ToolResult failFastResult(Context ctx, RunState state, int stepNo, int total, String op,
            String reason) {
        String observation = captureFreshObservation(ctx, state);
        String body = BrowserBatchReport.buildFailFastText(state, stepNo, total, op, reason, observation);
        return ctx.getFinalizer().finish("error", body, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    private static String captureFreshObservation(Context ctx, RunState state) {
        Map<String, Object> observeCmd = new LinkedHashMap<>();
        observeCmd.put("op", "observe");
        observeCmd.put("path", ctx.getNextScreenshot().get().toString());
        observeCmd.put("annotate", true);
        observeCmd.put("viewportOnly", true);
        try {
            BrowserBackend.Reply reply = ctx.getBackend().execute(ctx.getSessionId(), observeCmd,
                    BrowserTool.timeout("observe", Map.of()));
            BrowserBatchReport.mergeMetadata(state, reply);
            String text = reply == null || reply.text() == null ? "" : reply.text();
            return BrowserBatchReport.clip(BrowserBatchReport.maskSecrets(text, state.getSecrets()),
                    BrowserBatchReport.MAX_OBSERVATION_TEXT_CHARS);
        } catch (BrowserBackend.BrowserException e) {
            log.debug("批量操作追加视口观测失败: {}", e.getMessage());
            return "（未能获取最新视口观测："
                    + BrowserBatchReport.maskSecrets(BrowserBatchReport.firstLine(e.getMessage(), "未知错误"),
                            state.getSecrets())
                    + "）";
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractSteps(Map<String, Object> command) {
        Object raw = command.get("steps");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> steps = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                steps.add((Map<String, Object>) map);
            }
        }
        return steps;
    }

    private static void sleepDelay(int delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
