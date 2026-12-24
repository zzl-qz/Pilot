package com.pilot.server.browser;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 浏览器运行时的双后端（Playwright / Ego Lite）命令分发、控制态同步与外部 CDP 发现桥接。
 */
class BrowserRuntimeDispatcher {

    private final BrowserRuntime runtime; // 所属浏览器运行时
    private final BrowserHome browserHome; // 浏览器运行目录
    private final ObjectMapper mapper; // JSON 编解码器
    private final BrowserRuntimeConfig config; // 配置与引擎模式查询
    private final BrowserRuntimeSessionRegistry sessions; // 会话状态与镜像订阅注册表
    private final BrowserRuntimeLauncher launcher; // sidecar 生命周期与后端持有者
    private volatile EgoBrowserBackend egoBackend; // 延迟初始化的 Ego Lite 外部桥接后端
    private volatile BrowserCdpDiscovery cdpDiscovery; // 按需初始化的外部 CDP 探测与拉起协作器

    BrowserRuntimeDispatcher(BrowserRuntime runtime, BrowserHome browserHome, ObjectMapper mapper,
        BrowserRuntimeConfig config, BrowserRuntimeSessionRegistry sessions, BrowserRuntimeLauncher launcher) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.browserHome = Checks.isNotNull(browserHome, "browserHome 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.config = Checks.isNotNull(config, "config 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.launcher = Checks.isNotNull(launcher, "launcher 不能为空");
    }

    /** 区分功能没开启、还在准备和浏览器自身不可用。 */
    Availability availability() {
        if (!config.isEnabled()) {
            return Availability.unavailable(BrowserRuntime.DISABLED_REASON);
        }
        if (config.usingEgoEngine()) {
            return egoBackend().availability();
        }
        PlaywrightBackend current = launcher.backend();
        return current == null ? Availability.unavailable(launcher.pendingReason()) : current.availability();
    }

    /** 外部工具可以直接接命令，内置浏览器首次使用时可能还得准备依赖。 */
    BrowserBackend.Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        if (config.usingEgoEngine()) {
            return egoBackend().execute(sessionId, command, timeout);
        }
        runtime.ensurePrepared();
        PlaywrightBackend current = launcher.backend();
        Checks.isNotNull(current, () -> new BrowserBackend.BrowserException("浏览器当前不可用：" + availability().reason()));
        return current.execute(sessionId, command, timeout);
    }

    /** 先撤掉会话的控制状态，再通知已经启动的浏览器释放资源。 */
    void closeSession(String sessionId) {
        sessions.clearSession(sessionId);
        forEachActiveBackend(target -> target.closeSession(sessionId));
    }

    String currentUrl(String sessionId) {
        if (config.usingEgoEngine()) {
            return egoBackend().currentUrl(sessionId);
        }
        PlaywrightBackend current = launcher.backend();
        return current == null ? null : current.currentUrl(sessionId);
    }

    /** 先关子任务开的浏览器，最后才清理主会话。 */
    void closeSessionTree(String parentSessionId) {
        String parent = parentSessionId == null ? "" : parentSessionId.strip();
        if (parent.isEmpty()) {
            return;
        }
        for (String childId : sessions.childSessionIdsOf(parent)) {
            closeSession(childId);
        }
        closeSession(parent);
    }

    void registerChildSession(String parentSessionId, String childBrowserSessionId, String agentId, String label) {
        sessions.registerChildSession(parentSessionId, childBrowserSessionId, agentId, label, egoBackend);
    }

    void clearOverlay(String sessionId) {
        sessions.recordControlState(sessionId, false, "");
        forEachActiveBackend(target -> target.clearOverlay(sessionId));
    }

    /** 界面查询和浏览器页面上的操作提示要一起更新。 */
    void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        sessions.recordControlState(sessionId, active, status);
        forEachActiveBackend(target -> target.setAgentControl(sessionId, active, status, resume));
    }

    /** 一轮任务结束时，子任务占着的浏览器也得交还给用户。 */
    void releaseSessionControls(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        for (String target : sessions.collectControlTargets(sessionId, egoBackend)) {
            releaseTurnControl(target);
        }
    }

    void releaseTurnControl(String sessionId) {
        sessions.recordControlState(sessionId, false, "");
        forEachActiveBackend(target -> target.releaseTurnControl(sessionId));
    }

    /** 用户主动停止后还要设为暂停，避免下一条自动操作马上又接手。 */
    void stopControl(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            sessions.recordControlState(sessionId, false, "");
            sessions.setInteractionsPaused(sessionId, true);
        }
        forEachActiveBackend(target -> target.stopControl(sessionId));
    }

    void invalidateRefs(String sessionId) {
        forEachActiveBackend(target -> target.invalidateRefs(sessionId));
    }

    /** 先记下画面订阅，浏览器还没启动好时也能在就绪后补上。 */
    void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
        updateMirrorSubscription(sessionId, start, maxWidth, quality);
        PlaywrightBackend current = launcher.backend();
        if (current != null) current.mirrorControl(sessionId, start, maxWidth, quality);
    }

    /** 暂停采集不等于取消订阅，恢复画面时还能用原来的连接。 */
    void mirrorCapture(String sessionId, boolean capture, int maxWidth, int quality) {
        recordMirrorCapture(sessionId, capture, maxWidth, quality);
        PlaywrightBackend current = launcher.backend();
        if (current != null) current.mirrorControl(sessionId, true, maxWidth, quality, capture);
    }

    /** 只有开始看画面才需要唤起浏览器，关闭时别反过来把进程启动了。 */
    private void updateMirrorSubscription(String sessionId, boolean start, int maxWidth, int quality) {
        if (sessionId == null || sessionId.isBlank()) return;
        if (start) {
            sessions.recordMirrorSubscription(sessionId, maxWidth, quality, true);
            runtime.ensurePrepared();
        } else {
            sessions.removeMirrorSubscription(sessionId);
        }
    }

    private void recordMirrorCapture(String sessionId, boolean capture, int maxWidth, int quality) {
        if (sessionId == null || sessionId.isBlank()) return;
        sessions.recordMirrorSubscription(sessionId, maxWidth, quality, capture);
        if (capture) runtime.ensurePrepared();
    }

    void focusPage(String sessionId) {
        if (config.usingEgoEngine()) {
            egoBackend().focusPage(sessionId);
            return;
        }
        runtime.ensurePrepared();
        PlaywrightBackend current = launcher.backend();
        if (current != null) {
            current.focusPage(sessionId);
        }
    }

    /** 第一次用到 Ego 时再创建，同时补上此前已经登记的子任务名称。 */
    EgoBrowserBackend egoBackend() {
        EgoBrowserBackend current = egoBackend;
        if (current != null) {
            return current;
        }
        synchronized (runtime) {
            if (egoBackend == null) {
                EgoBrowserBackend created = new EgoBrowserBackend(mapper, config::currentEgoHostPolicy);
                sessions.syncLabelsTo(created);
                egoBackend = created;
            }
            return egoBackend;
        }
    }

    BrowserRuntime.CdpProbeResult probeCdpEndpoint(String rawEndpoint) {
        return cdpDiscovery().probe(rawEndpoint);
    }

    List<BrowserRuntime.CdpDiscoveryCandidate> discoverCdpEndpoints() {
        return cdpDiscovery().discover(browserHome.directory());
    }

    List<BrowserRuntime.CdpDiscoveryCandidate> discoverCdpEndpoints(Map<String, String> candidates) {
        return cdpDiscovery().discover(candidates);
    }

    BrowserRuntime.LaunchCdpResult launchLocalDebugChrome(int requestedPort) {
        BrowserCdpDiscovery.LaunchHooks hooks = new BrowserCdpDiscovery.LaunchHooks(runtime::isDesktopAvailable,
            runtime::resolveLocalBrowserExecutable, runtime::startDetachedProcess, runtime::cdpLaunchPollIntervalMs,
            runtime::cdpLaunchTimeoutMs);
        return cdpDiscovery().launchLocalDebugChrome(requestedPort, browserHome.directory(), hooks);
    }

    /** 清理时只通知已经启动的浏览器，别为了一次关闭再启动一个。 */
    private void forEachActiveBackend(Consumer<BrowserBackend> action) {
        EgoBrowserBackend ego = egoBackend;
        if (ego != null) {
            action.accept(ego);
        }
        PlaywrightBackend current = launcher.backend();
        if (current != null) {
            action.accept(current);
        }
    }

    /** 第一次探测浏览器才需要创建实例。拿到锁后再看一眼，其他请求可能已经建好了。 */
    private BrowserCdpDiscovery cdpDiscovery() {
        BrowserCdpDiscovery current = cdpDiscovery;
        if (current != null) {
            return current;
        }
        synchronized (runtime) {
            if (cdpDiscovery == null) {
                cdpDiscovery = new BrowserCdpDiscovery(mapper);
            }
            return cdpDiscovery;
        }
    }
}
