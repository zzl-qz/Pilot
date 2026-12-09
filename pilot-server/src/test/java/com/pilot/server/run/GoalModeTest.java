package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GoalModeTest {

    @Test
    void parsesSlashGoalWithWordBoundaryColonAndCaseInsensitivity() {
        assertFalse(GoalMode.parse(null).active());
        assertFalse(GoalMode.parse("").active());
        assertFalse(GoalMode.parse("   ").active());
        assertFalse(GoalMode.parse("请完成整个重构目标").active());
        assertFalse(GoalMode.parse("先分析一下，然后 /goal 继续").active());
        assertFalse(GoalMode.parse("/goalx 重构模块").active());
        assertFalse(GoalMode.parse("/goals 重构模块").active());
        assertFalse(GoalMode.parse("/goal-run 重构模块").active());

        GoalMode bare = GoalMode.parse(" /goal ");
        assertTrue(bare.active());
        assertEquals("", bare.prompt());

        GoalMode bareColon = GoalMode.parse("/goal:");
        assertTrue(bareColon.active());
        assertEquals("", bareColon.prompt());

        GoalMode bareFullWidthColon = GoalMode.parse("/GOAL：");
        assertTrue(bareFullWidthColon.active());
        assertEquals("", bareFullWidthColon.prompt());

        GoalMode withSpace = GoalMode.parse("/GOAL  重构支付链路并补齐单测");
        assertTrue(withSpace.active());
        assertEquals("重构支付链路并补齐单测", withSpace.prompt());

        GoalMode withColon = GoalMode.parse("/goal:完成端到端集成验证");
        assertTrue(withColon.active());
        assertEquals("完成端到端集成验证", withColon.prompt());

        GoalMode withColonAndSpace = GoalMode.parse("  /Goal:  完成端到端集成验证  ");
        assertTrue(withColonAndSpace.active());
        assertEquals("完成端到端集成验证", withColonAndSpace.prompt());

        GoalMode withFullWidthColon = GoalMode.parse("/goal：拆分模块并验证");
        assertTrue(withFullWidthColon.active());
        assertEquals("拆分模块并验证", withFullWidthColon.prompt());

        GoalMode multiline = GoalMode.parse("/goal\n第一项目标\n第二项目标");
        assertTrue(multiline.active());
        assertEquals("第一项目标\n第二项目标", multiline.prompt());
    }

    @Test
    void parsesSlashPlanWithWordBoundaryColonAndCaseInsensitivity() {
        assertFalse(PlanSlashMode.parse(null).active());
        assertFalse(PlanSlashMode.parse("").active());
        assertFalse(PlanSlashMode.parse("帮我制定改造计划").active());
        assertFalse(PlanSlashMode.parse("先排查再 /plan 方案").active());
        assertFalse(PlanSlashMode.parse("/planx 方案").active());
        assertFalse(PlanSlashMode.parse("/plans 方案").active());

        PlanSlashMode bare = PlanSlashMode.parse(" /plan ");
        assertTrue(bare.active());
        assertEquals("", bare.prompt());

        PlanSlashMode withSpace = PlanSlashMode.parse("/PLAN  梳理权限系统改造方案");
        assertTrue(withSpace.active());
        assertEquals("梳理权限系统改造方案", withSpace.prompt());

        PlanSlashMode withColon = PlanSlashMode.parse("/plan: 评估数据库迁移方案");
        assertTrue(withColon.active());
        assertEquals("评估数据库迁移方案", withColon.prompt());

        PlanSlashMode withFullWidthColon = PlanSlashMode.parse("/plan：评估数据库迁移方案");
        assertTrue(withFullWidthColon.active());
        assertEquals("评估数据库迁移方案", withFullWidthColon.prompt());
    }
}
