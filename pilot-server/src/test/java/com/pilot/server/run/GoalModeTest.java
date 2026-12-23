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

    @Test
    void parsesBoostSwarmColonAndComposableLeadingModePrefixes() {
        BoostMode boostColon = BoostMode.parse("/boost: 排查 Netty 流式请求体");
        assertTrue(boostColon.active());
        assertEquals("排查 Netty 流式请求体", boostColon.goal());
        assertTrue(BoostMode.parse("/BOOST：排查死锁").active());
        assertFalse(BoostMode.parse("/boostx 排查").active());

        SwarmMode swarmColon = SwarmMode.parse("/swarm: 拆分三模块并行重构");
        assertTrue(swarmColon.active());
        assertEquals("拆分三模块并行重构", swarmColon.prompt());
        assertTrue(SwarmMode.parse("/SWARM：多代理协同").active());
        assertFalse(SwarmMode.parse("/swarmx 忽略").active());

        // 支持开头连续组合 /goal /boost 或 /goal /swarm，且提取纯净正文；句中出现不误触发
        String combo = "/goal /boost 修好并发竞态并补齐单测";
        assertTrue(GoalMode.parse(combo).active());
        assertTrue(BoostMode.parse(combo).active());
        assertEquals("修好并发竞态并补齐单测", GoalMode.parse(combo).prompt());
        assertEquals("修好并发竞态并补齐单测", BoostMode.parse(combo).goal());

        String swarmCombo = "/swarm /goal: 跨模块升级认证体系";
        assertTrue(SwarmMode.parse(swarmCombo).active());
        assertTrue(GoalMode.parse(swarmCombo).active());
        assertEquals("跨模块升级认证体系", SwarmMode.parse(swarmCombo).prompt());
        assertEquals("跨模块升级认证体系", GoalMode.parse(swarmCombo).prompt());

        String midSentence = "/goal 修复 /boost 路由解析问题";
        assertTrue(GoalMode.parse(midSentence).active());
        assertFalse(BoostMode.parse(midSentence).active(), "正文中间出现的 /boost 不应误触发 BoostMode");

        String browserGoal = "/goal /browser 验证登录页";
        assertTrue(GoalMode.parse(browserGoal).active());
        assertTrue(BrowserMode.parse(browserGoal).active());
        assertFalse(BrowserMode.parse(browserGoal).preferEgo());
        assertEquals("验证登录页", BrowserMode.parse(browserGoal).prompt());

        String egoBoost = "/boost /ego-browser: 排查回调报错";
        assertTrue(BoostMode.parse(egoBoost).active());
        assertTrue(BrowserMode.parse(egoBoost).active());
        assertTrue(BrowserMode.parse(egoBoost).preferEgo());
        assertEquals("排查回调报错", BrowserMode.parse(egoBoost).prompt());
    }

    @Test
    void parsesGrillPipelineAndTeamworkModeBoundaries() {
        assertFalse(GrillMode.parse(null, null).active());
        assertFalse(GrillMode.parse("/grill-mex 主题", null).active());
        assertFalse(GrillMode.parse("/grill-me: 主题", null).active());
        GrillMode grillSlash = GrillMode.parse(" /GRILL-ME  架构拆分 ", null);
        assertTrue(grillSlash.active());
        assertEquals("架构拆分", grillSlash.topic());
        GrillMode grillSkill = GrillMode.parse("  确认边界  ", "plan-interview");
        assertTrue(grillSkill.active());
        assertEquals("确认边界", grillSkill.topic());

        assertFalse(PipelineMode.parse(null).active());
        assertFalse(PipelineMode.parse("/pipelinex a").active());
        PipelineMode barePipe = PipelineMode.parse("/pipeline");
        assertTrue(barePipe.active());
        assertEquals("", barePipe.pipelineName());
        assertEquals("", barePipe.argument());
        PipelineMode namedPipe = PipelineMode.parse("/PIPELINE  verify   src/main ");
        assertTrue(namedPipe.active());
        assertEquals("verify", namedPipe.pipelineName());
        assertEquals("src/main", namedPipe.argument());

        TeamworkMode team = TeamworkMode.parse("/teamwork /goal: 并行重构模块");
        assertTrue(team.active());
        assertEquals("并行重构模块", team.prompt());
    }
}
