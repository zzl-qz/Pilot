package com.pilot.server.config;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 研发工作流配置：控制默认智能直行、编码前计划审批卡点与简单修改快车道；
 * 计划审批开关支持运行时切换并持久化。
 */
@Slf4j
@Component
public class WorkflowSettings {

    static final String PLAN_APPROVAL_KEY = "agent.plan-approval-before-edit"; // 编码前计划审批持久化配置键

    private final boolean enabled; // 工作流总开关
    private final boolean fastTrackSimpleEdit; // 简单修改快车道开关
    private final SettingsStore store; // 可选持久化设置存储（测试或离线构造时允许为 null）
    private final AtomicBoolean planApprovalBeforeEdit; // 当前生效的编码前计划审批开关

    public WorkflowSettings(boolean enabled, boolean fastTrackSimpleEdit, boolean defaultPlanApprovalBeforeEdit,
        SettingsStore store) {
        this.enabled = enabled;
        this.fastTrackSimpleEdit = fastTrackSimpleEdit;
        this.store = store;
        this.planApprovalBeforeEdit = new AtomicBoolean(restorePlanApproval(defaultPlanApprovalBeforeEdit));
    }

    @Autowired
    public WorkflowSettings(@Value("${pilot.workflow.enabled:true}") boolean enabled,
        @Value("${pilot.workflow.fast-track-simple-edit:true}") boolean fastTrackSimpleEdit,
        @Value("${pilot.workflow.plan-approval-before-edit:false}") boolean defaultPlanApprovalBeforeEdit,
        ObjectProvider<SettingsStore> storeProvider) {
        this(enabled, fastTrackSimpleEdit, defaultPlanApprovalBeforeEdit,
            storeProvider == null ? null : storeProvider.getIfAvailable());
    }

    /** 兼容既有强约束工作流测试：默认开启编码前计划审批卡点 */
    public static WorkflowSettings defaults() {
        return new WorkflowSettings(true, false, true, (SettingsStore)null);
    }

    /** 默认产品态（智能直行）：普通修改免审批直达实施，仅 /plan、只读要求或显式方案请求先确认 */
    public static WorkflowSettings smartDefaults() {
        return new WorkflowSettings(true, true, false, (SettingsStore)null);
    }

    /** 返回完全关闭工作流门控的配置实例 */
    public static WorkflowSettings disabled() {
        return new WorkflowSettings(false, false, false, (SettingsStore)null);
    }

    /** 是否启用研发工作流 */
    public boolean enabled() {
        return enabled;
    }

    /** 是否启用简单修改快车道 */
    public boolean fastTrackSimpleEdit() {
        return fastTrackSimpleEdit;
    }

    /** 是否在每次编码前强制计划审批 */
    public boolean planApprovalBeforeEdit() {
        return planApprovalBeforeEdit.get();
    }

    /** 保存编码前计划审批开关并立即生效，返回切换前的状态 */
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

    /** 库里开关写错了就用原来的默认值，别直接跳过计划审批。 */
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
