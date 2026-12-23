package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.InMemorySettingsStore;

class PermissionSettingsTest {
    @Test
    void fallsBackToConfiguredModeWhenNothingSaved() {
        PermissionSettings settings =
            new PermissionSettings(properties(PermissionMode.READ_ONLY), new InMemorySettingsStore());

        assertEquals(PermissionMode.READ_ONLY, settings.mode());
    }

    @Test
    void savedValueWinsOverConfiguredDefault() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save("agent.permission-mode", "AUTO_EDIT");

        PermissionSettings settings = new PermissionSettings(properties(PermissionMode.READ_ONLY), store);

        assertEquals(PermissionMode.AUTO_EDIT, settings.mode());
    }

    @Test
    void updateAppliesImmediatelyAndPersists() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        PermissionSettings settings = new PermissionSettings(properties(PermissionMode.READ_ONLY), store);

        settings.update(PermissionMode.ASK);

        assertEquals(PermissionMode.ASK, settings.mode());
        // 模拟重启：新的实例应从存储里恢复
        assertEquals(PermissionMode.ASK, new PermissionSettings(properties(PermissionMode.READ_ONLY), store).mode());
    }

    @Test
    void unrecognizedSavedValueFallsBackToConfiguredDefault() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save("agent.permission-mode", "ROOT");

        PermissionSettings settings = new PermissionSettings(properties(PermissionMode.ASK), store);

        assertEquals(PermissionMode.ASK, settings.mode());
    }

    @Test
    void commandSandboxModeDefaultsToAvailableAndPersistsToggle() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        PermissionSettings settings = new PermissionSettings(properties(PermissionMode.AUTO), store);

        SandboxMode initial = settings.sandboxMode();
        assertTrue(initial == SandboxMode.WORKSPACE_WRITE || initial == SandboxMode.DANGER_FULL_ACCESS, initial.name());
        assertEquals(initial.sandboxed(), settings.sandboxEnabled());

        settings.updateSandboxEnabled(true);
        assertEquals(SandboxMode.WORKSPACE_WRITE, settings.sandboxMode());
        assertTrue(new PermissionSettings(properties(PermissionMode.AUTO), store).sandboxEnabled());

        settings.updateSandboxMode(SandboxMode.READ_ONLY);
        assertEquals(SandboxMode.READ_ONLY,
            new PermissionSettings(properties(PermissionMode.AUTO), store).sandboxMode());
        assertTrue(new PermissionSettings(properties(PermissionMode.AUTO), store).sandboxEnabled());

        settings.updateSandboxEnabled(false);
        assertEquals(SandboxMode.DANGER_FULL_ACCESS,
            new PermissionSettings(properties(PermissionMode.AUTO), store).sandboxMode());
        assertFalse(new PermissionSettings(properties(PermissionMode.AUTO), store).sandboxEnabled());
    }

    @Test
    void rejectsNullArgumentsWithIllegalArgumentException() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        assertThrows(IllegalArgumentException.class, () -> new PermissionSettings(null, store));
        assertThrows(IllegalArgumentException.class, () -> new PermissionSettings(properties(PermissionMode.AUTO), null));

        PermissionSettings settings = new PermissionSettings(properties(PermissionMode.AUTO), store);
        assertThrows(IllegalArgumentException.class, () -> settings.update(null));
        assertThrows(IllegalArgumentException.class, () -> settings.updateSandboxMode(null));
    }

    private static AgentProperties properties(PermissionMode mode) {
        return new AgentProperties("E:\\work", mode, 120, 3, 5, 300, 4, 120_000, true);
    }
}
