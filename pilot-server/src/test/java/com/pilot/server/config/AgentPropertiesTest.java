package com.pilot.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.lint.LintGate;
import com.pilot.core.permission.PermissionMode;

class AgentPropertiesTest {
    @Test
    void directAndGoalDefaultsAreHighAccidentFusesRatherThanShortBusinessBudgets() {
        AgentProperties properties =
            new AgentProperties(".", PermissionMode.READ_ONLY, 120, 3, 5, 300, 4, 120_000, true);

        assertEquals(120, properties.directMaxRequests());
        assertEquals(50_000_000L, properties.directMaxInputTokens());
        assertEquals(2_000_000L, properties.directMaxOutputTokens());
        assertEquals(28_800_000L, properties.directMaxActiveMillis());
        assertEquals(50_000_000L, properties.goalMaxInputTokens());
        assertEquals(2_000_000L, properties.goalMaxOutputTokens());
        assertEquals(28_800_000L, properties.goalMaxActiveMillis());
    }

    @Test
    void defaultsRequireEvidenceBeforeCompleting() {
        AgentProperties properties = new AgentProperties(".", null, 0, null, null, 0, 0, null, null);

        assertEquals(PermissionMode.AUTO, properties.permissionMode(), "默认完全放行");
        assertEquals(1_000, properties.maxSteps());
        assertEquals("brief", properties.repositoryBrief(), "仓库快照默认只留会变的值，不带目录树");
        assertTrue(properties.repositoryBriefEnabled());
        assertFalse(properties.repositoryBriefDetailed());
        assertEquals(500, properties.directMaxRequests());
        assertEquals(400_000, properties.contextMaxChars());
        assertFalse(properties.completionChecksEnabled(), "普通对话默认关闭严格收尾门禁");
        assertFalse(properties.lintGateEnabledValue(), "收尾规范检查默认关闭");
        assertTrue(properties.preflightLocalizationEnabledValue(), "Pre-flight 预定位默认开启");
        assertFalse(properties.selfReviewEnabledValue(), "无条件收尾自审默认关闭，避免撤回流式草稿");
        assertFalse(properties.independentReviewEnabledValue(), "同步阻塞独立代码审查默认关闭");
        assertFalse(properties.shallowLintEnabledValue(), "启发式裸数字/ReuseScan 浅检查默认关闭");
        assertFalse(properties.adversarialReviewEnabledValue(), "对抗复核默认关闭，避免模型答完后再被隐藏审查打回");
        assertFalse(properties.lintGate().shallowChecksEnabled(), "生产 LintGate 默认不启用浅检查");
        assertEquals(LintGate.LintAssessment.Kind.DISABLED,
            properties.lintGate().assess(Path.of("."), List.of("src/A.java")).kind(), "默认关闭时 lintGate() 返回禁用实例");
        assertEquals(LintGate.LintAssessment.Kind.UNCONFIGURED,
            properties.lintGate(true).assess(Path.of("."), List.of("src/A.java")).kind(),
            "显式 lintGate(true) 应启用真实仓库 lint 检查且保持关闭浅检查");
    }

    @Test
    void repositoryBriefHasThreeModesAndRejectsUnknownValues() {
        var off = new AgentProperties(".", null, 0, null, null, 0, 0, null, null, null, null, null, null, null, null,
            null, null, null, null, " OFF ");
        assertEquals("off", off.repositoryBrief(), "大小写与空白被规范化");
        assertFalse(off.repositoryBriefEnabled(), "off 时首条 run 也不注入");
        assertFalse(off.repositoryBriefDetailed());

        var brief = new AgentProperties(".", null, 0, null, null, 0, 0, null, null, null, null, null, null, null, null,
            null, null, null, null, "brief");
        assertTrue(brief.repositoryBriefEnabled());
        assertFalse(brief.repositoryBriefDetailed(), "brief 不带目录树");

        var error =
            assertThrows(IllegalArgumentException.class, () -> new AgentProperties(".", null, 0, null, null, 0, 0, null,
                null, null, null, null, null, null, null, null, null, null, null, "false"), "写错的档位要启动失败，不能静默退回 full");
        assertTrue(error.getMessage().contains("pilot.agent.repository-brief"));
    }

    @Test
    void directDefaultsKeepTheirOwnFuseWhenMaximumStepsAreIncreased() {
        var defaults = new AgentProperties(".", null, 1500, null, null, 0, 0, null, true);
        assertEquals(1_500, defaults.maxSteps());
        assertEquals(500, defaults.directMaxRequests());
        assertFalse(defaults.lintGateEnabledValue(), "lintGateEnabled 默认关闭");
        var lintOn = new AgentProperties(".", null, 1500, null, null, 0, 0, null, true, null, null, null, null, null,
            null, null, null, true, null);
        assertTrue(lintOn.lintGateEnabledValue(), "显式设 true 应启用 lintGate");
        var lintOff = new AgentProperties(".", null, 1500, null, null, 0, 0, null, true, null, null, null, null, null,
            null, null, null, false, null);
        assertFalse(lintOff.lintGateEnabledValue());

        var configured = new AgentProperties(".", null, 1500, 0, 5, 90, 20, 50_000, true, true, 1250, 70_000L, 7_000L,
            70_000L, 20_000L, 2_000L, 80_000L, null, null);
        assertEquals(1_250, configured.directMaxRequests());
        assertEquals(0, configured.repeatRemindAt());
        assertEquals(90, configured.approvalTimeoutSeconds());
        assertEquals(16, configured.runThreads());
        assertEquals(70_000L, configured.directMaxInputTokens());
        assertEquals(80_000L, configured.goalMaxActiveMillis());
        assertThrows(IllegalArgumentException.class, () -> new AgentProperties(".", null, 1, 5, 5, 0, 0, null, true));
    }

    @Test
    void networkAutoReconnectDefaultsToFiveAndClampsToHardBounds() {
        var defaults = new AgentProperties(".", null, 0, null, null, 0, 0, null, null);
        assertEquals(5, defaults.networkAutoReconnectAttemptsValue());

        var disabled = new AgentProperties(".", null, 0, null, null, 0, 0, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, -3);
        assertEquals(0, disabled.networkAutoReconnectAttemptsValue(), "负数应收敛到 0（关闭重连）");

        var bounded = new AgentProperties(".", null, 0, null, null, 0, 0, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, 999);
        assertEquals(AgentProperties.HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS,
            bounded.networkAutoReconnectAttemptsValue(), "超大配置值必须被硬上限截断，防止无限重连");
    }
}
