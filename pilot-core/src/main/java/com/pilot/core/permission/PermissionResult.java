package com.pilot.core.permission;

import com.pilot.kit.util.Checks;

/** 权限检查结果：决策加上给用户/模型看的原因与三层安全边界分类。 */
public record PermissionResult(PermissionDecision decision, String reason, PermissionTier tier) {
    public PermissionResult(PermissionDecision decision, String reason) {
        this(decision, reason, PermissionTier.IN_SANDBOX);
    }

    public PermissionResult {
        Checks.isNotNull(decision, () -> new IllegalArgumentException("decision must not be null"));
        reason = reason == null ? "" : reason;
        tier = tier == null ? PermissionTier.IN_SANDBOX : tier;
    }

    public static PermissionResult allow() {
        return new PermissionResult(PermissionDecision.ALLOW, "", PermissionTier.IN_SANDBOX);
    }

    public static PermissionResult allow(PermissionTier tier) {
        return new PermissionResult(PermissionDecision.ALLOW, "", tier);
    }

    public static PermissionResult deny(String reason) {
        return new PermissionResult(PermissionDecision.DENY, reason, PermissionTier.IN_SANDBOX);
    }

    public static PermissionResult deny(String reason, PermissionTier tier) {
        return new PermissionResult(PermissionDecision.DENY, reason, tier);
    }

    public static PermissionResult ask(String reason) {
        return new PermissionResult(PermissionDecision.ASK, reason, PermissionTier.IN_SANDBOX);
    }

    public static PermissionResult ask(String reason, PermissionTier tier) {
        return new PermissionResult(PermissionDecision.ASK, reason, tier);
    }

    public PermissionResult withTier(PermissionTier newTier) {
        return new PermissionResult(decision, reason, newTier == null ? tier : newTier);
    }

    public boolean isAllowed() {
        return decision == PermissionDecision.ALLOW;
    }
}
