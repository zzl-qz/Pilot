// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.approval;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Guardian 审批装饰器：在人工审批前接入只读 {@link GuardianApprovalReviewer}，按 Fail-Closed 策略放行、拦截或升级。
 *
 * <p>示例：{@code ApprovalBroker broker = new GuardianApprovalBroker(delegate, reviewer, "s1", s -> List.of());}
 */
public final class GuardianApprovalBroker implements ApprovalBroker {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardianApprovalBroker.class);

    private record PendingCall(String callId, String toolName, String argsSummary, Map<String, Object> args) {
    }

    /** 可选会话、上下文与审计配置，避免长参数列表。 */
    public record Options(String sessionId, Function<String, List<String>> contextProvider,
        Consumer<GuardianAuditEvent> auditListener, Clock clock) {
        public Options {
            sessionId = sessionId == null ? "" : sessionId.strip();
            contextProvider = contextProvider == null ? ignored -> List.of() : contextProvider;
            auditListener = auditListener == null ? ignored -> {
            } : auditListener;
            clock = clock == null ? Clock.systemUTC() : clock;
        }
    }

    private final ApprovalBroker delegate;
    private final GuardianApprovalReviewer reviewer;
    private final Options options;
    private final ConcurrentMap<String, String> guardianDenialReasons = new ConcurrentHashMap<>();

    /**
     * 创建绑定会话与审计选项的 Guardian 审批代理。
     * 示例：{@code new GuardianApprovalBroker(base, reviewer, new Options("s1", ctx, audit, null));}
     */
    public GuardianApprovalBroker(ApprovalBroker delegate, GuardianApprovalReviewer reviewer, Options options) {
        Objects.requireNonNull(delegate, "delegate must not be null");
        this.reviewer = Objects.requireNonNull(reviewer, "reviewer must not be null");
        this.options = options == null ? new Options("", null, null, null) : options;
        this.delegate = this.options.sessionId().isEmpty() ? delegate
            : ApprovalBroker.forSession(delegate, this.options.sessionId());
    }

    /**
     * 注册待审批调用并先经 Guardian 审查：放行返回 true，拦截写入理由返回 false，其余升级人工审批。
     * 示例：{@code broker.register("c1", "run_command", "git status", Map.of());}
     */
    @Override
    public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
        Map<String, Object> args) {
        long startedAtNanos = System.nanoTime();
        PendingCall call = new PendingCall(callId, toolName, argsSummary, args);
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        GuardianApprovalReviewer.ReviewRequest request = new GuardianApprovalReviewer.ReviewRequest(toolName,
            argsSummary, safeArgs, safeRecentSteps(), Boolean.TRUE.equals(safeArgs.get("hardBlocked")));
        GuardianApprovalReviewer.ReviewOutcome outcome = reviewer.review(request);
        long elapsedMillis = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        emitAudit(new GuardianAuditEvent(options.sessionId(), callId, toolName, outcome.decision(), outcome.riskScore(),
            outcome.reason(), elapsedMillis, options.clock().instant()));
        return applyOutcome(call, outcome);
    }

    private CompletableFuture<Boolean> applyOutcome(PendingCall call, GuardianApprovalReviewer.ReviewOutcome outcome) {
        return switch (outcome.decision()) {
            case ALLOW -> CompletableFuture.completedFuture(true);
            case DENY -> {
                if (call.callId() != null && !call.callId().isBlank()) {
                    guardianDenialReasons.put(call.callId(),
                        "[Guardian 拦截] 风险分 " + outcome.riskScore() + "：" + outcome.reason());
                }
                yield CompletableFuture.completedFuture(false);
            }
            case ESCALATE_TO_USER ->
                delegate.register(call.callId(), call.toolName(), call.argsSummary(), call.args());
        };
    }

    private List<String> safeRecentSteps() {
        try {
            List<String> steps = options.contextProvider().apply(options.sessionId());
            return steps == null ? List.of() : steps;
        } catch (RuntimeException contextError) {
            LOGGER.warn("Failed to collect parent context for Guardian review (sessionId={}): {}", options.sessionId(),
                contextError.getMessage(), contextError);
            return List.of();
        }
    }

    private void emitAudit(GuardianAuditEvent event) {
        if (event.decision() == GuardianApprovalReviewer.Decision.ALLOW) {
            LOGGER.info(
                "[GuardianAudit] decision=ALLOW riskScore={} tool={} callId={} sessionId={} elapsedMs={} reason={}",
                event.riskScore(), event.toolName(), event.callId(), event.sessionId(), event.elapsedMillis(),
                event.reason());
        } else {
            LOGGER.warn(
                "[GuardianAudit] decision={} riskScore={} tool={} callId={} sessionId={} elapsedMs={} reason={}",
                event.decision(), event.riskScore(), event.toolName(), event.callId(), event.sessionId(),
                event.elapsedMillis(), event.reason());
        }
        try {
            options.auditListener().accept(event);
        } catch (RuntimeException listenerError) {
            LOGGER.warn("Guardian audit listener failed for callId={}: {}", event.callId(), listenerError.getMessage(),
                listenerError);
        }
    }

    /** 委托底层人工审批表完成审批决策。示例：{@code broker.resolve("c1", true);} */
    @Override
    public boolean resolve(String callId, boolean approved) {
        return delegate.resolve(callId, approved);
    }

    /** 委托底层人工审批表完成带理由的审批决策。示例：{@code broker.resolve("c1", false, "取消执行");} */
    @Override
    public boolean resolve(String callId, boolean approved, String reason) {
        return delegate.resolve(callId, approved, reason);
    }

    /** 优先返回 Guardian 拦截理由，否则委托底层人工拒绝理由。示例：{@code String reason = broker.takeRejectionReason("c1");} */
    @Override
    public String takeRejectionReason(String callId) {
        if (callId != null && !callId.isBlank()) {
            String guardianReason = guardianDenialReasons.remove(callId);
            if (guardianReason != null) {
                return guardianReason;
            }
        }
        return delegate.takeRejectionReason(callId);
    }

    /** 委托查询当前等待人工审批的列表。示例：{@code List<PendingApproval> list = broker.pending();} */
    @Override
    public List<PendingApproval> pending() {
        return delegate.pending();
    }

    /** 委托查找指定 callId 的待人工审批项。示例：{@code Optional<PendingApproval> item = broker.find("c1");} */
    @Override
    public Optional<PendingApproval> find(String callId) {
        return delegate.find(callId);
    }
}
