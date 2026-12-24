package com.pilot.core.browser;

import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 浏览器批量执行的客户端断言步骤处理器（{@code assert_text} / {@code assert_url} / {@code assert_no_errors}）
 */
@Slf4j
final class BrowserBatchAssertions {

    private BrowserBatchAssertions() {
    }

    static BrowserBackend.Reply executeAssertUrl(BrowserBatchExecutor.Context ctx, BrowserBatchReport.RunState state,
            Map<String, Object> step) {
        String expected = BrowserBatchReport.str(step.get("url"));
        boolean exact = Boolean.TRUE.equals(step.get("exact"));
        boolean absent = Boolean.TRUE.equals(step.get("absent"));
        long waitMs = step.get("ms") instanceof Number n ? Math.clamp(n.longValue(), 0L, 15_000L) : 0L;
        waitForAssertUrl(ctx, expected, waitMs, absent);
        String liveUrl = Copies.firstNonBlank(ctx.getBackend().currentUrl(ctx.getSessionId()), state.getLastUrl());
        boolean matched = exact ? liveUrl.equals(expected) : liveUrl.contains(expected);
        if (!absent && !matched) {
            throw new BrowserBackend.BrowserException(
                    "assert_url 失败：当前 URL \"" + liveUrl + "\" 未匹配预期 \"" + expected + "\"");
        }
        if (absent && matched) {
            throw new BrowserBackend.BrowserException(
                    "assert_url 失败：当前 URL \"" + liveUrl + "\" 仍包含不应出现的 \"" + expected + "\"");
        }
        String verdict = absent ? "assert_url 通过：当前 URL 不含 \"" + expected + "\""
                : "assert_url 通过：当前 URL 匹配 \"" + expected + "\"";
        return new BrowserBackend.Reply(verdict, null, Map.of("url", liveUrl));
    }

    static BrowserBackend.Reply executeAssertNoErrors(BrowserBatchExecutor.Context ctx,
            BrowserBatchReport.RunState state, Map<String, Object> step) {
        Map<String, Object> diagMeta = state.getLastMetadata();
        if (!diagMeta.containsKey("consoleErrors") && !diagMeta.containsKey("failedRequests")) {
            BrowserBackend.Reply probe = ctx.getBackend().execute(ctx.getSessionId(), Map.of("op", "console"),
                    BrowserTool.timeout("console", Map.of()));
            diagMeta = probe.metadata();
        }
        BrowserTool.BrowserRuntimeHealth health = BrowserTool.BrowserRuntimeHealth.fromMetadata("assert_no_errors",
                state.getLastUrl(), diagMeta, "ok", "", false);
        List<String> problems = new ArrayList<>();
        if (!Boolean.TRUE.equals(step.get("allowConsoleErrors")) && health.consoleErrors() > 0) {
            problems.add("consoleErrors=" + health.consoleErrors());
        }
        if (!Boolean.TRUE.equals(step.get("allowPageErrors")) && health.pageErrors() > 0) {
            problems.add("pageErrors=" + health.pageErrors());
        }
        if (!Boolean.TRUE.equals(step.get("allowFailedRequests")) && health.failedRequests() > 0) {
            problems.add("failedRequests=" + health.failedRequests());
        }
        if (!problems.isEmpty()) {
            String tail = BrowserBatchReport.formatDiagnosticsTail(diagMeta);
            throw new BrowserBackend.BrowserException(
                    "assert_no_errors 失败：" + String.join(", ", problems) + tail);
        }
        return new BrowserBackend.Reply("assert_no_errors 通过：无控制台错误、页面异常与失败请求", null, diagMeta);
    }

    static BrowserBackend.Reply executeAssertText(BrowserBatchExecutor.Context ctx, Map<String, Object> step) {
        String expected = BrowserBatchReport.str(step.get("text"));
        boolean absent = Boolean.TRUE.equals(step.get("absent"));
        boolean caseSensitive = Boolean.TRUE.equals(step.get("caseSensitive"));
        long waitMs = step.get("ms") instanceof Number n ? Math.clamp(n.longValue(), 0L, 15_000L) : 0L;
        waitForAssertText(ctx, step, expected, absent, waitMs);
        BrowserBackend.Reply textReply = ctx.getBackend().execute(ctx.getSessionId(), Map.of("op", "text"),
                BrowserTool.timeout("text", Map.of()));
        String pageText = textReply.text() == null ? "" : textReply.text();
        if (pageText.contains("已隐藏页面文本")) {
            throw new BrowserBackend.BrowserException("当前页面为受保护敏感页，无法执行 assert_text 校验");
        }
        boolean matched = caseSensitive ? pageText.contains(expected)
                : pageText.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
        if (!absent && !matched) {
            String excerpt = BrowserBatchReport.clip(pageText.replace('\n', ' ').strip(), 180);
            throw new BrowserBackend.BrowserException(
                    "assert_text 失败：页面未出现预期文本 \"" + expected + "\"（当前页面文本摘要：" + excerpt + "）");
        }
        if (absent && matched) {
            throw new BrowserBackend.BrowserException("assert_text 失败：页面仍包含不应出现的文本 \"" + expected + "\"");
        }
        String verdict = absent ? "assert_text 通过：页面不含 \"" + expected + "\""
                : "assert_text 通过：页面包含 \"" + expected + "\"";
        return new BrowserBackend.Reply(verdict, null, textReply.metadata());
    }

    private static void waitForAssertUrl(BrowserBatchExecutor.Context ctx, String expected, long waitMs,
            boolean absent) {
        if (waitMs <= 0L || absent) return;
        try {
            ctx.getBackend().execute(ctx.getSessionId(), Map.of("op", "wait", "url", expected, "ms", waitMs),
                    Duration.ofSeconds(20));
        } catch (BrowserBackend.BrowserException waitError) {
            log.debug("assert_url 前置等待未达成，转入当前 URL 断言校验: {}", waitError.getMessage());
        }
    }

    private static void waitForAssertText(BrowserBatchExecutor.Context ctx, Map<String, Object> step, String expected,
            boolean absent, long waitMs) {
        if (waitMs <= 0L) return;
        Map<String, Object> waitCmd = new LinkedHashMap<>();
        waitCmd.put("op", "wait");
        waitCmd.put("text", expected);
        waitCmd.put("state", absent ? "hidden" : "visible");
        waitCmd.put("ms", waitMs);
        String frame = BrowserBatchReport.str(step.get("frame"));
        if (!frame.isEmpty()) waitCmd.put("frame", frame);
        try {
            ctx.getBackend().execute(ctx.getSessionId(), waitCmd, Duration.ofSeconds(20));
        } catch (BrowserBackend.BrowserException waitError) {
            log.debug("assert_text 前置等待未达成，转入即时文本断言校验: {}", waitError.getMessage());
        }
    }
}
