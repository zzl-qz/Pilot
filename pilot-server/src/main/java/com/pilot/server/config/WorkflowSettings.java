package com.pilot.server.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.loop.IndependentVerificationGate;

/**
 * 强约束研发工作流配置：控制入口分流、编码前计划审批卡点、编码中阶段检查点与编码后独立验证门禁。
 * 生产环境默认全部开启，确保非编码任务不误改文件、编码前必审计划、编码后必跑真实测试。
 */
@Component
public class WorkflowSettings {
    private final boolean enabled;
    private final int maxVerifyRetries;
    private final int sameFailureLimit;

    public WorkflowSettings(@Value("${pilot.workflow.enabled:true}") boolean enabled,
        @Value("${pilot.workflow.max-verify-retries:3}") int maxVerifyRetries,
        @Value("${pilot.workflow.same-failure-limit:2}") int sameFailureLimit) {
        this.enabled = enabled;
        this.maxVerifyRetries = Math.max(1, maxVerifyRetries);
        this.sameFailureLimit = Math.max(2, sameFailureLimit);
    }

    public static WorkflowSettings defaults() {
        return new WorkflowSettings(true, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT);
    }

    public static WorkflowSettings disabled() {
        return new WorkflowSettings(false, IndependentVerificationGate.DEFAULT_MAX_RETRIES,
            IndependentVerificationGate.DEFAULT_SAME_FAILURE_LIMIT);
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
}
