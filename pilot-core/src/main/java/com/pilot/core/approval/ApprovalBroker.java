package com.pilot.core.approval;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 审批挂起与恢复注册表：Agent 线程在 {@link #register} 返回的 Future 上阻塞，
 * 外部审批入口通过 {@link #resolve} 唤醒，超时由具体实现负责以 {@code false} 结束
 */
public interface ApprovalBroker {

    /**
     * 注册一次待审批调用；返回的 Future 在批准时为 true，拒绝或超时为 false，
     * 同一个 callId 只能注册一次以避免批准落到错误调用上
     */
    CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary, Map<String, Object> args);

    default CompletableFuture<Boolean> register(String sessionId, String callId, String toolName, String argsSummary,
                                                Map<String, Object> args) {
        return register(callId, toolName, argsSummary, args);
    }

    /**
     * 完成指定 callId 的审批决策，返回是否成功唤醒了一个等待中的审批
     */
    default boolean resolve(String callId, boolean approved) {
        return false;
    }

    /**
     * 带用户说明的审批决策，拒绝时附带原因供前端回放与模型调整方案
     */
    default boolean resolve(String callId, boolean approved, String reason) {
        return resolve(callId, approved);
    }

    /**
     * 取出并清理用户拒绝时填写的理由（一次性读取，避免残留）
     */
    default String takeRejectionReason(String callId) {
        return "";
    }

    default List<PendingApproval> pending() {
        return List.of();
    }

    /**
     * 查找指定 callId 的待审批项，供审批入口在放行前读取结构化绑定信息（如目标域名）
     */
    default Optional<PendingApproval> find(String callId) {
        if (callId == null || callId.isBlank()) {
            return Optional.empty();
        }
        return pending().stream().filter(item -> callId.equals(item.callId())).findFirst();
    }

    /**
     * 给审批注册表套一层默认 sessionId，省得调用方每次 register 都要手动传会话号
     */
    static ApprovalBroker forSession(ApprovalBroker delegate, String sessionId) {
        Checks.isNotNull(delegate, "delegate 不能为空");
        String cleanSessionId = Copies.trimmed(sessionId);
        if (cleanSessionId.isEmpty()) {
            return delegate;
        }

        // 只在注册时补上默认 sessionId，其余查询和审批操作原样透传给底层实现
        return new ApprovalBroker() {
            @Override
            public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                                                       Map<String, Object> args) {
                return delegate.register(cleanSessionId, callId, toolName, argsSummary, args);
            }

            @Override
            public CompletableFuture<Boolean> register(String explicitSessionId, String callId, String toolName,
                                                       String argsSummary, Map<String, Object> args) {
                // 调用方如果已经显式传了 sessionId 就以它为准，没传才补默认的
                String owner = Copies.firstNonBlank(explicitSessionId, cleanSessionId);
                return delegate.register(owner, callId, toolName, argsSummary, args);
            }

            @Override
            public boolean resolve(String callId, boolean approved) {
                return delegate.resolve(callId, approved);
            }

            @Override
            public boolean resolve(String callId, boolean approved, String reason) {
                return delegate.resolve(callId, approved, reason);
            }

            @Override
            public String takeRejectionReason(String callId) {
                return delegate.takeRejectionReason(callId);
            }

            @Override
            public List<PendingApproval> pending() {
                return delegate.pending();
            }

            @Override
            public Optional<PendingApproval> find(String callId) {
                return delegate.find(callId);
            }
        };
    }

    /**
     * 无审批能力的默认实现：任何需要审批的调用直接视为拒绝
     */
    static ApprovalBroker denyAll() {
        return (callId, toolName, argsSummary, args) -> CompletableFuture.completedFuture(false);
    }
}
