package com.pilot.server.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.model.ModelRuntimeSettings;
import com.pilot.server.store.InMemorySettingsStore;

import tools.jackson.databind.ObjectMapper;

/** 联网搜索运行时设置与解析协作者单测：参数校验、跨源凭据防泄漏、只读探测叠加与代理辅助。 */
class WebSearchSettingsTest {

    @Test
    void rejectsNullConstructorArgumentsAndNullUpdateCommand() {
        var defaults = new WebSearchProperties(false, null, null, null);
        var store = new InMemorySettingsStore();

        assertThrows(IllegalArgumentException.class, () -> new WebSearchSettings(null, store));
        assertThrows(IllegalArgumentException.class, () -> new WebSearchSettings(defaults, null));

        var settings = new WebSearchSettings(defaults, store);
        assertThrows(IllegalArgumentException.class, () -> settings.update(null));
    }

    @Test
    void clearsStoredApiKeyWhenOutboundEndpointOrProxyRedirectsWithoutNewKey() {
        var defaults = new WebSearchProperties(false, null, null, null);
        var store = new InMemorySettingsStore();
        var settings = new WebSearchSettings(defaults, store);

        settings.update(new WebSearchSettings.UpdateCommand("bocha", "sk-bocha-origin-secret", false,
            "https://api.bochaai.com/v1", null, true, false, ""));
        assertEquals("sk-bocha-origin-secret", settings.snapshot().activeApiKey());

        // 同源路径变更应保留既有密钥
        settings.update(new WebSearchSettings.UpdateCommand("bocha", null, false, "https://api.bochaai.com/v2", null,
            null, null, null));
        assertEquals("sk-bocha-origin-secret", settings.snapshot().activeApiKey());

        // 只读探测跨源端点且未传新密钥时，不得携带已保存密钥
        WebSearchConfig probe = settings.probeConfig(new WebSearchSettings.UpdateCommand("bocha", null, false,
            "https://evil.example/bocha", null, null, null, null), WebSearchConfig.PublicSources.DEFAULT);
        assertEquals("", probe.resolveApiKey(WebSearchProvider.BOCHA));
        assertEquals("sk-bocha-origin-secret", settings.snapshot().activeApiKey());

        // 持久化跨源端点重定向且未提供新密钥时自动清空已保存密钥
        settings.update(new WebSearchSettings.UpdateCommand("bocha", null, false, "https://proxy.corp/bocha", null,
            null, null, null));
        assertEquals("", settings.snapshot().activeApiKey());

        // 重新设置密钥后修改代理重定向，同样清空旧密钥
        settings.update(new WebSearchSettings.UpdateCommand("bocha", "sk-bocha-new-secret", false, null, null, null,
            null, ""));
        assertEquals("sk-bocha-new-secret", settings.snapshot().activeApiKey());
        settings.update(new WebSearchSettings.UpdateCommand("bocha", null, false, null, null, null, null,
            "http://127.0.0.1:7890"));
        assertEquals("", settings.snapshot().activeApiKey());
    }

    @Test
    void resolvesProxyParsingMaskingNoticesAndTemporaryClientLifecycle() {
        assertEquals("", WebSearchSettingsResolver.maskProxy(""));
        assertEquals("http://127.0.0.1:7890", WebSearchSettingsResolver.maskProxy("http://127.0.0.1:7890"));
        assertEquals("http://alice:***@proxy.example:7890",
            WebSearchSettingsResolver.maskProxy("http://alice:s3cr3t@proxy.example:7890"));
        assertEquals("[REDACTED]", WebSearchSettingsResolver.maskProxy("://invalid uri"));

        assertTrue(WebSearchSettingsResolver.proxyNoticeFor("socks5://127.0.0.1:1080").contains("SOCKS5"));
        assertTrue(WebSearchSettingsResolver.proxyNoticeFor("socks5h://127.0.0.1:1080").contains("SOCKS5"));
        assertEquals("", WebSearchSettingsResolver.proxyNoticeFor("http://127.0.0.1:7890"));

        InetSocketAddress httpDefault = WebSearchSettingsResolver.parseHttpProxyAddress("http://proxy.local");
        assertNotNull(httpDefault);
        assertEquals("proxy.local", httpDefault.getHostString());
        assertEquals(80, httpDefault.getPort());

        InetSocketAddress httpsDefault = WebSearchSettingsResolver.parseHttpProxyAddress("https://proxy.local");
        assertNotNull(httpsDefault);
        assertEquals(443, httpsDefault.getPort());

        assertNull(WebSearchSettingsResolver.parseHttpProxyAddress("socks5://127.0.0.1:1080"));
        assertTrue(WebSearchSettingsResolver.isLoopbackHost("localhost"));
        assertTrue(WebSearchSettingsResolver.isLoopbackHost("127.0.0.1"));
        assertTrue(WebSearchSettingsResolver.isLoopbackHost("::1"));
        assertTrue(WebSearchSettingsResolver.isLoopbackHost("[::1]"));
        assertFalse(WebSearchSettingsResolver.isLoopbackHost("api.bochaai.com"));

        var settings = new WebSearchSettings(new WebSearchProperties(false, null, null, null),
            new InMemorySettingsStore());
        assertNull(settings.createTemporaryClientIfNeeded(""));
        HttpClient temp = settings.createTemporaryClientIfNeeded("http://127.0.0.1:7890");
        assertNotNull(temp);
        temp.close();
    }

    @Test
    void restoresFallbackWhenStoredProviderInvalidAndClearsProviderKeys() {
        var store = new InMemorySettingsStore();
        store.save(WebSearchSettingsResolver.KEY_PROVIDER, "unknown-provider");
        store.save(WebSearchSettingsResolver.providerKeySlot(WebSearchProvider.TAVILY), "tvly-secret-123");
        var settings = new WebSearchSettings(new WebSearchProperties(false, null, null, null), store);

        assertEquals(WebSearchProvider.AUTO, settings.snapshot().provider());
        assertEquals("tvly", settings.snapshot().activeApiKey().substring(0, 4));
        assertEquals("tavily", settings.snapshot().effectiveProviderId());

        settings.clearApiKey("tavily");
        assertEquals("", settings.snapshot().activeApiKey());
        assertEquals("searxng", settings.snapshot().effectiveProviderId());
    }

    @Test
    void controllerValidatesDependenciesAndHandlesReadUpdateClearAndMissingRuntime() {
        var settings = new WebSearchSettings(new WebSearchProperties(false, null, null, null),
            new InMemorySettingsStore());
        var mapper = new ObjectMapper();
        var beanFactory = new StaticListableBeanFactory();
        ObjectProvider<LocalSearchRuntime> emptyRuntime = beanFactory.getBeanProvider(LocalSearchRuntime.class);
        ObjectProvider<ModelRuntimeSettings> emptyModel = beanFactory.getBeanProvider(ModelRuntimeSettings.class);

        assertThrows(IllegalArgumentException.class,
            () -> new WebSearchSettingsController(null, mapper, emptyRuntime, emptyModel));
        assertThrows(IllegalArgumentException.class,
            () -> new WebSearchSettingsController(settings, null, emptyRuntime, emptyModel));

        var controller = new WebSearchSettingsController(settings, mapper, emptyRuntime, emptyModel);
        WebSearchSettings.View initial = controller.get();
        assertEquals("auto", initial.provider());
        assertFalse(initial.apiKeySet());

        ResponseStatusException badBody =
            assertThrows(ResponseStatusException.class, () -> controller.update(null));
        assertEquals(HttpStatus.BAD_REQUEST, badBody.getStatusCode());

        WebSearchSettings.View updated = controller.update(new WebSearchSettingsController.UpdateRequest("bocha",
            "sk-bocha-controller-test", false, "https://api.bochaai.com/v1", null, false, true, ""));
        assertEquals("bocha", updated.provider());
        assertTrue(updated.apiKeySet());
        assertTrue(updated.preferPilotSearch());
        assertFalse(updated.apiKeyMasked().contains("controller-test"));

        WebSearchSettings.View cleared = controller.clearApiKey("bocha");
        assertFalse(cleared.apiKeySet());

        ResponseStatusException missingRuntime =
            assertThrows(ResponseStatusException.class, controller::restartLocal);
        assertEquals(HttpStatus.BAD_REQUEST, missingRuntime.getStatusCode());
    }
}
