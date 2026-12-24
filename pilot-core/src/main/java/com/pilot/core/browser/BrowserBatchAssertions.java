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

    // 校验当前页面 URL 是否匹配（或不含）预期片段；带 ms 时先等页面跳过去再判
    static BrowserBackend.Reply executeAssertUrl(BrowserBatchExecutor.Context ctx, BrowserBatchReport.RunState state,
            Map<String, Object> step) {
        // 先解析断言选项，并按需等待 URL 跳转到位
        String expected = BrowserBatchReport.str(step.get("url"));
        boolean exact = Boolean.TRUE.equals(step.get("exact"));
        boolean absent = Boolean.TRUE.equals(step.get("absent"));
        long waitMs = step.get("ms") instanceof Number n ? Math.clamp(n.longValue(), 0L, 15_000L) : 0L;
        waitForAssertUrl(ctx, expected, waitMs, absent);

        // 取实时地址（拿不到就退回上一步记录的 URL），按正向/反向规则给出裁决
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

    // 检查页面是否零报错（控制台错误、未捕获页面异常、失败请求），支持按开关逐项豁免
    static BrowserBackend.Reply executeAssertNoErrors(BrowserBatchExecutor.Context ctx,
            BrowserBatchReport.RunState state, Map<String, Object> step) {
        // 如果上一步元数据里没有诊断计数，主动发一次 console 探测补齐
        Map<String, Object> diagMeta = state.getLastMetadata();
        if (!diagMeta.containsKey("consoleErrors") && !diagMeta.containsKey("failedRequests")) {
            BrowserBackend.Reply probe = ctx.getBackend().execute(ctx.getSessionId(), Map.of("op", "console"),
                    BrowserTool.timeout("console", Map.of()));
            diagMeta = probe.metadata();
        }

        // 汇总未豁免的错误项，有任意一项 >0 就附带诊断尾巴抛错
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

    // 校验页面可见文本中是否出现（或已消失）预期文案；受保护敏感页会直接拒绝校验
    static BrowserBackend.Reply executeAssertText(BrowserBatchExecutor.Context ctx, Map<String, Object> step) {
        // 有等待时间就先等目标文本出现或消失，避免异步渲染还没落完就误报失败
        String expected = BrowserBatchReport.str(step.get("text"));
        boolean absent = Boolean.TRUE.equals(step.get("absent"));
        boolean caseSensitive = Boolean.TRUE.equals(step.get("caseSensitive"));
        long waitMs = step.get("ms") instanceof Number n ? Math.clamp(n.longValue(), 0L, 15_000L) : 0L;
        waitForAssertText(ctx, step, expected, absent, waitMs);

        // 拉取当前整页文本；如果 sidecar 已经把敏感页文本遮掉了，直接报错防误判
        BrowserBackend.Reply textReply = ctx.getBackend().execute(ctx.getSessionId(), Map.of("op", "text"),
                BrowserTool.timeout("text", Map.of()));
        String pageText = textReply.text() == null ? "" : textReply.text();
        if (pageText.contains("已隐藏页面文本")) {
            throw new BrowserBackend.BrowserException("当前页面为受保护敏感页，无法执行 assert_text 校验");
        }

        // 按大小写选项做子串比对，失败时附一段页面摘要方便排查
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

    // 正向 URL 断言的前置等待；超时不直接抛，交给主逻辑用当前真实 URL 报清晰错误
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

    // 文本断言的前置等待（正向等 visible，反向等 hidden）；超时同样交回主逻辑输出页面摘要
    private static void waitForAssertText(BrowserBatchExecutor.Context ctx, Map<String, Object> step, String expected,
            boolean absent, long waitMs) {
        if (waitMs <= 0L) return;

        // 拼装 sidecar wait 命令，如有 iframe 限定一并透传
        Map<String, Object> waitCmd = new LinkedHashMap<>();
        waitCmd.put("op", "wait");
        waitCmd.put("text", expected);
        waitCmd.put("state", absent ? "hidden" : "visible");
        waitCmd.put("ms", waitMs);
        String frame = BrowserBatchReport.str(step.get("frame"));
        if (!frame.isEmpty()) waitCmd.put("frame", frame);

        // 等待超时只记 debug，真正的失败诊断由后续 text 快照统一给出
        try {
            ctx.getBackend().execute(ctx.getSessionId(), waitCmd, Duration.ofSeconds(20));
        } catch (BrowserBackend.BrowserException waitError) {
            log.debug("assert_text 前置等待未达成，转入即时文本断言校验: {}", waitError.getMessage());
        }
    }
}
