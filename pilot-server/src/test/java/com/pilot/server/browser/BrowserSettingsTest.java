package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.server.store.InMemorySettingsStore;

/** {@link BrowserSettings} 的 CDP 端点归一化、回环安全校验与持久化恢复测试。 */
class BrowserSettingsTest {
    @Test
    void normalizesValidLoopbackEndpointsAndStripsPathsAndDefaultPorts() {
        assertEquals("", BrowserSettings.normalizeCdpEndpoint(null));
        assertEquals("", BrowserSettings.normalizeCdpEndpoint(""));
        assertEquals("", BrowserSettings.normalizeCdpEndpoint("   \t  "));

        assertEquals("http://127.0.0.1:9222", BrowserSettings.normalizeCdpEndpoint("http://127.0.0.1:9222"));
        assertEquals("http://localhost:9222", BrowserSettings.normalizeCdpEndpoint("http://localhost:9222/"));
        assertEquals("https://127.0.0.1:9223",
            BrowserSettings.normalizeCdpEndpoint(" https://127.0.0.1:9223/devtools/browser/abc?x=1#y "));
        assertEquals("http://[::1]:9222", BrowserSettings.normalizeCdpEndpoint("http://[::1]:9222/json/version"));
        assertEquals("http://[::1]", BrowserSettings.normalizeCdpEndpoint("http://[::1]/"));
        assertEquals("http://localhost:9222", BrowserSettings.normalizeCdpEndpoint("HTTP://LOCALHOST:9222/foo"));
        assertEquals("http://127.0.0.1", BrowserSettings.normalizeCdpEndpoint("http://127.0.0.1:80/json/version"));
        assertEquals("https://localhost", BrowserSettings.normalizeCdpEndpoint("https://localhost:443/"));
        assertEquals("http://127.0.0.2:9222", BrowserSettings.normalizeCdpEndpoint("http://127.0.0.2:9222"));
    }

    @Test
    void rejectsNonLoopbackHostsInvalidSchemesCredentialsAndMalformedUrls() {
        List<String> rejected = List.of("http://10.0.0.5:9222", "http://192.168.1.10:9222",
            "http://169.254.169.254/latest/meta-data", "http://0.0.0.0:9222", "http://example.com:9222",
            "http://127.0.0.1.evil.com:9222", "http://localhost.evil.com:9222", "http://127.0.0.999:9222",
            "http://127.01.0.1:9222", "http://[::ffff:127.0.0.1]:9222", "ws://127.0.0.1:9222", "wss://127.0.0.1:9222",
            "file:///tmp/x", "ftp://127.0.0.1:9222", "http://user:pass@127.0.0.1:9222", "http://127.0.0.1:99999",
            "http://127.0.0.1:0", "http://127.0.0.1:abc", "localhost:9222", "不是地址");

        for (String bad : rejected) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> BrowserSettings.normalizeCdpEndpoint(bad), "应拒绝非法端点：" + bad);
            assertFalse(error.getMessage().isBlank(), "错误提示不应为空：" + bad);
        }
    }

    @Test
    void fallsBackToConfiguredDefaultAndRestoresSavedValueAcrossRestarts() {
        BrowserSettings emptyDefault = new BrowserSettings(new InMemorySettingsStore(), "");
        assertEquals("", emptyDefault.cdpEndpoint());

        BrowserSettings configuredDefault =
            new BrowserSettings(new InMemorySettingsStore(), "http://127.0.0.1:9222/json/version");
        assertEquals("http://127.0.0.1:9222", configuredDefault.cdpEndpoint());

        BrowserSettings invalidDefault = new BrowserSettings(new InMemorySettingsStore(), "http://10.0.0.5:9222");
        assertEquals("", invalidDefault.cdpEndpoint());

        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save(BrowserSettings.KEY_CDP_ENDPOINT, "http://localhost:9333/devtools");
        BrowserSettings restored = new BrowserSettings(store, "http://127.0.0.1:9222");
        assertEquals("http://localhost:9333", restored.cdpEndpoint());

        // 显式清空落盘应覆盖非空配置文件默认值
        store.save(BrowserSettings.KEY_CDP_ENDPOINT, "");
        BrowserSettings cleared = new BrowserSettings(store, "http://127.0.0.1:9222");
        assertEquals("", cleared.cdpEndpoint());

        // 库中存在损坏值时回退到配置默认值
        store.save(BrowserSettings.KEY_CDP_ENDPOINT, "http://10.0.0.5:9222");
        BrowserSettings corrupted = new BrowserSettings(store, "http://127.0.0.1:9222");
        assertEquals("http://127.0.0.1:9222", corrupted.cdpEndpoint());
    }

    @Test
    void updatePersistsNormalizedValueAndPreservesPreviousStateOnFailure() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings settings = new BrowserSettings(store, "");

        assertEquals("http://127.0.0.1:9222", settings.updateCdpEndpoint(" http://127.0.0.1:9222/json/version "));
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertEquals("http://127.0.0.1:9222", store.find(BrowserSettings.KEY_CDP_ENDPOINT).orElseThrow());

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> settings.updateCdpEndpoint("http://10.0.0.5:9222"));
        assertTrue(error.getMessage().contains("回环"));
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertEquals("http://127.0.0.1:9222", store.find(BrowserSettings.KEY_CDP_ENDPOINT).orElseThrow());

        assertEquals("", settings.updateCdpEndpoint("   "));
        assertEquals("", settings.cdpEndpoint());
        assertEquals("", new BrowserSettings(store, "http://127.0.0.1:9222").cdpEndpoint());
    }
}
