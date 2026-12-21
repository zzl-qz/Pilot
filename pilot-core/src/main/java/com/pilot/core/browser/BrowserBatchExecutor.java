package com.pilot.core.browser;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;

/**
 * 确定性多步浏览器批量执行器（Turbo Batch）：
 * 在单次工具调用内串行执行导航、填表、等待、点击、文本断言、控制台/网络检查与视口观测，
 * 严守同源/外网/支付/接管边界，自动脱敏密码字段，失败时立即短路并附带步骤号、部分轨迹与最新视口观测。
 */
final class BrowserBatchExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserBatchExecutor.class);
    private static final int MAX_DIAGNOSTIC_SECTION_CHARS = 2400;
    private static final int MAX_OBSERVATION_TEXT_CHARS = 3200;
    private static final Set<String> INTERACTIVE_OPS = Set.of("click", "dblclick", "right_click", "hover", "fill",
        "fill_form", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "emulate");
    private static final Set<String> PAUSE_BLOCKED_OPS =
        Set.of("navigate", "reload", "back", "forward", "resize", "click", "dblclick", "right_click", "hover", "fill",
            "fill_form", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "emulate");
    private static final Set<String> DIAGNOSTIC_OPS = Set.of("console", "network", "text", "snapshot", "observe");
    private static final List<String> SENSITIVE_FIELD_KEYWORDS =
        List.of("password", "passwd", "pwd", "passcode", "secret", "token", "otp", "cvv", "pin", "密码", "口令", "验证码");

    @FunctionalInterface
    interface BatchFinalizer {
        ToolResult finish(String status, String text, String screenshotPath, Map<String, Object> metadata,
            String gateKind);
    }

    record Context(BrowserBackend backend, String sessionId, PathValidator paths, Supplier<Path> nextScreenshot,
        BatchFinalizer finalizer) {
    }

    private static final class RunState {
        final List<String> trace = new ArrayList<>();
        final List<String> diagnostics = new ArrayList<>();
        final List<String> secrets = new ArrayList<>();
        final List<String> outputPaths = new ArrayList<>();
        final Map<String, Object> lastMetadata = new LinkedHashMap<>();
        String lastUrl = "";
        String lastTitle = "";
        String lastTabId = "";
        String lastScreenshot = "";
        String lastOutputPath = "";
        String lastExecutedOp = "";
        int peakConsoleErrors;
        int peakPageErrors;
        int peakFailedRequests;
        int failedSteps;
    }

    private BrowserBatchExecutor() {
    }

    static ToolResult execute(Context ctx, Map<String, Object> command) {
        List<Map<String, Object>> steps = extractSteps(command);
        boolean stopOnError = !Boolean.FALSE.equals(command.get("stopOnError"));
        int delayMs = command.get("delayMs") instanceof Number n ? Math.clamp(n.intValue(), 0, 1000) : 0;
        boolean approvedExternal = Boolean.TRUE.equals(command.get("approvedExternal"));
        String approvedHost = str(command.get("approvedHost"));
        String expectedUrl = str(command.get("expected_url"));
        boolean observeAfter = Boolean.TRUE.equals(command.get("observeAfter"));

        RunState state = new RunState();
        state.lastUrl = firstNonBlank(ctx.backend().currentUrl(ctx.sessionId()), expectedUrl);
        collectSensitiveValues(steps, state.secrets);

        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = steps.get(i);
            int stepNo = i + 1;
            String op = str(step.get("op")).toLowerCase(Locale.ROOT);
            ToolResult guardBlocked =
                checkStepSafety(ctx, state, stepNo, steps.size(), op, approvedExternal, approvedHost);
            if (guardBlocked != null) {
                return guardBlocked;
            }
            ctx.backend().setAgentControl(ctx.sessionId(), true, "批量 " + stepNo + "/" + steps.size() + "：" + op);
            try {
                BrowserBackend.Reply reply = runSingleStep(ctx, step, op, approvedExternal, approvedHost, expectedUrl);
                recordStepSuccess(state, stepNo, op, reply);
            } catch (BrowserBackend.BrowserException failure) {
                state.failedSteps++;
                String reason = maskSecrets(firstLine(failure.getMessage(), "步骤执行失败"), state.secrets);
                state.trace.add(stepNo + ". [FAIL] " + op + ": " + reason);
                if (stopOnError) {
                    return failFastResult(ctx, state, stepNo, steps.size(), op, reason);
                }
            }
            if (delayMs > 0 && i + 1 < steps.size()) {
                sleepDelay(delayMs);
            }
        }
        String freshObservation = "";
        if (observeAfter && !"observe".equals(state.lastExecutedOp) && !"screenshot".equals(state.lastExecutedOp)) {
            freshObservation = captureFreshObservation(ctx, state);
        }
        String body = buildSuccessText(state, steps.size(), freshObservation);
        String status = state.failedSteps > 0 ? "error" : "ok";
        return ctx.finalizer().finish(status, body, state.lastScreenshot, buildMergedMetadata(state), "");
    }

    private static ToolResult checkStepSafety(Context ctx, RunState state, int stepNo, int total, String op,
        boolean approvedExternal, String approvedHost) {
        if (ctx.backend().interactionsPaused(ctx.sessionId()) && PAUSE_BLOCKED_OPS.contains(op)) {
            state.trace.add(stepNo + ". [PAUSED] " + op + ": 用户已接管浏览器");
            String text = "用户已接管浏览器并暂停了批量操作（停在第 " + stepNo + "/" + total + " 步 " + op
                + " 前）。登录、验证码或 MFA 请由用户在当前页面完成；恢复后先重新 snapshot 验证状态。\n已完成轨迹：\n" + String.join("\n", state.trace);
            return ctx.finalizer().finish("blocked", text, state.lastScreenshot, buildMergedMetadata(state), "manual");
        }
        String liveUrl = firstNonBlank(ctx.backend().currentUrl(ctx.sessionId()), state.lastUrl);
        if (INTERACTIVE_OPS.contains(op) && BrowserCommand.isPaymentUrl(liveUrl)) {
            state.trace.add(stepNo + ". [BLOCKED] " + op + ": 敏感支付页面");
            String text = "已拦截敏感支付或结账页面上的自动操作（" + liveUrl + "，批量第 " + stepNo + "/" + total
                + " 步）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。\n已完成轨迹：\n"
                + String.join("\n", state.trace);
            return ctx.finalizer().finish("blocked", text, state.lastScreenshot, buildMergedMetadata(state), "payment");
        }
        if (!approvedExternal && BrowserCommand.isExternalUrl(liveUrl)) {
            state.trace.add(stepNo + ". [BLOCKED] " + op + ": 未审批外网页面 " + liveUrl);
            String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步前检测到页面已跳转至未审批外网地址（" + liveUrl
                + "），已中止后续步骤。\n已完成轨迹：\n" + String.join("\n", state.trace);
            return ctx.finalizer().finish("blocked", text, state.lastScreenshot, buildMergedMetadata(state), "");
        }
        if (approvedExternal && !approvedHost.isEmpty() && !liveUrl.isBlank()
            && !BrowserCommand.sameBatchExternalHost(BrowserCommand.hostOf(liveUrl), approvedHost)) {
            state.trace.add(stepNo + ". [BLOCKED] " + op + ": 越过已审批站点边界 " + liveUrl);
            String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步越过已审批外网站点边界（当前：" + liveUrl + "，预期域名："
                + approvedHost + "），已中止。\n已完成轨迹：\n" + String.join("\n", state.trace);
            return ctx.finalizer().finish("blocked", text, state.lastScreenshot, buildMergedMetadata(state), "");
        }
        return null;
    }

    private static BrowserBackend.Reply runSingleStep(Context ctx, Map<String, Object> step, String op,
        boolean approvedExternal, String approvedHost, String expectedUrl) {
        if ("assert_text".equals(op)) {
            return executeAssertText(ctx, step);
        }
        Map<String, Object> stepCmd = new LinkedHashMap<>(step);
        Path workspaceOutput = null;
        if ("screenshot".equals(op)) {
            stepCmd.remove("outputPath");
            BrowserCommand.OutputPathResolution res = BrowserCommand.resolveScreenshotOutputPath(step, ctx.paths());
            if (res.error() != null) {
                throw new BrowserBackend.BrowserException(res.error());
            }
            workspaceOutput = res.target();
        }
        if ("observe".equals(op) || "screenshot".equals(op)) {
            stepCmd.put("path", ctx.nextScreenshot().get().toString());
        }
        if (approvedExternal) {
            stepCmd.put("approvedExternal", true);
            if (!approvedHost.isEmpty()) {
                stepCmd.put("approvedHost", approvedHost);
            }
            if (!expectedUrl.isEmpty()) {
                stepCmd.put("expected_url", expectedUrl);
            }
        }
        Duration stepTimeout = BrowserTool.timeout(op, step);
        BrowserBackend.Reply reply = ctx.backend().execute(ctx.sessionId(), stepCmd, stepTimeout);
        if (workspaceOutput != null) {
            String saveError = BrowserTool.validateAndSaveWorkspaceScreenshot(reply.screenshot(), workspaceOutput);
            if (saveError != null) {
                throw new BrowserBackend.BrowserException(saveError);
            }
            String displayPath = ctx.paths() != null ? ctx.paths().display(workspaceOutput)
                : workspaceOutput.toAbsolutePath().normalize().toString();
            Map<String, Object> enrichedMeta = new LinkedHashMap<>(reply.metadata());
            enrichedMeta.put("outputPath", displayPath);
            String baseText = reply.text() == null ? "已截图" : reply.text();
            return new BrowserBackend.Reply(baseText + "\n工作区截图: " + displayPath, reply.screenshot(), enrichedMeta);
        }
        return reply;
    }

    private static BrowserBackend.Reply executeAssertText(Context ctx, Map<String, Object> step) {
        String expected = str(step.get("text"));
        boolean absent = Boolean.TRUE.equals(step.get("absent"));
        boolean caseSensitive = Boolean.TRUE.equals(step.get("caseSensitive"));
        long waitMs = step.get("ms") instanceof Number n ? Math.clamp(n.longValue(), 0L, 15_000L) : 0L;
        if (waitMs > 0L) {
            Map<String, Object> waitCmd = new LinkedHashMap<>();
            waitCmd.put("op", "wait");
            waitCmd.put("text", expected);
            waitCmd.put("state", absent ? "hidden" : "visible");
            waitCmd.put("ms", waitMs);
            String frame = str(step.get("frame"));
            if (!frame.isEmpty()) {
                waitCmd.put("frame", frame);
            }
            try {
                ctx.backend().execute(ctx.sessionId(), waitCmd, Duration.ofSeconds(20));
            } catch (BrowserBackend.BrowserException waitError) {
                LOGGER.debug("assert_text 前置等待未达成，转入即时文本断言校验: {}", waitError.getMessage());
            }
        }
        BrowserBackend.Reply textReply =
            ctx.backend().execute(ctx.sessionId(), Map.of("op", "text"), BrowserTool.timeout("text", Map.of()));
        String pageText = textReply.text() == null ? "" : textReply.text();
        if (pageText.contains("已隐藏页面文本")) {
            throw new BrowserBackend.BrowserException("当前页面为受保护敏感页，无法执行 assert_text 校验");
        }
        boolean matched = caseSensitive ? pageText.contains(expected)
            : pageText.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
        if (!absent && !matched) {
            String excerpt = clip(pageText.replace('\n', ' ').strip(), 180);
            throw new BrowserBackend.BrowserException(
                "assert_text 失败：页面未出现预期文本 \"" + expected + "\"（当前页面文本摘要：" + excerpt + "）");
        }
        if (absent && matched) {
            throw new BrowserBackend.BrowserException("assert_text 失败：页面仍包含不应出现的文本 \"" + expected + "\"");
        }
        String verdict =
            absent ? "assert_text 通过：页面不含 \"" + expected + "\"" : "assert_text 通过：页面包含 \"" + expected + "\"";
        return new BrowserBackend.Reply(verdict, null, textReply.metadata());
    }

    private static void recordStepSuccess(RunState state, int stepNo, String op, BrowserBackend.Reply reply) {
        state.lastExecutedOp = op;
        mergeMetadata(state, reply);
        String maskedReply = maskSecrets(reply == null || reply.text() == null ? op : reply.text(), state.secrets);
        state.trace.add(stepNo + ". [OK] " + op + " -> " + firstLine(maskedReply, op));
        if (DIAGNOSTIC_OPS.contains(op) && !maskedReply.isBlank()) {
            state.diagnostics
                .add("### 第 " + stepNo + " 步 " + op + "\n" + clip(maskedReply, MAX_DIAGNOSTIC_SECTION_CHARS));
        }
    }

    private static ToolResult failFastResult(Context ctx, RunState state, int stepNo, int total, String op,
        String reason) {
        String observation = captureFreshObservation(ctx, state);
        StringBuilder out = new StringBuilder();
        out.append("ERROR: 批量操作第 ").append(stepNo).append('/').append(total).append(" 步 (").append(op).append(") 失败：")
            .append(reason).append('\n');
        out.append("已完成轨迹：\n").append(String.join("\n", state.trace));
        if (!state.outputPaths.isEmpty()) {
            out.append("\n工作区截图: ").append(String.join(", ", state.outputPaths));
        }
        if (!state.diagnostics.isEmpty()) {
            out.append("\n\n[已采集诊断]\n").append(String.join("\n\n", state.diagnostics));
        }
        if (!observation.isBlank()) {
            out.append("\n\n[最新视口观测]\n").append(observation);
        }
        return ctx.finalizer().finish("error", out.toString(), state.lastScreenshot, buildMergedMetadata(state), "");
    }

    private static String captureFreshObservation(Context ctx, RunState state) {
        Map<String, Object> observeCmd = new LinkedHashMap<>();
        observeCmd.put("op", "observe");
        observeCmd.put("path", ctx.nextScreenshot().get().toString());
        observeCmd.put("annotate", true);
        observeCmd.put("viewportOnly", true);
        try {
            BrowserBackend.Reply reply =
                ctx.backend().execute(ctx.sessionId(), observeCmd, BrowserTool.timeout("observe", Map.of()));
            mergeMetadata(state, reply);
            String text = reply == null || reply.text() == null ? "" : reply.text();
            return clip(maskSecrets(text, state.secrets), MAX_OBSERVATION_TEXT_CHARS);
        } catch (BrowserBackend.BrowserException e) {
            LOGGER.debug("批量操作追加视口观测失败: {}", e.getMessage());
            return "（未能获取最新视口观测：" + maskSecrets(firstLine(e.getMessage(), "未知错误"), state.secrets) + "）";
        }
    }

    private static void mergeMetadata(RunState state, BrowserBackend.Reply reply) {
        if (reply == null) {
            return;
        }
        if (reply.screenshot() != null && !reply.screenshot().isBlank()) {
            state.lastScreenshot = reply.screenshot();
        }
        Map<String, Object> meta = reply.metadata();
        if (meta == null || meta.isEmpty()) {
            return;
        }
        state.lastMetadata.putAll(meta);
        String url = str(meta.get("url"));
        if (!url.isEmpty()) {
            state.lastUrl = url;
        }
        String title = str(meta.get("title"));
        if (!title.isEmpty()) {
            state.lastTitle = title;
        }
        String tabId = firstNonBlank(str(meta.get("tabId")), str(meta.get("activeTabId")));
        if (!tabId.isEmpty()) {
            state.lastTabId = tabId;
        }
        String outputPath = str(meta.get("outputPath"));
        if (!outputPath.isEmpty()) {
            state.lastOutputPath = outputPath;
            if (!state.outputPaths.contains(outputPath)) {
                state.outputPaths.add(outputPath);
            }
        }
        BrowserTool.BrowserRuntimeHealth health =
            BrowserTool.BrowserRuntimeHealth.fromMetadata("batch", state.lastUrl, meta, "ok", "", false);
        state.peakConsoleErrors = Math.max(state.peakConsoleErrors, health.consoleErrors());
        state.peakPageErrors = Math.max(state.peakPageErrors, health.pageErrors());
        state.peakFailedRequests = Math.max(state.peakFailedRequests, health.failedRequests());
    }

    private static Map<String, Object> buildMergedMetadata(RunState state) {
        Map<String, Object> merged = new LinkedHashMap<>(state.lastMetadata);
        if (!state.lastUrl.isEmpty()) {
            merged.put("url", state.lastUrl);
        }
        if (!state.lastTitle.isEmpty()) {
            merged.put("title", state.lastTitle);
        }
        if (!state.lastTabId.isEmpty()) {
            merged.put("tabId", state.lastTabId);
        }
        if (!state.lastOutputPath.isEmpty()) {
            merged.put("outputPath", state.lastOutputPath);
            merged.put("outputPaths", List.copyOf(state.outputPaths));
        }
        merged.put("consoleErrors", state.peakConsoleErrors);
        merged.put("pageErrors", state.peakPageErrors);
        merged.put("failedRequests", state.peakFailedRequests);
        return Map.copyOf(merged);
    }

    private static String buildSuccessText(RunState state, int totalSteps, String freshObservation) {
        StringBuilder out = new StringBuilder();
        out.append("已完成批量操作 ").append(state.trace.size()).append('/').append(totalSteps).append(" 步");
        if (!state.lastUrl.isEmpty()) {
            out.append("（").append(state.lastUrl).append("）");
        }
        if (state.peakConsoleErrors > 0 || state.peakPageErrors > 0 || state.peakFailedRequests > 0) {
            out.append(" [consoleErrors=").append(state.peakConsoleErrors).append(", pageErrors=")
                .append(state.peakPageErrors).append(", failedRequests=").append(state.peakFailedRequests).append(']');
        }
        out.append('\n').append(String.join("\n", state.trace));
        if (!state.outputPaths.isEmpty()) {
            out.append("\n工作区截图: ").append(String.join(", ", state.outputPaths));
        }
        if (!state.diagnostics.isEmpty()) {
            out.append("\n\n[步骤观测与诊断]\n").append(String.join("\n\n", state.diagnostics));
        }
        if (!freshObservation.isBlank()) {
            out.append("\n\n[最新视口观测]\n").append(freshObservation);
        }
        return out.toString();
    }

    private static void collectSensitiveValues(List<Map<String, Object>> steps, List<String> out) {
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> step : steps) {
            String op = str(step.get("op")).toLowerCase(Locale.ROOT);
            if (("fill".equals(op) || "type".equals(op)) && isSensitiveTarget(step)) {
                addSecret(step.get("text"), seen, out);
            } else if ("fill_form".equals(op) && step.get("fields") instanceof List<?> fields) {
                for (Object item : fields) {
                    if (item instanceof Map<?, ?> field && isSensitiveTarget(field)) {
                        addSecret(field.get("value"), seen, out);
                    }
                }
            }
        }
    }

    private static boolean isSensitiveTarget(Map<?, ?> target) {
        for (String key : List.of("label", "selector", "targetText", "ref", "kind")) {
            Object raw = target.get(key);
            if (raw == null) {
                continue;
            }
            String lower = String.valueOf(raw).toLowerCase(Locale.ROOT);
            for (String keyword : SENSITIVE_FIELD_KEYWORDS) {
                if (lower.contains(keyword)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addSecret(Object rawValue, Set<String> seen, List<String> out) {
        if (!(rawValue instanceof String value) || value.length() < 3) {
            return;
        }
        if (seen.add(value)) {
            out.add(value);
        }
    }

    static String maskSecrets(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text == null ? "" : text;
        }
        String masked = text;
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty() && masked.contains(secret)) {
                masked = masked.replace(secret, "***");
            }
        }
        return masked;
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
                steps.add((Map<String, Object>)map);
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

    private static String firstLine(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String stripped = raw.strip();
        int nl = stripped.indexOf('\n');
        return nl >= 0 ? stripped.substring(0, nl).strip() : stripped;
    }

    private static String clip(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "\n…（已截断）";
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        return b == null ? "" : b.strip();
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
