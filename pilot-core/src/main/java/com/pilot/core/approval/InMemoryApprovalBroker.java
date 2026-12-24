package com.pilot.core.approval;

import com.pilot.core.message.ToolNames;
import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * 内存版审批注册表（callId -> Future），通过 {@link CompletableFuture#completeOnTimeout} 自动超时而无需轮询线程
 */
public class InMemoryApprovalBroker implements ApprovalBroker {

    private static final int MAX_REASON_LENGTH = 500; // 普通审批拒绝理由最大字符数
    private static final int MAX_PLAN_REASON_LENGTH = 4_000; // 计划审批拒绝/修改意见最大字符数
    private static final Duration MIN_PLAN_APPROVAL_TIMEOUT = Duration.ofMinutes(30); // 计划审批最短等待时长
    private static final Duration SHORT_TEST_TIMEOUT_THRESHOLD = Duration.ofSeconds(10); // 低于此值视为测试短超时，不放大

    private final Duration timeout; // 默认审批等待超时
    private final Clock clock; // 时间源（便于单测固定时间）
    private final ConcurrentMap<String, Entry> pending = new ConcurrentHashMap<>(); // callId -> 等待中的审批项
    private final ConcurrentMap<String, String> rejectionReasons = new ConcurrentHashMap<>(); // callId -> 一次性拒绝理由
    private final ListenerList<Runnable> listeners = new ListenerList<>(); // 队列变更监听器

    /**
     * 单个待审批条目与挂起 Future 绑定
     */
    @Getter
    private static class Entry {
        private final PendingApproval approval; // 待审批展示信息
        private final CompletableFuture<Boolean> future; // 阻塞等待结果的 Future

        Entry(PendingApproval approval, CompletableFuture<Boolean> future) {
            this.approval = approval;
            this.future = future;
        }
    }

    public InMemoryApprovalBroker(Duration timeout) {
        this(timeout, Clock.systemUTC());
    }

    /**
     * 构造审批注册表并校验默认超时必须为正数
     */
    public InMemoryApprovalBroker(Duration timeout, Clock clock) {
        Checks.isNotNull(timeout, "timeout 不能为空");
        Checks.isTrue(!timeout.isNegative() && !timeout.isZero(), "timeout 必须为正数");
        this.timeout = timeout;
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    @Override
    public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                                               Map<String, Object> args) {
        return register("", callId, toolName, argsSummary, args);
    }

    /**
     * 登记一条挂起中的审批请求并挂上自动超时拒绝，避免人不在时 Agent 线程无限期卡死
     */
    @Override
    public CompletableFuture<Boolean> register(String sessionId, String callId, String toolName, String argsSummary,
                                               Map<String, Object> args) {
        Checks.isNotBlank(callId, "callId 不能为空");

        // 1. 登记待审批项并阻止重复 callId 覆盖
        Duration effectiveTimeout = effectiveTimeout(toolName);
        Instant requestedAt = clock.instant();
        Instant expiresAt = requestedAt.plus(effectiveTimeout);
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        Entry entry = new Entry(
                new PendingApproval(callId, toolName, argsSummary, args, requestedAt, sessionId, expiresAt), future);
        Entry existing = pending.putIfAbsent(callId, entry);
        Checks.isTrue(existing == null, () -> new IllegalStateException("审批已处于等待状态：" + callId));

        // 2. 挂载超时自动拒绝与完成清理回调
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

    /**
     * 计划审批需要人慢慢看方案，至少给 30 分钟；但如果全局超时本身很短（单测场景）就别强行拉长
     */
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

    /**
     * 落地用户审批决定并唤醒等待中的 Agent 线程；如果审批已超时或不存在则返回 false
     */
    @Override
    public boolean resolve(String callId, boolean approved, String reason) {
        if (callId == null || callId.isBlank()) {
            return false;
        }
        Entry entry = pending.remove(callId);
        if (entry == null) {
            return false;
        }

        // 计划审批允许写更长的修改意见，普通工具拒绝理由做短截断防撑爆上下文
        int maxLen = ToolNames.REQUEST_PLAN_APPROVAL.equals(entry.getApproval().toolName())
                ? MAX_PLAN_REASON_LENGTH
                : MAX_REASON_LENGTH;
        String cleanReason = cleanReason(reason, maxLen);
        if (!approved && !cleanReason.isEmpty()) {
            // 先写入理由再唤醒阻塞线程，保证 takeRejectionReason 读到完整内容
            rejectionReasons.put(callId, cleanReason);
        }

        // 如果唤醒失败（刚好被超时抢先完成），顺手把刚塞进去的拒绝理由清掉防止泄漏
        boolean resolved = entry.getFuture().complete(approved);
        if (!resolved) {
            rejectionReasons.remove(callId);
        }
        notifyListeners();
        return resolved;
    }

    /**
     * 取出并删除指定调用的拒绝理由，保证只读一次不残留
     */
    @Override
    public String takeRejectionReason(String callId) {
        if (callId == null || callId.isBlank()) {
            return "";
        }
        String reason = rejectionReasons.remove(callId);
        return reason == null ? "" : reason;
    }

    /**
     * 去空白并按上限截断拒绝理由，避免超长用户输入撑爆模型提示词
     */
    private static String cleanReason(String reason, int maxLength) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        String trimmed = reason.strip();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }

    /**
     * 按发起时间从早到晚列出当前所有等审批的请求
     */
    @Override
    public List<PendingApproval> pending() {
        return pending.values().stream()
                .map(Entry::getApproval)
                .sorted(Comparator.comparing(PendingApproval::requestedAt))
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

    /**
     * 测试用时间基准，便于断言请求时间
     */
    Instant now() {
        return clock.instant();
    }
}
