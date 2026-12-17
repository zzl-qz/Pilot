package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.tool.Availability;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.BundledRuntime;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.runtime.SourceLayout;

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
    static final int DEFAULT_CDP_PORT = BrowserCdpDiscovery.DEFAULT_CDP_PORT;
    /** 固定版本：sidecar 协议与快照脚本只针对这个版本验证过。 */
    static final String PLAYWRIGHT_VERSION = BrowserProvisioner.PLAYWRIGHT_VERSION;

    private final BrowserHome browserHome;
    private final ObjectMapper mapper;
    private final RuntimeMirrors mirrors;
    private final BrowserCdpDiscovery cdpDiscovery;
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
    private volatile String appliedTrustedDomains = "";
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
    private volatile BrowserDomainTrustStore domainTrust;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDomainTrust(BrowserDomainTrustStore domainTrust) {
        this.domainTrust = domainTrust;
    }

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
        this.cdpDiscovery = new BrowserCdpDiscovery(mapper);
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
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.registerSessionLabel(child, cleanLabel);
        }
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
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.clearOverlay(sessionId);
        }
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
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.setAgentControl(sessionId, active, status, resume);
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.setAgentControl(sessionId, active, status, resume);
        }
    }

    /** 运行结束时清理主会话及所属浏览器子通道残留的智能体接管态，避免 Web 镜像交互与 Ego Lite 空间被永久锁死。 */
    public void releaseSessionControls(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String key : agentControls.keySet()) {
            if (sessionId.equals(key) || sessionId.equals(parentSessionOf(key))) {
                targets.add(key);
            }
        }
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            targets.addAll(
                ego.activeSessionsMatching(key -> sessionId.equals(key) || sessionId.equals(parentSessionOf(key))));
        }
        for (String target : targets) {
            releaseTurnControl(target);
        }
    }

    @Override
    public void releaseTurnControl(String sessionId) {
        recordControlState(sessionId, false, "");
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.releaseTurnControl(sessionId);
        }
        PlaywrightBackend current = backend;
        if (current != null) {
            current.releaseTurnControl(sessionId);
        }
    }

    @Override
    public void stopControl(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            recordControlState(sessionId, false, "");
            setInteractionsPaused(sessionId, true);
        }
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.stopControl(sessionId);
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
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            ego.invalidateRefs(sessionId);
        }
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
        if (usingEgoEngine()) {
            egoBackend().focusPage(sessionId);
            return;
        }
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
            ? (activeCdpEndpoint().isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP) : engineMode;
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

    /** 返回定向路由至 Ego Lite 引擎的会话视图（供单轮 {@code /ego-browser} 显式唤起，不改写全局设置）。 */
    public BrowserBackend forEgoSession() {
        return new EgoSessionBackend();
    }

    /** 从会话视图解包底层 {@link BrowserRuntime}，供子代理注册与注销浏览器泳道。 */
    public static BrowserRuntime unwrap(BrowserBackend backend) {
        if (backend instanceof BrowserRuntime runtime) {
            return runtime;
        }
        if (backend instanceof EgoSessionBackend view) {
            return view.owner();
        }
        return null;
    }

    private final class EgoSessionBackend implements BrowserBackend {
        private BrowserRuntime owner() {
            return BrowserRuntime.this;
        }

        @Override
        public Availability availability() {
            if (!enabled) {
                return Availability.unavailable("浏览器运行时已在配置中关闭（pilot.browser.enabled=false）");
            }
            return egoBackend().availability();
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            if (!enabled) {
                throw new BrowserException("浏览器运行时已在配置中关闭（pilot.browser.enabled=false）");
            }
            return egoBackend().execute(sessionId, command, timeout);
        }

        @Override
        public void closeSession(String sessionId) {
            BrowserRuntime.this.closeSession(sessionId);
        }

        @Override
        public String currentUrl(String sessionId) {
            return egoBackend().currentUrl(sessionId);
        }

        @Override
        public boolean interactionsPaused(String sessionId) {
            return BrowserRuntime.this.interactionsPaused(sessionId);
        }

        @Override
        public void clearOverlay(String sessionId) {
            BrowserRuntime.this.recordControlState(sessionId, false, "");
            egoBackend().clearOverlay(sessionId);
        }

        @Override
        public boolean agentControlled(String sessionId) {
            return BrowserRuntime.this.agentControlled(sessionId);
        }

        @Override
        public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
            BrowserRuntime.this.recordControlState(sessionId, active, status);
            egoBackend().setAgentControl(sessionId, active, status, resume);
        }

        @Override
        public void releaseTurnControl(String sessionId) {
            BrowserRuntime.this.recordControlState(sessionId, false, "");
            egoBackend().releaseTurnControl(sessionId);
        }

        @Override
        public void stopControl(String sessionId) {
            if (sessionId != null && !sessionId.isBlank()) {
                BrowserRuntime.this.recordControlState(sessionId, false, "");
                BrowserRuntime.this.setInteractionsPaused(sessionId, true);
            }
            egoBackend().stopControl(sessionId);
        }

        @Override
        public void invalidateRefs(String sessionId) {
            egoBackend().invalidateRefs(sessionId);
        }

        @Override
        public void focusPage(String sessionId) {
            egoBackend().focusPage(sessionId);
        }
    }

    private EgoBrowserBackend egoBackend() {
        EgoBrowserBackend current = egoBackend;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (egoBackend == null) {
                EgoBrowserBackend created = new EgoBrowserBackend(mapper, this::currentEgoHostPolicy);
                childLanes.forEach((childId, lane) -> created.registerSessionLabel(childId, lane.label()));
                egoBackend = created;
            }
            return egoBackend;
        }
    }

    private EgoBrowserBackend.HostPolicy currentEgoHostPolicy() {
        String effectiveAllow = allowHosts;
        if (!effectiveAllow.isEmpty()) {
            String trustedExtra = domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
            effectiveAllow = mergeAllowHosts(mergeAllowHosts(effectiveAllow, activeCdpAllowHosts()), trustedExtra);
        }
        return new EgoBrowserBackend.HostPolicy(effectiveAllow, denyHosts);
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
        String currentTrusted = domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
        boolean changed = !appliedCdpEndpoint.equals(effectiveEndpoint) || appliedPersistentProfile != persistentProfile
            || !appliedCdpAllowHosts.equals(nextAllowHosts) || !appliedEngineMode.equals(nextMode)
            || !appliedTrustedDomains.equals(currentTrusted);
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
        this.appliedTrustedDomains = domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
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
            default ->
                !BrowserSettings.MODE_BUILTIN.equals(previousMode) ? "正在切回内置 Stealth 浏览器，请稍候…" : "正在重新加载浏览器配置，请稍候…";
        };
        long generation = launchPrepareLocked(effectiveEndpoint, persistentProfile, nextAllowHosts, true);
        log.info("浏览器运行时已触发热切换（generation={}，mode={}，persistentProfile={}）", generation, nextMode, persistentProfile);
    }

    /** 探测本机 Chrome/Edge CDP 调试端口是否可达，返回浏览器版本与协议版本。 */
    public CdpProbeResult probeCdpEndpoint(String rawEndpoint) {
        return cdpDiscovery.probe(rawEndpoint);
    }

    /** 自动扫描本机常见调试端口与 Chrome/Edge 的 DevToolsActivePort，返回存活的 CDP 候选列表。 */
    public List<CdpDiscoveryCandidate> discoverCdpEndpoints() {
        return cdpDiscovery.discover(browserHome.directory());
    }

    List<CdpDiscoveryCandidate> discoverCdpEndpoints(Map<String, String> candidates) {
        return cdpDiscovery.discover(candidates);
    }

    /** 按操作系统枚举 Chrome/Edge/Brave/Chromium 的 DevToolsActivePort 标准位置。 */
    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        return BrowserCdpDiscovery.devToolsActivePortFiles(osName, userHome, environment, browserHomeDir);
    }

    static int parseDevToolsActivePort(Path file) {
        return BrowserCdpDiscovery.parseDevToolsActivePort(file);
    }

    /** 跨平台一键拉起本机带远程调试端口的 Chrome/Edge 进程，使用独立可持久化调试档案目录。 */
    public LaunchCdpResult launchLocalDebugChrome(int requestedPort) {
        BrowserCdpDiscovery.LaunchHooks hooks =
            new BrowserCdpDiscovery.LaunchHooks(this::isDesktopAvailable, this::resolveLocalBrowserExecutable,
                this::startDetachedProcess, this::cdpLaunchPollIntervalMs, this::cdpLaunchTimeoutMs);
        return cdpDiscovery.launchLocalDebugChrome(requestedPort, browserHome.directory(), hooks);
    }

    /** 枚举当前操作系统下 Chrome / Edge / Brave / Chromium 的标准可执行文件候选路径。 */
    static List<Path> localBrowserExecutableCandidates(String osName, Map<String, String> environment) {
        return BrowserCdpDiscovery.localBrowserExecutableCandidates(osName, environment);
    }

    boolean isDesktopAvailable() {
        return desktopAvailable();
    }

    Path resolveLocalBrowserExecutable() {
        return BrowserCdpDiscovery.resolveLocalBrowserExecutable();
    }

    void startDetachedProcess(List<String> command) throws IOException {
        BrowserCdpDiscovery.startDetachedProcess(command);
    }

    long cdpLaunchTimeoutMs() {
        return BrowserCdpDiscovery.CDP_LAUNCH_TIMEOUT_MS;
    }

    long cdpLaunchPollIntervalMs() {
        return BrowserCdpDiscovery.CDP_LAUNCH_POLL_INTERVAL_MS;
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
        this.appliedTrustedDomains = domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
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
        if (!browsersDir.isEmpty() && BrowserProvisioner.hasChromium(Path.of(browsersDir))) {
            return true;
        }
        if (BrowserProvisioner.hasChromium(home.resolve("browsers"))) {
            return true;
        }
        return sharedRuntime != null && BrowserProvisioner.hasChromium(sharedRuntime.resolve("browsers"));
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
                Path script = home.resolve(BrowserProvisioner.SCRIPT_NAME);
                BrowserProvisioner.writeSidecarScripts(script);
                BrowserProvisioner.writePackageJson(home);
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
                        if (browsersDir.isEmpty() && !BrowserProvisioner.hasChromium(home.resolve("browsers"))
                            && BrowserProvisioner.hasChromium(sharedRuntime.resolve("browsers"))) {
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
        return BrowserProvisioner.findNode();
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

    boolean install(Path home, Path node) {
        return BrowserProvisioner.installPlaywright(home, node, mirrors, this::run);
    }

    boolean installChromium(Path home, Path node) {
        return BrowserProvisioner.installChromium(home, node, BrowserProvisioner.browsersPath(home, browsersDir),
            mirrors, this::run);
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

    static boolean desktopAvailable(String osName, Map<String, String> environment) {
        return BrowserProvisioner.desktopAvailable(osName, environment);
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
        Path effectiveBrowsers =
            sharedBrowsers != null ? sharedBrowsers : BrowserProvisioner.browsersPath(home, browsersDir);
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
        String trustedExtra = domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
        String mergedHosts = mergeAllowHosts(mergeAllowHosts(allowHosts, targetCdpAllowHosts), trustedExtra);
        // 主机清单与外部端点都交给 sidecar 判：留空即保持原有保守行为，写错由 sidecar 忽略。
        Map<String, String> passthrough = new LinkedHashMap<>();
        passthrough.put("PILOT_BROWSER_ALLOW_HOSTS", mergedHosts);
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
        return BrowserProvisioner.sharedRepositoryRuntime(browserHome, home, workingDirectory);
    }

    int run(Path home, Path node, Duration timeout, List<String> command, Map<String, String> environment) {
        return BrowserProvisioner.runCommand(home, node, timeout, command, environment);
    }
}
