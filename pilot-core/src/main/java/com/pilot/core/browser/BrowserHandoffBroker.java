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

    private final Clock clock; // 计算过期时间用的时钟（测试可注入假时钟）
    private final ConcurrentMap<String, Entry> waiting = new ConcurrentHashMap<>(); // 按 browserSessionId 索引当前挂起的接管请求
    private final ListenerList<Consumer<PendingHandoffEvent>> listeners = new ListenerList<>(); // 接管生命周期事件订阅者（前端推送用）
    private volatile Predicate<String> interactiveSessionCheck; // 检测对话是否连着活跃前端面板

    public BrowserHandoffBroker() {
        this(Clock.systemUTC());
    }

    public BrowserHandoffBroker(Clock clock) {
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    // 登记一条待人工接管请求并返回等待 Future；同浏览器会话若已有旧请求会被新请求顶掉并取消
    public CompletableFuture<Resolution> request(PendingHandoff handoff, Duration timeout) {
        Checks.isTrue(handoff != null && !handoff.browserSessionId().isBlank(), "browserSessionId 不能为空");

        // 补齐发起时间与过期截止时刻，规范化接管描述对象
        String key = handoff.browserSessionId();
        Instant requestedAt = handoff.requestedAt() != null ? handoff.requestedAt() : clock.instant();
        Instant expiresAt = handoff.expiresAt();
        if (expiresAt == null && timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            expiresAt = requestedAt.plus(timeout);
        }
        PendingHandoff normalized = new PendingHandoff(handoff.handoffId(), handoff.sessionId(), key, handoff.agentId(),
                handoff.kind(), handoff.reason(), handoff.url(), requestedAt, expiresAt);

        // 新请求顶替旧请求。即便外面直接取消了等待，也得清理记录并通知面板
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

    // 用户点击“我已完成，交回智能体”时唤醒对应挂起调用
    public boolean resume(String sessionOrBrowserSessionId, String note) {
        return resolve(sessionOrBrowserSessionId, true, note);
    }

    // 用户取消接管或前端中止时，以未完成状态唤醒挂起调用
    public boolean cancel(String sessionOrBrowserSessionId, String reason) {
        return resolve(sessionOrBrowserSessionId, false, reason);
    }

    // 取消指定对话会话名下的全部挂起接管请求（如对话被用户停止或关闭时统一清场）
    public int cancelBySession(String sessionId, String reason) {
        String key = Copies.trimmed(sessionId);
        if (key.isEmpty()) return 0;

        // 对快照逐条原子摘除，防止并发 resume/cancel 时重复广播事件
        int cancelled = 0;
        for (Entry entry : List.copyOf(waiting.values())) {
            PendingHandoff handoff = entry.getHandoff();
            if (!key.equals(handoff.sessionId()) && !key.equals(handoff.browserSessionId())) continue;
            if (!waiting.remove(handoff.browserSessionId(), entry)) continue;
            String text = Copies.trimmed(reason);
            entry.getFuture().complete(new Resolution(false, text));
            notifyListeners(new PendingHandoffEvent(EventKind.CANCELLED, handoff, text));
            cancelled++;
        }
        return cancelled;
    }

    // 列出当前挂起的接管请求（按发起时间升序；sessionId 为空时返回全局列表）
    public List<PendingHandoff> pending(String sessionId) {
        String filter = Copies.trimmed(sessionId);
        return waiting.values().stream()
                .map(Entry::getHandoff)
                .filter(item -> filter.isEmpty() || filter.equals(item.sessionId())
                        || filter.equals(item.browserSessionId()))
                .sorted(Comparator.comparing(PendingHandoff::requestedAt))
                .toList();
    }

    // 按精确浏览器会话 ID 查询是否正在等待人工接管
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

    // 统一完成一条挂起接管：优先按 browserSessionId 精准命中，找不到再挑同一对话下最早那条
    private boolean resolve(String sessionOrBrowserSessionId, boolean completed, String note) {
        String target = Copies.trimmed(sessionOrBrowserSessionId);
        if (target.isEmpty()) {
            return false;
        }

        // 先查直接键（browserSessionId），未命中则回退按对话 sessionId 找最早发起的等待项
        Entry entry = waiting.get(target);
        if (entry == null) {
            entry = waiting.values().stream()
                    .filter(item -> target.equals(item.getHandoff().sessionId()))
                    .min(Comparator.comparing(item -> item.getHandoff().requestedAt()))
                    .orElse(null);
        }

        // 用原子 remove(k, v) 抢到所有权后再完成 Future 并广播事件，保证只通知一次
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
