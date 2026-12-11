package com.pilot.core.approval;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

import com.pilot.core.message.ToolNames;
import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;

/**
 * 内存版审批注册表：callId → Future。
 * 超时通过 {@link CompletableFuture#completeOnTimeout} 实现，不需要轮询线程。
 */
public final class InMemoryApprovalBroker implements ApprovalBroker {
    private static final int MAX_REASON_LENGTH = 500;
    private static final int MAX_PLAN_REASON_LENGTH = 4_000;
    private static final Duration MIN_PLAN_APPROVAL_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration SHORT_TEST_TIMEOUT_THRESHOLD = Duration.ofSeconds(10);

    private final Duration timeout;
    private final Clock clock;
    private final ConcurrentMap<String, Entry> pending = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> rejectionReasons = new ConcurrentHashMap<>();
    private final ListenerList<Runnable> listeners = new ListenerList<>();

    public InMemoryApprovalBroker(Duration timeout) {
        this(timeout, Clock.systemUTC());
    }

    public InMemoryApprovalBroker(Duration timeout, Clock clock) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        Checks.isTrue(!timeout.isNegative() && !timeout.isZero(),
            () -> new IllegalArgumentException("timeout must be positive"));
        this.timeout = timeout;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
        Map<String, Object> args) {
        return register("", callId, toolName, argsSummary, args);
    }

    @Override
    public CompletableFuture<Boolean> register(String sessionId, String callId, String toolName, String argsSummary,
        Map<String, Object> args) {
        Checks.isNotBlank(callId, () -> new IllegalArgumentException("callId must not be blank"));
        Duration effectiveTimeout = effectiveTimeout(toolName);
        Instant requestedAt = clock.instant();
        Instant expiresAt = requestedAt.plus(effectiveTimeout);
        CompletableFuture<Boolean> future = new CompletableFuture<Boolean>();
        Entry entry = new Entry(
            new PendingApproval(callId, toolName, argsSummary, args, requestedAt, sessionId, expiresAt), future);
        Entry existing = pending.putIfAbsent(callId, entry);
        Checks.isTrue(existing == null, () -> new IllegalStateException("approval already pending: " + callId));
        future.completeOnTimeout(false, effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .whenComplete((approved, error) -> {
                if (pending.remove(callId, entry)) {
                    rejectionReasons.remove(callId);
                    notifyListeners();
                }
            });
        notifyListeners();
        return future;
    }

    private Duration effectiveTimeout(String toolName) {
        boolean isPlanApproval = ToolNames.REQUEST_PLAN_APPROVAL.equals(toolName);
        if (isPlanApproval && timeout.compareTo(SHORT_TEST_TIMEOUT_THRESHOLD) >= 0
            && timeout.compareTo(MIN_PLAN_APPROVAL_TIMEOUT) < 0) {
            return MIN_PLAN_APPROVAL_TIMEOUT;
        }
        return timeout;
    }

    @Override
    public boolean resolve(String callId, boolean approved) {
        return resolve(callId, approved, "");
    }

    @Override
    public boolean resolve(String callId, boolean approved, String reason) {
        if (callId == null || callId.isBlank()) {
            return false;
        }
        Entry entry = pending.remove(callId);
        if (entry == null) {
            return false;
        }
        int maxLen = ToolNames.REQUEST_PLAN_APPROVAL.equals(entry.approval().toolName()) ? MAX_PLAN_REASON_LENGTH
            : MAX_REASON_LENGTH;
        String cleanReason = cleanReason(reason, maxLen);
        if (!approved && !cleanReason.isEmpty()) {
            // 先写入理由再唤醒阻塞线程，保证 takeRejectionReason 读到完整内容
            rejectionReasons.put(callId, cleanReason);
        }
        boolean resolved = entry.future().complete(approved);
        if (!resolved) {
            rejectionReasons.remove(callId);
        }
        notifyListeners();
        return resolved;
    }

    @Override
    public String takeRejectionReason(String callId) {
        if (callId == null || callId.isBlank()) {
            return "";
        }
        String reason = rejectionReasons.remove(callId);
        return reason == null ? "" : reason;
    }

    private static String cleanReason(String reason, int maxLength) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        String trimmed = reason.strip();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }

    @Override
    public List<PendingApproval> pending() {
        return pending.values().stream().map(Entry::approval).sorted(Comparator.comparing(PendingApproval::requestedAt))
            .toList();
    }

    public Duration timeout() {
        return timeout;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        listeners.broadcast(Runnable::run);
    }

    private record Entry(PendingApproval approval, CompletableFuture<Boolean> future) {
    }

    /** 测试用：当前时间基准，便于断言请求时间。 */
    Instant now() {
        return clock.instant();
    }
}
