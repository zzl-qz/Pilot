package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

import tools.jackson.databind.ObjectMapper;

/**
 * 浏览器运行时的装配与生命周期入口：协调内置 Playwright sidecar、外部 Chrome CDP 与 Ego Lite 桥接引擎。
 */
@Component
public class BrowserRuntime implements BrowserBackend, SmartLifecycle {

    static final int DEFAULT_CDP_PORT = BrowserCdpDiscovery.DEFAULT_CDP_PORT; // 默认本机 Chrome CDP 调试端口
    static final String PLAYWRIGHT_VERSION = BrowserProvisioner.PLAYWRIGHT_VERSION; // 固定校验过的 playwright-core 版本
    static final String DISABLED_REASON = "浏览器运行时已在配置中关闭（pilot.browser.enabled=false）"; // 配置关闭时的不可用原因

    private final BrowserHome browserHome; // 浏览器运行目录
    private final ObjectMapper mapper; // JSON 编解码器
    private final RuntimeMirrors mirrors; // npm 与 Chromium 镜像源配置
    private final BrowserRuntimeConfig config; // 配置、主机访问策略与环境变量装配
    private final BrowserRuntimeSessionRegistry sessions; // 会话级接管、子泳道与镜像订阅表
    private final BrowserRuntimeLauncher launcher; // 后台装配、按需准备与热切换生命周期管理
    private final BrowserRuntimeDispatcher dispatcher; // 双后端路由、控制态分发与外部 CDP 发现桥接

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

    /** 浏览器会话泳道描述（主会话或派生的浏览器子代理通道）。 */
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
        this.browserHome = Checks.isNotNull(browserHome, "browserHome 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.mirrors = Checks.isNotNull(mirrors, "mirrors 不能为空");
        this.config = new BrowserRuntimeConfig(enabled, provision, downloadChromium, headless, preferBundled,
            browsersDir, idleShutdownSeconds, allowHosts, denyHosts, cdpEndpoint);
        this.sessions = new BrowserRuntimeSessionRegistry();
        this.launcher = new BrowserRuntimeLauncher(this, browserHome, mapper, config, sessions);
        this.dispatcher = new BrowserRuntimeDispatcher(this, browserHome, mapper, config, sessions, launcher);
    }

    @Autowired(required = false)
    public void setDomainTrust(BrowserDomainTrustStore domainTrust) {
        config.setDomainTrust(domainTrust);
    }

    @Autowired(required = false)
    public void setBrowserSettings(BrowserSettings browserSettings) {
        config.setBrowserSettings(browserSettings);
    }

    @Autowired(required = false)
    public void setSensitiveRules(@Value("${pilot.browser.sensitive-hosts:}") String sensitiveHosts,
        @Value("${pilot.browser.sensitive-allow-hosts:}") String sensitiveAllowHosts,
        @Value("${pilot.browser.max-download-bytes:0}") long maxDownloadBytes) {
        config.setSensitiveRules(sensitiveHosts, sensitiveAllowHosts, maxDownloadBytes);
    }

    @Autowired(required = false)
    public void setBundledRuntime(BundledRuntime bundledRuntime) {
        launcher.setBundledRuntime(bundledRuntime);
    }

    @Autowired(required = false)
    public void setLazy(@Value("${pilot.browser.lazy:true}") boolean lazy) {
        launcher.setLazy(lazy);
    }

    public boolean isLazy() {
        return launcher.isLazy();
    }

    public boolean isLazyDeferred() {
        return launcher.isLazyDeferred();
    }

    boolean isEnabled() {
        return config.isEnabled();
    }

    @Override
    public Availability availability() {
        return dispatcher.availability();
    }

    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        return dispatcher.execute(sessionId, command, timeout);
    }

    @Override
    public void closeSession(String sessionId) {
        dispatcher.closeSession(sessionId);
    }

    @Override
    public String currentUrl(String sessionId) {
        return dispatcher.currentUrl(sessionId);
    }

    @Override
    public void closeSessionTree(String parentSessionId) {
        dispatcher.closeSessionTree(parentSessionId);
    }

    public void setLaneListener(BiConsumer<String, LaneInfo> listener) {
        sessions.setLaneListener(listener);
    }

    public void registerChildSession(String parentSessionId, String childBrowserSessionId, String agentId,
        String label) {
        dispatcher.registerChildSession(parentSessionId, childBrowserSessionId, agentId, label);
    }

    public void unregisterChildSession(String childBrowserSessionId) {
        sessions.unregisterChildSession(childBrowserSessionId);
    }

    public String parentSessionOf(String browserSessionId) {
        return sessions.parentSessionOf(browserSessionId);
    }

    public List<LaneInfo> activeLanes(String parentSessionId) {
        return sessions.activeLanes(parentSessionId);
    }

    public void setInteractionsPaused(String sessionId, boolean paused) {
        sessions.setInteractionsPaused(sessionId, paused);
    }

    @Override
    public boolean interactionsPaused(String sessionId) {
        return sessions.interactionsPaused(sessionId);
    }

    @Override
    public void clearOverlay(String sessionId) {
        dispatcher.clearOverlay(sessionId);
    }

    @Override
    public boolean agentControlled(String sessionId) {
        return sessions.agentControlled(sessionId);
    }

    public String agentControlStatus(String sessionId) {
        return sessions.agentControlStatus(sessionId);
    }

    public void recordControlState(String sessionId, boolean active, String status) {
        sessions.recordControlState(sessionId, active, status);
    }

    @Override
    public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        dispatcher.setAgentControl(sessionId, active, status, resume);
    }

    public void releaseSessionControls(String sessionId) {
        dispatcher.releaseSessionControls(sessionId);
    }

    @Override
    public void releaseTurnControl(String sessionId) {
        dispatcher.releaseTurnControl(sessionId);
    }

    @Override
    public void stopControl(String sessionId) {
        dispatcher.stopControl(sessionId);
    }

    @Override
    public boolean supportsProcessRecording() {
        return launcher.supportsProcessRecording();
    }

    @Override
    public void invalidateRefs(String sessionId) {
        dispatcher.invalidateRefs(sessionId);
    }

    @Override
    public void setEventListener(BrowserEventListener listener) {
        launcher.setEventListener(listener);
    }

    @Override
    public void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
        dispatcher.mirrorControl(sessionId, start, maxWidth, quality);
    }

    public void mirrorCapture(String sessionId, boolean capture, int maxWidth, int quality) {
        dispatcher.mirrorCapture(sessionId, capture, maxWidth, quality);
    }

    @Override
    public void focusPage(String sessionId) {
        dispatcher.focusPage(sessionId);
    }

    public boolean headless() {
        return config.headless();
    }

    public String activeCdpEndpoint() {
        return config.activeCdpEndpoint();
    }

    public boolean activePersistentProfile() {
        return config.activePersistentProfile();
    }

    public String activeCdpAllowHosts() {
        return config.activeCdpAllowHosts();
    }

    public String activeEngineMode() {
        return config.activeEngineMode();
    }

    public boolean usingExternalCdp() {
        return config.usingExternalCdp();
    }

    public boolean usingEgoEngine() {
        return config.usingEgoEngine();
    }

    public EgoBrowserBackend.EgoProbeResult probeEgo() {
        return egoBackend().probe();
    }

    public EgoBrowserBackend.EgoProbeResult cachedEgoProbe() {
        return egoBackend().cachedProbe();
    }

    /** 返回定向路由至 Ego Lite 引擎的会话视图，不改写全局引擎设置。 */
    public BrowserBackend forEgoSession() {
        return new BrowserRuntimeEgoSession(this);
    }

    /** 从会话视图解包底层 {@link BrowserRuntime}，供子代理注册与注销浏览器泳道。 */
    public static BrowserRuntime unwrap(BrowserBackend backend) {
        if (backend instanceof BrowserRuntime runtime) {
            return runtime;
        }
        return backend instanceof BrowserRuntimeEgoSession view ? view.owner() : null;
    }

    EgoBrowserBackend egoBackend() {
        return dispatcher.egoBackend();
    }

    /** 只改调试地址时保留账号和站点设置，清空地址就切回内置浏览器。 */
    public synchronized void updateCdpEndpoint(String normalizedEndpoint) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        updateSettings(nextEndpoint, activePersistentProfile(), activeCdpAllowHosts(),
            nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
    }

    /** 旧调用方没传引擎类型，沿用是否填写调试地址来判断。 */
    public synchronized void updateSettings(String normalizedEndpoint, boolean persistentProfile,
        String normalizedAllowHosts) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        updateSettings(nextEndpoint, persistentProfile, normalizedAllowHosts,
            nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
    }

    /** 准备新配置和切换浏览器放在一起，避免并发更新把前后两份设置混用。 */
    public synchronized void updateSettings(String normalizedEndpoint, boolean persistentProfile,
        String normalizedAllowHosts, String rawEngineMode) {
        launcher.applyHotSwitchLocked(
            config.prepareUpdate(normalizedEndpoint, persistentProfile, normalizedAllowHosts, rawEngineMode));
    }

    public CdpProbeResult probeCdpEndpoint(String rawEndpoint) {
        return dispatcher.probeCdpEndpoint(rawEndpoint);
    }

    public List<CdpDiscoveryCandidate> discoverCdpEndpoints() {
        return dispatcher.discoverCdpEndpoints();
    }

    List<CdpDiscoveryCandidate> discoverCdpEndpoints(Map<String, String> candidates) {
        return dispatcher.discoverCdpEndpoints(candidates);
    }

    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        return BrowserCdpDiscovery.devToolsActivePortFiles(osName, userHome, environment, browserHomeDir);
    }

    static int parseDevToolsActivePort(Path file) {
        return BrowserCdpDiscovery.parseDevToolsActivePort(file);
    }

    public LaunchCdpResult launchLocalDebugChrome(int requestedPort) {
        return dispatcher.launchLocalDebugChrome(requestedPort);
    }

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

    public boolean mirrorCapable() {
        return launcher.mirrorCapable();
    }

    @Override
    public synchronized void start() {
        launcher.startLocked();
    }

    public synchronized void ensurePrepared() {
        launcher.ensurePreparedLocked();
    }

    boolean isLocallyReadyWithoutDownload(String effectiveCdp) {
        return launcher.isLocallyReadyWithoutDownload(effectiveCdp);
    }

    @Override
    public void stop() {
        launcher.stop();
    }

    @Override
    public boolean isRunning() {
        return launcher.isRunning();
    }

    PlaywrightBackend createBackend(Path node, Path script, Path home, long idleMillis,
        Map<String, String> environment) {
        return new PlaywrightBackend(node, script, home, mapper, idleMillis, environment);
    }

    Path resolveNodeExecutable() {
        return BrowserProvisioner.findNode();
    }

    boolean install(Path home, Path node) {
        return BrowserProvisioner.installPlaywright(home, node, mirrors, this::run);
    }

    boolean installChromium(Path home, Path node) {
        return BrowserProvisioner.installChromium(home, node, BrowserProvisioner.browsersPath(home, config.browsersDir()),
            mirrors, this::run);
    }

    /** 桌面开窗与浏览器运行时共用同一套跨平台会话判定。 */
    public static boolean desktopAvailable() {
        return desktopAvailable(HostOs.name(), System.getenv());
    }

    static boolean desktopAvailable(String osName, Map<String, String> environment) {
        return BrowserProvisioner.desktopAvailable(osName, environment);
    }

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
        return config.sidecarEnvironment(home, headless, sharedNodeModules, sharedBrowsers, targetCdpEndpoint,
            targetPersistentProfile, targetCdpAllowHosts);
    }

    static String mergeAllowHosts(String configured, String dynamic) {
        return BrowserRuntimeConfig.mergeAllowHosts(configured, dynamic);
    }

    Path sharedRepositoryRuntime(Path home, Path workingDirectory) {
        return BrowserProvisioner.sharedRepositoryRuntime(browserHome, home, workingDirectory);
    }

    int run(Path home, Path node, Duration timeout, List<String> command, Map<String, String> environment) {
        return BrowserProvisioner.runCommand(home, node, timeout, command, environment);
    }
}
