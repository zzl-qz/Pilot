// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;

class EngineConfigTest {
    @Test
    void loadsDefaultsAndOverridesFromPropertiesAndEnvironment() {
        EngineConfig defaultConfig = EngineConfig.createDefaults();
        assertEquals(EngineConfig.DEFAULT_MAX_STEPS, defaultConfig.maxSteps());
        Properties properties = new Properties();
        properties.setProperty("pilot.engine.max-steps", "40");
        Map<String, String> environment = Map.of("PILOT_SANDBOX_ENABLED", "false");

        EngineConfig config = EngineConfig.loadFromSources(properties, environment);
        assertEquals(40, config.maxSteps());
        assertEquals(EngineConfig.DEFAULT_CONTEXT_CHAR_LIMIT, config.contextCharLimit());
        assertEquals(Duration.ofSeconds(90), config.modelRequestTimeout());
        assertTrue(config.isOutputLimitEnabled());
        assertFalse(config.isSandboxEnabled());
    }

    @Test
    void rejectsInvalidConfigValuesWithOffendingValueAndExpectedShape() {
        Properties properties = new Properties();
        properties.setProperty("pilot.engine.max-steps", "not-a-number");
        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> EngineConfig.loadFromSources(properties, Map.of()));
        assertTrue(error.getMessage().contains("not-a-number"));
        assertTrue(error.getMessage().contains("positive integer"));
    }
}
