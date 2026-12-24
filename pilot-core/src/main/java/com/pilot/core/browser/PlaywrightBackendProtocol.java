package com.pilot.core.browser;

import com.pilot.core.browser.BrowserBackend.BrowserException;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 读出 Playwright 返回的页面信息，也在这里区分哪些操作可以再试一次。
 */
final class PlaywrightBackendProtocol {

    private static final int MAX_SCREENSHOT_RETRIES = 2;
    private static final long SCREENSHOT_RETRY_DELAY_MS = 180L;
    private static final Duration CLICK_FALLBACK_SCROLL_TIMEOUT = Duration.ofSeconds(4);

    @FunctionalInterface
    interface RequestSender {
        JsonNode send(String sessionId, String op, Map<String, Object> arguments, Duration timeout);
    }

    private PlaywrightBackendProtocol() {
    }

    /**
     * 判断握手响应的能力列表是否声明了页面镜像支持
     */
    static boolean declaresMirror(JsonNode capabilities) {
        if (!capabilities.isArray()) {
            return false;
        }
        for (JsonNode item : capabilities) {
            if ("mirror".equals(item.asString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 点击被遮挡和没截到图分开处理。普通操作即使顺带要图，也不能因为图没回来就把动作再做一遍。
     */
    static JsonNode executeWithStabilityFallback(RequestSender sender, String sessionId, String op,
            Map<String, Object> arguments, Duration timeout) {
        if (isClickOp(op)) {
            return executeClickWithInterceptFallback(sender, sessionId, op, arguments, timeout);
        }
        if (requiresScreenshotCapture(op, arguments)) {
            return executeScreenshotWithRetry(sender, sessionId, op, arguments, timeout);
        }
        return sender.send(sessionId, op, arguments, timeout);
    }

    /**
     * 把地址、检查结果和文件信息单独交给调用方，避免再从页面描述里猜。
     */
    static Map<String, Object> extractMetadata(JsonNode reply) {
        if (reply == null || !reply.isObject()) {
            return Map.of();
        }
        // 只带上浏览器实际返回的字段。没做布局检查和检查没过是两回事
        Map<String, Object> metadata = new LinkedHashMap<>();
        putIfNonBlank(metadata, "url", reply.path("url").asString(""));
        putIfNonBlank(metadata, "title", reply.path("title").asString(""));
        putBooleanIfPresent(metadata, reply, "loading");
        putBooleanIfPresent(metadata, reply, "canGoBack");
        putBooleanIfPresent(metadata, reply, "canGoForward");
        putBooleanIfPresent(metadata, reply, "sensitive");
        if (reply.path("layoutPass").isBoolean()) {
            metadata.put("layoutPass", reply.get("layoutPass").asBoolean());
            metadata.put("layoutSummary", reply.path("layoutSummary").asString(""));
        }
        if (reply.path("observationFailed").isBoolean()) {
            metadata.put("observationFailed", reply.get("observationFailed").asBoolean());
        }

        // 脚本报错、页面异常和请求失败分别计数，后面要按类别汇总整批操作
        putIntIfPresent(metadata, reply, "consoleErrors");
        putIntIfPresent(metadata, reply, "pageErrors");
        putIntIfPresent(metadata, reply, "failedRequests");
        putStringIfPresent(metadata, reply, "tabId");
        putStringIfPresent(metadata, reply, "activeTabId");
        extractTabs(metadata, reply.get("tabs"));
        extractBlockedOrigins(metadata, reply.get("blockedOrigins"));
        extractGate(metadata, reply.get("gate"));
        extractDownload(metadata, reply.get("download"));
        extractRecording(metadata, reply.get("recording"));
        return metadata.isEmpty() ? Map.of() : Map.copyOf(metadata);
    }

    static boolean isAvailabilityFatalMessage(String message) {
        return message.startsWith("浏览器启动失败") || message.startsWith("没有找到可用的");
    }

    static String friendlyError(String message) {
        String text = message == null ? "" : message;
        if (text.contains("Cannot find module") || text.contains("playwright-core")) {
            return "浏览器运行时依赖尚未安装（playwright-core 未就绪）。服务启动时会自动安装，请稍后再试。";
        }
        return text;
    }

    // 只有明确没点到目标时才把元素滚进视口并强制点一次。普通超时不能说明上一次没点中
    private static JsonNode executeClickWithInterceptFallback(RequestSender sender, String sessionId, String op,
            Map<String, Object> arguments, Duration timeout) {
        try {
            return sender.send(sessionId, op, arguments, timeout);
        } catch (BrowserException e) {
            if (!isPointerInterceptFailure(e.getMessage()) || Boolean.TRUE.equals(arguments.get("force"))) {
                throw e;
            }
            scrollTargetIntoViewQuietly(sender, sessionId, arguments);
            Map<String, Object> forced = new LinkedHashMap<>(arguments);
            forced.put("force", true);
            return sender.send(sessionId, op, forced, timeout);
        }
    }

    // 滚动只需要定位信息。元素在 iframe 里时，连同所在的框架一起传过去
    private static void scrollTargetIntoViewQuietly(RequestSender sender, String sessionId,
            Map<String, Object> arguments) {
        Object ref = arguments.get("ref");
        Object selector = arguments.get("selector");
        if (ref == null && selector == null) {
            return;
        }
        Map<String, Object> scrollArgs = new LinkedHashMap<>();
        if (ref != null) {
            scrollArgs.put("ref", ref);
        }
        if (selector != null) {
            scrollArgs.put("selector", selector);
        }
        Object frame = arguments.get("frame");
        if (frame != null) {
            scrollArgs.put("frame", frame);
        }
        try {
            sender.send(sessionId, "scroll", scrollArgs, CLICK_FALLBACK_SCROLL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 滚入视口失败不阻断后续强制点击兜底
        }
    }

    // 截图晚一点才写好时可以再试，各次尝试共用一个截止时间
    private static JsonNode executeScreenshotWithRetry(RequestSender sender, String sessionId, String op,
            Map<String, Object> arguments, Duration timeout) {
        long deadlineNanos = System.nanoTime() + Math.max(1L, timeout.toNanos());
        JsonNode lastReply = null;
        BrowserException lastError = null;
        for (int attempt = 0; attempt <= MAX_SCREENSHOT_RETRIES; attempt++) {
            // 第一次至少给 250 毫秒。后面连这点时间都不够了，就不再发请求
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (attempt > 0 && remainingMs < 250L) break;
            ScreenshotAttempt result = attemptScreenshot(sender, sessionId, op, arguments, attempt,
                    Duration.ofMillis(Math.max(250L, remainingMs)));
            if (result.isTerminal()) return result.getReply();
            if (result.getReply() != null) lastReply = result.getReply();
            if (result.getError() != null) lastError = result.getError();
            sleepRetryPause(deadlineNanos);
        }

        // 即使没等到图片，之前返回的页面文字也可能有用，留给上层一起报告
        if (lastReply != null) return lastReply;
        throw lastError != null ? lastError : new BrowserException("未取得截图");
    }

    // 最后一次仍然缺图时把原回复交上去。进程缺失等反复截图也解决不了的错误则直接抛出
    private static ScreenshotAttempt attemptScreenshot(RequestSender sender, String sessionId, String op,
            Map<String, Object> arguments, int attempt, Duration attemptTimeout) {
        try {
            JsonNode reply = sender.send(sessionId, op, arguments, attemptTimeout);
            boolean done = hasNonEmptyScreenshot(reply) || attempt >= MAX_SCREENSHOT_RETRIES;
            return new ScreenshotAttempt(reply, null, done);
        } catch (BrowserException e) {
            if (attempt >= MAX_SCREENSHOT_RETRIES || !isTransientScreenshotError(e.getMessage())) throw e;
            return new ScreenshotAttempt(null, e, false);
        }
    }

    // 等待最多只占剩余时间的四分之一，给下一次截图留时间
    private static void sleepRetryPause(long deadlineNanos) {
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        long delay = Math.min(SCREENSHOT_RETRY_DELAY_MS, Math.max(0L, remainingMs / 4));
        if (delay <= 0L) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("浏览器操作被中断");
        }
    }

    private static boolean isClickOp(String op) {
        return "click".equals(op) || "dblclick".equals(op) || "right_click".equals(op);
    }

    private static boolean isPointerInterceptFailure(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("intercepts pointer events") || lower.contains("not receiving pointer events")
                || lower.contains("outside of the viewport");
    }

    private static boolean requiresScreenshotCapture(String op, Map<String, Object> arguments) {
        return "screenshot".equals(op) || "observe".equals(op)
                || ("inspect".equals(op) && Boolean.TRUE.equals(arguments.get("observeAfter")));
    }

    private static boolean hasNonEmptyScreenshot(JsonNode reply) {
        if (reply == null) {
            return false;
        }
        String screenshot = reply.path("screenshot").asString("");
        if (screenshot.isBlank()) {
            return false;
        }
        // 拿到文件名还不够，空文件也要重试。图片能否解码由保存截图的地方检查
        try {
            Path file = Path.of(screenshot);
            return Files.isRegularFile(file) && Files.size(file) > 0L;
        } catch (RuntimeException | IOException ignored) {
            return false;
        }
    }

    private static boolean isTransientScreenshotError(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        if (isAvailabilityFatalMessage(message) || message.contains("浏览器已关闭")
                || message.contains("找不到 Node.js") || message.contains("sidecar 脚本缺失")) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return message.contains("未取得截图") || message.contains("截图失败") || lower.contains("screenshot");
    }

    private static void putIfNonBlank(Map<String, Object> metadata, String key, String value) {
        if (!value.isBlank()) {
            metadata.put(key, value);
        }
    }

    private static void putBooleanIfPresent(Map<String, Object> metadata, JsonNode reply, String key) {
        if (reply.has(key) && reply.get(key).isBoolean()) {
            metadata.put(key, reply.get(key).asBoolean());
        }
    }

    private static void putIntIfPresent(Map<String, Object> metadata, JsonNode reply, String key) {
        if (reply.has(key) && reply.get(key).isNumber()) {
            metadata.put(key, reply.get(key).asInt());
        }
    }

    private static void putStringIfPresent(Map<String, Object> metadata, JsonNode reply, String key) {
        if (reply.has(key) && reply.get(key).isString()) {
            metadata.put(key, reply.get(key).asString());
        }
    }

    private static void extractTabs(Map<String, Object> metadata, JsonNode tabsNode) {
        if (tabsNode == null || !tabsNode.isArray()) return;
        List<Map<String, Object>> tabList = new ArrayList<>();
        for (JsonNode item : tabsNode) {
            // 标题或网址还没加载出来没关系，没有 id 的标签却没法切换或关闭
            if (item == null || !item.isObject()) continue;
            String id = item.path("id").asString("");
            if (id.isBlank()) continue;
            Map<String, Object> tab = new LinkedHashMap<>();
            tab.put("id", id);
            tab.put("title", item.path("title").asString(""));
            tab.put("url", item.path("url").asString(""));
            tab.put("active", item.path("active").asBoolean(false));
            tabList.add(Map.copyOf(tab));
        }
        metadata.put("tabs", List.copyOf(tabList));
    }

    private static void extractBlockedOrigins(Map<String, Object> metadata, JsonNode blocked) {
        if (blocked == null || !blocked.isArray() || blocked.isEmpty()) {
            return;
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : blocked) {
            String value = item.asString("");
            if (!value.isBlank()) {
                list.add(value);
            }
        }
        // 过滤完只剩空串时，不要给面板报一条没有来源的拦截记录
        if (!list.isEmpty()) {
            metadata.put("blockedOrigins", List.copyOf(list));
        }
    }

    private static void extractGate(Map<String, Object> metadata, JsonNode gate) {
        if (gate == null || !gate.isObject()) {
            return;
        }
        String kind = gate.path("kind").asString("");
        if (!kind.isBlank()) {
            metadata.put("gate", Map.of("kind", kind, "reason", gate.path("reason").asString("")));
        }
    }

    private static void extractDownload(Map<String, Object> metadata, JsonNode download) {
        if (download == null || !download.isObject()) {
            return;
        }
        Map<String, Object> dl = new LinkedHashMap<>();
        dl.put("name", download.path("name").asString(""));
        dl.put("path", download.path("path").asString(""));
        dl.put("mimeType", download.path("mimeType").asString(""));
        dl.put("sizeBytes", download.path("sizeBytes").asLong(0L));
        dl.put("basis", download.path("basis").asString(""));
        metadata.put("download", Map.copyOf(dl));
    }

    private static void extractRecording(Map<String, Object> metadata, JsonNode recording) {
        if (recording == null || !recording.isObject()) {
            return;
        }
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("path", recording.path("path").asString(""));
        rec.put("frames", recording.path("frames").asInt(0));
        rec.put("actions", recording.path("actions").asInt(0));
        rec.put("durationMs", recording.path("durationMs").asLong(0L));
        metadata.put("recording", Map.copyOf(rec));
    }

    @Getter
    private static class ScreenshotAttempt {

        private final JsonNode reply; // 本次尝试的响应体
        private final BrowserException error; // 本次尝试捕获的可重试异常
        private final boolean terminal; // 是否已达成终止条件直接返回

        private ScreenshotAttempt(JsonNode reply, BrowserException error, boolean terminal) {
            this.reply = reply;
            this.error = error;
            this.terminal = terminal;
        }
    }
}
