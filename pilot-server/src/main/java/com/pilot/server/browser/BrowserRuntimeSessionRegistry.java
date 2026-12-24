package com.pilot.server.browser;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;

import com.pilot.core.browser.PlaywrightBackend;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时的会话级内存状态注册表：维护用户接管暂停态、子代理泳道、智能体控制锁与活跃镜像订阅。
 */
@Slf4j
class BrowserRuntimeSessionRegistry {

    private final ConcurrentMap<String, Boolean> interactionsPaused = new ConcurrentHashMap<>(); // 用户接管暂停开关（键为 sessionId）
    private final ConcurrentMap<String, BrowserRuntime.LaneInfo> childLanes = new ConcurrentHashMap<>(); // 派生子代理泳道表（键为 childBrowserSessionId）
    private final ConcurrentMap<String, ControlState> agentControls = new ConcurrentHashMap<>(); // 智能体自动控制锁定态（键为 browserSessionId）
    private final ConcurrentMap<String, MirrorSubscription> mirrorSubscriptions = new ConcurrentHashMap<>(); // 活跃镜像订阅参数，用于后端热切换后自动重放
    private volatile BiConsumer<String, BrowserRuntime.LaneInfo> laneListener; // 浏览器子通道增删监听者

    void setLaneListener(BiConsumer<String, BrowserRuntime.LaneInfo> listener) {
        this.laneListener = listener;
    }

    /** 把子任务的浏览器挂到主会话下，面板才能按任务切换画面。 */
    void registerChildSession(String parentSessionId, String childBrowserSessionId, String agentId, String label,
        EgoBrowserBackend egoBackend) {
        if (parentSessionId == null || parentSessionId.isBlank() || childBrowserSessionId == null
            || childBrowserSessionId.isBlank()) {
            return;
        }
        String parent = parentSessionId.strip();
        String child = childBrowserSessionId.strip();
        String cleanAgent = agentId == null ? "" : agentId.strip();
        String cleanLabel = label == null || label.isBlank() ? "子代理浏览器" : label.strip();
        BrowserRuntime.LaneInfo lane = new BrowserRuntime.LaneInfo(child, parent, cleanAgent, cleanLabel, Instant.now());
        // 先记下归属再发通知，监听器收到事件后马上就可能反查主会话。
        childLanes.put(child, lane);
        if (egoBackend != null) {
            egoBackend.registerSessionLabel(child, cleanLabel);
        }
        BiConsumer<String, BrowserRuntime.LaneInfo> listener = laneListener;
        if (listener != null) {
            listener.accept(parent, lane);
        }
    }

    /** 只有确实移除了浏览器才通知面板，重复关闭不会再触发切换。 */
    void unregisterChildSession(String childBrowserSessionId) {
        if (childBrowserSessionId == null || childBrowserSessionId.isBlank()) {
            return;
        }
        BrowserRuntime.LaneInfo removed = childLanes.remove(childBrowserSessionId.strip());
        BiConsumer<String, BrowserRuntime.LaneInfo> listener = laneListener;
        if (removed != null && listener != null) {
            listener.accept(removed.parentSessionId(), null);
        }
    }

    /** 找不到登记记录时，仍可从子浏览器会话号里取出主会话号。 */
    String parentSessionOf(String browserSessionId) {
        if (browserSessionId == null || browserSessionId.isBlank()) {
            return "";
        }
        String key = browserSessionId.strip();
        BrowserRuntime.LaneInfo lane = childLanes.get(key);
        if (lane != null) {
            return lane.parentSessionId();
        }
        int marker = key.indexOf("::browser::");
        return marker > 0 ? key.substring(0, marker) : key;
    }

    /** 按创建顺序列出子浏览器，让面板里的顺序保持稳定。 */
    List<BrowserRuntime.LaneInfo> activeLanes(String parentSessionId) {
        String parent = parentSessionId == null ? "" : parentSessionId.strip();
        if (parent.isEmpty()) {
            return List.of();
        }
        List<BrowserRuntime.LaneInfo> result = new ArrayList<>();
        result.add(new BrowserRuntime.LaneInfo(parent, parent, "", "主会话", Instant.EPOCH));
        childLanes.values().stream().filter(lane -> parent.equals(lane.parentSessionId()))
            .sorted(Comparator.comparing(BrowserRuntime.LaneInfo::createdAt)).forEach(result::add);
        return List.copyOf(result);
    }

    List<String> childSessionIdsOf(String parentSessionId) {
        List<String> children = new ArrayList<>();
        for (BrowserRuntime.LaneInfo lane : List.copyOf(childLanes.values())) {
            if (parentSessionId.equals(lane.parentSessionId())) {
                children.add(lane.browserSessionId());
            }
        }
        return children;
    }

    /** 外部工具可能比子任务启动得晚，接入时把已有的任务名补齐。 */
    void syncLabelsTo(EgoBrowserBackend target) {
        if (target == null) {
            return;
        }
        childLanes.forEach((childId, lane) -> target.registerSessionLabel(childId, lane.label()));
    }

    void setInteractionsPaused(String sessionId, boolean paused) {
        if (paused) {
            interactionsPaused.put(sessionId, Boolean.TRUE);
        } else {
            interactionsPaused.remove(sessionId);
        }
    }

    /** 主会话暂停时，名下的子任务也不能继续操作页面。 */
    boolean interactionsPaused(String sessionId) {
        if (interactionsPaused.containsKey(sessionId)) {
            return true;
        }
        String parent = parentSessionOf(sessionId);
        return !parent.equals(sessionId) && interactionsPaused.containsKey(parent);
    }

    boolean agentControlled(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        ControlState state = agentControls.get(sessionId);
        return state != null && state.isActive();
    }

    String agentControlStatus(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "";
        }
        ControlState state = agentControls.get(sessionId);
        return state == null ? "" : state.getStatus();
    }

    /** 只有正在操作时才保留提示，结束后连同旧状态一起移除。 */
    void recordControlState(String sessionId, boolean active, String status) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (active) {
            agentControls.put(sessionId, new ControlState(true, status == null ? "" : status));
        } else {
            agentControls.remove(sessionId);
        }
    }

    /** 要释放哪些浏览器，既要看本地登记，也要看外部工具还在操作哪些会话。 */
    Set<String> collectControlTargets(String sessionId, EgoBrowserBackend egoBackend) {
        Set<String> targets = new LinkedHashSet<>();
        for (String key : agentControls.keySet()) {
            if (sessionId.equals(key) || sessionId.equals(parentSessionOf(key))) {
                targets.add(key);
            }
        }
        if (egoBackend != null) {
            targets.addAll(
                egoBackend.activeSessionsMatching(key -> sessionId.equals(key) || sessionId.equals(parentSessionOf(key))));
        }
        return targets;
    }

    /** 记住每条连接需要的画面尺寸和质量，切换浏览器后按原设置恢复。 */
    void recordMirrorSubscription(String sessionId, int maxWidth, int quality, boolean capture) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        mirrorSubscriptions.put(sessionId, new MirrorSubscription(maxWidth, quality, capture));
    }

    void removeMirrorSubscription(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        mirrorSubscriptions.remove(sessionId);
    }

    /** 把仍在线的前端镜像订阅重放到刚接管的新后端，避免热切换配置后画面黑屏。 */
    void replayMirrorSubscriptions(PlaywrightBackend target) {
        if (target == null || mirrorSubscriptions.isEmpty()) {
            return;
        }
        mirrorSubscriptions.forEach((sessionId, sub) -> {
            try {
                target.mirrorControl(sessionId, true, sub.getMaxWidth(), sub.getQuality(), sub.isCapture());
            } catch (RuntimeException e) {
                log.debug("热切换后重放会话 {} 镜像订阅失败：{}", sessionId, e.getMessage());
            }
        });
    }

    void clearSession(String sessionId) {
        interactionsPaused.remove(sessionId);
        childLanes.remove(sessionId);
        agentControls.remove(sessionId);
    }

    /** 切换浏览器时清掉旧控制状态，面板订阅先留着给新浏览器用。 */
    void clearTransientState() {
        interactionsPaused.clear();
        childLanes.clear();
        agentControls.clear();
    }

    @Getter
    private static class ControlState {

        private final boolean active; // 智能体是否处于自动控制态
        private final String status; // 页面浮层展示的当前操作摘要

        private ControlState(boolean active, String status) {
            this.active = active;
            this.status = status;
        }
    }

    @Getter
    private static class MirrorSubscription {

        private final int maxWidth; // 镜像截图最大宽度
        private final int quality; // 镜像截图 JPEG 画质
        private final boolean capture; // 是否推送截图帧

        private MirrorSubscription(int maxWidth, int quality, boolean capture) {
            this.maxWidth = maxWidth;
            this.quality = quality;
            this.capture = capture;
        }
    }
}
