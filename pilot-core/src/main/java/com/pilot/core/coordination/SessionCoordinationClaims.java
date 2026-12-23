package com.pilot.core.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;

/**
 * 文件与目录路径占用管理：负责互斥申请、原地续租、冲突预检与单条/按会话批量释放
 */
class SessionCoordinationClaims {

    private final SessionCoordinationState state; // 共享协调状态容器

    SessionCoordinationClaims(SessionCoordinationState state) {
        this.state = Checks.isNotNull(state, "state 不能为空");
    }

    /**
     * 申请或续租路径占用；调用方已持有互斥锁且完成过期条目清理
     */
    CoordinationClaim acquire(String callerSessionId, String path, CoordinationClaimKind kind, Duration ttl,
        boolean renewExisting, List<WorkspaceEventDraft> out) {
        Session caller = state.requireSession(callerSessionId);
        ProjectCoordinationScope scope = state.resolveScope(caller);
        String canonicalPath = state.canonicalPath(path);
        Checks.isTrue(scope.includes(state.toPath(canonicalPath)),
            () -> new CoordinationRefusedException(CoordinationRefusedException.OUT_OF_SCOPE, null, canonicalPath,
                "路径不在你的协调范围内：" + canonicalPath));

        CoordinationClaimKind claimKind = kind == null ? CoordinationClaimKind.FILE : kind;
        Instant now = state.now();
        Instant expiresAt = now.plus(ttl == null ? state.getClaimTtl() : ttl);
        CoordinationClaim candidate = new CoordinationClaim(SessionCoordinationState.newId(), caller.projectId(),
            caller.id(), canonicalPath, claimKind, now, expiresAt);

        // 判定是否与其他会话的现有占用发生路径重叠
        List<CoordinationClaim> claims = state.getClaims();
        for (CoordinationClaim existing : claims) {
            Checks.isTrue(!(!existing.ownedBy(caller.id()) && existing.overlaps(candidate, scope.caseInsensitive())),
                () -> new CoordinationRefusedException(CoordinationRefusedException.CLAIMED, existing.sessionId(),
                    existing.path(), "已被会话 " + existing.sessionId() + " 占用：" + existing.path()));
        }

        // 若自身已有更大或相等的占用覆盖该路径，直接原地续租，不缩窄原有目录占用范围
        if (renewExisting) {
            CoordinationClaim renewed = tryRenewCoveringClaim(caller.id(), canonicalPath, scope.caseInsensitive(),
                expiresAt);
            if (renewed != null) {
                return renewed;
            }
        }

        // 替换自身旧的重叠占用并落盘新占用
        claims.removeIf(
            existing -> existing.ownedBy(caller.id()) && existing.overlaps(candidate, scope.caseInsensitive()));
        claims.add(candidate);
        out.add(state.claimCreatedEvent(caller, candidate));
        state.persist();
        return candidate;
    }

    /**
     * 释放指定会话持有的全部路径占用，返回已释放的路径列表
     */
    List<String> releaseBySession(String sessionId, List<WorkspaceEventDraft> out) {
        List<String> releasedPaths = new ArrayList<>();
        boolean changed = false;
        for (Iterator<CoordinationClaim> iterator = state.getClaims().iterator(); iterator.hasNext();) {
            CoordinationClaim claim = iterator.next();
            if (claim.ownedBy(sessionId)) {
                iterator.remove();
                releasedPaths.add(claim.path());
                out.add(state.releaseEvent(claim, SessionCoordinationService.RELEASED));
                changed = true;
            }
        }
        if (changed) {
            state.persist();
        }
        return List.copyOf(releasedPaths);
    }

    /**
     * 释放调用方自己持有的单条占用
     */
    CoordinationClaim release(String callerSessionId, String claimId, List<WorkspaceEventDraft> out) {
        CoordinationClaim claim = Checks.isNotNull(findClaim(claimId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个占用：" + claimId));
        Checks.isTrue(claim.ownedBy(callerSessionId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, claim.sessionId(), claim.path(),
                "只有占用方可以释放：" + claim.sessionId()));
        state.getClaims().remove(claim);
        out.add(state.releaseEvent(claim, SessionCoordinationService.RELEASED));
        state.persist();
        return claim;
    }

    /**
     * 查找阻塞目标路径的外部占用；未被他人占用时返回 null
     */
    CoordinationClaim findBlocker(String callerSessionId, String path) {
        Session caller = state.requireSession(callerSessionId);
        ProjectCoordinationScope scope = state.resolveScope(caller);
        String canonicalPath = state.canonicalPath(path);
        for (CoordinationClaim claim : state.getClaims()) {
            if (!claim.ownedBy(caller.id()) && claim.covers(canonicalPath, scope.caseInsensitive())) {
                return claim;
            }
        }
        return null;
    }

    private CoordinationClaim tryRenewCoveringClaim(String callerId, String canonicalPath, boolean caseInsensitive,
        Instant expiresAt) {
        List<CoordinationClaim> claims = state.getClaims();
        for (int i = 0; i < claims.size(); i++) {
            CoordinationClaim existing = claims.get(i);
            if (existing.ownedBy(callerId) && existing.covers(canonicalPath, caseInsensitive)) {
                CoordinationClaim renewed = new CoordinationClaim(existing.id(), existing.projectId(),
                    existing.sessionId(), existing.path(), existing.kind(), existing.claimedAt(), expiresAt);
                claims.set(i, renewed);
                state.persist();
                return renewed;
            }
        }
        return null;
    }

    private CoordinationClaim findClaim(String claimId) {
        return state.getClaims().stream().filter(claim -> claim.id().equals(claimId)).findFirst().orElse(null);
    }
}
