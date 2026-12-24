package com.pilot.core.approval;

import com.pilot.core.approval.GuardianApprovalReviewer.Decision;
import com.pilot.core.approval.GuardianApprovalReviewer.ReviewOutcome;
import com.pilot.core.approval.GuardianApprovalReviewer.ReviewRequest;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Guardian 审批装饰器：在人工审批前接入只读 {@link GuardianApprovalReviewer}，按 Fail-Closed 策略放行、拦截或升级
 */
@Slf4j
public class GuardianApprovalBroker implements ApprovalBroker {

    private final ApprovalBroker delegate; // 底层人工审批注册表（已按需绑定 sessionId）
    private final GuardianApprovalReviewer reviewer; // 只读安全审查器
    private final Options options; // 会话上下文与审计配置
    private final ConcurrentMap<String, String> guardianDenialReasons = new ConcurrentHashMap<>(); // callId -> Guardian 拦截理由

    /**
     * 待审查工具调用参数快照
     */
    @Getter
    private static class PendingCall {
        private final String callId; // 工具调用 ID
        private final String toolName; // 工具名
        private final String argsSummary; // 参数摘要文本
        private final Map<String, Object> args; // 原始结构化参数

        PendingCall(String callId, String toolName, String argsSummary, Map<String, Object> args) {
            this.callId = callId;
            this.toolName = toolName;
            this.argsSummary = argsSummary;
            this.args = args;
        }
    }

    /**
     * 可选会话、上下文与审计配置
     */
    public record Options(
            String sessionId,
            Function<String, List<String>> contextProvider,
            Consumer<GuardianAuditEvent> auditListener,
            Clock clock) {

        // 没传的回调和时钟都给安全空实现，避免后续判空满天飞
        public Options {
            sessionId = Copies.trimmed(sessionId);
            contextProvider = contextProvider == null ? ignored -> List.of() : contextProvider;
            auditListener = auditListener == null ? ignored -> {
            } : auditListener;
            clock = clock == null ? Clock.systemUTC() : clock;
        }
    }

    /**
     * 组装 Guardian 审查代理；如果指定了 sessionId，顺手把底层审批注册表绑定到该会话
     */
    public GuardianApprovalBroker(ApprovalBroker delegate, GuardianApprovalReviewer reviewer, Options options) {
        Checks.isNotNull(delegate, "delegate 不能为空");
        this.reviewer = Checks.isNotNull(reviewer, "reviewer 不能为空");
        this.options = options == null ? new Options("", null, null, null) : options;
        this.delegate = this.options.sessionId().isEmpty()
                ? delegate
                : ApprovalBroker.forSession(delegate, this.options.sessionId());
    }

    /**
     * 注册待审批调用并先经 Guardian 审查：放行返回 true，拦截写入理由返回 false，其余升级人工审批
     */
    @Override
    public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                                               Map<String, Object> args) {
        long startedAtNanos = System.nanoTime();
        PendingCall call = new PendingCall(callId, toolName, argsSummary, args);
        Map<String, Object> safeArgs = args == null ? Map.of() : args;

        // 1. 收集脱敏前父会话步骤并触发只读 Guardian 审查
        ReviewRequest request = new ReviewRequest(toolName, argsSummary, safeArgs, safeRecentSteps(),
                Boolean.TRUE.equals(safeArgs.get("hardBlocked")));
        ReviewOutcome outcome = reviewer.review(request);
        long elapsedMillis = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);

        // 2. 记录审计事件并按裁决放行、拦截或透传人工队列
        emitAudit(new GuardianAuditEvent(options.sessionId(), callId, toolName, outcome.decision(),
                outcome.riskScore(), outcome.reason(), elapsedMillis, options.clock().instant()));
        return applyOutcome(call, outcome);
    }

    /**
     * 按 Guardian 的裁决落地：放行直接返回 true，拦截记下理由后返回 false，拿不准就转给人工审批
     */
    private CompletableFuture<Boolean> applyOutcome(PendingCall call, ReviewOutcome outcome) {
        return switch (outcome.decision()) {
            case ALLOW -> CompletableFuture.completedFuture(true);
            case DENY -> {
                if (call.getCallId() != null && !call.getCallId().isBlank()) {
                    guardianDenialReasons.put(call.getCallId(),
                            "[Guardian 拦截] 风险分 " + outcome.riskScore() + "：" + outcome.reason());
                }
                yield CompletableFuture.completedFuture(false);
            }
            case ESCALATE_TO_USER ->
                    delegate.register(call.getCallId(), call.getToolName(), call.getArgsSummary(), call.getArgs());
        };
    }

    /**
     * 兜底拿最近几步父会话上下文；就算取上下文抛异常也不能影响主流程，直接退化成空列表
     */
    private List<String> safeRecentSteps() {
        try {
            List<String> steps = options.contextProvider().apply(options.sessionId());
            return steps == null ? List.of() : steps;
        } catch (RuntimeException contextError) {
            log.warn("Failed to collect parent context for Guardian review (sessionId={}): {}",
                    options.sessionId(), contextError.getMessage(), contextError);
            return List.of();
        }
    }

    /**
     * 打印审计日志并通知外部监听器；监听回调出错只打告警，绝不把审批主流程带崩
     */
    private void emitAudit(GuardianAuditEvent event) {
        // 放行走 info，拦截或升级人工走 warn，方便线上快速筛出高风险记录
        if (event.decision() == Decision.ALLOW) {
            log.info("[GuardianAudit] decision=ALLOW riskScore={} tool={} callId={} sessionId={} elapsedMs={} reason={}",
                    event.riskScore(), event.toolName(), event.callId(), event.sessionId(), event.elapsedMillis(),
                    event.reason());
        } else {
            log.warn("[GuardianAudit] decision={} riskScore={} tool={} callId={} sessionId={} elapsedMs={} reason={}",
                    event.decision(), event.riskScore(), event.toolName(), event.callId(), event.sessionId(),
                    event.elapsedMillis(), event.reason());
        }

        // 回调外部监听器（如入库或推前端），吞掉异常防止卡死审批返回
        try {
            options.auditListener().accept(event);
        } catch (RuntimeException listenerError) {
            log.warn("Guardian audit listener failed for callId={}: {}", event.callId(), listenerError.getMessage(),
                    listenerError);
        }
    }

    @Override
    public boolean resolve(String callId, boolean approved) {
        return delegate.resolve(callId, approved);
    }

    @Override
    public boolean resolve(String callId, boolean approved, String reason) {
        return delegate.resolve(callId, approved, reason);
    }

    /**
     * 优先返回 Guardian 拦截理由，否则委托底层人工拒绝理由
     */
    @Override
    public String takeRejectionReason(String callId) {
        if (callId == null || callId.isBlank()) return delegate.takeRejectionReason(callId);
        String guardianReason = guardianDenialReasons.remove(callId);
        return guardianReason != null ? guardianReason : delegate.takeRejectionReason(callId);
    }

    @Override
    public List<PendingApproval> pending() {
        return delegate.pending();
    }

    @Override
    public Optional<PendingApproval> find(String callId) {
        return delegate.find(callId);
    }
}
