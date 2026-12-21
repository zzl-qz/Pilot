// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.permission;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.pilot.core.approval.GuardianApprovalReviewer;

/**
 * Guardian 只读审批子代理配置（默认关闭，Opt-in 开启）。
 *
 * <p>示例：{@code pilot.approval.guardian.enabled=true}、{@code pilot.approval.guardian.model=gpt-5.1-mini}。
 */
@ConfigurationProperties(prefix = "pilot.approval.guardian")
public record GuardianApprovalProperties(Boolean enabled, String model, Long timeoutMillis, Integer maxAllowRiskScore) {
    private static final long MIN_TIMEOUT_MILLIS = 100L;
    private static final long MAX_TIMEOUT_MILLIS = 30_000L;

    public GuardianApprovalProperties {
        enabled = Boolean.TRUE.equals(enabled);
        model = model == null ? "" : model.strip();
        long defaultMillis = GuardianApprovalReviewer.DEFAULT_TIMEOUT.toMillis();
        long rawMillis = timeoutMillis == null || timeoutMillis <= 0L ? defaultMillis : timeoutMillis;
        timeoutMillis = Math.max(MIN_TIMEOUT_MILLIS, Math.min(MAX_TIMEOUT_MILLIS, rawMillis));
        int rawScore =
            maxAllowRiskScore == null ? GuardianApprovalReviewer.DEFAULT_MAX_ALLOW_RISK_SCORE : maxAllowRiskScore;
        maxAllowRiskScore = Math.max(0, Math.min(100, rawScore));
    }

    /** 返回默认关闭的 Guardian 配置。示例：{@code GuardianApprovalProperties props = GuardianApprovalProperties.disabled();} */
    public static GuardianApprovalProperties disabled() {
        return new GuardianApprovalProperties(false, "", GuardianApprovalReviewer.DEFAULT_TIMEOUT.toMillis(),
            GuardianApprovalReviewer.DEFAULT_MAX_ALLOW_RISK_SCORE);
    }

    /** 返回是否启用 Guardian 只读审批子代理。示例：{@code boolean active = props.isEnabled();} */
    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    /** 返回归一化后的 Guardian 单次审查超时时间。示例：{@code Duration timeout = props.effectiveTimeout();} */
    public Duration effectiveTimeout() {
        return Duration.ofMillis(timeoutMillis);
    }
}
