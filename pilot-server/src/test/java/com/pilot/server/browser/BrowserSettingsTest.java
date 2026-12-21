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

    @Test
    void persistentProfileUsesConfigDefaultRestoresSavedValueAndHandlesCorruption() {
        BrowserSettings defaultFalse = new BrowserSettings(new InMemorySettingsStore(), "", false);
        assertFalse(defaultFalse.persistentProfile());

        BrowserSettings defaultTrue = new BrowserSettings(new InMemorySettingsStore(), "", true);
        assertTrue(defaultTrue.persistentProfile());

        InMemorySettingsStore store = new InMemorySettingsStore();
        assertTrue(new BrowserSettings(store, "", false).updatePersistentProfile(true));
        assertEquals("true", store.find(BrowserSettings.KEY_PERSISTENT_PROFILE).orElseThrow());
        assertTrue(new BrowserSettings(store, "", false).persistentProfile());

        // 库中保存的 false 覆盖配置默认值 true
        store.save(BrowserSettings.KEY_PERSISTENT_PROFILE, "false");
        assertFalse(new BrowserSettings(store, "", true).persistentProfile());

        // 损坏值回退到配置默认值
        store.save(BrowserSettings.KEY_PERSISTENT_PROFILE, "not-a-bool");
        assertTrue(new BrowserSettings(store, "", true).persistentProfile());
        assertFalse(new BrowserSettings(store, "", false).persistentProfile());
    }

    @Test
    void normalizesDeduplicatesFiltersAndCapsAllowHosts() {
        assertEquals("", BrowserSettings.normalizeAllowHosts(null));
        assertEquals("", BrowserSettings.normalizeAllowHosts("  ,  "));
        assertEquals("github.com,*.example.com,*,localhost,127.0.0.1",
            BrowserSettings.normalizeAllowHosts(" GitHub.COM., *.Example.com.. , *, LOCALHOST, 127.0.0.1，github.com "));

        // 过滤含协议、路径、端口、非法通配或危险字符的条目
        assertEquals("ok-1.example.org,*.sub.test", BrowserSettings.normalizeAllowHosts(
            "https://evil.com foo/bar a.com:8080 *. ** *.*.com -bad.com bad-.com a..b.com <script> ok-1.example.org *.sub.test"));

        // 支持 RFC1918 私有局域网 IP、CIDR 与前缀通配，同时剔除云元数据、过宽网段与公网裸 IP
        assertEquals("192.168.1.130,192.168.0.0/16,10.0.0.0/8,172.16.0.0/12,192.168.1.*",
            BrowserSettings.normalizeAllowHosts(
                "192.168.1.130 192.168.0.0/16 10.0.0.0/8 172.16.0.0/12 192.168.1.* 169.254.169.254 169.254.0.0/16 192.168.0.0/8 8.8.8.8"));

        // 最多保留 64 项
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            many.append("host").append(i).append(".example.com ");
        }
        String capped = BrowserSettings.normalizeAllowHosts(many.toString());
        String[] parts = capped.split(",");
        assertEquals(64, parts.length);
        assertEquals("host0.example.com", parts[0]);
        assertEquals("host63.example.com", parts[63]);
    }

    @Test
    void batchUpdateAppliesNonNullFieldsAtomicallyAndPreservesStateOnError() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings settings = new BrowserSettings(store, "", false);

        settings.update("http://127.0.0.1:9222/json/version", true, "GitHub.com, *.Example.com.");
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertTrue(settings.persistentProfile());
        assertEquals("github.com,*.example.com", settings.cdpAllowHosts());

        // 仅更新单个字段，null 字段保留原值
        settings.update(null, false, null);
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertFalse(settings.persistentProfile());
        assertEquals("github.com,*.example.com", settings.cdpAllowHosts());
        assertEquals("cdp", settings.engineMode());

        // 切换至 Ego 桥接模式并校验重启恢复；拒绝非法模式与无端点的 CDP 模式
        settings.update(null, null, null, "ego");
        assertEquals("ego", settings.engineMode());
        assertEquals("ego", new BrowserSettings(store, "", false).engineMode());
        assertThrows(IllegalArgumentException.class, () -> settings.update(null, null, null, "firefox"));
        assertThrows(IllegalArgumentException.class, () -> settings.update("", null, null, "cdp"));
        assertEquals("ego", settings.engineMode());
        settings.update(null, null, null, "cdp");
        assertEquals("cdp", settings.engineMode());

        // 重启后全部恢复
        BrowserSettings restored = new BrowserSettings(store, "", true);
        assertEquals("http://127.0.0.1:9222", restored.cdpEndpoint());
        assertFalse(restored.persistentProfile());
        assertEquals("github.com,*.example.com", restored.cdpAllowHosts());

        // 端点校验失败时不得产生部分写入
        assertThrows(IllegalArgumentException.class,
            () -> settings.update("http://10.0.0.5:9222", true, "changed.com"));
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertFalse(settings.persistentProfile());
        assertEquals("github.com,*.example.com", settings.cdpAllowHosts());
    }
}
