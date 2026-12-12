package com.pilot.server.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.loop.IndependentVerificationGate;

/**
 * 强约束研发工作流配置：控制入口分流、编码前计划审批卡点、简单修改快车道（及单文件精准修改）、编码中阶段检查点与编码后独立验证门禁。
 * 默认开启简单修改快车道（SIMPLE_EDIT 免弹窗直通实施），复杂任务仍经计划审批与独立测试验证。
 */
@Component
public class WorkflowSettings {
    private final boolean enabled;
    private final int maxVerifyRetries;
    private final int sameFailureLimit;
    private final boolean fastTrackSimpleEdit;

    public WorkflowSettings(boolean enabled, int maxVerifyRetries, int sameFailureLimit) {
        this(enabled, maxVerifyRetries, sameFailureLimit, false);
    }

    @Autowired
    public WorkflowSettings(@Value("${pilot.workflow.enabled:true}") boolean enabled,
        @Value("${pilot.workflow.max-verify-retries:3}") int maxVerifyRetries,
        @Value("${pilot.workflow.same-failure-limit:2}") int sameFailureLimit,
        @Value("${pilot.workflow.fast-track-simple-edit:true}") boolean fastTrackSimpleEdit) {
        this.enabled = enabled;
        this.maxVerifyRetries = Math.max(1, maxVerifyRetries);
        this.sameFailureLimit = Math.max(2, sameFailureLimit);
        this.fastTrackSimpleEdit = fastTrackSimpleEdit;
    }

    public static WorkflowSettings defaults() {
        return new WorkflowSettings(true, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT, false);
    }

    public static WorkflowSettings disabled() {
        return new WorkflowSettings(false, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT, false);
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
}
