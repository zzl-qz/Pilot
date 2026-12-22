package com.pilot.server.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.SettingsStore;
import com.pilot.server.store.SqliteStore;

class ModelSettingsTest {

    private final InMemorySettingsStore store = new InMemorySettingsStore();
    private final ModelProperties defaults =
        new ModelProperties("env-key", "https://api.example.com/v1", "gpt-default", List.of("gpt-default"));

    @Test
    void fallsBackToConfiguredProperties() {
        ModelSettings settings = new ModelSettings(defaults, store);

        assertEquals("gpt-default", settings.snapshot().model());
        assertEquals("https://api.example.com/v1", settings.snapshot().endpoint());
        assertTrue(settings.snapshot().hasApiKey());
    }

    @Test
    void updatePersistsAndSurvivesRestart() {
        ModelSettings settings = new ModelSettings(defaults, store);

        settings.update("https://gateway.test/v1", "gpt-new", "sk-new-key");

        ModelSettings restarted = new ModelSettings(defaults, store);
        assertEquals("gpt-new", restarted.snapshot().model());
        assertEquals("https://gateway.test/v1", restarted.snapshot().endpoint());
        assertEquals("sk-new-key", restarted.snapshot().apiKey());
    }

    @Test
    void changingEndpointWithoutKeyDoesNotReuseSavedSecretAndMetadataIsRejected() {
        ModelSettings settings = new ModelSettings(defaults, store);
        settings.update("https://api.other.example/v1", "gpt-new", null);
        assertFalse(settings.snapshot().hasApiKey());
        assertThrows(IllegalArgumentException.class,
            () -> settings.update("http://169.254.169.254/latest", "model", ""));
    }

    @Test
    void blankFieldsKeepPreviousValues() {
        ModelSettings settings = new ModelSettings(defaults, store);

        settings.update(null, "only-model", "   ");

        assertEquals("only-model", settings.snapshot().model());
        assertEquals("https://api.example.com/v1", settings.snapshot().endpoint());
        assertEquals("env-key", settings.snapshot().apiKey(), "空白 Key 不应清掉原值");
    }

    @Test
    void childModelIsOptionalAndDoesNotChangeTheMainModel() {
        ModelSettings settings = new ModelSettings(defaults, store);

        assertEquals("", settings.snapshot().childModel());
        settings.updateChild("child-model");
        assertEquals("child-model", settings.snapshot().childModel());
        assertEquals("gpt-default", settings.snapshot().model());
        assertEquals("env-key", settings.snapshot().apiKey());

        ModelSettings restarted = new ModelSettings(defaults, store);
        assertEquals("child-model", restarted.snapshot().childModel());
        restarted.updateChild("  ");
        assertEquals("", restarted.snapshot().childModel());
        assertEquals("gpt-default", new ModelSettings(defaults, store).snapshot().model());
        assertEquals("", new ModelSettings(defaults, store).snapshot().childModel());
    }

    @Test
    void planningAndExecutionModelsPersistAndDriveDualRouting() {
        ModelSettings settings = new ModelSettings(defaults, store);
        assertFalse(settings.snapshot().hasDualModelRouting());
        assertEquals("gpt-default", settings.snapshot().effectivePlanningModel());
        assertEquals("gpt-default", settings.snapshot().effectiveExecutionModel());

        settings.updatePhaseModels("o3-pro", "gpt-4.1-mini");
        assertTrue(settings.snapshot().hasDualModelRouting());
        assertEquals("o3-pro", settings.snapshot().effectivePlanningModel());
        assertEquals("gpt-4.1-mini", settings.snapshot().effectiveExecutionModel());

        ModelSettings restarted = new ModelSettings(defaults, store);
        assertEquals("o3-pro", restarted.snapshot().planningModel());
        assertEquals("gpt-4.1-mini", restarted.snapshot().executionModel());
        assertTrue(restarted.snapshot().hasDualModelRouting());
    }

    @Test
    void explicitlyClearsApiKeyAndPersistsTheClear() {
        ModelSettings settings = new ModelSettings(defaults, store);
        settings.update(null, null, null, true);

        assertFalse(settings.snapshot().hasApiKey());
        assertFalse(new ModelSettings(defaults, store).snapshot().hasApiKey());
    }

    @Test
    void failedAtomicSaveDoesNotPublishNewSnapshot() {
        SettingsStore failingStore = new SettingsStore() {
            @Override
            public Optional<String> find(String key) {
                return Optional.empty();
            }

            @Override
            public void save(String key, String value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void saveAll(Map<String, String> values) {
                throw new IllegalStateException("write failed");
            }
        };
        ModelSettings settings = new ModelSettings(defaults, failingStore);

        assertThrows(IllegalStateException.class,
            () -> settings.update("https://gateway.test/v1", "new-model", "new-key"));
        assertEquals("gpt-default", settings.snapshot().model());
        assertEquals("https://api.example.com/v1", settings.snapshot().endpoint());
        assertEquals("env-key", settings.snapshot().apiKey());
    }

    /** 端点/模型/密钥必须在一次 saveAll 里落盘，否则崩溃时可能留下半套配置。 */
    @Test
    void persistsAllModelKeysInOneAtomicWrite() {
        ArrayList<Map<String, String>> batches = new ArrayList<Map<String, String>>();
        SettingsStore recording = new SettingsStore() {
            private final Map<String, String> values = new HashMap<>();

            @Override
            public Optional<String> find(String key) {
                return Optional.ofNullable(values.get(key));
            }

            @Override
            public void save(String key, String value) {
                throw new AssertionError("模型配置应走 saveAll");
            }

            @Override
            public void saveAll(Map<String, String> updates) {
                batches.add(Map.copyOf(updates));
                values.putAll(updates);
            }
        };
        ModelSettings settings = new ModelSettings(defaults, recording);

        settings.update("https://gateway.test/v1", "gpt-new", "sk-1");

        assertEquals(1, batches.size(), "一次更新只应有一次批量写入");
        assertEquals(Set.of("model.endpoint", "model.name", "model.api-key", "model.context-tokens",
            "model.max-output-tokens", "model.child-name", "model.browser-name", "model.planning-name",
            "model.execution-name", "model.review-name"), batches.get(0).keySet());
        assertEquals("sk-1", batches.get(0).get("model.api-key"));
    }

    @Test
    void rejectsNonHttpEndpoint() {
        ModelSettings settings = new ModelSettings(defaults, store);

        assertThrows(IllegalArgumentException.class, () -> settings.update("file:/etc/passwd", null, null));
        assertEquals("https://api.example.com/v1", settings.snapshot().endpoint(), "失败的更新不应落盘");
    }

    @Test
    void masksApiKeyForDisplay() {
        ModelSettings settings = new ModelSettings(defaults, store);
        settings.update(null, null, "sk-1234567890abcdef");

        ModelSettings.Snapshot snapshot = settings.snapshot();
        assertTrue(snapshot.hasApiKey());
        assertFalse(snapshot.maskedApiKey().contains("1234567890abcdef"), "掩码不能泄露完整 Key");
        assertTrue(snapshot.maskedApiKey().endsWith("cdef"));
    }

    @Test
    void reportsMissingKeyWhenBlank() {
        ModelSettings settings =
            new ModelSettings(new ModelProperties("", "https://api.example.com/v1", "m", List.of("m")), store);

        assertFalse(settings.snapshot().hasApiKey());
        assertEquals("", settings.snapshot().maskedApiKey());
    }

    @Test
    void toStringNeverExposesRawApiKey() {
        String rawKey = "sk-super-secret-value-9876543210";
        ModelProperties props = new ModelProperties(rawKey, "https://api.example.com/v1", "m", List.of("m"));
        assertFalse(props.toString().contains(rawKey), "ModelProperties.toString 不得泄露明文密钥: " + props);

        ModelSettings settings = new ModelSettings(props, store);
        String snapshotText = settings.snapshot().toString();
        assertFalse(snapshotText.contains(rawKey), "Snapshot.toString 不得泄露明文密钥: " + snapshotText);
        assertTrue(snapshotText.contains("sk-sup…3210"), snapshotText);
    }

    @Test
    void sqliteStoreRestrictsDatabaseFileToOwnerOnlyOnPosix(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path db = tempDir.resolve("pilot.db");
        new SqliteStore(db);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(db)));
    }
}
