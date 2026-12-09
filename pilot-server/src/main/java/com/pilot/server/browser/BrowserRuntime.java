package com.pilot.server.browser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.tool.Availability;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.NpmInstall;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.runtime.SourceLayout;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时的装配与生命周期。
 *
 * <p>启动时在后台线程里依次完成：释放 sidecar 脚本 → 用固定版本的 {@code playwright-core}
 * 安装依赖（首次）→ 与 sidecar 握手并真的启动一次浏览器。只有握手成功，{@link #availability()}
 * 才返回可用，{@code browser} 工具才会向模型声明；失败时原因会保留下来原样告知模型。
 *
 * <p>浏览器来源：Chromium 默认收进 {@code .pilot/browser/browsers}（显式配 {@code pilot.browser.home}
 * 或 {@code PILOT_DATA_DIR} 时改用对应目录，见 {@link BrowserHome}），
 * {@code PLAYWRIGHT_BROWSERS_PATH} 指向该处，下载也落这里，删 {@code .pilot} 即全量清理；
 * 优先于系统 Chrome / Edge 使用——版本配套、行为跨机器一致；
 * {@code pilot.browser.prefer-bundled=false} 可反转。
 *
 * <p>默认无头运行（{@code pilot.browser.headless=true}）：页面只在右侧「浏览器」面板里显示，
 * 地址栏与点击/滚轮/键盘都在面板内完成，不再额外弹一个浏览器窗口。想用系统窗口直接接管时
 * 设 {@code PILOT_BROWSER_HEADLESS=false}；无桌面会话时配置的有头也会自动降级无头。
 * 空闲回收：无头 10 分钟（面板正在显示该页面时不回收），有头默认不回收（可用
 * {@code pilot.browser.idle-shutdown-seconds} 显式控制）。
 *
 * <p>运行时目录默认是仓库根的 {@code .pilot/browser}（与内置 Node/Python 同处，不进 git）；
 * 显式配了 {@code pilot.data.dir}/{@code PILOT_DATA_DIR} 时改用它下面的 {@code browser}，
 * 找不到仓库根时也用数据目录。详见 {@link BrowserHome}。
 */
@Component
@Slf4j
public class BrowserRuntime implements BrowserBackend, SmartLifecycle {
    private static final Duration NPM_INSTALL_TIMEOUT = Duration.ofMinutes(5);
    /** 下载 Chromium，体积大，官方源和镜像各试一次。 */
    private static final Duration CHROMIUM_INSTALL_TIMEOUT = Duration.ofMinutes(15);
    /** 探测本机外部 Chrome CDP 端点的连接与请求超时。 */
    private static final Duration CDP_PROBE_TIMEOUT = Duration.ofSeconds(2);
    /** 直连本机回环调试端口：显式绕过外部代理且不跟随重定向，防止代理干扰或 SSRF。 */
    private static final HttpClient CDP_PROBE_CLIENT =
        HttpClient.newBuilder().proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(CDP_PROBE_TIMEOUT).build();
    /** 固定版本：sidecar 协议与快照脚本只针对这个版本验证过。 */
    static final String PLAYWRIGHT_VERSION = "1.64.1";
    private static final String SCRIPT_RESOURCE = "browser/browser-sidecar.mjs";
    private static final String SCRIPT_NAME = "browser-sidecar.mjs";

    private final BrowserHome browserHome;
    private final ObjectMapper mapper;
    private final RuntimeMirrors mirrors;
    private final boolean enabled;
    private final boolean provision;
    private final boolean downloadChromium;
    /** 配置要求的有头/无头；实际生效值还要叠加无桌面降级。 */
    private final boolean headlessConfigured;
    private final boolean preferBundled;
    private final String browsersDir;
    /** >=0：显式秒数；-1：自动（无头 10 分钟，有头不回收）。 */
    private final long idleShutdownSeconds;
    /** 外网主机清单：逗号或空白分隔，{@code *.example.com} 覆盖子域；空表示不额外收紧。 */
    private final String allowHosts;
    private final String denyHosts;
    /** 外部 CDP 端点（用户自己开着的 Chrome）；留空表示只用内置浏览器。 */
    private volatile String cdpEndpoint;
    private volatile BrowserSettings browserSettings;
    private volatile boolean endpointUpdated;
    /** 串行化后台准备流程，避免连续热切换并发读写目录或同时拉起多个 sidecar。 */
    private final Object prepareLock = new Object();
    private long prepareGeneration;

    private volatile PlaywrightBackend backend;
    private volatile String pendingReason = "浏览器运行时尚未启动";
    private volatile boolean running;
    private volatile Thread worker;
    /** 最近一次装配实际生效的 headless（含无桌面降级）：前端据此判断有没有窗口可置前。 */
    private volatile boolean lastHeadless = true;
    /** 镜像订阅方注册的监听者：backend 异步重建时随实例转移。 */
    private volatile BrowserEventListener eventListener;
    /** 浏览器子通道增删监听者：用于前端自动切到活跃的 browser_agent 泳道。 */
    private volatile BiConsumer<String, LaneInfo> laneListener;
    /** 用户接管开关（会话级内存态，不落库）：BrowserTool 据此拦截交互类动作。 */
    private final ConcurrentMap<String, Boolean> interactionsPaused = new ConcurrentHashMap<>();
    /** 派生出的子浏览器泳道（键为 childBrowserSessionId）。 */
    private final ConcurrentMap<String, LaneInfo> childLanes = new ConcurrentHashMap<>();
    /** 智能体自动控制锁定态（键为 browserSessionId）。 */
    private final ConcurrentMap<String, ControlState> agentControls = new ConcurrentHashMap<>();
    private volatile String sensitiveHosts = "";
    private volatile String sensitiveAllowHosts = "";
    private volatile long maxDownloadBytes = 0L;

    private record ControlState(boolean active, String status) {
    }

    /** 外部 Chrome CDP 端点探测结果。 */
    public record CdpProbeResult(boolean ok, String endpoint, String browser, String protocolVersion, String error) {
        public CdpProbeResult {
            endpoint = endpoint == null ? "" : endpoint;
            browser = browser == null ? "" : browser;
            protocolVersion = protocolVersion == null ? "" : protocolVersion;
            error = error == null ? "" : error;
        }
    }

    public record LaneInfo(String browserSessionId, String parentSessionId, String agentId, String label,
        Instant createdAt) {
        public LaneInfo {
            browserSessionId = browserSessionId == null ? "" : browserSessionId.strip();
            parentSessionId = parentSessionId == null ? "" : parentSessionId.strip();
            agentId = agentId == null ? "" : agentId.strip();
            label = label == null ? "" : label.strip();
            createdAt = createdAt == null ? Instant.now() : createdAt;
        }
    }

    @Autowired(required = false)
    public void setBrowserSettings(BrowserSettings browserSettings) {
        this.browserSettings = browserSettings;
        if (browserSettings != null && !endpointUpdated) {
            this.cdpEndpoint = safeNormalizeCdpEndpoint(browserSettings.cdpEndpoint());
        }
    }

    @Autowired(required = false)
    public void setSensitiveRules(@Value("${pilot.browser.sensitive-hosts:}") String sensitiveHosts,
        @Value("${pilot.browser.sensitive-allow-hosts:}") String sensitiveAllowHosts,
        @Value("${pilot.browser.max-download-bytes:0}") long maxDownloadBytes) {
        this.sensitiveHosts = sensitiveHosts == null ? "" : sensitiveHosts.strip();
        this.sensitiveAllowHosts = sensitiveAllowHosts == null ? "" : sensitiveAllowHosts.strip();
        this.maxDownloadBytes = Math.max(0L, maxDownloadBytes);
    }

    public BrowserRuntime(BrowserHome browserHome, ObjectMapper mapper, RuntimeMirrors mirrors,
        @Value("${pilot.browser.enabled:true}") boolean enabled,
        @Value("${pilot.browser.provision:true}") boolean provision,
        @Value("${pilot.browser.download-chromium:true}") boolean downloadChromium,
        @Value("${pilot.browser.headless:true}") boolean headless,
        @Value("${pilot.browser.prefer-bundled:true}") boolean preferBundled,
        @Value("${pilot.browser.browsers-dir:}") String browsersDir,
        @Value("${pilot.browser.idle-shutdown-seconds:-1}") long idleShutdownSeconds,
        @Value("${pilot.browser.allow-hosts:}") String allowHosts,
        @Value("${pilot.browser.deny-hosts:}") String denyHosts,
        @Value("${pilot.browser.cdp-endpoint:}") String cdpEndpoint) {
        this.browserHome = browserHome;
        this.mapper = mapper;
        this.mirrors = mirrors;
        this.enabled = enabled;
        this.provision = provision;
        this.downloadChromium = downloadChromium;
        this.headlessConfigured = headless;
        this.preferBundled = preferBundled;
        this.browsersDir = browsersDir == null ? "" : browsersDir.strip();
        this.idleShutdownSeconds = idleShutdownSeconds;
        this.allowHosts = allowHosts == null ? "" : allowHosts.strip();
        this.denyHosts = denyHosts == null ? "" : denyHosts.strip();
        this.cdpEndpoint = safeNormalizeCdpEndpoint(cdpEndpoint);
    }

    @Override
    public Availability availability() {
        if (!enabled) {
            return Availability.unavailable("浏览器运行时已在配置中关闭（pilot.browser.enabled=false）");
        }
        PlaywrightBackend current = backend;
        return current == null ? Availability.unavailable(pendingReason) : current.availability();
    }

    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        PlaywrightBackend current = backend;
        Checks.isNotNull(current, () -> new BrowserException("浏览器当前不可用：" + availability().reason()));
        return current.execute(sessionId, command, timeout);
    }

    @Override
    public void closeSession(String sessionId) {
        interactionsPaused.remove(sessionId); // 会话关闭即复位接管开关
        childLanes.remove(sessionId);
        agentControls.remove(sessionId);
        PlaywrightBackend current = backend;
        if (current != null) {
            current.closeSession(sessionId);
        }
    }

    @Override
    public void closeSessionTree(String parentSessionId) {
        String parent = parentSessionId == null ? "" : parentSessionId.strip();
        if (parent.isEmpty()) {
            return;
        }
        for (LaneInfo lane : List.copyOf(childLanes.values())) {
            if (parent.equals(lane.parentSessionId())) {
                closeSession(lane.browserSessionId());
            }
        }
        closeSession(parent);
    }

    public void setLaneListener(BiConsumer<String, LaneInfo> listener) {
        this.laneListener = listener;
    }

    public void registerChildSession(String parentSessionId, String childBrowserSessionId, String agentId,
        String label) {
        if (parentSessionId == null || parentSessionId.isBlank() || childBrowserSessionId == null
            || childBrowserSessionId.isBlank()) {
            return;
        }
        String parent = parentSessionId.strip();
        String child = childBrowserSessionId.strip();
        String cleanAgent = agentId == null ? "" : agentId.strip();
        String cleanLabel = label == null || label.isBlank() ? "子代理浏览器" : label.strip();
        LaneInfo lane = new LaneInfo(child, parent, cleanAgent, cleanLabel, Instant.now());
        childLanes.put(child, lane);
        BiConsumer<String, LaneInfo> listener = laneListener;
        if (listener != null) {
            listener.accept(parent, lane);
        }
    }

    public void unregisterChildSession(String childBrowserSessionId) {
        if (childBrowserSessionId != null && !childBrowserSessionId.isBlank()) {
            LaneInfo removed = childLanes.remove(childBrowserSessionId.strip());
            BiConsumer<String, LaneInfo> listener = laneListener;
            if (removed != null && listener != null) {
                listener.accept(removed.parentSessionId(), null);
            }
        }
    }

    public String parentSessionOf(String browserSessionId) {
        if (browserSessionId == null || browserSessionId.isBlank()) {
            return "";
        }
        String key = browserSessionId.strip();
        LaneInfo lane = childLanes.get(key);
        if (lane != null) {
            return lane.parentSessionId();
        }
        int marker = key.indexOf("::browser::");
        return marker > 0 ? key.substring(0, marker) : key;
    }

    public List<LaneInfo> activeLanes(String parentSessionId) {
        String parent = parentSessionId == null ? "" : parentSessionId.strip();
        if (parent.isEmpty()) {
            return List.of();
        }
        List<LaneInfo> result = new ArrayList<>();
        result.add(new LaneInfo(parent, parent, "", "主会话", Instant.EPOCH));
        childLanes.values().stream().filter(lane -> parent.equals(lane.parentSessionId()))
            .sorted(Comparator.comparing(LaneInfo::createdAt)).forEach(result::add);
        return List.copyOf(result);
    }

    /** 用户接管：暂停/恢复智能体的页面交互动作（观察类不受影响）；内存态，重启即清零。 */
    public void setInteractionsPaused(String sessionId, boolean paused) {
        if (paused) {
            interactionsPaused.put(sessionId, Boolean.TRUE);
        } else {
            interactionsPaused.remove(sessionId);
        }
    }

    @Override
    public boolean interactionsPaused(String sessionId) {
        if (interactionsPaused.containsKey(sessionId)) {
            return true;
        }
        String parent = parentSessionOf(sessionId);
        return !parent.equals(sessionId) && interactionsPaused.containsKey(parent);
    }

    @Override
    public void clearOverlay(String sessionId) {
        recordControlState(sessionId, false, "");
        PlaywrightBackend current = backend;
        if (current != null) {
            current.clearOverlay(sessionId);
        }
    }

    @Override
    public boolean agentControlled(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        ControlState state = agentControls.get(sessionId);
        return state != null && state.active();
    }

    public String agentControlStatus(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "";
        }
        ControlState state = agentControls.get(sessionId);
        return state == null ? "" : state.status();
    }

    /** 仅更新运行时的控制态投影（用于接收 sidecar 主动推送的事件，避免回发死循环）。 */
    public void recordControlState(String sessionId, boolean active, String status) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (active) {
            agentControls.put(sessionId, new ControlState(true, status == null ? "" : status));
        } else {
            agentControls.remove(sessionId);
        }
    }

    @Override
    public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        recordControlState(sessionId, active, status);
        PlaywrightBackend current = backend;
        if (current != null) {
            current.setAgentControl(sessionId, active, status, resume);
        }
    }

    /** 运行结束时清理主会话及所属浏览器子通道残留的智能体接管态，避免 Web 镜像交互被永久锁死。 */
    public void releaseSessionControls(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        List<String> targets = new ArrayList<>();
        for (String key : agentControls.keySet()) {
            if (sessionId.equals(key) || sessionId.equals(parentSessionOf(key))) {
                targets.add(key);
            }
        }
        for (String target : targets) {
            setAgentControl(target, false, "", false);
        }
    }

    @Override
    public void stopControl(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            recordControlState(sessionId, false, "");
            setInteractionsPaused(sessionId, true);
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.stopControl(sessionId);
        }
    }

    @Override
    public boolean supportsProcessRecording() {
        PlaywrightBackend current = backend;
        return current != null && current.supportsProcessRecording();
    }

    @Override
    public void invalidateRefs(String sessionId) {
        PlaywrightBackend current = backend;
        if (current != null) {
            current.invalidateRefs(sessionId);
        }
    }

    @Override
    public void setEventListener(BrowserEventListener listener) {
        synchronized (this) {
            this.eventListener = listener;
            PlaywrightBackend current = backend;
            if (current != null) {
                current.setEventListener(listener);
            }
        }
    }

    @Override
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
        PlaywrightBackend current = backend;
        if (current != null) {
            current.mirrorControl(sessionId, start, maxWidth, quality);
        }
    }

    /** 开/关截图推帧，但不把会话从「有人在看」里摘掉。 */
    public void mirrorCapture(String sessionId, boolean capture, int maxWidth, int quality) {
        PlaywrightBackend current = backend;
        if (current != null) {
            current.mirrorControl(sessionId, true, maxWidth, quality, capture);
        }
    }

    @Override
    public void focusPage(String sessionId) {
        PlaywrightBackend current = backend;
        if (current != null) {
            current.focusPage(sessionId);
        }
    }

    /** 最近一次装配实际生效的 headless（含无桌面降级）；外部 Chrome 接管模式固定返回 false。 */
    public boolean headless() {
        return !usingExternalCdp() && lastHeadless;
    }

    /** 当前生效的已归一化外部 CDP 端点；空字符串表示使用内置 Chromium。 */
    public String activeCdpEndpoint() {
        String current = !endpointUpdated && browserSettings != null ? browserSettings.cdpEndpoint() : this.cdpEndpoint;
        return current == null ? "" : current;
    }

    /** 是否已配置外部本机 Chrome CDP 接管模式。 */
    public boolean usingExternalCdp() {
        return !activeCdpEndpoint().isEmpty();
    }

    /**
     * 热切换外部 CDP 端点（留空切回内置 Chromium）。
     *
     * <p>运行时已启动时会平稳关闭旧 backend、清理失效会话态，并在后台线程重建连接，无需重启服务。
     */
    public synchronized void updateCdpEndpoint(String normalizedEndpoint) {
        String next = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        this.cdpEndpoint = next;
        this.endpointUpdated = true;
        this.lastHeadless = next.isEmpty() && resolveHeadless();
        if (!running || !enabled) {
            return;
        }
        PlaywrightBackend previous = backend;
        backend = null;
        clearRuntimeSessionState();
        pendingReason = next.isEmpty() ? "正在切回内置浏览器，请稍候…" : "正在连接外部 Chrome（" + next + "），请稍候…";
        closeBackendQuietly(previous);
        long generation = launchPrepareLocked(next, true);
        log.info("浏览器运行时已触发热切换（generation={}，mode={}）", generation, next.isEmpty() ? "builtin" : "cdp");
    }

    /** 探测本机 Chrome/Edge CDP 调试端口是否可达，返回浏览器版本与协议版本。 */
    public CdpProbeResult probeCdpEndpoint(String rawEndpoint) {
        String normalized;
        try {
            normalized = BrowserSettings.normalizeCdpEndpoint(rawEndpoint);
        } catch (IllegalArgumentException e) {
            return new CdpProbeResult(false, "", "", "", e.getMessage());
        }
        if (normalized.isEmpty()) {
            return new CdpProbeResult(false, "", "", "", "请先填写本机 Chrome CDP 端点地址（例如 http://127.0.0.1:9222）");
        }
        URI target = URI.create(normalized + "/json/version");
        HttpRequest request = HttpRequest.newBuilder(target).timeout(CDP_PROBE_TIMEOUT)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return new CdpProbeResult(false, normalized, "", "", "端点返回 HTTP " + response.statusCode()
                    + "，请确认填写的是 Chrome/Edge 远程调试端口（如 --remote-debugging-port=9222）");
            }
            JsonNode root = mapper.readTree(response.body());
            if (root == null || !root.isObject()) {
                return new CdpProbeResult(false, normalized, "", "", "端点响应不是有效的 CDP JSON，请确认该端口为 Chrome/Edge 调试服务");
            }
            String browser = root.path("Browser").asString("").strip();
            String protocolVersion = root.path("Protocol-Version").asString("").strip();
            if (browser.isEmpty() && protocolVersion.isEmpty()) {
                return new CdpProbeResult(false, normalized, "", "",
                    "端点响应缺少 Browser / Protocol-Version 字段，该端口可能不是 Chrome/Edge CDP 调试服务");
            }
            return new CdpProbeResult(true, normalized, browser, protocolVersion, "");
        } catch (HttpTimeoutException e) {
            return new CdpProbeResult(false, normalized, "", "",
                "连接 " + normalized + " 超时，请确认本机 Chrome/Edge 已使用 --remote-debugging-port=9222 启动且端口畅通");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CdpProbeResult(false, normalized, "", "", "探测本机 CDP 端点被中断");
        } catch (IOException e) {
            if (hasCause(e, ConnectException.class)) {
                return new CdpProbeResult(false, normalized, "", "",
                    "无法连接到 " + normalized + "（连接被拒绝）。请先用 --remote-debugging-port=9222 启动本机 Chrome 或 Edge 后重试");
            }
            String detail =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return new CdpProbeResult(false, normalized, "", "",
                "探测 " + normalized + " 失败：" + detail + "。请确认已用 --remote-debugging-port=9222 启动 Chrome/Edge");
        } catch (RuntimeException e) {
            return new CdpProbeResult(false, normalized, "", "", "端点响应解析失败，请确认该端口为 Chrome/Edge CDP 调试服务");
        }
    }

    /** sidecar 是否声明了镜像事件能力（握手协商结果；未就绪时为 false）。 */
    public boolean mirrorCapable() {
        PlaywrightBackend current = backend;
        return current != null && current.mirrorCapable();
    }

    @Override
    public synchronized void start() {
        running = true;
        if (!enabled) {
            return;
        }
        String effectiveCdp = activeCdpEndpoint();
        this.cdpEndpoint = effectiveCdp;
        pendingReason = "浏览器运行时正在准备（首次使用需要安装依赖，请稍后再试）";
        launchPrepareLocked(effectiveCdp, false);
    }

    @Override
    public void stop() {
        PlaywrightBackend current;
        Thread currentWorker;
        synchronized (this) {
            running = false;
            prepareGeneration++;
            current = backend;
            backend = null;
            currentWorker = worker;
            worker = null;
            clearRuntimeSessionState();
        }
        if (currentWorker != null && currentWorker != Thread.currentThread()) {
            currentWorker.interrupt();
        }
        closeBackendQuietly(current);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private long launchPrepareLocked(String targetCdp, boolean switched) {
        long generation = ++prepareGeneration;
        Thread previousWorker = worker;
        if (previousWorker != null && previousWorker != Thread.currentThread() && previousWorker.isAlive()) {
            previousWorker.interrupt();
        }
        Thread thread = new Thread(() -> prepare(generation, targetCdp, switched), "pilot-browser-provision");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
        return generation;
    }

    private void prepare(long targetGeneration, String targetCdp, boolean switched) {
        if (switched) {
            notifyBrowserSwitched();
        }
        synchronized (prepareLock) {
            if (!isCurrentGeneration(targetGeneration)) {
                return;
            }
            try {
                Path home = browserHome.directory();
                Files.createDirectories(home);
                Path script = home.resolve(SCRIPT_NAME);
                writeIfChanged(script);
                writePackageJson(home);
                Path node = resolveNodeExecutable();
                if (node == null) {
                    String reason = "没有找到 Node.js（浏览器验证需要 Node 22）。安装 Node，或让内置运行时下载完成后重启服务。";
                    updatePendingReason(targetGeneration, reason);
                    log.warn(reason);
                    return;
                }
                Path playwright = home.resolve("node_modules").resolve("playwright-core");
                Path sharedNodeModules = null;
                Path sharedBrowsers = null;
                if (!Files.isDirectory(playwright)) {
                    Path sharedRuntime = sharedRepositoryRuntime(home, SourceLayout.workingDirectory());
                    if (sharedRuntime != null) {
                        sharedNodeModules = sharedRuntime.resolve("node_modules");
                        if (browsersDir.isEmpty() && !hasChromium(home.resolve("browsers"))
                            && hasChromium(sharedRuntime.resolve("browsers"))) {
                            sharedBrowsers = sharedRuntime.resolve("browsers");
                        }
                        log.info("隔离目录 {} 未安装 playwright-core，只读复用主仓库共享运行时 {}（日志与会话端点仍保持隔离）", home, sharedRuntime);
                    } else {
                        if (!provision) {
                            updatePendingReason(targetGeneration, "浏览器依赖 playwright-core 尚未安装（目录：" + home
                                + "），且自动安装已关闭（pilot.browser.provision=false）。可开启自动安装，或通过 --pilot.browser.home 指向已准备的浏览器运行时目录。");
                            return;
                        }
                        if (!install(home, node)) {
                            updatePendingReason(targetGeneration,
                                "安装 playwright-core 失败（目录：" + home + "，需要能访问 npm 源）。日志：" + home.resolve("install.log"));
                            return;
                        }
                    }
                }
                if (!isCurrentGeneration(targetGeneration)) {
                    return;
                }
                boolean headless = targetCdp.isEmpty() && resolveHeadless();
                Map<String, String> environment =
                    sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers, targetCdp);
                PlaywrightBackend candidate = createBackend(node, script, home, idleMillis(headless), environment);
                candidate.setEventListener(eventListener);
                Availability result = candidate.probe();
                if (!result.available() && targetCdp.isEmpty() && provision && downloadChromium
                    && sharedBrowsers == null && result.reason().contains("没有找到可用的")
                    && isCurrentGeneration(targetGeneration) && installChromium(home, node)) {
                    result = candidate.probe();
                }
                // 即使探测失败也保留 backend：之后用户装好浏览器或启动 Chrome 调试端口，availability() 会自动重测。
                boolean accepted;
                synchronized (this) {
                    accepted = running && targetGeneration == prepareGeneration;
                    if (accepted) {
                        lastHeadless = headless;
                        candidate.setEventListener(eventListener);
                        backend = candidate;
                    }
                }
                if (!accepted) {
                    closeBackendQuietly(candidate);
                }
            } catch (IOException | RuntimeException e) {
                String reason = "浏览器运行时准备失败：" + e.getMessage();
                updatePendingReason(targetGeneration, reason);
                log.warn(reason, e);
            }
        }
    }

    PlaywrightBackend createBackend(Path node, Path script, Path home, long idleMillis,
        Map<String, String> environment) {
        return new PlaywrightBackend(node, script, home, mapper, idleMillis, environment);
    }

    Path resolveNodeExecutable() {
        return findNode();
    }

    private synchronized boolean isCurrentGeneration(long targetGeneration) {
        return running && targetGeneration == prepareGeneration;
    }

    private synchronized void updatePendingReason(long targetGeneration, String reason) {
        if (targetGeneration == prepareGeneration) {
            this.pendingReason = reason;
        }
    }

    private void clearRuntimeSessionState() {
        interactionsPaused.clear();
        childLanes.clear();
        agentControls.clear();
    }

    private void notifyBrowserSwitched() {
        BrowserEventListener listener = eventListener;
        if (listener == null) {
            return;
        }
        try {
            ObjectNode payload = mapper.createObjectNode();
            payload.put("event", "browser-closed");
            payload.put("reason", "cdp-switched");
            listener.onEvent("", "browser-closed", payload);
        } catch (RuntimeException e) {
            log.debug("通知浏览器热切换事件失败：{}", e.getMessage());
        }
    }

    private static void closeBackendQuietly(PlaywrightBackend target) {
        if (target == null) {
            return;
        }
        try {
            target.close();
        } catch (RuntimeException e) {
            log.warn("关闭旧浏览器后端时发生异常：{}", e.getMessage());
        }
    }

    private static String safeNormalizeCdpEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return BrowserSettings.normalizeCdpEndpoint(raw);
        } catch (IllegalArgumentException e) {
            log.warn("忽略无效的外部 CDP 端点配置（{}）：{}", raw, e.getMessage());
            return "";
        }
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    boolean install(Path home, Path node) {
        Path npm = sibling(node, "npm");
        if (npm == null) {
            log.warn("没有找到 npm，无法安装 playwright-core");
            return false;
        }
        log.info("第一次使用浏览器验证，正在安装 playwright-core@{}", PLAYWRIGHT_VERSION);
        List<String> command = NpmInstall.command(npm, List.of("--omit=dev"));
        for (Map<String, String> environment : mirrors.npmAttempts(Map.of())) {
            if (run(home, node, NPM_INSTALL_TIMEOUT, command, environment) == 0
                && Files.isDirectory(home.resolve("node_modules").resolve("playwright-core"))) {
                return true;
            }
            if (environment.isEmpty()) {
                log.info("首次安装未成功，使用备用 npm 源重试");
            }
        }
        return false;
    }

    boolean installChromium(Path home, Path node) {
        Path cli = home.resolve("node_modules").resolve("playwright-core").resolve("cli.js");
        if (!Files.isRegularFile(cli)) {
            return false;
        }
        Path browsers = browsersPath(home);
        log.info("本机没有可用的浏览器，正在下载内置 Chromium（完整版约 400MB，仅此一次，落盘 {}）", browsers);
        // 只装完整版：sidecar 一律显式传 executablePath（无头降级也是完整版跑无头模式），
        // playwright 1.49+ 附带的 headless-shell 用不上，--no-shell 省掉这份下载。
        // 首次下载失败后使用配置的备用镜像。
        List<String> command = List.of(node.toString(), cli.toString(), "install", "chromium", "--no-shell");
        Map<String, String> base = chromiumDownloadEnvironment(browsers);
        if (run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, base) == 0 && hasChromium(browsers)) {
            return true;
        }
        log.info("首次下载未成功，使用备用 Chromium 镜像重试");
        Map<String, String> mirror = new LinkedHashMap<>(base);
        mirror.putAll(mirrors.chromiumEnvironment());
        return run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, mirror) == 0 && hasChromium(browsers);
    }

    /** Chromium 下载/安装命令的环境变量：落盘目录收进 .pilot，不污染全局缓存。 */
    private Map<String, String> chromiumDownloadEnvironment(Path browsers) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PLAYWRIGHT_BROWSERS_PATH", browsers.toString());
        return env;
    }

    /** @return PLAYWRIGHT_BROWSERS_PATH 下是否已有 chromium-* 目录（安装成功的粗校验） */
    private static boolean hasChromium(Path browsers) {
        if (!Files.isDirectory(browsers)) {
            return false;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(browsers)) {
            return entries
                .anyMatch(path -> Files.isDirectory(path) && path.getFileName().toString().startsWith("chromium-"));
        } catch (IOException e) {
            return false;
        }
    }

    /** 有头/无头的实际生效值：配置值叠加无桌面降级。 */
    private boolean resolveHeadless() {
        if (!headlessConfigured && !desktopAvailable()) {
            log.warn("配置为有头，但当前环境没有桌面会话（Windows 服务会话 / 无 DISPLAY），自动降级为无头运行");
            return true;
        }
        return headlessConfigured;
    }

    /** 桌面开窗与浏览器运行时共用同一套会话判定，避免各平台各写一份。 */
    public static boolean desktopAvailable() {
        return desktopAvailable(HostOs.name(), System.getenv());
    }

    /**
     * 有没有可用的桌面会话——有头窗口能不能真开出来只取决于操作系统层面。
     *
     * <p><b>不能用 {@code GraphicsEnvironment.isHeadless()}：</b>Spring Boot 启动时会把
     * {@code java.awt.headless} 统一设成 {@code true}（Web 应用的标准做法，防止 AWT 意外初始化），
     * 该标志只约束 JVM 内的 AWT，与子进程 Chromium 能否开窗口无关——用它判断会在
     * 所有 Spring Boot 部署里误降级，本地有桌面的 Windows 也一样中招（实测踩过）。
     *
     * <p>真实信号：Windows 服务会话（Session 0，{@code SESSIONNAME=Services}）没有交互桌面，
     * 控制台与 RDP 会话都有，变量缺失时按有桌面处理（本地 Web 应用是主流形态）；
     * Linux 看非空 {@code DISPLAY} / {@code WAYLAND_DISPLAY}（CI、纯 SSH 环境正确降级）；
     * macOS 在纯 SSH 会话（{@code SSH_CONNECTION} 或 {@code SSH_TTY} 非空）时视为无本地桌面。
     */
    static boolean desktopAvailable(String osName, Map<String, String> environment) {
        Map<String, String> env = environment == null ? Map.of() : environment;
        if (HostOs.isWindows(osName)) {
            String session = env.get("SESSIONNAME");
            return !"Services".equalsIgnoreCase(session) && !"Service".equalsIgnoreCase(session);
        }
        if (HostOs.isMac(osName)) {
            return !nonBlank(env.get("SSH_CONNECTION")) && !nonBlank(env.get("SSH_TTY"));
        }
        return nonBlank(env.get("DISPLAY")) || nonBlank(env.get("WAYLAND_DISPLAY"));
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 空闲回收策略：显式秒数优先；自动模式下无头 10 分钟，有头不回收（用户可能正看着窗口）。 */
    private long idleMillis(boolean headless) {
        if (idleShutdownSeconds >= 0) {
            return idleShutdownSeconds * 1000L;
        }
        return headless ? 10 * 60_000L : 0L;
    }

    /** sidecar 进程的注入环境：浏览器选型与有头/无头全部由 Java 配置驱动。 */
    Map<String, String> sidecarEnvironment(Path home, boolean headless) {
        return sidecarEnvironment(home, headless, null, null, activeCdpEndpoint());
    }

    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers) {
        return sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers, activeCdpEndpoint());
    }

    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers,
        String targetCdpEndpoint) {
        Map<String, String> env = new LinkedHashMap<>();
        Path effectiveBrowsers = sharedBrowsers != null ? sharedBrowsers : browsersPath(home);
        env.put("PLAYWRIGHT_BROWSERS_PATH", effectiveBrowsers.toString());
        env.put("PILOT_BROWSER_HEADLESS", headless ? "true" : "false");
        if (sharedNodeModules != null) {
            env.put("NODE_PATH", sharedNodeModules.toAbsolutePath().normalize().toString());
        }
        if (!preferBundled) {
            env.put("PILOT_BROWSER_PREFER_BUNDLED", "false");
        }
        // 主机清单与外部端点都交给 sidecar 判：留空即保持原有保守行为，写错由 sidecar 忽略。
        Map<String, String> passthrough = new LinkedHashMap<>();
        passthrough.put("PILOT_BROWSER_ALLOW_HOSTS", allowHosts);
        passthrough.put("PILOT_BROWSER_DENY_HOSTS", denyHosts);
        passthrough.put("PILOT_BROWSER_CDP", targetCdpEndpoint == null ? "" : targetCdpEndpoint);
        passthrough.put("PILOT_BROWSER_SENSITIVE_HOSTS", sensitiveHosts);
        passthrough.put("PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS", sensitiveAllowHosts);
        if (maxDownloadBytes > 0) {
            passthrough.put("PILOT_BROWSER_MAX_DOWNLOAD_BYTES", Long.toString(maxDownloadBytes));
        }
        passthrough.forEach((key, value) -> {
            if (!value.isEmpty()) {
                env.put(key, value);
            }
        });
        return env;
    }

    /** 仅当未显式指定 pilot.browser.home 且隔离数据目录缺依赖时，才只读探测主仓库 .pilot/browser。 */
    Path sharedRepositoryRuntime(Path home, Path workingDirectory) {
        if (browserHome.explicitlyConfigured() || workingDirectory == null) {
            return null;
        }
        Path root = SourceLayout.serverRoot(workingDirectory);
        if (root == null) {
            return null;
        }
        Path candidate = SourceLayout.localData(root).resolve("browser").toAbsolutePath().normalize();
        Path normalizedHome = home.toAbsolutePath().normalize();
        if (candidate.equals(normalizedHome)) {
            return null;
        }
        return Files.isDirectory(candidate.resolve("node_modules").resolve("playwright-core")) ? candidate : null;
    }

    /** 内置 Chromium 落盘目录：默认在运行时目录下的 browsers/，可用配置改到别处。 */
    private Path browsersPath(Path home) {
        if (browsersDir.isEmpty()) {
            return home.resolve("browsers");
        }
        Path configured = Path.of(browsersDir);
        return configured.isAbsolute() ? configured.normalize()
            : SourceLayout.workingDirectory().resolve(configured).normalize();
    }

    int run(Path home, Path node, Duration timeout, List<String> command, Map<String, String> environment) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(home.toFile());
        String path = builder.environment().getOrDefault("PATH", "");
        builder.environment().put("PATH", node.getParent() + File.pathSeparator + path);
        RuntimeMirrors.applyEnvironment(builder.environment(), environment);
        return ProcessSupport.runLogged(builder, home.resolve("install.log"), timeout, log);
    }

    private void writeIfChanged(Path script) throws IOException {
        Path policy = script.resolveSibling("browser-policy.mjs");
        try (InputStream input = new ClassPathResource("browser/browser-policy.mjs").getInputStream()) {
            byte[] bytes = input.readAllBytes();
            if (!Files.isRegularFile(policy) || !java.util.Arrays.equals(Files.readAllBytes(policy), bytes)) {
                Files.write(policy, bytes);
            }
        }
        byte[] bundled;
        try (InputStream in = new ClassPathResource(SCRIPT_RESOURCE).getInputStream()) {
            bundled = in.readAllBytes();
        }
        if (Files.isRegularFile(script) && java.util.Arrays.equals(Files.readAllBytes(script), bundled)) {
            return;
        }
        Files.copy(new java.io.ByteArrayInputStream(bundled), script, StandardCopyOption.REPLACE_EXISTING);
    }

    private void writePackageJson(Path home) throws IOException {
        String json = """
            {
              "name": "pilot-browser-sidecar",
              "private": true,
              "type": "module",
              "dependencies": {
                "playwright-core": "%s"
              }
            }
            """.formatted(PLAYWRIGHT_VERSION);
        Path file = home.resolve("package.json");
        if (Files.isRegularFile(file) && Files.readString(file).equals(json)) {
            return;
        }
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    /** 内置运行时优先，其次 PATH，最后各平台常见安装位置。 */
    private static Path findNode() {
        var bundled = ExecutablePath.directories(RuntimeEnvironment.bundledBinPath());
        var inherited = ExecutablePath.directories(System.getenv("PATH"));
        List<Path> platformFallback = new ArrayList<>();
        if (HostOs.isWindows()) {
            addIfNonBlank(platformFallback, System.getenv("ProgramFiles"), "nodejs");
            addIfNonBlank(platformFallback, System.getenv("ProgramFiles(x86)"), "nodejs");
            addIfNonBlank(platformFallback, System.getenv("LOCALAPPDATA"), "Programs", "nodejs");
        } else {
            platformFallback.add(Path.of("/opt/homebrew/bin"));
            platformFallback.add(Path.of("/usr/local/bin"));
            platformFallback.add(Path.of("/usr/bin"));
        }
        return executable(Stream.concat(Stream.concat(bundled, inherited), platformFallback.stream()), "node");
    }

    private static void addIfNonBlank(List<Path> target, String root, String... rest) {
        if (root != null && !root.isBlank()) {
            target.add(Path.of(root, rest));
        }
    }

    private static Path sibling(Path node, String name) {
        return executable(Stream.concat(Stream.of(node.getParent()), ExecutablePath.directories(System.getenv("PATH"))),
            name);
    }

    private static Path executable(Stream<Path> directories, String name) {
        boolean windows = HostOs.isWindows();
        String[] names = windows ? new String[] {name + ".exe", name + ".cmd"} : new String[] {name};
        return ExecutablePath.candidates(directories, names).filter(Files::isRegularFile).filter(Files::isExecutable)
            .findFirst().orElse(null);
    }
}
