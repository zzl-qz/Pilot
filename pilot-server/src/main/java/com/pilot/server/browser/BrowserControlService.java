package com.pilot.server.browser;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 浏览器镜像的订阅分发与上行动作入口（瞬态通道，与持久化事件流完全隔离）。
 */
@Service
public class BrowserControlService implements BrowserEventListener {

    private final BrowserRuntime runtime; // 浏览器运行时
    private final ObjectMapper mapper; // JSON 编解码器
    private final boolean enabled; // 镜像通道总开关（关闭时端点返回 204）
    private final BrowserControlServiceNavState navState; // 导航缓存与状态报文投影
    private final BrowserControlServiceStreamHub streamHub; // SSE 订阅、背压队列与截屏控制枢纽
    private final BrowserControlServiceActions actions; // 上行控制动作、子泳道与人工接管协作器
    private volatile BrowserHandoffBroker handoffs; // 可选人工接管代理
    private volatile BrowserEvidenceService evidence; // 可选宿主机证据服务

    public BrowserControlService(BrowserRuntime runtime, ObjectMapper mapper,
        @Value("${pilot.browser.mirror.enabled:true}") boolean enabled,
        @Value("${pilot.browser.mirror.max-width:1280}") int maxWidth,
        @Value("${pilot.browser.mirror.quality:78}") int quality) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.enabled = enabled;
        int clampedWidth = Math.clamp(maxWidth, 320, 1920);
        int clampedQuality = Math.clamp(quality, 20, 90);
        this.navState = new BrowserControlServiceNavState(runtime, mapper);
        this.streamHub =
            new BrowserControlServiceStreamHub(runtime, navState, clampedWidth, clampedQuality, this::hasPendingHandoff);
        this.actions = new BrowserControlServiceActions(runtime, mapper, navState, streamHub, () -> handoffs,
            () -> evidence);
        // 事件与子通道监听注册在此处而非 BrowserRuntime 构造时，避免两个 bean 构造依赖成环
        runtime.setEventListener(this);
        runtime.setLaneListener(this::onLaneChanged);
    }

    /** 接管请求到来前，要能判断会话里有没有人正在看浏览器。 */
    @Autowired(required = false)
    public void setHandoffs(BrowserHandoffBroker handoffs) {
        this.handoffs = handoffs;
        if (handoffs != null) {
            handoffs.addListener(actions::onHandoffEvent);
            handoffs.setInteractiveSessionCheck(this::hasActiveSubscribers);
        }
    }

    /** 当前会话是否存在活跃的浏览器控制面板/状态流订阅者，用于区分交互运行与无人值守运行。 */
    public boolean hasActiveSubscribers(String sessionId) {
        return streamHub.hasActiveSubscribers(sessionId);
    }

    @Autowired(required = false)
    public void setEvidence(BrowserEvidenceService evidence) {
        this.evidence = evidence;
        if (evidence != null) {
            evidence.addListener(this::onEvidenceRecord);
        }
    }

    /** 镜像链路是否开启（pilot.browser.mirror.enabled=false 时端点直接 204）。 */
    public boolean mirrorEnabled() {
        return enabled;
    }

    /** sidecar 是否已声明镜像事件能力（旧 sidecar 无事件通道时不推帧）。 */
    public boolean mirrorCapable() {
        return runtime.mirrorCapable();
    }

    /** 镜像面板的轻量状态：前端据此决定是否显示浏览器 tab 与能否建立 SSE。 */
    public Map<String, Object> status(String sessionId) {
        return navState.statusMap(sessionId, enabled, streamHub.stateOf(sessionId), handoffs, evidence);
    }

    int trackedEmitterLocks() {
        return streamHub.trackedEmitterLocks();
    }

    int trackedEmitterQueues() {
        return streamHub.trackedEmitterQueues();
    }

    /** 返回与单个 SSE 连接绑定的串行发送锁（供控制器心跳写入复用）。 */
    public Object sendLock(SseEmitter emitter) {
        return streamHub.sendLock(emitter);
    }

    public SseEmitter subscribe(String sessionId) {
        return subscribe(sessionId, new SseEmitter(0L));
    }

    /** 订阅某个会话的镜像帧；连接建立即补发当前状态与最新一帧。 */
    public SseEmitter subscribe(String sessionId, SseEmitter emitter) {
        return streamHub.subscribe(sessionId, emitter, true, actions::statePayload, actions::pendingHandoffJson);
    }

    public SseEmitter subscribeState(String sessionId) {
        return subscribeState(sessionId, new SseEmitter(0L));
    }

    /** 仅订阅导航与生命周期状态，不开启截图推帧。 */
    public SseEmitter subscribeState(String sessionId, SseEmitter emitter) {
        return streamHub.subscribe(sessionId, emitter, false, actions::statePayload, actions::pendingHandoffJson);
    }

    /** 订阅者断开（页面关闭/折叠/出错）；最后一个断开时停止该会话的 screencast，幂等。 */
    public void unsubscribe(String sessionId, SseEmitter emitter) {
        streamHub.unsubscribe(sessionId, emitter);
    }

    /** 面板直嵌页面时暂停截图推帧、嵌不进去时重新打开，同时维持订阅避免空闲回收。 */
    public void setCapture(String sessionId, boolean capture) {
        streamHub.setCapture(sessionId, capture);
    }

    /** 把某个会话当前选中的浏览器窗口置前（不置顶循环）。 */
    public void focus(String sessionId) {
        actions.focus(sessionId);
    }

    /** 浏览器子代理创建或关闭子通道时自动同步或回落前端聚焦泳道。 */
    void onLaneChanged(String parentSessionId, BrowserRuntime.LaneInfo added) {
        actions.onLaneChanged(parentSessionId, added);
    }

    public Map<String, Object> selectLane(String sessionId, String browserSessionId) {
        return actions.selectLane(sessionId, browserSessionId);
    }

    public Map<String, Object> resumeHandoff(String sessionId, String browserSessionId, String note) {
        return actions.resumeHandoff(sessionId, browserSessionId, note);
    }

    public Map<String, Object> cancelHandoff(String sessionId, String browserSessionId, String reason) {
        return actions.cancelHandoff(sessionId, browserSessionId, reason);
    }

    /** 没启用操作记录时也给页面一份能直接展示的空列表。 */
    public Map<String, Object> evidence(String sessionId, String runId, int limit) {
        if (evidence == null) {
            return Map.of("items", List.of(), "summary", Map.of("total", 0));
        }
        List<BrowserEvidenceRecord> items = evidence.list(sessionId, runId, limit);
        Map<String, Object> summary = evidence.summary(sessionId, runId);
        return Map.of("items", items, "summary", summary);
    }

    public Optional<Path> resolveEvidenceImage(String sessionId, String evidenceId) {
        return evidence == null ? Optional.empty() : evidence.resolveScreenshot(sessionId, evidenceId);
    }

    public Optional<Path> resolveEvidenceRecording(String sessionId, String evidenceId) {
        return evidence == null ? Optional.empty() : evidence.resolveRecording(sessionId, evidenceId);
    }

    public Map<String, Object> userAction(String sessionId, String op, Map<String, Object> args) {
        return userAction(sessionId, null, op, args);
    }

    public Map<String, Object> userAction(String sessionId, String targetBrowserSessionId, String op,
        Map<String, Object> args) {
        return actions.userAction(sessionId, targetBrowserSessionId, op, args);
    }

    /** 用户接管：暂停或恢复智能体的页面交互动作（观察类不受影响），状态由运行时统一回推。 */
    public void setPaused(String sessionId, boolean paused) {
        actions.setPaused(sessionId, paused);
    }

    /** 立即终止智能体控制锁定、移除页面蓝框并暂停后续交互动作，交由用户接管。 */
    public Map<String, Object> stopControl(String sessionId, String targetBrowserSessionId) {
        return actions.stopControl(sessionId, targetBrowserSessionId);
    }

    /** 独立停止单个子代理浏览器泳道，不暂停主会话或其他并行泳道。 */
    public Map<String, Object> stopLane(String sessionId, String lane) {
        return actions.stopLane(sessionId, lane);
    }

    /** 独立停止指定标签页上的智能体操作，不干扰用户前台标签与其他并行通道。 */
    public Map<String, Object> stopTab(String sessionId, String tabId) {
        return stopTab(sessionId, tabId, null);
    }

    /** 独立停止指定标签页上的智能体操作（可显式指定所属浏览器子通道）。 */
    public Map<String, Object> stopTab(String sessionId, String tabId, String targetBrowserSessionId) {
        return actions.stopTab(sessionId, tabId, targetBrowserSessionId);
    }

    /** 同一对话可能开了多个浏览器，先找回对应的对话再分发事件。 */
    @Override
    public void onEvent(String sessionId, String kind, JsonNode payload) {
        String parentId = "browser-closed".equals(kind) ? "" : runtime.parentSessionOf(sessionId);
        if (parentId == null || parentId.isBlank()) {
            parentId = sessionId;
        }
        switch (kind) {
            case "mirror-frame" -> handleMirrorFrame(parentId, sessionId, payload);
            case "agent-action" -> handleAgentAction(parentId, sessionId, payload);
            case "control-state" -> handleControlState(parentId, sessionId, payload);
            case "control-stopped" -> handleControlStopped(parentId, sessionId, payload);
            case "nav", "mirror-nav" -> handleNavigation(parentId, sessionId, payload);
            case "tabs" -> handleTabs(parentId, sessionId, payload);
            case "tab-stopped", "lane-stopped" -> handleScopedStopEvent(parentId, sessionId, kind, payload);
            case "browser-closed" -> handleBrowserClosed(payload);
            default -> {
                // 未知事件忽略，保持向前兼容新版本 sidecar
            }
        }
    }

    /** 容器关闭时立即结束所有浏览器 SSE 订阅，避免 Tomcat 优雅停机等待长连接。 */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        streamHub.onContextClosed();
    }

    /** 清理控制与广播线程；Spring 关闭时由容器回调。 */
    @PreDestroy
    public void shutdown() {
        streamHub.shutdown();
    }

    /** 镜像帧只留最新一张，免得看画面的人一直在追旧帧。 */
    private void handleMirrorFrame(String parentId, String sessionId, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state == null) return;
        synchronized (state) {
            if (!state.capturing()) return;
            state.laneFrames.put(sessionId, payload);
            if (!sessionId.equals(state.activeLane)) return;
            state.frame = payload; // latest-wins；无画面消费者时不保留帧
            streamHub.broadcast(state, "frame", payload.toString());
        }
    }

    /** 给动作标上来自哪个浏览器，切换画面时还能看到各自的上一步。 */
    private void handleAgentAction(String parentId, String sessionId, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        JsonNode enriched = BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.laneActions.put(sessionId, enriched);
            streamHub.broadcast(state, "action", enriched.toString());
        }
    }

    /** 浏览器开始自动操作后，跟随它切画面并通知前端。 */
    private void handleControlState(String parentId, String sessionId, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        boolean active = payload.path("agentControlled").asBoolean(false);
        String controlStatus = payload.path("controlStatus").asString("");
        // 先记下谁在操作，再决定是否切换，免得界面读到旧状态。
        runtime.recordControlState(sessionId, active, controlStatus);
        if (active) {
            actions.autoFollowActiveLane(parentId, sessionId);
        }
        JsonNode enriched = BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state != null) {
            // 既要更新这一条控制状态，也要刷新整个对话的浏览器列表。
            streamHub.broadcast(state, "control-state", enriched.toString());
            streamHub.broadcast(state, "state", actions.statePayload(parentId));
        }
    }

    /** 停止控制还要暂停后续交互，不能只把界面上的操作标志关掉。 */
    private void handleControlStopped(String parentId, String sessionId, JsonNode payload) {
        runtime.recordControlState(sessionId, false, "");
        runtime.setInteractionsPaused(sessionId, true);
        JsonNode enriched = BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state != null) {
            streamHub.broadcast(state, "control-stopped", enriched.toString());
            streamHub.broadcast(state, "state", actions.statePayload(parentId));
        }
    }

    /** 每个浏览器都记住最新地址，只有正在看的那个能更新当前地址栏。 */
    private void handleNavigation(String parentId, String sessionId, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        // 即使暂时没人订阅，也得为下次打开面板记住这次跳转。
        BrowserControlServiceNavState.NavSnapshot updated = navState.cacheNavEvent(parentId, sessionId, payload);
        JsonNode enriched = updated.getPayload() == null
            ? BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId) : updated.getPayload();
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state == null) {
            return;
        }
        // 切换画面和写入地址要用同一把锁，避免显示另一个页面的地址。
        synchronized (state) {
            state.laneNavs.put(sessionId, enriched);
            if (sessionId.equals(state.activeLane)) {
                state.navigation = enriched;
            }
            streamHub.broadcast(state, "nav", enriched.toString());
        }
    }

    /** 后台浏览器的标签列表先存着，等用户切过去再显示。 */
    private void handleTabs(String parentId, String sessionId, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        JsonNode enriched = BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.laneTabs.put(sessionId, enriched);
            if (sessionId.equals(state.activeLane)) {
                streamHub.broadcast(state, "tabs", enriched.toString());
            }
        }
    }

    private void handleScopedStopEvent(String parentId, String sessionId, String kind, JsonNode payload) {
        navState.recordBackendMode(parentId, sessionId, payload);
        JsonNode enriched = BrowserControlServiceNavState.withBrowserSessionId(payload, sessionId);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(parentId);
        if (state != null) {
            streamHub.broadcast(state, kind, enriched.toString());
            streamHub.broadcast(state, "state", actions.statePayload(parentId));
        }
    }

    private void handleBrowserClosed(JsonNode payload) {
        // 进程级事件：浏览器断连后清空全部导航与模式缓存并广播关闭通知
        navState.clearAll();
        streamHub.clearAllOnBrowserClosed(payload);
    }

    private void onEvidenceRecord(BrowserEvidenceRecord record) {
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(record.sessionId());
        if (state != null) {
            streamHub.broadcast(state, "evidence", mapper.writeValueAsString(record));
        }
    }

    private boolean hasPendingHandoff(String sessionId) {
        BrowserHandoffBroker broker = handoffs;
        return broker != null && !broker.pending(sessionId).isEmpty();
    }
}
