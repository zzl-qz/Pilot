package com.pilot.core.flow;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkflowToolRulesTest {

    @ParameterizedTest
    @ValueSource(strings = {"修复权限页样式问题", "不要加阴影，把按钮背景改清晰一点", "重构一下 PermissionSettings.tsx 的校验函数", "为什么接口报500？顺手修一下",
        "Fix auth error message typo?", "Refactor helper without changing behavior",
        "Don't add extra logs, just fix the NPE", "不用给计划，直接修改 A.java"})
    void genericWordsNeverBlockFastTrackSimpleEdit(String goal) {
        assertFalse(WorkflowToolRules.requiresPlanReview(goal), goal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"先给计划，等我确认后再改", "修改 A.java，先提交方案", "先规划一下再动手", "Fix A.java after my approval",
        "Show me a plan before editing", "本轮只读，不要修改任何文件", "修改配置后直接部署到生产", "跨模块重构数据库迁移脚本",
        "Deploy the service after updating config"})
    void explicitPlanRequestsReadOnlyAndHighRiskOpsStillRequirePlanReview(String goal) {
        assertTrue(WorkflowToolRules.requiresPlanReview(goal), goal);
    }
}
