package com.pilot.server.browser;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import lombok.Getter;

/**
 * 浏览器控制面板的导航快照缓存、后端模式投影、泳道选择态与状态报文组装。
 */
class BrowserControlServiceNavState {

    private static final List<String> USER_ACTION_METADATA_KEYS = List.of("url", "title", "loading", "canGoBack",
        "canGoForward", "tabs", "activeTabId", "tabId", "consoleErrors", "failedRequests", "blockedOrigins", "stopped",
        "lane", "stoppedTabIds", "background", "openedBy", "agentId", "profileId", "busy"); // 用户动作响应透传的元信息键白名单

    private final BrowserRuntime runtime; // 浏览器运行时（提供可用性、接管态与活跃泳道列表）
    private final ObjectMapper mapper; // JSON 编解码器
    private final ConcurrentMap<String, ConcurrentMap<String, NavSnapshot>> navCaches = new ConcurrentHashMap<>(); // 会话内各泳道导航快照缓存
    private final ConcurrentMap<String, ConcurrentMap<String, String>> backendModeCaches = new ConcurrentHashMap<>(); // 会话内各泳道后端隔离模式缓存
    private final ConcurrentMap<String, String> activeLanes = new ConcurrentHashMap<>(); // 会话当前聚焦的浏览器泳道

    BrowserControlServiceNavState(BrowserRuntime runtime, ObjectMapper mapper) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    void putActiveLane(String sessionId, String lane) {
        activeLanes.put(sessionId, lane);
    }

    String activeLaneOf(String sessionId, BrowserControlServiceStreamHub.SessionState state) {
        if (state == null) {
            return activeLanes.getOrDefault(sessionId, sessionId);
        }
        synchronized (state) {
            return state.activeLane == null || state.activeLane.isBlank() ? sessionId : state.activeLane;
        }
    }

    NavSnapshot cachedNav(String parentId, String laneId) {
        ConcurrentMap<String, NavSnapshot> lanes = navCaches.get(parentId);
        if (lanes == null) {
            return NavSnapshot.EMPTY;
        }
        return lanes.getOrDefault(laneId, NavSnapshot.EMPTY);
    }

    void recordBackendMode(String parentId, String laneId, JsonNode payload) {
        if (parentId == null || parentId.isBlank() || laneId == null || laneId.isBlank() || payload == null) {
            return;
        }
        String mode = payload.path("backendMode").asString("").strip();
        if (!mode.isEmpty()) {
            backendModeCaches.computeIfAbsent(parentId, ignored -> new ConcurrentHashMap<>()).put(laneId, mode);
        }
    }

    String cachedBackendMode(String parentId, String laneId) {
        ConcurrentMap<String, String> lanes = backendModeCaches.get(parentId);
        return lanes == null ? "" : lanes.getOrDefault(laneId, "");
    }

    /** 必须在持有 state 锁时调用，恢复该会话先前选中的泳道及各泳道导航快照。 */
    void restoreCachedNavs(String sessionId, BrowserControlServiceStreamHub.SessionState state) {
        String preferredLane = activeLanes.get(sessionId);
        if (preferredLane != null && !preferredLane.isBlank()) {
            state.activeLane = preferredLane;
        }
        ConcurrentMap<String, NavSnapshot> cached = navCaches.get(sessionId);
        if (cached != null) {
            cached.forEach((laneId, snapshot) -> {
                if (snapshot.getPayload() != null) {
                    state.laneNavs.put(laneId, snapshot.getPayload());
                }
            });
            state.navigation = state.laneNavs.get(state.activeLane);
        }
    }

    NavSnapshot cacheNavEvent(String parentId, String browserSessionId, JsonNode raw) {
        ConcurrentMap<String, NavSnapshot> lanes =
            navCaches.computeIfAbsent(parentId, ignored -> new ConcurrentHashMap<>());
        return lanes.compute(browserSessionId, (ignored, prev) -> {
            NavSnapshot previous = prev == null ? NavSnapshot.EMPTY : prev;
            NavSnapshot next = snapshotFromNode(raw, previous);
            ObjectNode object =
                raw != null && raw.isObject() ? ((ObjectNode)raw).deepCopy() : mapper.createObjectNode();
            object.put("browserSessionId", browserSessionId);
            object.put("url", next.getUrl());
            object.put("title", next.getTitle());
            object.put("loading", next.isLoading());
            object.put("canGoBack", next.isCanGoBack());
            object.put("canGoForward", next.isCanGoForward());
            return new NavSnapshot(next.getUrl(), next.getTitle(), next.isLoading(), next.isCanGoBack(),
                next.isCanGoForward(), object);
        });
    }

    void recordReplyNavigation(String parentId, String browserSessionId, Map<String, Object> meta,
        BrowserControlServiceStreamHub.SessionState state) {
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
        if (state != null && updated.getPayload() != null) {
            synchronized (state) {
                state.laneNavs.put(browserSessionId, updated.getPayload());
                if (browserSessionId.equals(state.activeLane)) {
                    state.navigation = updated.getPayload();
                }
            }
        }
    }

    void clearAll() {
        navCaches.clear();
        backendModeCaches.clear();
    }

    Map<String, Object> statusMap(String sessionId, boolean enabled, BrowserControlServiceStreamHub.SessionState state,
        BrowserHandoffBroker handoffs, BrowserEvidenceService evidence) {
        Availability availability = runtime.availability();
        int evidenceCount =
            evidence == null ? 0 : evidence.list(sessionId, "", BrowserEvidenceService.MAX_RECORDS_PER_SESSION).size();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", enabled);
        status.put("capable", runtime.mirrorCapable());
        status.put("available", availability.available());
        status.put("lazyDeferred", runtime.isLazyDeferred());
        status.put("reason", availability.reason());
        status.putAll(baseStateMap(sessionId, availability, state, handoffs));
        status.put("evidenceCount", evidenceCount);
        return status;
    }

    String statePayload(String sessionId, BrowserControlServiceStreamHub.SessionState state,
        BrowserHandoffBroker handoffs, BrowserEvidenceService evidence) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.putAll(baseStateMap(sessionId, runtime.availability(), state, handoffs));
        if (evidence != null) {
            body.put("evidenceCount",
                evidence.list(sessionId, "", BrowserEvidenceService.MAX_RECORDS_PER_SESSION).size());
        }
        return mapper.writeValueAsString(body);
    }

    static JsonNode withBrowserSessionId(JsonNode payload, String browserSessionId) {
        if (payload instanceof ObjectNode object && !object.has("browserSessionId")) {
            ObjectNode copy = object.deepCopy();
            copy.put("browserSessionId", browserSessionId);
            return copy;
        }
        return payload;
    }

    static boolean containsTabId(JsonNode tabsPayload, String tabId) {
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

    static void putNavMetadata(Map<String, Object> target, Map<String, Object> meta) {
        if (meta == null || meta.isEmpty()) {
            return;
        }
        for (String key : USER_ACTION_METADATA_KEYS) {
            if (meta.containsKey(key)) {
                target.put(key, meta.get(key));
            }
        }
    }

    private Map<String, Object> baseStateMap(String sessionId, Availability availability,
        BrowserControlServiceStreamHub.SessionState state, BrowserHandoffBroker handoffs) {
        String activeLane = activeLaneOf(sessionId, state);
        boolean controlled = runtime.agentControlled(activeLane)
            || (!activeLane.equals(sessionId) && runtime.agentControlled(sessionId));
        List<BrowserHandoffBroker.PendingHandoff> pending = handoffs == null ? List.of() : handoffs.pending(sessionId);
        NavSnapshot nav = currentNavSnapshot(sessionId, activeLane, state);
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
        map.put("url", nav.getUrl());
        map.put("title", nav.getTitle());
        map.put("loading", nav.isLoading());
        map.put("canGoBack", nav.isCanGoBack());
        map.put("canGoForward", nav.isCanGoForward());
        return map;
    }

    private NavSnapshot currentNavSnapshot(String parentId, String laneId,
        BrowserControlServiceStreamHub.SessionState state) {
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

    private String currentControlStatus(String sessionId, String activeLane) {
        String activeStatus = runtime.agentControlStatus(activeLane);
        if (activeStatus != null && !activeStatus.isEmpty()) {
            return activeStatus;
        }
        String parentStatus = activeLane.equals(sessionId) ? "" : runtime.agentControlStatus(sessionId);
        return parentStatus == null ? "" : parentStatus;
    }

    private static NavSnapshot snapshotFromNode(JsonNode node, NavSnapshot previous) {
        if (node == null || !node.isObject()) {
            return previous;
        }
        String url = node.has("url") ? node.path("url").asString("") : previous.getUrl();
        boolean sameUrl = url.equals(previous.getUrl());
        String title = node.has("title") ? node.path("title").asString("") : (sameUrl ? previous.getTitle() : "");
        boolean loading =
            node.has("loading") && node.get("loading").isBoolean() && node.get("loading").asBoolean();
        boolean canGoBack = node.has("canGoBack") && node.get("canGoBack").isBoolean()
            ? node.get("canGoBack").asBoolean() : (sameUrl && previous.isCanGoBack());
        boolean canGoForward = node.has("canGoForward") && node.get("canGoForward").isBoolean()
            ? node.get("canGoForward").asBoolean() : (sameUrl && previous.isCanGoForward());
        return new NavSnapshot(url, title, loading, canGoBack, canGoForward, node);
    }

    @Getter
    static class NavSnapshot {

        static final NavSnapshot EMPTY = new NavSnapshot("", "", false, false, false, null);

        private final String url; // 当前页面地址
        private final String title; // 当前页面标题
        private final boolean loading; // 页面是否仍在加载中
        private final boolean canGoBack; // 浏览器历史能否后退
        private final boolean canGoForward; // 浏览器历史能否前进
        private final JsonNode payload; // 补全字段后的导航事件 JSON 载荷

        NavSnapshot(String url, String title, boolean loading, boolean canGoBack, boolean canGoForward,
            JsonNode payload) {
            this.url = url;
            this.title = title;
            this.loading = loading;
            this.canGoBack = canGoBack;
            this.canGoForward = canGoForward;
            this.payload = payload;
        }
    }
}
