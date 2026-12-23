package com.pilot.core.browser;

import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 浏览器接管等待协议：当智能体遇到登录、MFA、验证码或支付门控时挂起并等待用户完成，
 * 用户在界面点击「我已完成，交回智能体」或取消后立即唤醒对应的阻塞调用
 */
public class BrowserHandoffBroker {

    public enum EventKind {
        REQUESTED, RESUMED, CANCELLED
    }

    public record PendingHandoff(String handoffId, String sessionId, String browserSessionId, String agentId,
            String kind, String reason, String url, Instant requestedAt, Instant expiresAt) {
        public PendingHandoff {
            handoffId = Copies.trimmed(handoffId);
            sessionId = Copies.trimmed(sessionId);
            browserSessionId = Copies.trimmed(browserSessionId);
            agentId = Copies.trimmed(agentId);
            kind = Copies.trimmedOr(kind, "manual");
            reason = Copies.trimmed(reason);
            url = Copies.trimmed(url);
            requestedAt = requestedAt == null ? Instant.now() : requestedAt;
        }
    }

    public record Resolution(boolean completed, String note) {
        public Resolution {
            note = Copies.trimmed(note);
        }
    }

    public record PendingHandoffEvent(EventKind eventKind, PendingHandoff handoff, String note) {
    }

    private final Clock clock;
    private final ConcurrentMap<String, Entry> waiting = new ConcurrentHashMap<>();
    private final ListenerList<Consumer<PendingHandoffEvent>> listeners = new ListenerList<>();
    private volatile Predicate<String> interactiveSessionCheck;

    public BrowserHandoffBroker() {
        this(Clock.systemUTC());
    }

    public BrowserHandoffBroker(Clock clock) {
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    public CompletableFuture<Resolution> request(PendingHandoff handoff, Duration timeout) {
        Checks.isTrue(handoff != null && !handoff.browserSessionId().isBlank(), "browserSessionId 不能为空");
        String key = handoff.browserSessionId();
        Instant requestedAt = handoff.requestedAt() != null ? handoff.requestedAt() : clock.instant();
        Instant expiresAt = handoff.expiresAt();
        if (expiresAt == null && timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            expiresAt = requestedAt.plus(timeout);
        }
        PendingHandoff normalized = new PendingHandoff(handoff.handoffId(), handoff.sessionId(), key, handoff.agentId(),
                handoff.kind(), handoff.reason(), handoff.url(), requestedAt, expiresAt);
        CompletableFuture<Resolution> future = new CompletableFuture<>();
        Entry entry = new Entry(normalized, future);
        Entry previous = waiting.put(key, entry);
        if (previous != null) {
            previous.getFuture().complete(new Resolution(false, "被新的接管请求替代"));
        }
        future.whenComplete((ignored, error) -> {
            if (waiting.remove(key, entry)) {
                notifyListeners(new PendingHandoffEvent(EventKind.CANCELLED, normalized, ""));
            }
        });
        notifyListeners(new PendingHandoffEvent(EventKind.REQUESTED, normalized, ""));
        return future;
    }

    public boolean resume(String sessionOrBrowserSessionId, String note) {
        return resolve(sessionOrBrowserSessionId, true, note);
    }

    public boolean cancel(String sessionOrBrowserSessionId, String reason) {
        return resolve(sessionOrBrowserSessionId, false, reason);
    }

    public int cancelBySession(String sessionId, String reason) {
        String key = Copies.trimmed(sessionId);
        if (key.isEmpty()) {
            return 0;
        }
        int cancelled = 0;
        for (Entry entry : List.copyOf(waiting.values())) {
            PendingHandoff handoff = entry.getHandoff();
            if (key.equals(handoff.sessionId()) || key.equals(handoff.browserSessionId())) {
                if (waiting.remove(handoff.browserSessionId(), entry)) {
                    String text = Copies.trimmed(reason);
                    entry.getFuture().complete(new Resolution(false, text));
                    notifyListeners(new PendingHandoffEvent(EventKind.CANCELLED, handoff, text));
                    cancelled++;
                }
            }
        }
        return cancelled;
    }

    public List<PendingHandoff> pending(String sessionId) {
        String filter = Copies.trimmed(sessionId);
        return waiting.values().stream()
                .map(Entry::getHandoff)
                .filter(item -> filter.isEmpty() || filter.equals(item.sessionId())
                        || filter.equals(item.browserSessionId()))
                .sorted(Comparator.comparing(PendingHandoff::requestedAt))
                .toList();
    }

    public Optional<PendingHandoff> pendingForBrowser(String browserSessionId) {
        String key = Copies.trimmed(browserSessionId);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        Entry entry = waiting.get(key);
        return entry == null ? Optional.empty() : Optional.of(entry.getHandoff());
    }

    public void addListener(Consumer<PendingHandoffEvent> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<PendingHandoffEvent> listener) {
        listeners.remove(listener);
    }

    /**
     * 注册交互面板在线检测：无人值守/无前端连接时避免工具无限挂起等待人工接管
     */
    public void setInteractiveSessionCheck(Predicate<String> check) {
        this.interactiveSessionCheck = check;
    }

    /**
     * 当前会话是否连接了可响应人工接管的交互客户端；未注册检测器时默认视为在线
     */
    public boolean hasInteractiveClient(String sessionId) {
        Predicate<String> check = this.interactiveSessionCheck;
        if (check == null) {
            return true;
        }
        String key = Copies.trimmed(sessionId);
        return !key.isEmpty() && check.test(key);
    }

    private boolean resolve(String sessionOrBrowserSessionId, boolean completed, String note) {
        String target = Copies.trimmed(sessionOrBrowserSessionId);
        if (target.isEmpty()) {
            return false;
        }
        Entry entry = waiting.get(target);
        if (entry == null) {
            entry = waiting.values().stream()
                    .filter(item -> target.equals(item.getHandoff().sessionId()))
                    .min(Comparator.comparing(item -> item.getHandoff().requestedAt()))
                    .orElse(null);
        }
        if (entry == null || !waiting.remove(entry.getHandoff().browserSessionId(), entry)) {
            return false;
        }
        String text = Copies.trimmed(note);
        boolean done = entry.getFuture().complete(new Resolution(completed, text));
        notifyListeners(new PendingHandoffEvent(completed ? EventKind.RESUMED : EventKind.CANCELLED, entry.getHandoff(),
                text));
        return done;
    }

    private void notifyListeners(PendingHandoffEvent event) {
        listeners.broadcast(listener -> listener.accept(event));
    }

    @Getter
    private static class Entry {
        private final PendingHandoff handoff;
        private final CompletableFuture<Resolution> future;

        Entry(PendingHandoff handoff, CompletableFuture<Resolution> future) {
            this.handoff = handoff;
            this.future = future;
        }
    }
}
