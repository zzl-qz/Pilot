package com.pilot.core.browser;

import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用 Node 子进程驱动 Playwright Chromium 的 {@link BrowserBackend} 实现
 * <p>
 * 能启动 Node 不代表能打开浏览器。先等 {@link #probe()} 成功，失败后再查状态时有机会重新检测。
 */
@Slf4j
public class PlaywrightBackend implements BrowserBackend, AutoCloseable {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration PAGE_SIGNAL_TIMEOUT = Duration.ofSeconds(10); // 镜像开关、前台置顶等轻量指令超时
    private static final long REPROBE_INTERVAL_MS = 60_000L;
    private static final long IDLE_SHUTDOWN_MS = 10 * 60_000L;

    /** {@code browser-sidecar.mjs} 运行所需的全部同目录 ES 模块清单（供运行期解包与测试复用） */
    public static final List<String> SIDECAR_SUPPORT_FILES = List.of("lan-policy.mjs", "browser-policy.mjs",
            "devtools-probes.mjs", "trimodal-anchor.mjs", "settle-engine.mjs", "input-clipboard.mjs",
            "cdp-stealth-engine.mjs", "script-runner.mjs", "sidecar-helpers.mjs", "layout-audit.mjs",
            "control-overlay.mjs", "snapshot-script.mjs", "mirror-screencast.mjs", "snapshot-engine.mjs",
            "target-locator.mjs", "form-actions.mjs", "browser-launcher.mjs", "session-page.mjs",
            "session-lifecycle.mjs", "actions-lifecycle.mjs", "actions-observe.mjs", "actions-interact.mjs",
            "actions-transfer.mjs", "actions-advanced.mjs", "actions-human.mjs", "actions-perf.mjs");

    private final PlaywrightBackendProcess sidecar;
    private final PlaywrightBackendEvents events = new PlaywrightBackendEvents();
    private final Map<String, Long> sessionGeneration = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, MirrorConfig> mirroredSessions = new ConcurrentHashMap<>(); // 正在镜像的会话
    private final ConcurrentMap<String, String> lastUrls = new ConcurrentHashMap<>(); // 各会话最近一次观测到的 URL
    private final Set<String> controlledSessions = ConcurrentHashMap.newKeySet(); // 智能体持续控制中的会话集合
    private final AtomicBoolean probing = new AtomicBoolean();

    private volatile boolean mirrorCapable; // 握手 capabilities 协商出的镜像能力标志
    private volatile long lastProbeAt;
    private volatile Availability state = Availability.unavailable("浏览器运行时尚未检测");
    private volatile boolean closed;

    public PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper) {
        this(node, script, home, mapper, IDLE_SHUTDOWN_MS);
    }

    PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper, long idleShutdownMs) {
        this(node, script, home, mapper, idleShutdownMs, Map.of());
    }

    public PlaywrightBackend(Path node, Path script, Path home, ObjectMapper mapper, long idleShutdownMs,
            Map<String, String> environment) {
        this.sidecar = new PlaywrightBackendProcess(node, script, home, mapper, idleShutdownMs, environment,
                this::handleSidecarEvent, () -> !mirroredSessions.isEmpty(), this::replayMirroredSessions);
    }

    // 查状态时直接给上次的结果，别让打开工具面板的人等浏览器启动
    @Override
    public Availability availability() {
        Availability current = state;
        // 首次检测由外面发起。失败后即使多个请求同时来查，也只让一个线程重试
        if (current.available() || closed || lastProbeAt == 0
                || System.currentTimeMillis() - lastProbeAt <= REPROBE_INTERVAL_MS
                || !probing.compareAndSet(false, true)) {
            return current;
        }
        Thread thread = new Thread(() -> {
            try {
                probe();
            } finally {
                probing.set(false);
            }
        }, "pilot-browser-reprobe");
        thread.setDaemon(true);
        thread.start();
        return current;
    }

    /**
     * 同步握手探测：成功才将能力标记为可用，可重复调用
     */
    public Availability probe() {
        // 开始和结束都记一次时间，避免检测很慢时一结束就触发下一轮重试
        lastProbeAt = System.currentTimeMillis();
        try {
            JsonNode reply = sidecar.request(null, "probe", Map.of(), PROBE_TIMEOUT);
            state = Availability.ready();
            // 旧版进程能操作浏览器，但不一定能持续给面板传画面
            mirrorCapable = PlaywrightBackendProtocol.declaresMirror(reply.path("capabilities"));
            log.info("浏览器运行时可用：{}", reply.path("text").asString(""));
        } catch (BrowserException e) {
            state = Availability.unavailable(PlaywrightBackendProtocol.friendlyError(e.getMessage()));
            log.warn("浏览器运行时不可用：{}", state.reason());
            sidecar.stopProcess();
        }
        lastProbeAt = System.currentTimeMillis();
        return state;
    }

    // 把操作名和参数分开发给 Node，调用方还要用原来的命令核对执行结果
    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        Availability current = state;
        Checks.isTrue(current.available(), () -> new BrowserException("浏览器当前不可用：" + current.reason()));
        Map<String, Object> arguments = new LinkedHashMap<>(command);
        String op = String.valueOf(arguments.remove("op"));
        JsonNode reply;
        try {
            reply = PlaywrightBackendProtocol.executeWithStabilityFallback(sidecar::request, sessionId, op, arguments,
                    timeout);
        } catch (BrowserException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            // 找不到按钮只影响这次操作。确定浏览器本身用不了时才改全局状态
            if (PlaywrightBackendProtocol.isAvailabilityFatalMessage(message)) {
                state = Availability.unavailable(message);
            }
            throw new BrowserException(restartNotice(sessionId) + message);
        }

        // 后续的点击一般不带网址，记住跳转后的实际地址供权限检查使用
        String prefix = restartNotice(sessionId);
        String screenshot = reply.path("screenshot").asString("");
        Map<String, Object> metadata = PlaywrightBackendProtocol.extractMetadata(reply);
        if (metadata.get("url") instanceof String live && !live.isBlank()) {
            lastUrls.put(sessionId, live);
        }
        return new Reply(prefix + reply.path("text").asString(""), screenshot.isBlank() ? null : screenshot, metadata);
    }

    @Override
    public String currentUrl(String sessionId) {
        return sessionId == null ? null : lastUrls.get(sessionId);
    }

    // 即使子进程已经退出，本地记下的网址、控制权和画面订阅也要一起清掉
    @Override
    public void closeSession(String sessionId) {
        sessionGeneration.remove(sessionId);
        mirroredSessions.remove(sessionId);
        controlledSessions.remove(sessionId);
        lastUrls.remove(sessionId);
        events.clearSession(sessionId);
        if (!sidecar.isAlive()) {
            return;
        }
        try {
            sidecar.request(sessionId, "close", Map.of(), PlaywrightBackendProcess.CLOSE_TIMEOUT);
        } catch (BrowserException ignored) {
            // 进程已退出时，会话本来就不存在
        }
    }

    @Override
    public void close() {
        closed = true;
        events.close();
        sidecar.close();
    }

    @Override
    public void setEventListener(BrowserEventListener listener) {
        events.setListener(listener);
    }

    /**
     * sidecar 是否声明了镜像事件能力
     */
    public boolean mirrorCapable() {
        return mirrorCapable;
    }

    @Override
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
        mirrorControl(sessionId, start, maxWidth, quality, true);
    }

    /**
     * 控制会话页面镜像；{@code capture=false} 时不推截图帧但仍保留防空闲回收登记
     */
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality, boolean capture) {
        updateMirrorRegistration(sessionId, start, maxWidth, quality, capture);
        sendMirrorCommand(sessionId, start, maxWidth, quality, capture);
    }

    @Override
    public void focusPage(String sessionId) {
        try {
            sidecar.request(sessionId, "focus", Map.of(), PAGE_SIGNAL_TIMEOUT);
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
        updateAgentControlState(sessionId, active);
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

    private void updateMirrorRegistration(String sessionId, boolean start, int maxWidth, int quality, boolean capture) {
        if (sessionId == null) return;
        if (start) {
            mirroredSessions.put(sessionId, new MirrorConfig(maxWidth, quality, capture));
        } else {
            mirroredSessions.remove(sessionId);
        }
    }

    private void updateAgentControlState(String sessionId, boolean active) {
        if (sessionId == null) return;
        if (active) {
            controlledSessions.add(sessionId);
        } else {
            controlledSessions.remove(sessionId);
        }
    }

    private void sendMirrorCommand(String sessionId, boolean start, int maxWidth, int quality, boolean capture) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("maxWidth", maxWidth);
        arguments.put("quality", quality);
        arguments.put("capture", capture);
        try {
            sidecar.request(sessionId, start ? "mirror-start" : "mirror-stop", arguments, PAGE_SIGNAL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 运行时未就绪或无活动页面：sidecar 已登记镜像请求，浏览器启动后自然生效
        }
    }

    // 新进程不知道哪些面板还开着。补发画面订阅，跳过本次已经在处理的会话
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
            sendMirrorCommand(sid, true, cfg.getMaxWidth(), cfg.getQuality(), cfg.isCapture());
        }
    }

    // 不要为了清掉旧页面上的标记，又启动一个新浏览器
    private void signalIfAlive(String sessionId, String op, Map<String, Object> args) {
        if (!sidecar.isAlive()) {
            return;
        }
        try {
            sidecar.request(sessionId, op, args, PAGE_SIGNAL_TIMEOUT);
        } catch (BrowserException ignored) {
            // 没有活动页面或正在退出
        }
    }

    // 用户也能直接在浏览器里停止控制或切换页面，不能只靠工具调用的返回值更新状态
    private void handleSidecarEvent(JsonNode node) {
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
        // 先更新上面的记录，再通知监听方。这样它收到事件后就能查到最新状态
        events.dispatch(sessionId, kind, node);
    }

    // 进程在会话使用期间被重启过时，提醒模型页面状态已丢失
    private String restartNotice(String sessionId) {
        long current = sidecar.currentGeneration();
        Long previous = sessionGeneration.put(sessionId, current);
        return previous != null && previous != current
                ? "（浏览器进程自上次使用后重启过，此前打开的页面和登录状态已丢失，请重新 navigate。）\n" : "";
    }

    @Getter
    private static class MirrorConfig {
        private final int maxWidth;
        private final int quality;
        private final boolean capture;

        MirrorConfig(int maxWidth, int quality, boolean capture) {
            this.maxWidth = maxWidth;
            this.quality = quality;
            this.capture = capture;
        }
    }
}
