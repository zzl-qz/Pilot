package com.pilot.server.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/** 验证 PluginTrustStore 持久化往返、损坏容错与 ExternalPluginService 关键参数断言。 */
class PluginTrustStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void persistsAndReloadsTrustedFingerprintsAcrossInstances(@TempDir Path dir) throws Exception {
        Path workspace = dir.resolve("ws");
        Path manifest = workspace.resolve(".pilot/plugins/demo/manifest.json");
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, "{\"id\":\"demo\",\"version\":\"1.0.0\"}");

        Path trustFile = dir.resolve("plugin-trust.json");
        String fingerprint = PluginTrustStore.fingerprint(manifest);
        assertTrue(fingerprint.startsWith("sha256:"));

        PluginTrustStore store = new PluginTrustStore(trustFile);
        assertFalse(store.isTrusted(workspace, fingerprint));
        store.trust(workspace, fingerprint);
        assertTrue(store.isTrusted(workspace, fingerprint));

        // 重新从磁盘加载，验证 TrustDocument POJO 序列化与反序列化往返一致
        PluginTrustStore reloaded = new PluginTrustStore(trustFile);
        assertTrue(reloaded.isTrusted(workspace, fingerprint));

        reloaded.revoke(workspace, fingerprint);
        assertFalse(new PluginTrustStore(trustFile).isTrusted(workspace, fingerprint));

        reloaded.trust(workspace, fingerprint);
        reloaded.revokeWorkspace(workspace);
        assertFalse(new PluginTrustStore(trustFile).isTrusted(workspace, fingerprint));
    }

    @Test
    void corruptedTrustFileFailsClosed(@TempDir Path dir) throws Exception {
        Path trustFile = dir.resolve("plugin-trust.json");
        Files.writeString(trustFile, "{not-valid-json");

        PluginTrustStore store = new PluginTrustStore(trustFile);
        assertFalse(store.isTrusted(dir, "sha256:abc"));
    }

    @Test
    void validatesNonNullArgumentsWithChecks(@TempDir Path dir) {
        IllegalArgumentException fpErr =
            assertThrows(IllegalArgumentException.class, () -> PluginTrustStore.fingerprint(null));
        assertTrue(fpErr.getMessage().contains("插件清单路径不能为空"));

        IllegalArgumentException dirErr = assertThrows(IllegalArgumentException.class,
            () -> new ExternalPluginService((Path)null, MAPPER, Set.of()));
        assertTrue(dirErr.getMessage().contains("全局插件目录不能为空"));

        IllegalArgumentException dataDirErr = assertThrows(IllegalArgumentException.class,
            () -> new ExternalPluginService((PilotDataDir)null, MAPPER, "read_only"));
        assertTrue(dataDirErr.getMessage().contains("PilotDataDir 不能为空"));

        try (ExternalPluginService service = new ExternalPluginService(dir.resolve("plugins"), MAPPER, Set.of())) {
            assertEquals("工作区路径不能为空", assertThrows(IllegalArgumentException.class,
                () -> service.trustWorkspacePlugin(null, dir.resolve("manifest.json"))).getMessage());
            assertEquals("插件清单路径不能为空", assertThrows(IllegalArgumentException.class,
                () -> service.trustWorkspacePlugin(dir, null)).getMessage());
            assertEquals("插件清单路径不能为空",
                assertThrows(IllegalArgumentException.class, () -> service.load(null, dir)).getMessage());
        }
    }
}
