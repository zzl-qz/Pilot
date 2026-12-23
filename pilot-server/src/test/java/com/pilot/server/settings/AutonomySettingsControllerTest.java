package com.pilot.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.server.settings.AutonomySettingsStore.AutonomySettings;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link AutonomySettingsController} 与 {@link AutonomySettingsStore} 契约、持久化与参数硬钳制测试。
 */
class AutonomySettingsControllerTest {

    private static final Set<String> EXPECTED_KEYS =
        Set.of("autoResumeGoals", "autoWakeMaster", "watchdogEnabled", "watchdogIntervalMs", "stallTimeoutSeconds");

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private PilotDataDir dataDir;
    private AutonomySettingsStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        dataDir = new PilotDataDir(tempDir.toString());
        store = new AutonomySettingsStore(dataDir, mapper);
        mvc = MockMvcBuilders.standaloneSetup(new AutonomySettingsController(store)).build();
    }

    @Test
    void returnsSafeDefaultsMatchingFrontendContractBeforePersisting() throws Exception {
        MvcResult result = mvc.perform(get("/api/settings/autonomy")).andExpect(status().isOk())
            .andExpect(jsonPath("$.autoResumeGoals").value(true)).andExpect(jsonPath("$.autoWakeMaster").value(true))
            .andExpect(jsonPath("$.watchdogEnabled").value(true))
            .andExpect(jsonPath("$.watchdogIntervalMs").value(15000))
            .andExpect(jsonPath("$.stallTimeoutSeconds").value(180)).andReturn();

        JsonNode json = mapper.readTree(result.getResponse().getContentAsString());
        assertEquals(EXPECTED_KEYS, json.propertyNames(), "AutonomySettings JSON 字段必须与前端 5 字段 100% 一致");
        assertFalse(Files.exists(store.settingsFile()), "纯读取不应凭空写入磁盘文件");
    }

    @Test
    void persistsUpdatesAtomicallyAndClampsOutOfRangeValues() throws Exception {
        // 下界越界值应硬钳制到 5000ms / 30s
        String lowPayload = """
            {
              "autoResumeGoals": true,
              "autoWakeMaster": false,
              "watchdogEnabled": false,
              "watchdogIntervalMs": 100,
              "stallTimeoutSeconds": 5
            }
            """;
        MvcResult lowRes = mvc
            .perform(put("/api/settings/autonomy").contentType(MediaType.APPLICATION_JSON).content(lowPayload))
            .andExpect(status().isOk()).andExpect(jsonPath("$.autoResumeGoals").value(true))
            .andExpect(jsonPath("$.autoWakeMaster").value(false)).andExpect(jsonPath("$.watchdogEnabled").value(false))
            .andExpect(jsonPath("$.watchdogIntervalMs").value(AutonomySettingsStore.MIN_WATCHDOG_INTERVAL_MS))
            .andExpect(jsonPath("$.stallTimeoutSeconds").value(AutonomySettingsStore.MIN_STALL_TIMEOUT_SECONDS))
            .andReturn();
        assertEquals(EXPECTED_KEYS, mapper.readTree(lowRes.getResponse().getContentAsString()).propertyNames());
        assertTrue(Files.isRegularFile(store.settingsFile()), "更新后必须原子落盘到 autonomy-settings.json");

        // 重建 store 实例模拟服务重启：完整恢复已落盘配置
        AutonomySettingsStore reloaded = new AutonomySettingsStore(dataDir, mapper);
        AutonomySettings restored = reloaded.read();
        assertTrue(restored.autoResumeGoals());
        assertFalse(restored.autoWakeMaster());
        assertFalse(restored.watchdogEnabled());
        assertEquals(5_000L, restored.watchdogIntervalMs());
        assertEquals(30L, restored.stallTimeoutSeconds());

        // 上界越界值应硬钳制到 300000ms / 3600s，且未传字段保持当前值
        String highPayload = """
            {
              "watchdogIntervalMs": 9999999,
              "stallTimeoutSeconds": 99999
            }
            """;
        mvc.perform(put("/api/settings/autonomy").contentType(MediaType.APPLICATION_JSON).content(highPayload))
            .andExpect(status().isOk()).andExpect(jsonPath("$.autoResumeGoals").value(true))
            .andExpect(jsonPath("$.autoWakeMaster").value(false)).andExpect(jsonPath("$.watchdogEnabled").value(false))
            .andExpect(jsonPath("$.watchdogIntervalMs").value(AutonomySettingsStore.MAX_WATCHDOG_INTERVAL_MS))
            .andExpect(jsonPath("$.stallTimeoutSeconds").value(AutonomySettingsStore.MAX_STALL_TIMEOUT_SECONDS));
    }

    @Test
    void clampsTamperedDiskFileAndFallsBackSafelyOnCorruptedJson() throws Exception {
        Files.createDirectories(store.settingsFile().getParent());
        Files.writeString(store.settingsFile(),
            "{\"autoResumeGoals\":true,\"watchdogIntervalMs\":1,\"stallTimeoutSeconds\":999999}");
        AutonomySettingsStore fromTampered = new AutonomySettingsStore(dataDir, mapper);
        AutonomySettings clamped = fromTampered.read();
        assertTrue(clamped.autoResumeGoals());
        assertEquals(5_000L, clamped.watchdogIntervalMs());
        assertEquals(3_600L, clamped.stallTimeoutSeconds());

        Files.writeString(store.settingsFile(), "{not-valid-json");
        AutonomySettingsStore fromCorrupt =
            new AutonomySettingsStore(dataDir, mapper, false, true, true, 20_000L, 240L);
        AutonomySettings fallback = fromCorrupt.read();
        assertFalse(fallback.autoResumeGoals());
        assertEquals(20_000L, fallback.watchdogIntervalMs());
        assertEquals(240L, fallback.stallTimeoutSeconds());
    }

    @Test
    void rejectsEmptyRequestBodyWithBadRequest() throws Exception {
        mvc.perform(put("/api/settings/autonomy").contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsNullDependenciesOnConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new AutonomySettingsStore(null, mapper));
        assertThrows(IllegalArgumentException.class, () -> new AutonomySettingsStore(dataDir, null));
        assertThrows(IllegalArgumentException.class, () -> new AutonomySettingsController(null));
    }
}
