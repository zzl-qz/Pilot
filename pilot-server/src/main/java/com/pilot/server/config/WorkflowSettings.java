package com.pilot.server.config;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.loop.IndependentVerificationGate;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 研发工作流配置：控制默认智能直行、按需触发编码前计划审批、简单修改快车道、编码中阶段检查点与编码后独立验证门禁。
 *
 * <p>默认 {@code planApprovalBeforeEdit = false}（智能直行：普通明确任务直接定位并实施，{@code /plan}、只读声明与显式计划请求仍先确认）；
 * 开启后恢复「每次编码前强制分类与计划审批」。通过 {@code PUT /api/settings/plan-approval} 切换后立即生效并落盘。
 */
@Component
@Slf4j
public class WorkflowSettings {
    static final String PLAN_APPROVAL_KEY = "agent.plan-approval-before-edit";

    private final boolean enabled;
    private final int maxVerifyRetries;
    private final int sameFailureLimit;
    private final boolean fastTrackSimpleEdit;
    private final SettingsStore store;
    private final AtomicBoolean planApprovalBeforeEdit;

    public WorkflowSettings(boolean enabled, int maxVerifyRetries, int sameFailureLimit) {
        this(enabled, maxVerifyRetries, sameFailureLimit, false, true, (SettingsStore)null);
    }

    public WorkflowSettings(boolean enabled, int maxVerifyRetries, int sameFailureLimit, boolean fastTrackSimpleEdit) {
        this(enabled, maxVerifyRetries, sameFailureLimit, fastTrackSimpleEdit, true, (SettingsStore)null);
    }

    public WorkflowSettings(boolean enabled, int maxVerifyRetries, int sameFailureLimit, boolean fastTrackSimpleEdit,
        boolean defaultPlanApprovalBeforeEdit, SettingsStore store) {
        this.enabled = enabled;
        this.maxVerifyRetries = Math.max(1, maxVerifyRetries);
        this.sameFailureLimit = Math.max(2, sameFailureLimit);
        this.fastTrackSimpleEdit = fastTrackSimpleEdit;
        this.store = store;
        this.planApprovalBeforeEdit = new AtomicBoolean(restorePlanApproval(defaultPlanApprovalBeforeEdit));
    }

    @Autowired
    public WorkflowSettings(@Value("${pilot.workflow.enabled:true}") boolean enabled,
        @Value("${pilot.workflow.max-verify-retries:3}") int maxVerifyRetries,
        @Value("${pilot.workflow.same-failure-limit:2}") int sameFailureLimit,
        @Value("${pilot.workflow.fast-track-simple-edit:true}") boolean fastTrackSimpleEdit,
        @Value("${pilot.workflow.plan-approval-before-edit:false}") boolean defaultPlanApprovalBeforeEdit,
        ObjectProvider<SettingsStore> storeProvider) {
        this(enabled, maxVerifyRetries, sameFailureLimit, fastTrackSimpleEdit, defaultPlanApprovalBeforeEdit,
            storeProvider == null ? null : storeProvider.getIfAvailable());
    }

    /** 兼容既有强约束工作流测试：默认开启编码前计划审批卡点。 */
    public static WorkflowSettings defaults() {
        return new WorkflowSettings(true, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT, false, true, (SettingsStore)null);
    }

    /** 默认产品态（智能直行）：普通修改免审批直达实施，仅 /plan、只读要求或显式方案请求先确认。 */
    public static WorkflowSettings smartDefaults() {
        return new WorkflowSettings(true, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT, true, false, (SettingsStore)null);
    }

    public static WorkflowSettings disabled() {
        return new WorkflowSettings(false, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT, false, false, (SettingsStore)null);
    }

    public boolean enabled() {
        return enabled;
    }

    public int maxVerifyRetries() {
        return maxVerifyRetries;
    }

    public int sameFailureLimit() {
        return sameFailureLimit;
    }

    public boolean fastTrackSimpleEdit() {
        return fastTrackSimpleEdit;
    }

    public boolean planApprovalBeforeEdit() {
        return planApprovalBeforeEdit.get();
    }

    /** 保存编码前计划审批开关并立即生效；返回切换前的状态。 */
    public boolean updatePlanApprovalBeforeEdit(boolean next) {
        if (store != null) {
            store.save(PLAN_APPROVAL_KEY, Boolean.toString(next));
        }
        boolean previous = planApprovalBeforeEdit.getAndSet(next);
        if (previous != next) {
            log.info("编码前计划审批开关已切换: {} -> {}", previous, next);
        }
        return previous;
    }

    private boolean restorePlanApproval(boolean fallback) {
        if (store == null) {
            return fallback;
        }
        return store.find(PLAN_APPROVAL_KEY).map(saved -> parseBoolean(saved, fallback)).orElse(fallback);
    }

    private static boolean parseBoolean(String saved, boolean fallback) {
        String normalized = saved == null ? "" : saved.strip();
        if ("true".equalsIgnoreCase(normalized)) {
            return true;
        }
        if ("false".equalsIgnoreCase(normalized)) {
            return false;
        }
        log.warn("库中的编码前计划审批开关无法识别（{}），回退到默认值 {}", saved, fallback);
        return fallback;
    }
}
