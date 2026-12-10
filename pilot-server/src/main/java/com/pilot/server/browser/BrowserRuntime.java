package com.pilot.server.browser;

import java.io.BufferedReader;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import com.pilot.server.runtime.BundledRuntime;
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
    /** 自动扫描本机常用调试端口时的短超时，避免多个空端口拖慢响应。 */
    private static final Duration CDP_DISCOVER_TIMEOUT = Duration.ofMillis(400);
    static final int DEFAULT_CDP_PORT = 9222;
    private static final int MIN_CDP_PORT = 1024;
    private static final int MAX_CDP_PORT = 65535;
    private static final long CDP_LAUNCH_POLL_INTERVAL_MS = 250L;
    private static final long CDP_LAUNCH_TIMEOUT_MS = 6_000L;
    private static final List<String> DEFAULT_CDP_SCAN_ENDPOINTS = List.of("http://127.0.0.1:9222",
        "http://127.0.0.1:9223", "http://127.0.0.1:9224", "http://127.0.0.1:9229", "http://127.0.0.1:9333");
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
    private volatile boolean persistentProfile;
    private volatile String cdpAllowHosts = "";
    private volatile String engineMode = BrowserSettings.MODE_BUILTIN;
    private volatile BrowserSettings browserSettings;
    private volatile boolean endpointUpdated;
    private volatile boolean persistentProfileUpdated;
    private volatile boolean cdpAllowHostsUpdated;
    private volatile boolean engineModeUpdated;
    private volatile String appliedCdpEndpoint = "";
    private volatile boolean appliedPersistentProfile;
    private volatile String appliedCdpAllowHosts = "";
    private volatile String appliedEngineMode = BrowserSettings.MODE_BUILTIN;
    /** 串行化后台准备流程，避免连续热切换并发读写目录或同时拉起多个 sidecar。 */
    private final Object prepareLock = new Object();
    private long prepareGeneration;

    private volatile PlaywrightBackend backend;
    private volatile EgoBrowserBackend egoBackend;
    private volatile String pendingReason = "浏览器运行时尚未启动";
    private volatile BundledRuntime bundledRuntime;
    private volatile boolean lazy;
    private volatile boolean lazyDeferred;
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
    /** 活跃镜像订阅参数（键为 browserSessionId）：热切换后端或冷启动完成时自动重放到新 sidecar。 */
    private final ConcurrentMap<String, MirrorSubscription> mirrorSubscriptions = new ConcurrentHashMap<>();
    private volatile String sensitiveHosts = "";
    private volatile String sensitiveAllowHosts = "";
    private volatile long maxDownloadBytes = 0L;

    private record ControlState(boolean active, String status) {
    }

    private record MirrorSubscription(int maxWidth, int quality, boolean capture) {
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

    /** 本机扫描发现的可用 Chrome/Edge CDP 调试候选端点。 */
    public record CdpDiscoveryCandidate(String endpoint, String browser, String protocolVersion, int tabCount,
        String source) {
        public CdpDiscoveryCandidate {
            endpoint = endpoint == null ? "" : endpoint;
            browser = browser == null ? "" : browser;
            protocolVersion = protocolVersion == null ? "" : protocolVersion;
            tabCount = Math.max(0, tabCount);
            source = source == null ? "" : source;
        }
    }

    /** 一键拉起本机调试 Chrome/Edge 的执行结果。 */
    public record LaunchCdpResult(boolean ok, String endpoint, String browser, String protocolVersion,
        boolean alreadyRunning, String error) {
        public LaunchCdpResult {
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
        if (browserSettings != null) {
            if (!endpointUpdated) {
                this.cdpEndpoint = safeNormalizeCdpEndpoint(browserSettings.cdpEndpoint());
            }
            if (!persistentProfileUpdated) {
                this.persistentProfile = browserSettings.persistentProfile();
            }
            if (!cdpAllowHostsUpdated) {
                this.cdpAllowHosts = BrowserSettings.normalizeAllowHosts(browserSettings.cdpAllowHosts());
            }
            if (!engineModeUpdated) {
                this.engineMode = browserSettings.engineMode();
            }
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

    @Autowired(required = false)
    public void setBundledRuntime(BundledRuntime bundledRuntime) {
        this.bundledRuntime = bundledRuntime;
    }

    @Autowired(required = false)
    public void setLazy(@Value("${pilot.browser.lazy:true}") boolean lazy) {
        this.lazy = lazy;
    }

    /** 是否开启按需懒下载模式（未安装 Chromium 时不拖慢冷启动）。 */
    public boolean isLazy() {
        return lazy;
    }

    /** 当前是否处于按需待命态（尚未触发首次依赖安装或 sidecar 准备）。 */
    public boolean isLazyDeferred() {
        return lazyDeferred;
    }

    @Override
    public Availability availability() {
        if (!enabled) {
            return Availability.unavailable("浏览器运行时已在配置中关闭（pilot.browser.enabled=false）");
        }
        if (usingEgoEngine()) {
            return egoBackend().availability();
        }
        PlaywrightBackend current = backend;
        return current == null ? Availability.unavailable(pendingReason) : current.availability();
    }

    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        if (usingEgoEngine()) {
            return egoBackend().execute(sessionId, command, timeout);
        }
        ensurePrepared();
        PlaywrightBackend current = backend;
        Checks.isNotNull(current, () -> new BrowserException("浏览器当前不可用：" + availability().reason()));
        return current.execute(sessionId, command, timeout);
    }

    @Override
    public void closeSession(String sessionId) {
        interactionsPaused.remove(sessionId); // 会话关闭即复位接管开关
        childLanes.remove(sessionId);
        agentControls.remove(sessionId);
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.closeSession(sessionId);
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.closeSession(sessionId);
        }
    }

    @Override
    public String currentUrl(String sessionId) {
        if (usingEgoEngine()) {
            return egoBackend().currentUrl(sessionId);
        }
        PlaywrightBackend current = backend;
        return current == null ? null : current.currentUrl(sessionId);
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
        if (sessionId != null && !sessionId.isBlank()) {
            if (start) {
                mirrorSubscriptions.put(sessionId, new MirrorSubscription(maxWidth, quality, true));
                ensurePrepared();
            } else {
                mirrorSubscriptions.remove(sessionId);
            }
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.mirrorControl(sessionId, start, maxWidth, quality);
        }
    }

    /** 开/关截图推帧，但不把会话从「有人在看」里摘掉。 */
    public void mirrorCapture(String sessionId, boolean capture, int maxWidth, int quality) {
        if (sessionId != null && !sessionId.isBlank()) {
            mirrorSubscriptions.put(sessionId, new MirrorSubscription(maxWidth, quality, capture));
            if (capture) {
                ensurePrepared();
            }
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.mirrorControl(sessionId, true, maxWidth, quality, capture);
        }
    }

    @Override
    public void focusPage(String sessionId) {
        ensurePrepared();
        PlaywrightBackend current = backend;
        if (current != null) {
            current.focusPage(sessionId);
        }
    }

    /** 最近一次装配实际生效的 headless（含无桌面降级）；外部 Chrome CDP 与 Ego Lite 接管模式固定返回 false。 */
    public boolean headless() {
        return !usingExternalCdp() && !usingEgoEngine() && lastHeadless;
    }

    /** 当前生效的已归一化外部 CDP 端点；空字符串表示未配置外部 CDP。 */
    public String activeCdpEndpoint() {
        String current = !endpointUpdated && browserSettings != null ? browserSettings.cdpEndpoint() : this.cdpEndpoint;
        return current == null ? "" : current;
    }

    /** 当前生效的内置浏览器持久化档案开关。 */
    public boolean activePersistentProfile() {
        return !persistentProfileUpdated && browserSettings != null ? browserSettings.persistentProfile()
            : this.persistentProfile;
    }

    /** 当前生效的补充放行主机清单（已归一化，逗号分隔）。 */
    public String activeCdpAllowHosts() {
        String current =
            !cdpAllowHostsUpdated && browserSettings != null ? browserSettings.cdpAllowHosts() : this.cdpAllowHosts;
        return current == null ? "" : current;
    }

    /** 当前生效的浏览器引擎模式：{@code builtin}、{@code cdp} 或 {@code ego}。 */
    public String activeEngineMode() {
        if (!engineModeUpdated && browserSettings != null) {
            return browserSettings.engineMode();
        }
        return engineMode == null || engineMode.isBlank()
            ? (activeCdpEndpoint().isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP)
            : engineMode;
    }

    /** 是否已配置外部本机 Chrome CDP 接管模式。 */
    public boolean usingExternalCdp() {
        return BrowserSettings.MODE_CDP.equals(activeEngineMode()) && !activeCdpEndpoint().isEmpty();
    }

    /** 是否已切换至 Ego Lite 外部桥接引擎模式。 */
    public boolean usingEgoEngine() {
        return BrowserSettings.MODE_EGO.equals(activeEngineMode());
    }

    /** 只读探测本机 Ego Lite 可用状态与版本。 */
    public EgoBrowserBackend.EgoProbeResult probeEgo() {
        return egoBackend().probe();
    }

    /** 读取缓存的本机 Ego Lite 探测状态（避免每次 GET 设置重复拉起子进程）。 */
    public EgoBrowserBackend.EgoProbeResult cachedEgoProbe() {
        return egoBackend().cachedProbe();
    }

    private EgoBrowserBackend egoBackend() {
        EgoBrowserBackend current = egoBackend;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (egoBackend == null) {
                egoBackend = new EgoBrowserBackend(mapper);
            }
            return egoBackend;
        }
    }

    /**
     * 热切换外部 CDP 端点（留空切回内置 Chromium）。
     *
     * <p>运行时已启动时会平稳关闭旧 backend、清理失效会话态，并在后台线程重建连接，无需重启服务。
     */
    public synchronized void updateCdpEndpoint(String normalizedEndpoint) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        updateSettings(nextEndpoint, activePersistentProfile(), activeCdpAllowHosts(),
            nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
    }

    /**
     * 热更新浏览器运行时设置（外部 CDP 端点、持久化档案、补充放行主机清单）。
     *
     * <p>任意一项与当前生效配置不同且运行时已启动时，平稳关闭旧 backend 并重建连接，无需重启服务。
     */
    public synchronized void updateSettings(String normalizedEndpoint, boolean persistentProfile,
        String normalizedAllowHosts) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        updateSettings(nextEndpoint, persistentProfile, normalizedAllowHosts,
            nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
    }

    /**
     * 热更新浏览器运行时设置（含多引擎模式 {@code builtin}/{@code cdp}/{@code ego}）。
     *
     * <p>无需重启服务即刻生效；切换至 {@code ego} 时平稳关闭旧 sidecar 避免后台资源占用。
     */
    public synchronized void updateSettings(String normalizedEndpoint, boolean persistentProfile,
        String normalizedAllowHosts, String rawEngineMode) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        String nextAllowHosts = BrowserSettings.normalizeAllowHosts(normalizedAllowHosts);
        String explicitMode = BrowserSettings.normalizeEngineMode(rawEngineMode);
        String nextMode = explicitMode != null ? explicitMode
            : (nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
        String effectiveEndpoint = BrowserSettings.MODE_CDP.equals(nextMode) ? nextEndpoint : "";
        boolean changed = !appliedCdpEndpoint.equals(effectiveEndpoint) || appliedPersistentProfile != persistentProfile
            || !appliedCdpAllowHosts.equals(nextAllowHosts) || !appliedEngineMode.equals(nextMode);
        String previousMode = appliedEngineMode;

        this.cdpEndpoint = nextEndpoint;
        this.endpointUpdated = true;
        this.persistentProfile = persistentProfile;
        this.persistentProfileUpdated = true;
        this.cdpAllowHosts = nextAllowHosts;
        this.cdpAllowHostsUpdated = true;
        this.engineMode = nextMode;
        this.engineModeUpdated = true;
        this.lastHeadless = BrowserSettings.MODE_BUILTIN.equals(nextMode) && resolveHeadless();
        if (!running || !enabled || !changed) {
            return;
        }
        applyRuntimeHotSwitch(effectiveEndpoint, persistentProfile, nextAllowHosts, nextMode, previousMode);
    }

    private void applyRuntimeHotSwitch(String effectiveEndpoint, boolean persistentProfile, String nextAllowHosts,
        String nextMode, String previousMode) {
        this.appliedCdpEndpoint = effectiveEndpoint;
        this.appliedPersistentProfile = persistentProfile;
        this.appliedCdpAllowHosts = nextAllowHosts;
        this.appliedEngineMode = nextMode;
        this.lazyDeferred = false;

        PlaywrightBackend previous = backend;
        backend = null;
        clearRuntimeSessionState();
        closeBackendQuietly(previous);
        if (BrowserSettings.MODE_EGO.equals(nextMode)) {
            EgoBrowserBackend.EgoProbeResult probe = egoBackend().probe();
            pendingReason = probe.ok() ? "" : probe.error();
            log.info("浏览器运行时已热切换至 Ego Lite 桥接引擎（ok={}，version={}）", probe.ok(), probe.version());
            return;
        }
        pendingReason = switch (nextMode) {
            case BrowserSettings.MODE_CDP -> "正在连接外部 Chrome（" + effectiveEndpoint + "），请稍候…";
            default -> !BrowserSettings.MODE_BUILTIN.equals(previousMode)
                ? "正在切回内置 Stealth 浏览器，请稍候…" : "正在重新加载浏览器配置，请稍候…";
        };
        long generation = launchPrepareLocked(effectiveEndpoint, persistentProfile, nextAllowHosts, true);
        log.info("浏览器运行时已触发热切换（generation={}，mode={}，persistentProfile={}）", generation, nextMode,
            persistentProfile);
    }

    /** 探测本机 Chrome/Edge CDP 调试端口是否可达，返回浏览器版本与协议版本。 */
    public CdpProbeResult probeCdpEndpoint(String rawEndpoint) {
        return probeCdpEndpoint(rawEndpoint, CDP_PROBE_TIMEOUT);
    }

    private CdpProbeResult probeCdpEndpoint(String rawEndpoint, Duration timeout) {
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
        HttpRequest request =
            HttpRequest.newBuilder(target).timeout(timeout).header("Accept", "application/json").GET().build();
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

    /** 自动扫描本机常见调试端口与 Chrome/Edge 的 DevToolsActivePort，返回存活的 CDP 候选列表。 */
    public List<CdpDiscoveryCandidate> discoverCdpEndpoints() {
        Map<String, String> candidates = new LinkedHashMap<>();
        Path userHome = Path.of(System.getProperty("user.home", "."));
        for (Path activePortFile : devToolsActivePortFiles(HostOs.name(), userHome, System.getenv(),
            browserHome.directory())) {
            int port = parseDevToolsActivePort(activePortFile);
            if (port >= MIN_CDP_PORT && port <= MAX_CDP_PORT) {
                candidates.putIfAbsent("http://127.0.0.1:" + port, "devtools-active-port");
            }
        }
        for (String endpoint : DEFAULT_CDP_SCAN_ENDPOINTS) {
            candidates.putIfAbsent(endpoint, "port-scan");
        }
        return discoverCdpEndpoints(candidates);
    }

    List<CdpDiscoveryCandidate> discoverCdpEndpoints(Map<String, String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<CdpDiscoveryCandidate> found = new ArrayList<>();
        for (Map.Entry<String, String> entry : candidates.entrySet()) {
            CdpProbeResult probe = probeCdpEndpoint(entry.getKey(), CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                int tabCount = countCdpPageTabs(probe.endpoint());
                found.add(new CdpDiscoveryCandidate(probe.endpoint(), probe.browser(), probe.protocolVersion(),
                    tabCount, entry.getValue()));
            }
        }
        return List.copyOf(found);
    }

    private int countCdpPageTabs(String endpoint) {
        URI target = URI.create(endpoint + "/json/list");
        HttpRequest request = HttpRequest.newBuilder(target).timeout(CDP_DISCOVER_TIMEOUT)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return 0;
            }
            JsonNode list = mapper.readTree(response.body());
            if (list == null || !list.isArray()) {
                return 0;
            }
            int count = 0;
            for (JsonNode item : list) {
                if ("page".equals(item.path("type").asString(""))) {
                    count++;
                }
            }
            return count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException | RuntimeException e) {
            log.debug("统计 {} 标签页数量失败：{}", endpoint, e.getMessage());
            return 0;
        }
    }

    /** 按操作系统枚举 Chrome/Edge/Brave/Chromium 的 DevToolsActivePort 标准位置。 */
    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        Set<Path> files = new LinkedHashSet<>();
        if (browserHomeDir != null) {
            files.add(browserHomeDir.resolve("chrome-debug-profile").resolve("DevToolsActivePort"));
        }
        Path home = userHome == null ? Path.of(".") : userHome;
        if (HostOs.isMac(osName)) {
            Path appSupport = home.resolve("Library").resolve("Application Support");
            files.add(appSupport.resolve("Google").resolve("Chrome").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Google").resolve("Chrome Canary").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Microsoft Edge").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("BraveSoftware").resolve("Brave-Browser").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Chromium").resolve("DevToolsActivePort"));
        } else if (HostOs.isWindows(osName)) {
            String localAppData = envIgnoreCase(environment, "LOCALAPPDATA");
            Path base = nonBlank(localAppData) ? Path.of(localAppData) : home.resolve("AppData").resolve("Local");
            files.add(base.resolve("Google").resolve("Chrome").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("Microsoft").resolve("Edge").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("BraveSoftware").resolve("Brave-Browser").resolve("User Data")
                .resolve("DevToolsActivePort"));
            files.add(base.resolve("Chromium").resolve("User Data").resolve("DevToolsActivePort"));
        } else {
            String xdgConfig = envIgnoreCase(environment, "XDG_CONFIG_HOME");
            Path configBase = nonBlank(xdgConfig) ? Path.of(xdgConfig) : home.resolve(".config");
            files.add(configBase.resolve("google-chrome").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("microsoft-edge").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("BraveSoftware").resolve("Brave-Browser").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("chromium").resolve("DevToolsActivePort"));
            files.add(home.resolve("snap").resolve("chromium").resolve("common").resolve("chromium")
                .resolve("DevToolsActivePort"));
        }
        return List.copyOf(files);
    }

    static int parseDevToolsActivePort(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return -1;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String firstLine = reader.readLine();
            if (firstLine == null || firstLine.isBlank()) {
                return -1;
            }
            int port = Integer.parseInt(firstLine.strip());
            return port >= MIN_CDP_PORT && port <= MAX_CDP_PORT ? port : -1;
        } catch (IOException | NumberFormatException e) {
            log.debug("忽略无效的 DevToolsActivePort 文件（{}）：{}", file, e.getMessage());
            return -1;
        }
    }

    /** 跨平台一键拉起本机带远程调试端口的 Chrome/Edge 进程，使用独立可持久化调试档案目录。 */
    public LaunchCdpResult launchLocalDebugChrome(int requestedPort) {
        if (requestedPort < MIN_CDP_PORT || requestedPort > MAX_CDP_PORT) {
            return new LaunchCdpResult(false, "", "", "", false,
                "调试端口必须在 " + MIN_CDP_PORT + " 到 " + MAX_CDP_PORT + " 之间");
        }
        String endpoint = "http://127.0.0.1:" + requestedPort;
        if (!isDesktopAvailable()) {
            return new LaunchCdpResult(false, endpoint, "", "", false, "当前运行环境没有交互式桌面会话，无法直接拉起本机 Chrome 窗口。");
        }
        CdpProbeResult existing = probeCdpEndpoint(endpoint, CDP_DISCOVER_TIMEOUT);
        if (existing.ok()) {
            return new LaunchCdpResult(true, endpoint, existing.browser(), existing.protocolVersion(), true, "");
        }
        Path executable = resolveLocalBrowserExecutable();
        if (executable == null) {
            return new LaunchCdpResult(false, endpoint, "", "", false,
                "未在本机找到 Chrome、Edge、Brave 或 Chromium 可执行文件。请先安装浏览器，或使用下方命令手动启动调试端口。");
        }
        Path profileDir = browserHome.directory().resolve("chrome-debug-profile").toAbsolutePath().normalize();
        try {
            Files.createDirectories(profileDir);
            List<String> command = List.of(executable.toString(), "--remote-debugging-port=" + requestedPort,
                "--user-data-dir=" + profileDir, "--no-first-run", "--no-default-browser-check");
            startDetachedProcess(command);
            log.info("已启动本机调试浏览器: executable={}, port={}, profileDir={}", executable, requestedPort, profileDir);
        } catch (IOException e) {
            String detail =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return new LaunchCdpResult(false, endpoint, "", "", false, "启动本机调试浏览器失败：" + detail + "。请检查权限或使用下方命令手动启动。");
        }

        long pollIntervalMs = Math.max(10L, cdpLaunchPollIntervalMs());
        long deadline = System.currentTimeMillis() + Math.max(pollIntervalMs, cdpLaunchTimeoutMs());
        while (true) {
            CdpProbeResult probe = probeCdpEndpoint(endpoint, CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                return new LaunchCdpResult(true, endpoint, probe.browser(), probe.protocolVersion(), false, "");
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                Thread.sleep(Math.min(pollIntervalMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new LaunchCdpResult(false, endpoint, "", "", false, "等待本机 Chrome 调试端口启动被中断");
            }
        }
        return new LaunchCdpResult(false, endpoint, "", "", false,
            "已启动本机浏览器（" + executable.getFileName() + "），但未能连接到 " + endpoint + "。请确认端口未被占用或尝试使用下方命令手动启动。");
    }

    /** 枚举当前操作系统下 Chrome / Edge / Brave / Chromium 的标准可执行文件候选路径。 */
    static List<Path> localBrowserExecutableCandidates(String osName, Map<String, String> environment) {
        Set<Path> candidates = new LinkedHashSet<>();
        if (HostOs.isMac(osName)) {
            candidates.add(Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
            candidates.add(Path.of("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
            candidates.add(Path.of("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"));
            candidates.add(Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium"));
        } else if (HostOs.isWindows(osName)) {
            List<String> roots = new ArrayList<>();
            for (String key : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
                String value = envIgnoreCase(environment, key);
                if (nonBlank(value)) {
                    roots.add(value.strip());
                }
            }
            String[][] relativePaths =
                {{"Google", "Chrome", "Application", "chrome.exe"}, {"Microsoft", "Edge", "Application", "msedge.exe"},
                    {"BraveSoftware", "Brave-Browser", "Application", "brave.exe"}};
            for (String[] rel : relativePaths) {
                for (String root : roots) {
                    candidates.add(Path.of(root, rel));
                }
            }
        } else {
            Set<Path> dirs = new LinkedHashSet<>();
            String pathEnv = envIgnoreCase(environment, "PATH");
            if (nonBlank(pathEnv)) {
                for (String part : pathEnv.split(":")) {
                    if (nonBlank(part)) {
                        dirs.add(Path.of(part.strip()));
                    }
                }
            }
            dirs.add(Path.of("/usr/bin"));
            dirs.add(Path.of("/usr/local/bin"));
            dirs.add(Path.of("/snap/bin"));
            List<String> names =
                List.of("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "microsoft-edge");
            for (String name : names) {
                for (Path dir : dirs) {
                    candidates.add(dir.resolve(name));
                }
            }
        }
        return List.copyOf(candidates);
    }

    boolean isDesktopAvailable() {
        return desktopAvailable();
    }

    Path resolveLocalBrowserExecutable() {
        for (Path candidate : localBrowserExecutableCandidates(HostOs.name(), System.getenv())) {
            if (Files.isRegularFile(candidate) && (HostOs.isWindows() || Files.isExecutable(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    void startDetachedProcess(List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        // 关闭标准输入管道，彻底解耦父子进程 stdio，避免父进程等待或子进程挂起。
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭本机调试浏览器标准输入失败：{}", e.getMessage());
        }
    }

    long cdpLaunchTimeoutMs() {
        return CDP_LAUNCH_TIMEOUT_MS;
    }

    long cdpLaunchPollIntervalMs() {
        return CDP_LAUNCH_POLL_INTERVAL_MS;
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
        String effectiveMode = activeEngineMode();
        String effectiveCdp = BrowserSettings.MODE_CDP.equals(effectiveMode) ? activeCdpEndpoint() : "";
        boolean effectivePersistent = activePersistentProfile();
        String effectiveAllowHosts = activeCdpAllowHosts();
        this.cdpEndpoint = activeCdpEndpoint();
        this.persistentProfile = effectivePersistent;
        this.cdpAllowHosts = effectiveAllowHosts;
        this.engineMode = effectiveMode;
        this.appliedCdpEndpoint = effectiveCdp;
        this.appliedPersistentProfile = effectivePersistent;
        this.appliedCdpAllowHosts = effectiveAllowHosts;
        this.appliedEngineMode = effectiveMode;
        if (BrowserSettings.MODE_EGO.equals(effectiveMode)) {
            lazyDeferred = false;
            pendingReason = "";
            log.info("浏览器运行时以 Ego Lite 外部桥接模式启动");
            return;
        }
        if (lazy && !isLocallyReadyWithoutDownload(effectiveCdp)) {
            lazyDeferred = true;
            pendingReason = "内置浏览器处于按需待命状态（点击「立即启用」或首次发起 /browser 任务时自动下载并启动）";
            log.info("内置浏览器处于按需懒下载模式，尚未下载 Chromium；首次使用时自动启用");
            return;
        }
        lazyDeferred = false;
        pendingReason = "浏览器运行时正在准备（首次使用需要安装依赖，请稍后再试）";
        launchPrepareLocked(effectiveCdp, effectivePersistent, effectiveAllowHosts, false);
    }

    /** 首次真正打开浏览器面板、发起 /browser 任务或调用浏览器工具时触发按需准备。 */
    public synchronized void ensurePrepared() {
        if (!running || !enabled || usingEgoEngine() || backend != null || !lazyDeferred) {
            return;
        }
        lazyDeferred = false;
        pendingReason = "浏览器运行时正在准备（首次使用需要安装依赖，请稍后再试）";
        launchPrepareLocked(appliedCdpEndpoint, appliedPersistentProfile, appliedCdpAllowHosts, false);
    }

    /** 本机已有就绪依赖（或已配置外部 CDP）时无需联网下载，可直接冷启 sidecar。 */
    boolean isLocallyReadyWithoutDownload(String effectiveCdp) {
        if (effectiveCdp != null && !effectiveCdp.isBlank()) {
            return true;
        }
        Path home = browserHome.directory();
        Path sharedRuntime = sharedRepositoryRuntime(home, SourceLayout.workingDirectory());
        boolean hasPlaywright =
            Files.isDirectory(home.resolve("node_modules").resolve("playwright-core")) || sharedRuntime != null;
        if (!hasPlaywright) {
            return false;
        }
        if (!browsersDir.isEmpty() && hasChromium(Path.of(browsersDir))) {
            return true;
        }
        if (hasChromium(home.resolve("browsers"))) {
            return true;
        }
        return sharedRuntime != null && hasChromium(sharedRuntime.resolve("browsers"));
    }

    @Override
    public void stop() {
        PlaywrightBackend current;
        Thread currentWorker;
        synchronized (this) {
            running = false;
            lazyDeferred = false;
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

    private long launchPrepareLocked(String targetCdp, boolean targetPersistentProfile, String targetCdpAllowHosts,
        boolean switched) {
        long generation = ++prepareGeneration;
        Thread previousWorker = worker;
        if (previousWorker != null && previousWorker != Thread.currentThread() && previousWorker.isAlive()) {
            previousWorker.interrupt();
        }
        Thread thread =
            new Thread(() -> prepare(generation, targetCdp, targetPersistentProfile, targetCdpAllowHosts, switched),
                "pilot-browser-provision");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
        return generation;
    }

    private void prepare(long targetGeneration, String targetCdp, boolean targetPersistentProfile,
        String targetCdpAllowHosts, boolean switched) {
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
                if (node == null && bundledRuntime != null && provision) {
                    updatePendingReason(targetGeneration, "正在按需准备内置 Node.js 运行时，请稍候…");
                    bundledRuntime.ensureNode();
                    node = resolveNodeExecutable();
                }
                if (node == null) {
                    String reason = "没有找到 Node.js（浏览器验证需要 Node 22）。安装 Node，或开启内置运行时自动准备后重试。";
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
                Map<String, String> environment = sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers,
                    targetCdp, targetPersistentProfile, targetCdpAllowHosts);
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
                } else {
                    replayMirrorSubscriptions(candidate);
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

    /** 把仍在线的前端镜像订阅重放到刚接管的新 backend，避免热切换 CDP/持久化档案后画面永远黑屏。 */
    private void replayMirrorSubscriptions(PlaywrightBackend target) {
        if (target == null || mirrorSubscriptions.isEmpty()) {
            return;
        }
        mirrorSubscriptions.forEach((sessionId, sub) -> {
            try {
                target.mirrorControl(sessionId, true, sub.maxWidth(), sub.quality(), sub.capture());
            } catch (RuntimeException e) {
                log.debug("热切换后重放会话 {} 镜像订阅失败：{}", sessionId, e.getMessage());
            }
        });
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

    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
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
        return sidecarEnvironment(home, headless, null, null, activeCdpEndpoint(), activePersistentProfile(),
            activeCdpAllowHosts());
    }

    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers) {
        return sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers, activeCdpEndpoint(),
            activePersistentProfile(), activeCdpAllowHosts());
    }

    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers,
        String targetCdpEndpoint) {
        return sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers, targetCdpEndpoint,
            activePersistentProfile(), activeCdpAllowHosts());
    }

    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers,
        String targetCdpEndpoint, boolean targetPersistentProfile, String targetCdpAllowHosts) {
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
        String effectiveCdp = targetCdpEndpoint == null ? "" : targetCdpEndpoint;
        if (targetPersistentProfile && effectiveCdp.isEmpty()) {
            env.put("PILOT_BROWSER_PERSISTENT_PROFILE", "true");
            env.put("PILOT_BROWSER_PROFILE_DIR", home.resolve("profile").toAbsolutePath().normalize().toString());
        }
        // 主机清单与外部端点都交给 sidecar 判：留空即保持原有保守行为，写错由 sidecar 忽略。
        Map<String, String> passthrough = new LinkedHashMap<>();
        passthrough.put("PILOT_BROWSER_ALLOW_HOSTS", mergeAllowHosts(allowHosts, targetCdpAllowHosts));
        passthrough.put("PILOT_BROWSER_DENY_HOSTS", denyHosts);
        passthrough.put("PILOT_BROWSER_CDP", effectiveCdp);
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

    static String mergeAllowHosts(String configured, String dynamic) {
        String base = configured == null ? "" : configured.strip();
        String extra = BrowserSettings.normalizeAllowHosts(dynamic);
        if (extra.isEmpty()) {
            return base;
        }
        if (base.isEmpty()) {
            return extra;
        }
        Set<String> merged = new LinkedHashSet<>();
        for (String raw : new String[] {base, extra}) {
            String normalized = BrowserSettings.normalizeAllowHosts(raw);
            if (!normalized.isEmpty()) {
                for (String host : normalized.split(",")) {
                    if (!host.isEmpty()) {
                        merged.add(host);
                    }
                }
            }
        }
        return String.join(",", merged);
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

    private static final List<String> SIDECAR_SUPPORT_FILES = List.of("browser-policy.mjs", "trimodal-anchor.mjs",
        "settle-engine.mjs", "input-clipboard.mjs", "cdp-stealth-engine.mjs", "script-runner.mjs");

    private void writeIfChanged(Path script) throws IOException {
        for (String name : SIDECAR_SUPPORT_FILES) {
            Path target = script.resolveSibling(name);
            try (InputStream input = new ClassPathResource("browser/" + name).getInputStream()) {
                byte[] bytes = input.readAllBytes();
                if (!Files.isRegularFile(target) || !java.util.Arrays.equals(Files.readAllBytes(target), bytes)) {
                    Files.write(target, bytes);
                }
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
