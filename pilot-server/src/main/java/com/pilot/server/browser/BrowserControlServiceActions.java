package com.pilot.server.browser;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器控制面板的上行动作调度、子泳道切换与自动跟随、定点停止控制以及人工接管协同。
 */
@Slf4j
class BrowserControlServiceActions {

    private static final Duration USER_COMMAND_TIMEOUT = Duration.ofSeconds(45); // 用户手动操作浏览器的单条指令超时上限
    private static final String FOREIGN_LANE_ERROR = "目标浏览器通道不属于当前会话"; // 越权访问他人会话通道时的错误提示

    private final BrowserRuntime runtime; // 浏览器运行时
    private final ObjectMapper mapper; // JSON 序列化器
    private final BrowserControlServiceNavState navState; // 导航缓存与状态报文投影
    private final BrowserControlServiceStreamHub streamHub; // SSE 广播与串行控制执行器
    private final Supplier<BrowserHandoffBroker> handoffsSupplier; // 可选人工接管代理提供器
    private final Supplier<BrowserEvidenceService> evidenceSupplier; // 可选证据服务提供器

    BrowserControlServiceActions(BrowserRuntime runtime, ObjectMapper mapper, BrowserControlServiceNavState navState,
        BrowserControlServiceStreamHub streamHub, Supplier<BrowserHandoffBroker> handoffsSupplier,
        Supplier<BrowserEvidenceService> evidenceSupplier) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.navState = Checks.isNotNull(navState, "navState 不能为空");
        this.streamHub = Checks.isNotNull(streamHub, "streamHub 不能为空");
        this.handoffsSupplier = Checks.isNotNull(handoffsSupplier, "handoffsSupplier 不能为空");
        this.evidenceSupplier = Checks.isNotNull(evidenceSupplier, "evidenceSupplier 不能为空");
    }

    void focus(String sessionId) {
        String target = activeLaneOf(sessionId);
        streamHub.submitControl(() -> runtime.focusPage(target));
    }

    /** 新浏览器加入时尽量不打断当前画面，正在看的浏览器退出了才另挑一个。 */
    void onLaneChanged(String parentSessionId, BrowserRuntime.LaneInfo added) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        String currentLane = activeLaneOf(parentSessionId);
        List<BrowserRuntime.LaneInfo> lanes = runtime.activeLanes(parentSessionId);
        if (added != null && !added.browserSessionId().isBlank()) {
            // 用户已经切到了还在运行的子任务，或者当前页面正在被操作，就别抢焦点。
            boolean currentIsActiveChild = !currentLane.equals(parentSessionId)
                && lanes.stream().anyMatch(lane -> currentLane.equals(lane.browserSessionId()));
            if (!currentIsActiveChild && !runtime.agentControlled(currentLane)) {
                selectLane(parentSessionId, added.browserSessionId());
                return;
            }
            broadcastStateIfSubscribed(parentSessionId);
            return;
        }
        boolean laneStillExists = currentLane.equals(parentSessionId)
            || lanes.stream().anyMatch(lane -> currentLane.equals(lane.browserSessionId()));
        if (!laneStillExists) {
            // 优先看其他子任务，都退出了就回到主会话。
            String fallbackLane = lanes.stream().map(BrowserRuntime.LaneInfo::browserSessionId)
                .filter(id -> !parentSessionId.equals(id)).findFirst().orElse(parentSessionId);
            selectLane(parentSessionId, fallbackLane);
            return;
        }
        broadcastStateIfSubscribed(parentSessionId);
    }

    /** 切换画面时把地址、上次操作和标签页一起换过去。 */
    Map<String, Object> selectLane(String sessionId, String browserSessionId) {
        String target = browserSessionId == null || browserSessionId.isBlank() ? sessionId : browserSessionId.strip();
        if (!target.equals(sessionId) && !sessionId.equals(runtime.parentSessionOf(target))) {
            return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
        }
        // 面板没打开也要记住选择，下次订阅时还得用。
        navState.putActiveLane(sessionId, target);
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) {
            return Map.of("ok", true, "activeLane", target);
        }
        synchronized (state) {
            String previous = state.activeLane;
            state.activeLane = target;
            // 先换成目标浏览器自己的缓存，免得新地址配上上一页的截图。
            state.frame = state.laneFrames.get(target);
            BrowserControlServiceNavState.NavSnapshot cached = navState.cachedNav(sessionId, target);
            state.navigation = state.laneNavs.getOrDefault(target, cached.getPayload());
            streamHub.switchMirrorLane(state, previous, target);
            streamHub.broadcast(state, "state", statePayload(sessionId));
            if (state.navigation != null) {
                streamHub.broadcast(state, "nav", state.navigation.toString());
            }
            // 切过去后可能很久都没有新操作，先把已有信息补给界面。
            JsonNode lastAction = state.laneActions.get(target);
            if (lastAction != null) {
                streamHub.broadcast(state, "action", lastAction.toString());
            }
            JsonNode lastTabs = state.laneTabs.get(target);
            if (lastTabs != null) {
                streamHub.broadcast(state, "tabs", lastTabs.toString());
            }
            if (state.capturing() && state.frame != null) {
                streamHub.broadcast(state, "frame", state.frame.toString());
            }
        }
        return Map.of("ok", true, "activeLane", target);
    }

    /** 当前画面还有自动操作时先不切走，空闲了才跟到另一个正在操作的浏览器。 */
    void autoFollowActiveLane(String parentId, String laneId) {
        if (parentId == null || parentId.isBlank() || laneId == null || laneId.isBlank()) {
            return;
        }
        String current = activeLaneOf(parentId);
        if (!laneId.equals(current) && !runtime.agentControlled(current)) {
            selectLane(parentId, laneId);
        }
    }

    Map<String, Object> resumeHandoff(String sessionId, String browserSessionId, String note) {
        return resolveHandoff(sessionId, browserSessionId, target -> handoffsSupplier.get().resume(target, note), true);
    }

    Map<String, Object> cancelHandoff(String sessionId, String browserSessionId, String reason) {
        return resolveHandoff(sessionId, browserSessionId, target -> handoffsSupplier.get().cancel(target, reason),
            false);
    }

    /** 有人需要手动接管时，先让自动操作停下来。 */
    void onHandoffEvent(BrowserHandoffBroker.PendingHandoffEvent event) {
        BrowserHandoffBroker.PendingHandoff handoff = event.handoff();
        String sessionId = handoff.sessionId();
        String target = handoff.browserSessionId();
        if (event.eventKind() == BrowserHandoffBroker.EventKind.REQUESTED) {
            runtime.setInteractionsPaused(target, true);
            // 清掉操作提示并切到需要人处理的那个浏览器。
            streamHub.submitControl(() -> runtime.clearOverlay(target));
            switchLaneOnHandoffRequested(sessionId, target);
        } else {
            BrowserHandoffBroker broker = handoffsSupplier.get();
            // 同一浏览器还有别的请求在等人处理，就继续暂停。
            if (broker == null || broker.pendingForBrowser(target).isEmpty()) {
                runtime.setInteractionsPaused(target, false);
                boolean resume = event.eventKind() == BrowserHandoffBroker.EventKind.RESUMED;
                streamHub.submitControl(() -> runtime.setAgentControl(target, false, "", resume));
            }
        }
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) return;
        String eventType = switch (event.eventKind()) {
            case REQUESTED -> "requested";
            case RESUMED -> "resumed";
            case CANCELLED -> "cancelled";
        };
        streamHub.broadcast(state, "handoff", handoffSnapshotJson(sessionId, eventType, handoff, event.note()));
        streamHub.broadcast(state, "state", statePayload(sessionId));
    }

    /** 接管时直接把画面切到发出请求的浏览器。 */
    private void switchLaneOnHandoffRequested(String sessionId, String target) {
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) return;
        synchronized (state) {
            if (target.equals(state.activeLane)) return;
            String previous = state.activeLane;
            state.activeLane = target;
            streamHub.switchMirrorLane(state, previous, target);
        }
    }

    /** 面板重新连上时，补发还没处理完的接管请求。 */
    String pendingHandoffJson(String sessionId) {
        BrowserHandoffBroker broker = handoffsSupplier.get();
        if (broker == null) {
            return null;
        }
        List<BrowserHandoffBroker.PendingHandoff> pending = broker.pending(sessionId);
        if (pending.isEmpty()) {
            return null;
        }
        return handoffSnapshotJson(sessionId, "pending", pending.getFirst(), "");
    }

    /** 用户点下去的动作只能发给本会话的浏览器。 */
    Map<String, Object> userAction(String sessionId, String targetBrowserSessionId, String op,
        Map<String, Object> args) {
        String target = resolveTargetBrowserSession(sessionId, targetBrowserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
        }
        Map<String, Object> command = new LinkedHashMap<>();
        if (args != null) {
            command.putAll(args);
        }
        // 只由用户面板入口设置；模型 BrowserTool 不转发此字段
        command.put("op", op);
        command.put("userInitiated", true);
        try {
            BrowserBackend.Reply reply = runtime.execute(target, command, USER_COMMAND_TIMEOUT);
            Map<String, Object> meta = reply.metadata();
            // 一次点击也可能跳到新页面，及时更新地址和前进、后退按钮的状态。
            navState.recordReplyNavigation(sessionId, target, meta, streamHub.stateOf(sessionId));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("text", reply.text() == null ? "" : reply.text());
            result.put("browserSessionId", target);
            BrowserControlServiceNavState.putNavMetadata(result, meta);
            return result;
        } catch (RuntimeException e) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("ok", false);
            failure.put("error", e.getMessage() == null ? "浏览器操作失败" : e.getMessage());
            failure.put("browserSessionId", target);
            return failure;
        }
    }

    /** 先记下整个对话的暂停状态，画面上的提示只改当前正在看的浏览器。 */
    void setPaused(String sessionId, boolean paused) {
        runtime.setInteractionsPaused(sessionId, paused);
        String activeLane = activeLaneOf(sessionId);
        streamHub.submitControl(() -> {
            if (paused) {
                runtime.clearOverlay(activeLane);
            } else {
                runtime.setAgentControl(activeLane, false, "", true);
            }
        });
        broadcastStateIfSubscribed(sessionId);
    }

    /** 立即停止自动操作，哪怕当前没有面板订阅状态。 */
    Map<String, Object> stopControl(String sessionId, String targetBrowserSessionId) {
        String target = resolveTargetBrowserSession(sessionId, targetBrowserSessionId);
        if (target == null) return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
        runtime.stopControl(target);
        Map<String, Object> result = Map.of("ok", true, "browserSessionId", target, "paused", true, "agentControlled", false);
        // 实际操作已经停了，下面只负责通知正在看的人。
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) return result;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "control-stopped");
        body.put("session", target);
        body.put("browserSessionId", target);
        body.put("agentControlled", false);
        body.put("controlStatus", "");
        streamHub.broadcast(state, "control-stopped", mapper.writeValueAsString(body));
        streamHub.broadcast(state, "state", statePayload(sessionId));
        return result;
    }

    /** 停止指定子任务的浏览器操作，其他子任务继续跑。 */
    Map<String, Object> stopLane(String sessionId, String lane) {
        if (lane == null || lane.isBlank()) {
            return Map.of("ok", false, "error", "请先指定要停止的子代理通道 lane");
        }
        String cleanLane = lane.strip();
        String target = resolveLaneTarget(sessionId, cleanLane);
        if (target == null) {
            return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
        }
        // 单独开的子浏览器用自己的会话号，主浏览器内的操作用原通道名。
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
        // 子任务要单独暂停，别连主会话也一起停掉。
        if (childLane) {
            runtime.recordControlState(target, false, "");
            runtime.setInteractionsPaused(target, true);
        } else if (cleanLane.equals(sessionId)) {
            runtime.recordControlState(sessionId, false, "");
        }
        Map<String, Object> meta = reply == null ? Map.of() : reply.metadata();
        updateTabsCacheFromMetadata(sessionId, target, meta);
        broadcastScopedStop(sessionId, target, "lane-stopped", Map.of("lane", cleanLane, "stopped", true));
        return scopedStopResult("lane", cleanLane, target, reply, meta);
    }

    /** 只停止用户指定的标签页，其他标签页保留原来的控制状态。 */
    Map<String, Object> stopTab(String sessionId, String tabId, String targetBrowserSessionId) {
        if (tabId == null || tabId.isBlank()) {
            return Map.of("ok", false, "error", "请先指定要停止的标签页 tabId");
        }
        String cleanTabId = tabId.strip();
        // 标签页可能开在另一个子任务里，不能默认发往当前画面。
        String target = resolveTabTarget(sessionId, cleanTabId, targetBrowserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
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
        // 用这次回复刷新列表，不必等下一次标签页事件。
        Map<String, Object> meta = reply == null ? Map.of() : reply.metadata();
        updateTabsCacheFromMetadata(sessionId, target, meta);
        broadcastScopedStop(sessionId, target, "tab-stopped", Map.of("tabId", cleanTabId, "stopped", true));
        return scopedStopResult("tabId", cleanTabId, target, reply, meta);
    }

    private static Map<String, Object> scopedStopResult(String key, String value, String target,
        BrowserBackend.Reply reply, Map<String, Object> meta) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("stopped", true);
        result.put(key, value);
        result.put("browserSessionId", target);
        result.put("text", reply == null || reply.text() == null ? "" : reply.text());
        BrowserControlServiceNavState.putNavMetadata(result, meta);
        return result;
    }

    String statePayload(String sessionId) {
        return navState.statePayload(sessionId, streamHub.stateOf(sessionId), handoffsSupplier.get(),
            evidenceSupplier.get());
    }

    /** 结束接管后回传仍在等待的请求，让界面知道还有谁需要处理。 */
    private Map<String, Object> resolveHandoff(String sessionId, String browserSessionId, Predicate<String> resolver,
        boolean unpauseOnUnresolved) {
        BrowserHandoffBroker broker = handoffsSupplier.get();
        if (broker == null) {
            setPaused(sessionId, false);
            return Map.of("ok", true, "resolved", false, "handoffs", List.of());
        }
        String target = resolveTargetBrowserSession(sessionId, browserSessionId);
        if (target == null) {
            return Map.of("ok", false, "error", FOREIGN_LANE_ERROR);
        }
        boolean resolved = resolver.test(target);
        // 主会话也可能只是手动暂停，没有对应的接管单可恢复。
        if (unpauseOnUnresolved && !resolved && target.equals(sessionId)) {
            setPaused(sessionId, false);
        }
        return Map.of("ok", true, "resolved", resolved, "handoffs", broker.pending(sessionId));
    }

    /** 没指定浏览器就用当前画面，明确指定了就得核对归属。 */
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

    /** 既能按浏览器会话号找，也能按子任务 ID 找。 */
    private String resolveLaneTarget(String sessionId, String cleanLane) {
        if (cleanLane.equals(sessionId)) return sessionId;
        if (cleanLane.contains("::browser::")) {
            return sessionId.equals(runtime.parentSessionOf(cleanLane)) ? cleanLane : null;
        }
        List<BrowserRuntime.LaneInfo> lanes = runtime.activeLanes(sessionId);
        if (lanes == null) return sessionId;
        for (BrowserRuntime.LaneInfo info : lanes) {
            if (cleanLane.equals(info.browserSessionId()) || cleanLane.equals(info.agentId())) {
                return info.browserSessionId();
            }
        }
        return sessionId;
    }

    /** 已指定浏览器时以它为准，否则按标签页 ID 反查。 */
    private String resolveTabTarget(String sessionId, String cleanTabId, String requestedBrowserSessionId) {
        if (requestedBrowserSessionId != null && !requestedBrowserSessionId.isBlank()) {
            return resolveTargetBrowserSession(sessionId, requestedBrowserSessionId);
        }
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) return activeLaneOf(sessionId);
        synchronized (state) {
            // 逐个查本会话缓存的标签页，没命中再用当前画面。
            for (Map.Entry<String, JsonNode> entry : state.laneTabs.entrySet()) {
                if (BrowserControlServiceNavState.containsTabId(entry.getValue(), cleanTabId)) {
                    return entry.getKey();
                }
            }
        }
        return activeLaneOf(sessionId);
    }

    /** 停止操作的回复也可能带着新的标签页列表。 */
    private void updateTabsCacheFromMetadata(String sessionId, String target, Map<String, Object> meta) {
        if (meta == null || !meta.containsKey("tabs")) {
            return;
        }
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) {
            return;
        }
        // 按平时收到的标签页事件格式补齐信息，切换画面时就能直接复用。
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "tabs");
        body.put("session", target);
        body.put("browserSessionId", target);
        body.put("activeTabId", meta.getOrDefault("activeTabId", ""));
        body.put("tabs", meta.get("tabs"));
        JsonNode node = mapper.valueToTree(body);
        synchronized (state) {
            state.laneTabs.put(target, node);
            // 后台页只更新记录，不抢当前页的标签栏。
            if (target.equals(state.activeLane)) {
                streamHub.broadcast(state, "tabs", node.toString());
            }
        }
    }

    /** 先通知面板具体停掉了哪个目标，再发一份最新状态让其余按钮跟着更新。 */
    private void broadcastScopedStop(String sessionId, String target, String eventName, Map<String, Object> extra) {
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state == null) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", eventName);
        body.put("session", target);
        body.put("browserSessionId", target);
        body.putAll(extra);
        streamHub.broadcast(state, eventName, mapper.writeValueAsString(body));
        streamHub.broadcast(state, "state", statePayload(sessionId));
    }

    private void broadcastStateIfSubscribed(String sessionId) {
        BrowserControlServiceStreamHub.SessionState state = streamHub.stateOf(sessionId);
        if (state != null) {
            streamHub.broadcast(state, "state", statePayload(sessionId));
        }
    }

    /** 把这次处理的接管请求和仍在等待的请求分开放。 */
    private String handoffSnapshotJson(String sessionId, String eventType, BrowserHandoffBroker.PendingHandoff handoff,
        String note) {
        BrowserHandoffBroker broker = handoffsSupplier.get();
        List<BrowserHandoffBroker.PendingHandoff> pending = broker == null ? List.of() : broker.pending(sessionId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", eventType);
        body.put("handoff", handoff);
        body.put("note", note == null ? "" : note);
        body.put("pending", pending);
        return mapper.writeValueAsString(body);
    }

    private String activeLaneOf(String sessionId) {
        return navState.activeLaneOf(sessionId, streamHub.stateOf(sessionId));
    }
}
