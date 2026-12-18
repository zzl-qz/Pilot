package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.tool.Availability;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器镜像的订阅分发与上行动作入口（瞬态通道，与持久化事件流完全分开）。
 *
 * <p>sidecar 的镜像帧是高频瞬态数据：每个会话只保留最新一帧（latest-wins），
 * 慢消费者自动丢帧、不排队；帧不落库、不落盘——断线重连靠补发缓存帧即可，
 * 无需游标。若把它塞进 {@code /sessions/{id}/events}（带 sequence、落 pilot.db），
 * 会把库撑爆并污染历史回放，因此这里是独立的 SSE 端点。
 *
 * <p>状态订阅只收导航与生命周期；存在画面订阅者时才开启 screencast，最后一个画面
 * 订阅者离开即停帧。全部订阅断开后释放会话的镜像状态。
 *
 * <p>线程模型：sidecar 事件在 PlaywrightBackend 的单线程事件流里进入 {@link #onEvent}；
 * SSE 写入以 per-state 锁串行化（HTTP 线程的补发与事件线程的广播互斥），
 * mirrorControl / focus 等控制动作统一交给单线程 executor，不阻塞请求与事件线程。
 */
@Service
@Slf4j
public class BrowserControlService implements BrowserEventListener {
    /** 用户在界面上手动操作浏览器时，单条指令的等待上限。 */
    private static final Duration USER_COMMAND_TIMEOUT = Duration.ofSeconds(45);

    private final BrowserRuntime runtime;
    private final ObjectMapper mapper;
    private final int maxWidth;
    private final int quality;
    private final boolean enabled;
    private final ConcurrentMap<String, State> states = new ConcurrentHashMap<>();
    private final ConcurrentMap<SseEmitter, Object> emitterLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<SseEmitter, EmitterQueue> emitterQueues = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ConcurrentMap<String, NavSnapshot>> navCaches = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ConcurrentMap<String, String>> backendModeCaches = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> activeLanes = new ConcurrentHashMap<>();
    private volatile BrowserHandoffBroker handoffs;
    private volatile BrowserEvidenceService evidence;
    /** 控制动作（开/关镜像、置前）串行执行，避免并发拉起重复请求。 */
    private final ExecutorService controls = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-control");
        thread.setDaemon(true);
        return thread;
    });
    /** 异步向 SSE 订阅者发包，避免单个慢客户端阻塞 Playwright 事件读线程与 state 锁。 */
    private final ExecutorService broadcastExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public BrowserControlService(BrowserRuntime runtime, ObjectMapper mapper,
        @Value("${pilot.browser.mirror.enabled:true}") boolean enabled,
        @Value("${pilot.browser.mirror.max-width:1280}") int maxWidth,
        @Value("${pilot.browser.mirror.quality:78}") int quality) {
        this.runtime = runtime;
        this.mapper = mapper;
        this.enabled = enabled;
        this.maxWidth = Math.clamp(maxWidth, 320, 1920);
        this.quality = Math.clamp(quality, 20, 90);
        // 事件与子通道监听注册在这里而不是 BrowserRuntime 构造时：避免两个 bean 的构造依赖成环。
        runtime.setEventListener(this);
        runtime.setLaneListener(this::onLaneChanged);
    }

    @Autowired(required = false)
    public void setHandoffs(BrowserHandoffBroker handoffs) {
        this.handoffs = handoffs;
        if (handoffs != null) {
            handoffs.addListener(this::onHandoffEvent);
            handoffs.setInteractiveSessionCheck(this::hasActiveSubscribers);
        }
    }

    /** 当前会话是否存在活跃的浏览器控制面板/状态流订阅者，用于区分交互运行与无人值守运行。 */
    public boolean hasActiveSubscribers(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        State state = states.get(sessionId.strip());
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return !state.subscribers.isEmpty();
        }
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

    /** 镜像面板的轻量状态：前端据此决定是否显示浏览器 tab、能否连 SSE。 */
    public Map<String, Object> status(String sessionId) {
        Availability availability = runtime.availability();
        int evidenceCount =
            evidence == null ? 0 : evidence.list(sessionId, "", BrowserEvidenceService.MAX_RECORDS_PER_SESSION).size();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", enabled);
        status.put("capable", runtime.mirrorCapable());
        status.put("available", availability.available());
        status.put("lazyDeferred", runtime.isLazyDeferred());
        status.put("reason", availability.reason());
        status.putAll(baseStateMap(sessionId, availability));
        status.put("evidenceCount", evidenceCount);
        return status;
    }

    int trackedEmitterLocks() {
        return emitterLocks.size();
    }

    int trackedEmitterQueues() {
        return emitterQueues.size();
    }

    /** 订阅某个会话的镜像帧；连接建立即补发当前状态与最新一帧。 */
    public Object sendLock(SseEmitter emitter) {
        return emitterLocks.computeIfAbsent(emitter, ignored -> new Object());
    }

    public SseEmitter subscribe(String sessionId) {
        return subscribe(sessionId, new SseEmitter(0L));
    }

    /** 同上，但允许调用方（控制器/测试）自带 emitter。 */
    public SseEmitter subscribe(String sessionId, SseEmitter emitter) {
        return subscribe(sessionId, emitter, true);
    }

    public SseEmitter subscribeState(String sessionId) {
        return subscribeState(sessionId, new SseEmitter(0L));
    }

    public SseEmitter subscribeState(String sessionId, SseEmitter emitter) {
        return subscribe(sessionId, emitter, false);
    }

    private SseEmitter subscribe(String sessionId, SseEmitter emitter, boolean capture) {
        while (true) {
            State state = states.computeIfAbsent(sessionId, State::new);
            synchronized (state) {
                // 最后一个订阅者可能刚移除了旧 state，不能把新连接挂在失效对象上。
                if (states.get(sessionId) != state) {
                    continue;
                }
                boolean first = state.subscribers.isEmpty();
                boolean wasCapturing = state.capturing();
                if (first) {
                    restoreCachedNavs(sessionId, state);
                }
                state.subscribers.put(emitter, capture);
                if (first || wasCapturing != state.capturing()) {
                    controlCapture(state);
                }
                push(state, emitter, "state", statePayload(sessionId));
                JsonNode activeNav = state.laneNavs.getOrDefault(state.activeLane, state.navigation);
                if (state.subscribers.containsKey(emitter) && activeNav != null) {
                    push(state, emitter, "nav", activeNav.toString());
                }
                JsonNode activeAction = state.laneActions.get(state.activeLane);
                if (state.subscribers.containsKey(emitter) && activeAction != null) {
                    push(state, emitter, "action", activeAction.toString());
                }
                JsonNode activeTabs = state.laneTabs.get(state.activeLane);
                if (state.subscribers.containsKey(emitter) && activeTabs != null) {
                    push(state, emitter, "tabs", activeTabs.toString());
                }
                if (handoffs != null && state.subscribers.containsKey(emitter)) {
                    List<BrowserHandoffBroker.PendingHandoff> pending = handoffs.pending(sessionId);
                    if (!pending.isEmpty()) {
                        push(state, emitter, "handoff",
                            handoffSnapshotJson(sessionId, "pending", pending.getFirst(), ""));
                    }
                }
                JsonNode activeFrame = state.laneFrames.getOrDefault(state.activeLane, state.frame);
                if (state.subscribers.containsKey(emitter) && capture && activeFrame != null) {
                    push(state, emitter, "frame", activeFrame.toString());
                }
                return emitter;
            }
        }
    }

    /** 订阅者断开（页面关闭/折叠/出错）；最后一个断开时停止该会话的 screencast。幂等。 */
    public void unsubscribe(String sessionId, SseEmitter emitter) {
        emitterLocks.remove(emitter);
        clearEmitterQueue(emitter);
        State state = states.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            drop(state, emitter);
        }
    }

    /**
     * 面板正在直接嵌页面时关掉截图；嵌不进去再打开。
     * 仍然保持订阅，浏览器不会因为没人看截图就被空闲回收。
     */
    public void setCapture(String sessionId, boolean capture) {
        State state = states.get(sessionId);
        if (state != null) {
            synchronized (state) {
                boolean before = state.capturing();
                state.captureEnabled = capture;
                if (before != state.capturing()) {
                    controlCapture(state);
                }
            }
        }
    }

    /** 把某个会话当前选中的浏览器窗口置前（不置顶循环）。 */
    public void focus(String sessionId) {
        String target = activeLaneOf(sessionId);
        controls.execute(() -> runtime.focusPage(target));
    }

    /**
     * 浏览器子代理创建或关闭子通道时更新前端泳道：
     * <ul>
     *   <li>当前聚焦在空闲主泳道时自动切到首个子代理画面；若已有另一个子代理正在执行，不抢占当前视图，仅推送最新并行泳道清单；</li>
     *   <li>子通道注销后，优先切到仍在运行的其它子代理泳道，否则自动回落主会话避免画布卡死。</li>
     * </ul>
     */
    void onLaneChanged(String parentSessionId, BrowserRuntime.LaneInfo added) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        String currentLane = activeLaneOf(parentSessionId);
        List<BrowserRuntime.LaneInfo> lanes = runtime.activeLanes(parentSessionId);
        if (added != null && !added.browserSessionId().isBlank()) {
            boolean currentIsActiveChild = !currentLane.equals(parentSessionId)
                && lanes.stream().anyMatch(lane -> currentLane.equals(lane.browserSessionId()));
            if (!currentIsActiveChild && !runtime.agentControlled(currentLane)) {
                selectLane(parentSessionId, added.browserSessionId());
                return;
            }
            State state = states.get(parentSessionId);
            if (state != null) {
                broadcast(state, "state", statePayload(parentSessionId));
            }
            return;
        }
        boolean laneStillExists = currentLane.equals(parentSessionId)
            || lanes.stream().anyMatch(lane -> currentLane.equals(lane.browserSessionId()));
        if (!laneStillExists) {
            String fallbackLane = lanes.stream().map(BrowserRuntime.LaneInfo::browserSessionId)
                .filter(id -> !parentSessionId.equals(id)).findFirst().orElse(parentSessionId);
            selectLane(parentSessionId, fallbackLane);
            return;
        }
        State state = states.get(parentSessionId);
        if (state != null) {
            broadcast(state, "state", statePayload(parentSessionId));
        }
    }

    public Map<String, Object> selectLane(String sessionId, String browserSessionId) {
        String target = browserSessionId == null || browserSessionId.isBlank() ? sessionId : browserSessionId.strip();
        if (!target.equals(sessionId) && !sessionId.equals(runtime.parentSessionOf(target))) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        activeLanes.put(sessionId, target);
        State state = states.get(sessionId);
        if (state == null) {
            return Map.of("ok", true, "activeLane", target);
        }
        synchronized (state) {
            String previous = state.activeLane;
            state.activeLane = target;
            state.frame = state.laneFrames.get(target);
            NavSnapshot cached = cachedNav(sessionId, target);
            state.navigation = state.laneNavs.getOrDefault(target, cached.payload());
            switchMirrorLane(state, previous, target);
            broadcast(state, "state", statePayload(sessionId));
            if (state.navigation != null) {
                broadcast(state, "nav", state.navigation.toString());
            }
            JsonNode lastAction = state.laneActions.get(target);
            if (lastAction != null) {
                broadcast(state, "action", lastAction.toString());
            }
            JsonNode lastTabs = state.laneTabs.get(target);
            if (lastTabs != null) {
                broadcast(state, "tabs", lastTabs.toString());
            }
            if (state.capturing() && state.frame != null) {
                broadcast(state, "frame", state.frame.toString());
            }
        }
        return Map.of("ok", true, "activeLane", target);
    }

    public Map<String, Object> resumeHandoff(String sessionId, String browserSessionId, String note) {
        return resolveHandoff(sessionId, browserSessionId, target -> handoffs.resume(target, note), true);
    }

    public Map<String, Object> cancelHandoff(String sessionId, String browserSessionId, String reason) {
        return resolveHandoff(sessionId, browserSessionId, target -> handoffs.cancel(target, reason), false);
    }

    private Map<String, Object> resolveHandoff(String sessionId, String browserSessionId, Predicate<String> resolver,
        boolean unpauseOnUnresolved) {
        if (handoffs == null) {
            setPaused(sessionId, false);
            return Map.of("ok", true, "resolved", false, "handoffs", List.of());
        }
        String target = resolveTargetBrowserSession(sessionId, browserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        boolean resolved = resolver.test(target);
        if (unpauseOnUnresolved && !resolved && target.equals(sessionId)) {
            setPaused(sessionId, false);
        }
        return Map.of("ok", true, "resolved", resolved, "handoffs", handoffs.pending(sessionId));
    }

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
        String target = resolveTargetBrowserSession(sessionId, targetBrowserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        Map<String, Object> command = new LinkedHashMap<>();
        if (args != null) {
            command.putAll(args);
        }
        // 只由用户面板入口设置；模型 BrowserTool 不转发此字段。
        command.put("op", op);
        command.put("userInitiated", true);
        try {
            BrowserBackend.Reply reply = runtime.execute(target, command, USER_COMMAND_TIMEOUT);
            Map<String, Object> meta = reply.metadata();
            recordReplyNavigation(sessionId, target, meta);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("text", reply.text() == null ? "" : reply.text());
            result.put("browserSessionId", target);
            putNavMetadata(result, meta);
            return result;
        } catch (RuntimeException e) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("ok", false);
            failure.put("error", e.getMessage() == null ? "浏览器操作失败" : e.getMessage());
            failure.put("browserSessionId", target);
            return failure;
        }
    }

    /**
     * 用户接管：暂停/恢复智能体的页面交互动作（观察类不受影响）。
     * 状态存在 BrowserRuntime（唯一事实源），变化经 state 事件回推全部订阅者，
     * 前端按钮只是它的投影——双击/多端不会产生不一致。
     */
    public void setPaused(String sessionId, boolean paused) {
        runtime.setInteractionsPaused(sessionId, paused);
        String activeLane = activeLaneOf(sessionId);
        controls.execute(() -> {
            if (paused) {
                runtime.clearOverlay(activeLane);
            } else {
                runtime.setAgentControl(activeLane, false, "", true);
            }
        });
        State state = states.get(sessionId);
        if (state != null) {
            broadcast(state, "state", statePayload(sessionId));
        }
    }

    /** 立即终止智能体控制锁定、移除页面蓝框并暂停后续交互动作，交由用户接管。 */
    public Map<String, Object> stopControl(String sessionId, String targetBrowserSessionId) {
        String target = resolveTargetBrowserSession(sessionId, targetBrowserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        runtime.stopControl(target);
        State state = states.get(sessionId);
        if (state != null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event", "control-stopped");
            body.put("session", target);
            body.put("browserSessionId", target);
            body.put("agentControlled", false);
            body.put("controlStatus", "");
            broadcast(state, "control-stopped", mapper.writeValueAsString(body));
            broadcast(state, "state", statePayload(sessionId));
        }
        return Map.of("ok", true, "browserSessionId", target, "paused", true, "agentControlled", false);
    }

    /** 独立停止单个子代理浏览器泳道：仅取消目标泳道并清理其控制态，不暂停主会话或其他并行泳道。 */
    public Map<String, Object> stopLane(String sessionId, String lane) {
        if (lane == null || lane.isBlank()) {
            return Map.of("ok", false, "error", "请先指定要停止的子代理通道 lane");
        }
        String cleanLane = lane.strip();
        String target = resolveLaneTarget(sessionId, cleanLane);
        if (target == null) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        boolean childLane = !target.equals(sessionId);
        String effectiveLane = childLane ? target : cleanLane;
        Map<String, Object> command = BrowserCommand.stopLaneCommand(effectiveLane);
        BrowserBackend.Reply reply;
        try {
            reply = runtime.execute(target, command, USER_COMMAND_TIMEOUT);
        } catch (RuntimeException e) {
            log.debug("Browser stopLane({}) failed: {}", target, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage() == null ? "停止子代理通道失败" : e.getMessage(), "lane",
                cleanLane, "browserSessionId", target);
        }
        if (childLane) {
            runtime.recordControlState(target, false, "");
            runtime.setInteractionsPaused(target, true);
        } else if (cleanLane.equals(sessionId)) {
            runtime.recordControlState(sessionId, false, "");
        }
        Map<String, Object> meta = reply == null ? Map.of() : reply.metadata();
        updateTabsCacheFromMetadata(sessionId, target, meta);
        broadcastScopedStop(sessionId, target, "lane-stopped", Map.of("lane", cleanLane, "stopped", true));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("stopped", true);
        result.put("lane", cleanLane);
        result.put("browserSessionId", target);
        result.put("text", reply == null || reply.text() == null ? "" : reply.text());
        putNavMetadata(result, meta);
        return result;
    }

    /** 独立停止指定标签页上的智能体操作，不干扰用户前台标签与其他并行标签/泳道。 */
    public Map<String, Object> stopTab(String sessionId, String tabId) {
        return stopTab(sessionId, tabId, null);
    }

    /** 独立停止指定标签页上的智能体操作（可显式指定所属浏览器子通道）。 */
    public Map<String, Object> stopTab(String sessionId, String tabId, String targetBrowserSessionId) {
        if (tabId == null || tabId.isBlank()) {
            return Map.of("ok", false, "error", "请先指定要停止的标签页 tabId");
        }
        String cleanTabId = tabId.strip();
        String target = resolveTabTarget(sessionId, cleanTabId, targetBrowserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", "目标浏览器通道不属于当前会话");
        }
        Map<String, Object> command = BrowserCommand.stopTabCommand(cleanTabId, null);
        BrowserBackend.Reply reply;
        try {
            reply = runtime.execute(target, command, USER_COMMAND_TIMEOUT);
        } catch (RuntimeException e) {
            log.debug("Browser stopTab({}, {}) failed: {}", target, cleanTabId, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage() == null ? "停止标签页失败" : e.getMessage(), "tabId",
                cleanTabId, "browserSessionId", target);
        }
        Map<String, Object> meta = reply == null ? Map.of() : reply.metadata();
        updateTabsCacheFromMetadata(sessionId, target, meta);
        broadcastScopedStop(sessionId, target, "tab-stopped", Map.of("tabId", cleanTabId, "stopped", true));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("stopped", true);
        result.put("tabId", cleanTabId);
        result.put("browserSessionId", target);
        result.put("text", reply == null || reply.text() == null ? "" : reply.text());
        putNavMetadata(result, meta);
        return result;
    }

    @Override
    public void onEvent(String sessionId, String kind, JsonNode payload) {
        String parentId = "browser-closed".equals(kind) ? "" : runtime.parentSessionOf(sessionId);
        if (parentId == null || parentId.isBlank()) {
            parentId = sessionId;
        }
        switch (kind) {
            case "mirror-frame" -> {
                recordBackendMode(parentId, sessionId, payload);
                State state = states.get(parentId);
                if (state == null) {
                    return;
                }
                synchronized (state) {
                    if (state.capturing()) {
                        state.laneFrames.put(sessionId, payload);
                        if (sessionId.equals(state.activeLane)) {
                            state.frame = payload; // latest-wins；无画面消费者时不保留帧。
                            broadcast(state, "frame", payload.toString());
                        }
                    }
                }
            }
            case "agent-action" -> {
                recordBackendMode(parentId, sessionId, payload);
                JsonNode enriched = withBrowserSessionId(payload, sessionId);
                State state = states.get(parentId);
                if (state != null) {
                    synchronized (state) {
                        state.laneActions.put(sessionId, enriched);
                        broadcast(state, "action", enriched.toString());
                    }
                }
            }
            case "control-state" -> {
                recordBackendMode(parentId, sessionId, payload);
                boolean active = payload.path("agentControlled").asBoolean(false);
                String controlStatus = payload.path("controlStatus").asString("");
                runtime.recordControlState(sessionId, active, controlStatus);
                if (active) {
                    autoFollowActiveLane(parentId, sessionId);
                }
                JsonNode enriched = withBrowserSessionId(payload, sessionId);
                State state = states.get(parentId);
                if (state != null) {
                    broadcast(state, "control-state", enriched.toString());
                    broadcast(state, "state", statePayload(parentId));
                }
            }
            case "control-stopped" -> {
                runtime.recordControlState(sessionId, false, "");
                runtime.setInteractionsPaused(sessionId, true);
                JsonNode enriched = withBrowserSessionId(payload, sessionId);
                State state = states.get(parentId);
                if (state != null) {
                    broadcast(state, "control-stopped", enriched.toString());
                    broadcast(state, "state", statePayload(parentId));
                }
            }
            case "nav", "mirror-nav" -> {
                recordBackendMode(parentId, sessionId, payload);
                NavSnapshot updated = cacheNavEvent(parentId, sessionId, payload);
                JsonNode enriched =
                    updated.payload() == null ? withBrowserSessionId(payload, sessionId) : updated.payload();
                State state = states.get(parentId);
                if (state != null) {
                    synchronized (state) {
                        state.laneNavs.put(sessionId, enriched);
                        if (sessionId.equals(state.activeLane)) {
                            state.navigation = enriched;
                        }
                        broadcast(state, "nav", enriched.toString());
                    }
                }
            }
            case "tabs" -> {
                recordBackendMode(parentId, sessionId, payload);
                JsonNode enriched = withBrowserSessionId(payload, sessionId);
                State state = states.get(parentId);
                if (state != null) {
                    synchronized (state) {
                        state.laneTabs.put(sessionId, enriched);
                        if (sessionId.equals(state.activeLane)) {
                            broadcast(state, "tabs", enriched.toString());
                        }
                    }
                }
            }
            case "tab-stopped", "lane-stopped" -> handleScopedStopEvent(parentId, sessionId, kind, payload);
            case "browser-closed" -> {
                // 进程级事件：浏览器断了（空闲回收/崩溃/用户手关），提示所有会话并清掉缓存帧与导航缓存。
                navCaches.clear();
                backendModeCaches.clear();
                for (State state : states.values()) {
                    synchronized (state) {
                        state.frame = null;
                        state.navigation = null;
                        state.laneFrames.clear();
                        state.laneNavs.clear();
                        state.laneActions.clear();
                        state.laneTabs.clear();
                        broadcast(state, "closed", payload.toString());
                    }
                }
            }
            default -> {
                // 未知事件忽略，向前兼容新 sidecar
            }
        }
    }

    /** 容器关闭时立即结束所有浏览器 SSE 订阅，避免 Tomcat 优雅停机等待长连接。 */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        for (State state : List.copyOf(states.values())) {
            List<SseEmitter> emitters;
            synchronized (state) {
                emitters = List.copyOf(state.subscribers.keySet());
                state.subscribers.clear();
            }
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.complete();
                } catch (RuntimeException failure) {
                    log.debug("停机关闭浏览器 SSE 失败: {}", failure.getMessage());
                }
            }
        }
        states.clear();
        for (SseEmitter emitter : List.copyOf(emitterQueues.keySet())) {
            clearEmitterQueue(emitter);
        }
        emitterLocks.clear();
    }

    /** 清理控制线程；Spring 关闭时由容器回调。 */
    @PreDestroy
    public void shutdown() {
        onContextClosed();
        controls.shutdownNow();
        broadcastExecutor.shutdownNow();
    }

    // ---- 内部 ---------------------------------------------------------------------------

    private static final int MAX_QUEUED_EVENTS = 16;

    private record QueuedEvent(State state, String name, String data) {
    }

    /** 每个订阅者独立的串行 FIFO 队列：严格保序并按需丢弃过期旧帧实现背压。 */
    private static final class EmitterQueue {
        private final java.util.ArrayDeque<QueuedEvent> pending = new java.util.ArrayDeque<>();
        private boolean isDraining;
    }

    private void broadcast(State state, String name, String data) {
        List<SseEmitter> targets;
        synchronized (state) {
            targets = state.subscribers.entrySet().stream()
                .filter(entry -> !name.equals("frame") || Boolean.TRUE.equals(entry.getValue())).map(Map.Entry::getKey)
                .toList();
        }
        for (SseEmitter emitter : targets) {
            enqueueDelivery(emitter, new QueuedEvent(state, name, data));
        }
    }

    private void enqueueDelivery(SseEmitter emitter, QueuedEvent event) {
        if (broadcastExecutor.isShutdown()) {
            return;
        }
        EmitterQueue queue = emitterQueues.computeIfAbsent(emitter, ignored -> new EmitterQueue());
        boolean shouldSchedule;
        synchronized (queue) {
            boolean isFrame = "frame".equals(event.name());
            if (isFrame) {
                queue.pending.removeIf(existing -> "frame".equals(existing.name()));
                if (queue.pending.size() >= MAX_QUEUED_EVENTS) {
                    return;
                }
            } else if (queue.pending.size() >= MAX_QUEUED_EVENTS
                && !queue.pending.removeIf(existing -> "frame".equals(existing.name()))) {
                queue.pending.pollFirst();
            }
            queue.pending.addLast(event);
            shouldSchedule = !queue.isDraining;
            if (shouldSchedule) {
                queue.isDraining = true;
            }
        }
        if (shouldSchedule) {
            broadcastExecutor.execute(() -> drainEmitterQueue(emitter, queue));
        }
    }

    private void drainEmitterQueue(SseEmitter emitter, EmitterQueue queue) {
        while (true) {
            QueuedEvent next;
            synchronized (queue) {
                next = queue.pending.pollFirst();
                if (next == null) {
                    queue.isDraining = false;
                    return;
                }
            }
            if (!pushAsync(next.state(), emitter, next.name(), next.data())) {
                synchronized (queue) {
                    queue.pending.clear();
                    queue.isDraining = false;
                }
                emitterQueues.remove(emitter, queue);
                return;
            }
        }
    }

    /** 初始订阅同步推送快照（持 state 锁调用），实时广播则走 {@link #broadcast} 异步有序投递。 */
    private void push(State state, SseEmitter emitter, String name, String data) {
        synchronized (sendLock(emitter)) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException error) {
                log.debug("Browser SSE initial {} push failed: {}", name, error.getMessage());
                drop(state, emitter);
            }
        }
    }

    private boolean pushAsync(State state, SseEmitter emitter, String name, String data) {
        boolean isDisconnected = false;
        synchronized (sendLock(emitter)) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException error) {
                log.debug("Browser SSE client disconnected during {} push: {}", name, error.getMessage());
                isDisconnected = true;
            }
        }
        // 必须在释放 sendLock 后再获取 state 锁，彻底消除与 subscribe/push 的 state -> sendLock AB-BA 死锁。
        if (isDisconnected) {
            synchronized (state) {
                drop(state, emitter);
            }
            return false;
        }
        return true;
    }

    private void clearEmitterQueue(SseEmitter emitter) {
        EmitterQueue removed = emitterQueues.remove(emitter);
        if (removed == null) {
            return;
        }
        synchronized (removed) {
            removed.pending.clear();
        }
    }

    /** 必须持有 state 锁。 */
    private void drop(State state, SseEmitter emitter) {
        clearEmitterQueue(emitter);
        emitterLocks.remove(emitter);
        boolean wasCapturing = state.capturing();
        if (state.subscribers.remove(emitter) == null) {
            return;
        }
        if (!state.subscribers.isEmpty()) {
            if (wasCapturing != state.capturing()) {
                controlCapture(state);
            }
            return;
        }
        // 订阅断开不代表用户完成接管；仍有待处理 handoff 时保留暂停状态。
        boolean pendingHandoff = handoffs != null && !handoffs.pending(state.id).isEmpty();
        boolean userTakeover = runtime.interactionsPaused(state.id);
        if (!pendingHandoff && !userTakeover) {
            runtime.setInteractionsPaused(state.id, false);
        }
        state.frame = null;
        state.laneFrames.clear();
        String active = state.activeLane;
        controls.execute(() -> runtime.mirrorControl(active, false, maxWidth, quality));
        // 先排入旧连接的停止命令，再允许新 state 被创建，避免旧停止命令覆盖新订阅。
        states.remove(state.id, state);
    }

    /** 必须持有 state 锁，保证订阅切换和控制命令的顺序一致。 */
    private void controlCapture(State state) {
        boolean capture = state.capturing();
        String target = state.activeLane;
        if (!capture) {
            state.frame = null;
            state.laneFrames.remove(target);
        }
        controls.execute(() -> {
            if (capture) {
                runtime.mirrorControl(target, true, maxWidth, quality);
            } else {
                runtime.mirrorCapture(target, false, maxWidth, quality);
            }
        });
    }

    private void onHandoffEvent(BrowserHandoffBroker.PendingHandoffEvent event) {
        BrowserHandoffBroker.PendingHandoff handoff = event.handoff();
        String sessionId = handoff.sessionId();
        String target = handoff.browserSessionId();
        if (event.eventKind() == BrowserHandoffBroker.EventKind.REQUESTED) {
            runtime.setInteractionsPaused(target, true);
            controls.execute(() -> runtime.clearOverlay(target));
            State state = states.get(sessionId);
            if (state != null) {
                synchronized (state) {
                    if (!target.equals(state.activeLane)) {
                        String previous = state.activeLane;
                        state.activeLane = target;
                        switchMirrorLane(state, previous, target);
                    }
                }
            }
        } else {
            if (handoffs == null || handoffs.pendingForBrowser(target).isEmpty()) {
                runtime.setInteractionsPaused(target, false);
                boolean resume = event.eventKind() == BrowserHandoffBroker.EventKind.RESUMED;
                controls.execute(() -> runtime.setAgentControl(target, false, "", resume));
            }
        }
        State state = states.get(sessionId);
        if (state != null) {
            String eventType = switch (event.eventKind()) {
                case REQUESTED -> "requested";
                case RESUMED -> "resumed";
                case CANCELLED -> "cancelled";
            };
            broadcast(state, "handoff", handoffSnapshotJson(sessionId, eventType, handoff, event.note()));
            broadcast(state, "state", statePayload(sessionId));
        }
    }

    private void onEvidenceRecord(BrowserEvidenceRecord record) {
        State state = states.get(record.sessionId());
        if (state != null) {
            broadcast(state, "evidence", mapper.writeValueAsString(record));
        }
    }

    private String resolveTargetBrowserSession(String sessionId, String requestedBrowserSessionId) {
        if (requestedBrowserSessionId == null || requestedBrowserSessionId.isBlank()) {
            return activeLaneOf(sessionId);
        }
        String candidate = requestedBrowserSessionId.strip();
        if (candidate.equals(sessionId) || sessionId.equals(runtime.parentSessionOf(candidate))) {
            return candidate;
        }
        return null;
    }

    private String resolveLaneTarget(String sessionId, String cleanLane) {
        if (cleanLane.equals(sessionId)) {
            return sessionId;
        }
        if (cleanLane.contains("::browser::")) {
            return sessionId.equals(runtime.parentSessionOf(cleanLane)) ? cleanLane : null;
        }
        List<BrowserRuntime.LaneInfo> lanes = runtime.activeLanes(sessionId);
        if (lanes != null) {
            for (BrowserRuntime.LaneInfo info : lanes) {
                if (cleanLane.equals(info.browserSessionId()) || cleanLane.equals(info.agentId())) {
                    return info.browserSessionId();
                }
            }
        }
        return sessionId;
    }

    private String resolveTabTarget(String sessionId, String cleanTabId, String requestedBrowserSessionId) {
        if (requestedBrowserSessionId != null && !requestedBrowserSessionId.isBlank()) {
            return resolveTargetBrowserSession(sessionId, requestedBrowserSessionId);
        }
        State state = states.get(sessionId);
        if (state != null) {
            synchronized (state) {
                for (Map.Entry<String, JsonNode> entry : state.laneTabs.entrySet()) {
                    if (containsTabId(entry.getValue(), cleanTabId)) {
                        return entry.getKey();
                    }
                }
            }
        }
        return activeLaneOf(sessionId);
    }

    private static boolean containsTabId(JsonNode tabsPayload, String tabId) {
        if (tabsPayload == null) {
            return false;
        }
        JsonNode tabs = tabsPayload.path("tabs");
        if (!tabs.isArray()) {
            return false;
        }
        for (JsonNode item : tabs) {
            if (tabId.equals(item.path("id").asString(""))) {
                return true;
            }
        }
        return false;
    }

    private void updateTabsCacheFromMetadata(String sessionId, String target, Map<String, Object> meta) {
        if (meta == null || !meta.containsKey("tabs")) {
            return;
        }
        State state = states.get(sessionId);
        if (state == null) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "tabs");
        body.put("session", target);
        body.put("browserSessionId", target);
        body.put("activeTabId", meta.getOrDefault("activeTabId", ""));
        body.put("tabs", meta.get("tabs"));
        JsonNode node = mapper.valueToTree(body);
        synchronized (state) {
            state.laneTabs.put(target, node);
            if (target.equals(state.activeLane)) {
                broadcast(state, "tabs", node.toString());
            }
        }
    }

    private void broadcastScopedStop(String sessionId, String target, String eventName, Map<String, Object> extra) {
        State state = states.get(sessionId);
        if (state == null) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", eventName);
        body.put("session", target);
        body.put("browserSessionId", target);
        body.putAll(extra);
        broadcast(state, eventName, mapper.writeValueAsString(body));
        broadcast(state, "state", statePayload(sessionId));
    }

    private void handleScopedStopEvent(String parentId, String sessionId, String kind, JsonNode payload) {
        recordBackendMode(parentId, sessionId, payload);
        JsonNode enriched = withBrowserSessionId(payload, sessionId);
        State state = states.get(parentId);
        if (state != null) {
            broadcast(state, kind, enriched.toString());
            broadcast(state, "state", statePayload(parentId));
        }
    }

    private String activeLaneOf(String sessionId) {
        State state = states.get(sessionId);
        if (state == null) {
            return activeLanes.getOrDefault(sessionId, sessionId);
        }
        synchronized (state) {
            return state.activeLane == null || state.activeLane.isBlank() ? sessionId : state.activeLane;
        }
    }

    private JsonNode withBrowserSessionId(JsonNode payload, String browserSessionId) {
        if (payload instanceof ObjectNode object && !object.has("browserSessionId")) {
            ObjectNode copy = object.deepCopy();
            copy.put("browserSessionId", browserSessionId);
            return copy;
        }
        return payload;
    }

    private String handoffSnapshotJson(String sessionId, String eventType, BrowserHandoffBroker.PendingHandoff handoff,
        String note) {
        List<BrowserHandoffBroker.PendingHandoff> pending = handoffs == null ? List.of() : handoffs.pending(sessionId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", eventType);
        body.put("handoff", handoff);
        body.put("note", note == null ? "" : note);
        body.put("pending", pending);
        return mapper.writeValueAsString(body);
    }

    private void switchMirrorLane(State state, String previous, String target) {
        if (!previous.equals(target) && state.capturing()) {
            controls.execute(() -> {
                runtime.mirrorControl(previous, false, maxWidth, quality);
                runtime.mirrorControl(target, true, maxWidth, quality);
            });
        }
    }

    private Map<String, Object> baseStateMap(String sessionId, Availability availability) {
        String activeLane = activeLaneOf(sessionId);
        boolean controlled = runtime.agentControlled(activeLane)
            || (!activeLane.equals(sessionId) && runtime.agentControlled(sessionId));
        List<BrowserHandoffBroker.PendingHandoff> pending = handoffs == null ? List.of() : handoffs.pending(sessionId);
        NavSnapshot nav = currentNavSnapshot(sessionId, activeLane);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("paused", runtime.interactionsPaused(sessionId) || runtime.interactionsPaused(activeLane));
        map.put("agentControlled", controlled);
        map.put("controlStatus", currentControlStatus(sessionId, activeLane));
        map.put("available", availability.available());
        map.put("capable", runtime.mirrorCapable());
        map.put("headless", runtime.headless());
        map.put("backendMode", cachedBackendMode(sessionId, activeLane));
        String cdpEndpoint = runtime.activeCdpEndpoint();
        map.put("externalCdp", runtime.usingExternalCdp());
        map.put("cdpEndpoint", cdpEndpoint == null ? "" : cdpEndpoint);
        map.put("engineMode", runtime.activeEngineMode());
        map.put("activeLane", activeLane);
        map.put("lanes", runtime.activeLanes(sessionId));
        map.put("handoffs", pending);
        map.put("url", nav.url());
        map.put("title", nav.title());
        map.put("loading", nav.loading());
        map.put("canGoBack", nav.canGoBack());
        map.put("canGoForward", nav.canGoForward());
        return map;
    }

    private NavSnapshot cachedNav(String parentId, String laneId) {
        ConcurrentMap<String, NavSnapshot> lanes = navCaches.get(parentId);
        if (lanes == null) {
            return NavSnapshot.EMPTY;
        }
        return lanes.getOrDefault(laneId, NavSnapshot.EMPTY);
    }

    private void recordBackendMode(String parentId, String laneId, JsonNode payload) {
        if (parentId == null || parentId.isBlank() || laneId == null || laneId.isBlank() || payload == null) {
            return;
        }
        String mode = payload.path("backendMode").asString("").strip();
        if (!mode.isEmpty()) {
            backendModeCaches.computeIfAbsent(parentId, ignored -> new ConcurrentHashMap<>()).put(laneId, mode);
        }
    }

    private String cachedBackendMode(String parentId, String laneId) {
        ConcurrentMap<String, String> lanes = backendModeCaches.get(parentId);
        return lanes == null ? "" : lanes.getOrDefault(laneId, "");
    }

    /** 当某个泳道进入智能体控制态而当前聚焦泳道已空闲时自动跟切，避免用户停在旧泳道看不到实时操作。 */
    private void autoFollowActiveLane(String parentId, String laneId) {
        if (parentId == null || parentId.isBlank() || laneId == null || laneId.isBlank()) {
            return;
        }
        String current = activeLaneOf(parentId);
        if (!laneId.equals(current) && !runtime.agentControlled(current)) {
            selectLane(parentId, laneId);
        }
    }

    private NavSnapshot currentNavSnapshot(String parentId, String laneId) {
        State state = states.get(parentId);
        if (state != null) {
            synchronized (state) {
                JsonNode node = state.laneNavs.get(laneId);
                if (node == null && laneId.equals(state.activeLane)) {
                    node = state.navigation;
                }
                if (node != null) {
                    return snapshotFromNode(node, cachedNav(parentId, laneId));
                }
            }
        }
        return cachedNav(parentId, laneId);
    }

    private void restoreCachedNavs(String sessionId, State state) {
        String preferredLane = activeLanes.get(sessionId);
        if (preferredLane != null && !preferredLane.isBlank()) {
            state.activeLane = preferredLane;
        }
        ConcurrentMap<String, NavSnapshot> cached = navCaches.get(sessionId);
        if (cached != null) {
            cached.forEach((laneId, snapshot) -> {
                if (snapshot.payload() != null) {
                    state.laneNavs.put(laneId, snapshot.payload());
                }
            });
            state.navigation = state.laneNavs.get(state.activeLane);
        }
    }

    private NavSnapshot cacheNavEvent(String parentId, String browserSessionId, JsonNode raw) {
        ConcurrentMap<String, NavSnapshot> lanes =
            navCaches.computeIfAbsent(parentId, ignored -> new ConcurrentHashMap<>());
        return lanes.compute(browserSessionId, (ignored, prev) -> {
            NavSnapshot previous = prev == null ? NavSnapshot.EMPTY : prev;
            NavSnapshot next = snapshotFromNode(raw, previous);
            ObjectNode object =
                raw != null && raw.isObject() ? ((ObjectNode)raw).deepCopy() : mapper.createObjectNode();
            object.put("browserSessionId", browserSessionId);
            object.put("url", next.url());
            object.put("title", next.title());
            object.put("loading", next.loading());
            object.put("canGoBack", next.canGoBack());
            object.put("canGoForward", next.canGoForward());
            return new NavSnapshot(next.url(), next.title(), next.loading(), next.canGoBack(), next.canGoForward(),
                object);
        });
    }

    private static NavSnapshot snapshotFromNode(JsonNode node, NavSnapshot previous) {
        if (node == null || !node.isObject()) {
            return previous;
        }
        String url = node.has("url") ? node.path("url").asString("") : previous.url();
        boolean sameUrl = url.equals(previous.url());
        String title = node.has("title") ? node.path("title").asString("") : (sameUrl ? previous.title() : "");
        boolean loading =
            node.has("loading") && node.get("loading").isBoolean() ? node.get("loading").asBoolean() : false;
        boolean canGoBack = node.has("canGoBack") && node.get("canGoBack").isBoolean()
            ? node.get("canGoBack").asBoolean() : (sameUrl && previous.canGoBack());
        boolean canGoForward = node.has("canGoForward") && node.get("canGoForward").isBoolean()
            ? node.get("canGoForward").asBoolean() : (sameUrl && previous.canGoForward());
        return new NavSnapshot(url, title, loading, canGoBack, canGoForward, node);
    }

    private void recordReplyNavigation(String parentId, String browserSessionId, Map<String, Object> meta) {
        if (meta == null || (!meta.containsKey("url") && !meta.containsKey("title") && !meta.containsKey("canGoBack")
            && !meta.containsKey("canGoForward"))) {
            return;
        }
        ObjectNode node = mapper.createObjectNode();
        if (meta.get("url") instanceof String url) {
            node.put("url", url);
        }
        if (meta.get("title") instanceof String title) {
            node.put("title", title);
        }
        if (meta.get("loading") instanceof Boolean loading) {
            node.put("loading", loading);
        }
        if (meta.get("canGoBack") instanceof Boolean canGoBack) {
            node.put("canGoBack", canGoBack);
        }
        if (meta.get("canGoForward") instanceof Boolean canGoForward) {
            node.put("canGoForward", canGoForward);
        }
        NavSnapshot updated = cacheNavEvent(parentId, browserSessionId, node);
        State state = states.get(parentId);
        if (state != null && updated.payload() != null) {
            synchronized (state) {
                state.laneNavs.put(browserSessionId, updated.payload());
                if (browserSessionId.equals(state.activeLane)) {
                    state.navigation = updated.payload();
                }
            }
        }
    }

    private static final List<String> USER_ACTION_METADATA_KEYS = List.of("url", "title", "loading", "canGoBack",
        "canGoForward", "tabs", "activeTabId", "tabId", "consoleErrors", "failedRequests", "blockedOrigins", "stopped",
        "lane", "stoppedTabIds", "background", "openedBy", "agentId", "profileId", "busy");

    private static void putNavMetadata(Map<String, Object> target, Map<String, Object> meta) {
        if (meta == null || meta.isEmpty()) {
            return;
        }
        for (String key : USER_ACTION_METADATA_KEYS) {
            if (meta.containsKey(key)) {
                target.put(key, meta.get(key));
            }
        }
    }

    private record NavSnapshot(String url, String title, boolean loading, boolean canGoBack, boolean canGoForward,
        JsonNode payload) {
        static final NavSnapshot EMPTY = new NavSnapshot("", "", false, false, false, null);
    }

    private String statePayload(String sessionId) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("sessionId", sessionId);
        state.putAll(baseStateMap(sessionId, runtime.availability()));
        if (evidence != null) {
            state.put("evidenceCount",
                evidence.list(sessionId, "", BrowserEvidenceService.MAX_RECORDS_PER_SESSION).size());
        }
        return mapper.writeValueAsString(state);
    }

    private String currentControlStatus(String sessionId, String activeLane) {
        String activeStatus = runtime.agentControlStatus(activeLane);
        if (activeStatus != null && !activeStatus.isEmpty()) {
            return activeStatus;
        }
        String parentStatus = activeLane.equals(sessionId) ? "" : runtime.agentControlStatus(sessionId);
        return parentStatus == null ? "" : parentStatus;
    }

    /** 每个会话的镜像状态：最新一帧 + 订阅者表 + 子泳道缓存。 */
    private static final class State {
        final String id;
        final Map<SseEmitter, Boolean> subscribers = new LinkedHashMap<>();
        final Map<String, JsonNode> laneFrames = new LinkedHashMap<>();
        final Map<String, JsonNode> laneNavs = new LinkedHashMap<>();
        final Map<String, JsonNode> laneActions = new LinkedHashMap<>();
        final Map<String, JsonNode> laneTabs = new LinkedHashMap<>();
        String activeLane;
        JsonNode frame;
        JsonNode navigation;
        boolean captureEnabled = true;

        boolean capturing() {
            return captureEnabled && subscribers.containsValue(true);
        }

        State(String id) {
            this.id = id;
            this.activeLane = id;
        }
    }
}
