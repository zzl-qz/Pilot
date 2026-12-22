package com.pilot.core.browser;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 用 Node 子进程驱动 Playwright Chromium 的 {@link BrowserBackend}。
 *
 * <p>sidecar（{@code browser/browser-sidecar.mjs}）通过 stdin/stdout 的 JSON Lines 通信。
 * 整个进程共享一个 Chromium，每个 Pilot 会话一个独立的浏览器上下文。
 *
 * <p>能力声明遵循「握手之后才算数」：{@link #availability()} 只在 {@link #probe()} 成功
 * （进程起来、能加载 playwright-core、能真的启动一次浏览器）之后才返回可用；
 * 探测失败的原因会原样交给模型，避免它不断重试一个永远不会成功的调用。
 * 探测失败后会按间隔自动重测，用户事后装好 Chrome 不需要重启服务。
 *
 * <p>构造时传入的 {@code environment} 会合并到 sidecar 进程环境（如
 * {@code PLAYWRIGHT_BROWSERS_PATH}、{@code PILOT_BROWSER_HEADLESS}），
 * 让 Java 配置驱动浏览器选型与有头/无头，sidecar 自己不读任何配置文件。
 */
@Slf4j
public final class PlaywrightBackend implements BrowserBackend, AutoCloseable {
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration START_TIMEOUT = Duration.ofSeconds(15);
    /** 关页面只是尽力而为，等太久没意义。 */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);
    /** 单会话超时后探测共享 sidecar 存活的轻量心跳上限。 */
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(3);
    /** 开关画面镜像、把页面切到前台这类轻量指令的等待上限。 */
    private static final Duration PAGE_SIGNAL_TIMEOUT = Duration.ofSeconds(10);
    private static final long REPROBE_INTERVAL_MS = 60_000L;
    private static final long IDLE_SHUTDOWN_MS = 10 * 60_000L;
    private static final int MAX_SCREENSHOT_RETRIES = 2;
    private static final long SCREENSHOT_RETRY_DELAY_MS = 180L;
    private static final Duration CLICK_FALLBACK_SCROLL_TIMEOUT = Duration.ofSeconds(4);

    /** {@code browser-sidecar.mjs} 运行所需的全部同目录 ES 模块清单（单一事实源，供运行期解包与测试复用）。 */
    public static final List<String> SIDECAR_SUPPORT_FILES = List.of("lan-policy.mjs", "browser-policy.mjs",
        "devtools-probes.mjs", "trimodal-anchor.mjs", "settle-engine.mjs", "input-clipboard.mjs",
        "cdp-stealth-engine.mjs", "script-runner.mjs", "sidecar-helpers.mjs", "layout-audit.mjs", "control-overlay.mjs",
        "snapshot-script.mjs", "mirror-screencast.mjs", "snapshot-engine.mjs", "target-locator.mjs", "form-actions.mjs",
        "browser-launcher.mjs", "session-page.mjs", "session-lifecycle.mjs", "actions-lifecycle.mjs",
        "actions-observe.mjs", "actions-interact.mjs", "actions-transfer.mjs", "actions-advanced.mjs",
        "actions-human.mjs", "actions-perf.mjs");

    private final Path node;
    private final Path script;
    private final Path home;
    private final ObjectMapper mapper;
    private final long idleShutdownMs;
    /** 合并进 sidecar 进程环境的变量（不可变）；构造器重载里默认为空。 */
    private final Map<String, String> environment;
    /** sidecar 主动事件的分发器：单线程保证到达顺序，listener 内部自行 latest-wins。 */
    private final ExecutorService events = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-events");
        thread.setDaemon(true);
        return thread;
    });

    private volatile BrowserEventListener listener;
    /** sidecar 是否声明了镜像事件能力（握手 ping 的 capabilities 协商结果）。 */
    private volatile boolean mirrorCapable;

    private record MirrorConfig(int maxWidth, int quality, boolean capture) {
    }

    private final Object lifecycle = new Object();
    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> sessionGeneration = new ConcurrentHashMap<>();
    /** 正在被右侧面板镜像的会话：有人看就不做空闲回收，进程重启后自动恢复。 */
    private final ConcurrentMap<String, MirrorConfig> mirroredSessions = new ConcurrentHashMap<>();
    /** 每个会话最近一次观测到的页面地址，供审批判断「这个站点是否已被记住」。 */
    private final ConcurrentMap<String, String> lastUrls = new ConcurrentHashMap<>();
    /** 智能体正在持续控制页面覆盖层的会话集合。 */
    private final Set<String> controlledSessions = ConcurrentHashMap.newKeySet();
    /** 镜像帧按会话保留最新一帧，防止慢消费者在事件执行器队列堆积大量 Base64 帧导致内存膨胀。 */
    private final ConcurrentMap<String, JsonNode> latestMirrorFrames = new ConcurrentHashMap<>();
    private final Set<String> mirrorDrainScheduled = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean probing = new AtomicBoolean();

    private Process process;
    private OutputStream stdin;
    private CompletableFuture<JsonNode> ready;
    private long generation;
    private volatile long lastUsed = System.currentTimeMillis();
    private volatile long lastProbeAt;
    private volatile Availability state = Availability.unavailable("浏览器运行时尚未检测");
    private volatile Thread reaper;
    private volatile boolean closed;

    public PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper) {
        this(node, script, home, mapper, IDLE_SHUTDOWN_MS);
    }

    PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper, long idleShutdownMs) {
        this(node, script, home, mapper, idleShutdownMs, Map.of());
    }

    /** @param environment 合并到 sidecar 进程的额外环境变量；内部会拷贝一份 */
    public PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper, long idleShutdownMs,
        Map<String, String> environment) {
        this.node = node;
        this.script = script;
        this.home = home;
        this.mapper = mapper;
        this.idleShutdownMs = idleShutdownMs;
        this.environment = Map.copyOf(environment);
    }

    @Override
    public Availability availability() {
        Availability current = state;
        if (!current.available() && !closed && System.currentTimeMillis() - lastProbeAt > REPROBE_INTERVAL_MS
            && lastProbeAt != 0 && probing.compareAndSet(false, true)) {
            Thread thread = new Thread(() -> {
                try {
                    probe();
                } finally {
                    probing.set(false);
                }
            }, "pilot-browser-reprobe");
            thread.setDaemon(true);
            thread.start();
        }
        return current;
    }

    /** 同步握手：成功才把能力标记为可用。可重复调用。 */
    public Availability probe() {
        lastProbeAt = System.currentTimeMillis();
        try {
            JsonNode reply = request(null, "probe", Map.of(), PROBE_TIMEOUT);
            state = Availability.ready();
            mirrorCapable = declaresMirror(reply.path("capabilities"));
            log.info("浏览器运行时可用：{}", reply.path("text").asString(""));
        } catch (BrowserException e) {
            state = Availability.unavailable(friendly(e.getMessage()));
            log.warn("浏览器运行时不可用：{}", state.reason());
            stopProcess();
        }
        lastProbeAt = System.currentTimeMillis();
        return state;
    }

    private static boolean declaresMirror(JsonNode capabilities) {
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

    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        Availability current = state;
        Checks.isTrue(current.available(), () -> new BrowserException("浏览器当前不可用：" + current.reason()));
        Map<String, Object> arguments = new LinkedHashMap<>(command);
        String op = String.valueOf(arguments.remove("op"));
        JsonNode reply;
        try {
            reply = executeWithStabilityFallback(sessionId, op, arguments, timeout);
        } catch (BrowserException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.startsWith("浏览器启动失败") || message.startsWith("没有找到可用的")) {
                state = Availability.unavailable(message);
            }
            throw new BrowserException(restartNotice(sessionId) + message);
        }
        String prefix = restartNotice(sessionId);
        String screenshot = reply.path("screenshot").asString("");
        Map<String, Object> metadata = extractMetadata(reply);
        if (metadata.get("url") instanceof String live && !live.isBlank()) {
            lastUrls.put(sessionId, live);
        }
        return new Reply(prefix + reply.path("text").asString(""), screenshot.isBlank() ? null : screenshot, metadata);
    }

    /** 针对点击指针事件拦截与瞬态截图缺失提供有界兜底，避免重复超时与空截图失败。 */
    private JsonNode executeWithStabilityFallback(String sessionId, String op, Map<String, Object> arguments,
        Duration timeout) {
        if (isClickOp(op)) {
            return executeClickWithInterceptFallback(sessionId, op, arguments, timeout);
        }
        if (requiresScreenshotCapture(op, arguments)) {
            return executeScreenshotWithRetry(sessionId, op, arguments, timeout);
        }
        return request(sessionId, op, arguments, timeout);
    }

    private JsonNode executeClickWithInterceptFallback(String sessionId, String op, Map<String, Object> arguments,
        Duration timeout) {
        try {
            return request(sessionId, op, arguments, timeout);
        } catch (BrowserException e) {
            if (!isPointerInterceptFailure(e.getMessage()) || Boolean.TRUE.equals(arguments.get("force"))) {
                throw e;
            }
            scrollTargetIntoViewQuietly(sessionId, arguments);
            Map<String, Object> forced = new LinkedHashMap<>(arguments);
            forced.put("force", true);
            return request(sessionId, op, forced, timeout);
        }
    }

    private void scrollTargetIntoViewQuietly(String sessionId, Map<String, Object> arguments) {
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
            request(sessionId, "scroll", scrollArgs, CLICK_FALLBACK_SCROLL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 滚入视口失败不阻断后续强制点击兜底
        }
    }

    private JsonNode executeScreenshotWithRetry(String sessionId, String op, Map<String, Object> arguments,
        Duration timeout) {
        long deadlineNanos = System.nanoTime() + Math.max(1L, timeout.toNanos());
        JsonNode lastReply = null;
        BrowserException lastError = null;
        for (int attempt = 0; attempt <= MAX_SCREENSHOT_RETRIES; attempt++) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (attempt > 0 && remainingMs < 250L) {
                break;
            }
            Duration attemptTimeout = Duration.ofMillis(Math.max(250L, remainingMs));
            try {
                JsonNode reply = request(sessionId, op, arguments, attemptTimeout);
                lastReply = reply;
                if (hasNonEmptyScreenshot(reply)) {
                    return reply;
                }
                if (attempt >= MAX_SCREENSHOT_RETRIES) {
                    return reply;
                }
            } catch (BrowserException e) {
                lastError = e;
                if (attempt >= MAX_SCREENSHOT_RETRIES || !isTransientScreenshotError(e.getMessage())) {
                    throw e;
                }
            }
            sleepRetryPause(deadlineNanos);
        }
        if (lastReply != null) {
            return lastReply;
        }
        throw lastError != null ? lastError : new BrowserException("未取得截图");
    }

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
        String lower = message.toLowerCase(java.util.Locale.ROOT);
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
        if (message.startsWith("浏览器启动失败") || message.startsWith("没有找到可用的") || message.contains("浏览器已关闭")
            || message.contains("找不到 Node.js") || message.contains("sidecar 脚本缺失")) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return message.contains("未取得截图") || message.contains("截图失败") || lower.contains("screenshot");
    }

    private static Map<String, Object> extractMetadata(JsonNode reply) {
        if (reply == null || !reply.isObject()) {
            return Map.of();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        String url = reply.path("url").asString("");
        if (!url.isBlank()) {
            metadata.put("url", url);
        }
        String title = reply.path("title").asString("");
        if (!title.isBlank()) {
            metadata.put("title", title);
        }
        if (reply.has("loading") && reply.get("loading").isBoolean()) {
            metadata.put("loading", reply.get("loading").asBoolean());
        }
        if (reply.has("canGoBack") && reply.get("canGoBack").isBoolean()) {
            metadata.put("canGoBack", reply.get("canGoBack").asBoolean());
        }
        if (reply.has("canGoForward") && reply.get("canGoForward").isBoolean()) {
            metadata.put("canGoForward", reply.get("canGoForward").asBoolean());
        }
        if (reply.has("sensitive") && reply.get("sensitive").isBoolean()) {
            metadata.put("sensitive", reply.get("sensitive").asBoolean());
        }
        if (reply.path("layoutPass").isBoolean()) {
            metadata.put("layoutPass", reply.get("layoutPass").asBoolean());
            metadata.put("layoutSummary", reply.path("layoutSummary").asString(""));
        }
        if (reply.path("observationFailed").isBoolean()) {
            metadata.put("observationFailed", reply.get("observationFailed").asBoolean());
        }
        if (reply.has("consoleErrors") && reply.get("consoleErrors").isNumber()) {
            metadata.put("consoleErrors", reply.get("consoleErrors").asInt());
        }
        if (reply.has("pageErrors") && reply.get("pageErrors").isNumber()) {
            metadata.put("pageErrors", reply.get("pageErrors").asInt());
        }
        if (reply.has("failedRequests") && reply.get("failedRequests").isNumber()) {
            metadata.put("failedRequests", reply.get("failedRequests").asInt());
        }
        if (reply.has("tabId") && reply.get("tabId").isString()) {
            metadata.put("tabId", reply.get("tabId").asString());
        }
        if (reply.has("activeTabId") && reply.get("activeTabId").isString()) {
            metadata.put("activeTabId", reply.get("activeTabId").asString());
        }
        JsonNode tabsNode = reply.get("tabs");
        if (tabsNode != null && tabsNode.isArray()) {
            java.util.List<Map<String, Object>> tabList = new java.util.ArrayList<>();
            for (JsonNode item : tabsNode) {
                if (item != null && item.isObject()) {
                    String id = item.path("id").asString("");
                    if (!id.isBlank()) {
                        Map<String, Object> tab = new LinkedHashMap<>();
                        tab.put("id", id);
                        tab.put("title", item.path("title").asString(""));
                        tab.put("url", item.path("url").asString(""));
                        tab.put("active", item.path("active").asBoolean(false));
                        tabList.add(Map.copyOf(tab));
                    }
                }
            }
            metadata.put("tabs", java.util.List.copyOf(tabList));
        }
        JsonNode blocked = reply.get("blockedOrigins");
        if (blocked != null && blocked.isArray() && !blocked.isEmpty()) {
            java.util.List<String> list = new java.util.ArrayList<>();
            for (JsonNode item : blocked) {
                String value = item.asString("");
                if (!value.isBlank()) {
                    list.add(value);
                }
            }
            if (!list.isEmpty()) {
                metadata.put("blockedOrigins", java.util.List.copyOf(list));
            }
        }
        JsonNode gate = reply.get("gate");
        if (gate != null && gate.isObject()) {
            String kind = gate.path("kind").asString("");
            String reason = gate.path("reason").asString("");
            if (!kind.isBlank()) {
                metadata.put("gate", Map.of("kind", kind, "reason", reason));
            }
        }
        JsonNode download = reply.get("download");
        if (download != null && download.isObject()) {
            Map<String, Object> dl = new LinkedHashMap<>();
            dl.put("name", download.path("name").asString(""));
            dl.put("path", download.path("path").asString(""));
            dl.put("mimeType", download.path("mimeType").asString(""));
            dl.put("sizeBytes", download.path("sizeBytes").asLong(0L));
            dl.put("basis", download.path("basis").asString(""));
            metadata.put("download", Map.copyOf(dl));
        }
        JsonNode recording = reply.get("recording");
        if (recording != null && recording.isObject()) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("path", recording.path("path").asString(""));
            rec.put("frames", recording.path("frames").asInt(0));
            rec.put("actions", recording.path("actions").asInt(0));
            rec.put("durationMs", recording.path("durationMs").asLong(0L));
            metadata.put("recording", Map.copyOf(rec));
        }
        return metadata.isEmpty() ? Map.of() : Map.copyOf(metadata);
    }

    @Override
    public String currentUrl(String sessionId) {
        return sessionId == null ? null : lastUrls.get(sessionId);
    }

    @Override
    public void closeSession(String sessionId) {
        sessionGeneration.remove(sessionId);
        mirroredSessions.remove(sessionId);
        controlledSessions.remove(sessionId);
        lastUrls.remove(sessionId);
        if (sessionId != null) {
            latestMirrorFrames.remove(sessionId);
        }
        synchronized (lifecycle) {
            if (process == null || !process.isAlive()) {
                return;
            }
        }
        try {
            request(sessionId, "close", Map.of(), CLOSE_TIMEOUT);
        } catch (BrowserException ignored) {
            // 进程已退出时，会话本来就不存在了
        }
    }

    @Override
    public void close() {
        closed = true;
        latestMirrorFrames.clear();
        mirrorDrainScheduled.clear();
        events.shutdownNow();
        stopProcess();
    }

    @Override
    public void setEventListener(BrowserEventListener listener) {
        this.listener = listener;
    }

    /** sidecar 是否声明镜像事件能力（capabilities 握手结果）。 */
    public boolean mirrorCapable() {
        return mirrorCapable;
    }

    @Override
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
        mirrorControl(sessionId, start, maxWidth, quality, true);
    }

    /**
     * @param capture 是否推截图帧。页面能直接嵌进面板时关掉，避免 JPEG 流把界面拖卡；
     *                会话仍算「有人在看」，空闲回收不会把浏览器收掉。
     */
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality, boolean capture) {
        // 订阅期间视为「有人在看」，空闲回收跳过（见 startReaper）
        if (sessionId != null) {
            if (start) {
                mirroredSessions.put(sessionId, new MirrorConfig(maxWidth, quality, capture));
            } else {
                mirroredSessions.remove(sessionId);
            }
        }
        sendMirrorCommand(sessionId, start, maxWidth, quality, capture);
    }

    private void sendMirrorCommand(String sessionId, boolean start, int maxWidth, int quality, boolean capture) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("maxWidth", maxWidth);
        arguments.put("quality", quality);
        arguments.put("capture", capture);
        try {
            request(sessionId, start ? "mirror-start" : "mirror-stop", arguments, PAGE_SIGNAL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 运行时未就绪或无活动页面：sidecar 已登记镜像请求，浏览器启动后自然生效。
        }
    }

    private void replayMirroredSessions(String skipSessionId) {
        if (closed || mirroredSessions.isEmpty()) {
            return;
        }
        for (Map.Entry<String, MirrorConfig> entry : mirroredSessions.entrySet()) {
            String sid = entry.getKey();
            if (sid == null || sid.equals(skipSessionId)) {
                continue;
            }
            MirrorConfig cfg = entry.getValue();
            sendMirrorCommand(sid, true, cfg.maxWidth(), cfg.quality(), cfg.capture());
        }
    }

    @Override
    public void focusPage(String sessionId) {
        try {
            request(sessionId, "focus", Map.of(), PAGE_SIGNAL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 没有活动页面，无窗可置
        }
    }

    @Override
    public void clearOverlay(String sessionId) {
        controlledSessions.remove(sessionId);
        signalIfAlive(sessionId, "clear-overlay", Map.of());
    }

    @Override
    public boolean agentControlled(String sessionId) {
        return sessionId != null && controlledSessions.contains(sessionId);
    }

    @Override
    public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        if (sessionId != null) {
            if (active) {
                controlledSessions.add(sessionId);
            } else {
                controlledSessions.remove(sessionId);
            }
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("agentControlled", active);
        args.put("status", status == null ? "" : status);
        args.put("resume", resume);
        signalIfAlive(sessionId, "control-state", args);
    }

    @Override
    public void stopControl(String sessionId) {
        if (sessionId != null) {
            controlledSessions.remove(sessionId);
        }
        signalIfAlive(sessionId, "stop-control", Map.of("source", "ui"));
    }

    @Override
    public boolean supportsProcessRecording() {
        return true;
    }

    @Override
    public void invalidateRefs(String sessionId) {
        signalIfAlive(sessionId, "invalidate-refs", Map.of());
    }

    private void signalIfAlive(String sessionId, String op, Map<String, Object> args) {
        synchronized (lifecycle) {
            if (process == null || !process.isAlive()) {
                return;
            }
        }
        try {
            request(sessionId, op, args, PAGE_SIGNAL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 没有活动页面或正在退出
        }
    }

    /** sidecar 的主动事件：从协议读取线程转交到单线程事件流，不阻塞 req/resp；镜像帧按会话 latest-wins 合并。 */
    private void dispatchEvent(JsonNode node) {
        String sessionId = node.path("session").asString("");
        String kind = node.path("event").asString("");
        if ("control-stopped".equals(kind)) {
            controlledSessions.remove(sessionId);
        } else if ("control-state".equals(kind)) {
            if (node.path("agentControlled").asBoolean(false)) {
                controlledSessions.add(sessionId);
            } else {
                controlledSessions.remove(sessionId);
            }
        } else if ("navigation".equals(kind)) {
            String navUrl = node.path("url").asString("");
            if (!sessionId.isBlank() && !navUrl.isBlank()) {
                lastUrls.put(sessionId, navUrl);
            }
        }
        if (listener == null) {
            return;
        }
        if ("mirror-frame".equals(kind)) {
            latestMirrorFrames.put(sessionId, node);
            if (mirrorDrainScheduled.add(sessionId)) {
                try {
                    events.execute(() -> drainMirrorFrames(sessionId));
                } catch (RejectedExecutionException ignored) {
                    mirrorDrainScheduled.remove(sessionId);
                }
            }
            return;
        }
        try {
            events.execute(() -> deliverEvent(sessionId, kind, node));
        } catch (RejectedExecutionException ignored) {
            // close 之后进程退出前的尾随事件：随运行时一起丢弃
        }
    }

    private void drainMirrorFrames(String sessionId) {
        while (!closed) {
            JsonNode frame = latestMirrorFrames.remove(sessionId);
            if (frame == null) {
                mirrorDrainScheduled.remove(sessionId);
                if (!latestMirrorFrames.containsKey(sessionId) || !mirrorDrainScheduled.add(sessionId)) {
                    return;
                }
                continue;
            }
            deliverEvent(sessionId, "mirror-frame", frame);
        }
        mirrorDrainScheduled.remove(sessionId);
    }

    private void deliverEvent(String sessionId, String kind, JsonNode node) {
        BrowserEventListener current = listener;
        if (current == null) {
            return;
        }
        try {
            current.onEvent(sessionId, kind, node);
        } catch (RuntimeException e) {
            log.debug("浏览器事件处理失败：{}", e.getMessage());
        }
    }

    /** 进程在会话使用期间被重启过（空闲回收、超时重置、崩溃）时，提醒模型页面状态已丢失。 */
    private String restartNotice(String sessionId) {
        long current;
        synchronized (lifecycle) {
            current = generation;
        }
        Long previous = sessionGeneration.put(sessionId, current);
        return previous != null && previous != current ? "（浏览器进程自上次使用后重启过，此前打开的页面和登录状态已丢失，请重新 navigate。）\n" : "";
    }

    private JsonNode request(String sessionId, String op, Map<String, Object> arguments, Duration timeout) {
        return request(sessionId, op, arguments, timeout, true);
    }

    private JsonNode request(String sessionId, String op, Map<String, Object> arguments, Duration timeout,
        boolean isolateTimeout) {
        long id = ids.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            Map<String, Object> message = new HashMap<>(arguments);
            message.put("id", id);
            message.put("op", op);
            if (sessionId != null) {
                message.put("session", sessionId);
            }
            String line = mapper.writeValueAsString(message);
            boolean restartedMirror = false;
            synchronized (lifecycle) {
                boolean wasStopped = process == null || !process.isAlive();
                ensureStarted();
                restartedMirror = wasStopped && !mirroredSessions.isEmpty() && !"mirror-start".equals(op)
                    && !"mirror-stop".equals(op) && !"probe".equals(op) && !"ping".equals(op);
                lastUsed = System.currentTimeMillis();
                stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
            if (restartedMirror) {
                String skip = "mirror-start".equals(op) ? sessionId : null;
                CompletableFuture.runAsync(() -> replayMirroredSessions(skip));
            }
            JsonNode reply = future.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            Checks.isTrue(reply.path("ok").asBoolean(false),
                () -> new BrowserException(reply.path("error").asString("浏览器操作失败")));
            return reply;
        } catch (TimeoutException e) {
            pending.remove(id);
            if (isolateTimeout && sessionId != null && !"ping".equals(op) && !"probe".equals(op) && !"close".equals(op)
                && isSidecarHealthy()) {
                // sidecar 事件循环仍健康：仅中止超时会话，不杀死共享 Chromium，保护其他并行会话的页面状态。
                closeSessionQuietly(sessionId);
                throw new BrowserException(
                    "浏览器操作超过 " + timeout.toSeconds() + " 秒没有响应，已重置当前会话页面（其他会话不受影响）；请重新 navigate 后再试。");
            }
            // sidecar 本身无响应或全局握手超时：整进程重置，下次调用重新拉起。
            stopProcess();
            throw new BrowserException("浏览器操作超过 " + timeout.toSeconds() + " 秒没有响应，已重置浏览器；页面状态已丢失，请重新 navigate 后再试。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("浏览器操作被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof BrowserException be ? be : new BrowserException(String.valueOf(cause));
        } catch (IOException e) {
            stopProcess();
            throw new BrowserException("无法与浏览器进程通信：" + e.getMessage());
        } finally {
            pending.remove(id);
        }
    }

    private boolean isSidecarHealthy() {
        synchronized (lifecycle) {
            if (process == null || !process.isAlive()) {
                return false;
            }
        }
        try {
            request(null, "ping", Map.of(), PING_TIMEOUT, false);
            return true;
        } catch (BrowserException ignored) {
            return false;
        }
    }

    private void closeSessionQuietly(String sessionId) {
        try {
            request(sessionId, "close", Map.of(), CLOSE_TIMEOUT, false);
        } catch (BrowserException ignored) {
            // 会话关闭失败不覆盖原始超时错误
        }
    }

    /** 调用方必须持有 {@code lifecycle}。 */
    private void ensureStarted() throws IOException {
        Checks.isTrue(!closed, () -> new BrowserException("浏览器运行时已关闭"));
        if (process != null && process.isAlive()) {
            return;
        }
        Checks.isTrue(Files.isRegularFile(node),
            () -> new BrowserException("找不到 Node.js（" + node + "），无法启动浏览器 sidecar。"));
        Checks.isTrue(Files.isRegularFile(script), () -> new BrowserException("浏览器 sidecar 脚本缺失：" + script));
        Files.createDirectories(home);
        ProcessBuilder builder = new ProcessBuilder(node.toString(), script.toString());
        builder.directory(home.toFile());
        if (!environment.isEmpty()) {
            environment.forEach((key, value) -> {
                if ("NODE_PATH".equals(key)) {
                    String existing = builder.environment().get("NODE_PATH");
                    if (existing != null && !existing.isBlank() && value != null && !value.isBlank()) {
                        builder.environment().put("NODE_PATH", value + File.pathSeparator + existing);
                        return;
                    }
                }
                builder.environment().put(key, value);
            });
        }
        builder.redirectError(ProcessBuilder.Redirect.appendTo(home.resolve("sidecar.log").toFile()));
        Process started = builder.start();
        process = started;
        stdin = started.getOutputStream();
        generation++;
        CompletableFuture<JsonNode> handshake = new CompletableFuture<>();
        ready = handshake;
        Thread reader = new Thread(() -> read(started, handshake), "pilot-browser-reader");
        reader.setDaemon(true);
        reader.start();
        startReaper();
        try {
            handshake.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            ProcessSupport.terminate(started);
            process = null;
            throw new BrowserException("浏览器 sidecar 启动失败：" + (e instanceof TimeoutException ? "握手超时" : e.getMessage()));
        }
    }

    private void read(Process owner, CompletableFuture<JsonNode> handshake) {
        try (BufferedReader reader =
            new BufferedReader(new InputStreamReader(owner.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node;
                try {
                    node = mapper.readTree(line);
                } catch (RuntimeException e) {
                    continue;
                }
                // 主动事件（无 id）走事件通道，其余仍是 req/resp 配对。
                if (node.has("event")) {
                    dispatchEvent(node);
                    continue;
                }
                long id = node.path("id").asLong(-1);
                if (id == 0) {
                    handshake.complete(node);
                    continue;
                }
                CompletableFuture<JsonNode> future = pending.get(id);
                if (future != null) {
                    future.complete(node);
                }
            }
        } catch (IOException ignored) {
            // 进程退出会关闭管道
        } finally {
            BrowserException gone = new BrowserException("浏览器进程已退出");
            handshake.completeExceptionally(gone);
            synchronized (lifecycle) {
                if (process == owner) {
                    process = null;
                    pending.values().forEach(future -> future.completeExceptionally(gone));
                }
            }
        }
    }

    private void startReaper() {
        if (reaper != null || idleShutdownMs <= 0) {
            return;
        }
        Thread thread = new Thread(() -> {
            long interval = Math.max(50, Math.min(30_000, idleShutdownMs / 2));
            while (!closed) {
                try {
                    Thread.sleep(interval);
                } catch (InterruptedException e) {
                    return;
                }
                // 面板正在显示某一页（镜像订阅中）就不算空闲：用户盯着页面看，不能把浏览器回收掉
                if (!mirroredSessions.isEmpty()) {
                    lastUsed = System.currentTimeMillis();
                    continue;
                }
                boolean idle = System.currentTimeMillis() - lastUsed > idleShutdownMs;
                if (idle && pending.isEmpty()) {
                    synchronized (lifecycle) {
                        if (process != null && System.currentTimeMillis() - lastUsed > idleShutdownMs) {
                            log.info("浏览器空闲超过 {} 秒，关闭 sidecar 释放内存", idleShutdownMs / 1000);
                            destroyLocked();
                        }
                    }
                }
            }
        }, "pilot-browser-reaper");
        thread.setDaemon(true);
        reaper = thread;
        thread.start();
    }

    private void stopProcess() {
        synchronized (lifecycle) {
            destroyLocked();
        }
    }

    private void destroyLocked() {
        Process current = process;
        process = null;
        if (current == null) {
            return;
        }
        BrowserException gone = new BrowserException("浏览器已关闭");
        pending.values().forEach(future -> future.completeExceptionally(gone));
        try {
            stdin.close();
        } catch (IOException ignored) {
            // 已经关了
        }
        // 先让 sidecar 自己收尾关掉 Chromium（stdin 关闭即退出），超时再强杀。
        try {
            if (!current.waitFor(3, TimeUnit.SECONDS)) {
                ProcessSupport.terminate(current);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(current);
        }
    }

    private static String friendly(String message) {
        String text = message == null ? "" : message;
        if (text.contains("Cannot find module") || text.contains("playwright-core")) {
            return "浏览器运行时依赖尚未安装（playwright-core 未就绪）。服务启动时会自动安装，请稍后再试。";
        }
        return text;
    }
}
