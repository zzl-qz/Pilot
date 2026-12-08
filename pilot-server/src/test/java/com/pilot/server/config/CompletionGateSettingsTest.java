package com.pilot.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.lint.LintGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.store.InMemorySettingsStore;

class CompletionGateSettingsTest {
    @Test
    void fallsBackToConfiguredDefaultWhenNothingSaved() {
        CompletionGateSettings defaultOff =
            new CompletionGateSettings(properties(null, null), new InMemorySettingsStore());
        assertFalse(defaultOff.enabled());
        assertFalse(defaultOff.lintGateEnabled());
        assertEquals(LintGate.LintAssessment.Kind.DISABLED,
            defaultOff.effectiveLintGate().assess(Path.of("."), List.of("src/A.java")).kind());

        CompletionGateSettings configuredOn =
            new CompletionGateSettings(properties(true, null), new InMemorySettingsStore());
        assertTrue(configuredOn.enabled());
        assertTrue(configuredOn.lintGateEnabled());
        assertEquals(LintGate.LintAssessment.Kind.UNCONFIGURED,
            configuredOn.effectiveLintGate().assess(Path.of("."), List.of("src/A.java")).kind());
    }

    @Test
    void savedValueWinsOverConfiguredDefault() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save(CompletionGateSettings.KEY, "true");

        CompletionGateSettings settings = new CompletionGateSettings(properties(false, false), store);

        assertTrue(settings.enabled());
        assertTrue(settings.lintGateEnabled());
    }

    @Test
    void updateAppliesImmediatelyPersistsAndSupportsIndependentLintGateFlag() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        CompletionGateSettings settings = new CompletionGateSettings(properties(false, false), store);

        assertFalse(settings.update(true));
        assertTrue(settings.enabled());
        assertTrue(settings.lintGateEnabled());
        // 模拟重启：新的实例应从存储恢复
        assertTrue(new CompletionGateSettings(properties(false, false), store).enabled());

        assertTrue(settings.update(false));
        assertFalse(settings.enabled());
        assertFalse(settings.lintGateEnabled());
        assertFalse(new CompletionGateSettings(properties(true, false), store).enabled(), "显式关闭落盘应覆盖配置默认 true");

        // 即使 completionChecks=false，显式配置 lintGateEnabled=true 仍启用仓库 lint
        CompletionGateSettings explicitLint =
            new CompletionGateSettings(properties(false, true), new InMemorySettingsStore());
        assertFalse(explicitLint.enabled());
        assertTrue(explicitLint.lintGateEnabled());
    }

    @Test
    void unrecognizedSavedValueFallsBackToConfiguredDefault() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save(CompletionGateSettings.KEY, "invalid-bool");

        CompletionGateSettings settings = new CompletionGateSettings(properties(true, false), store);

        assertTrue(settings.enabled());
    }

    private static AgentProperties properties(Boolean completionChecks, Boolean lintGateEnabled) {
        return new AgentProperties(".", PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, completionChecks, false, null,
            null, null, null, null, null, null, lintGateEnabled, null);
    }
}
