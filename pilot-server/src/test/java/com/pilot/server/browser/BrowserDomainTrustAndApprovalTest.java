package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.message.ToolNames;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.ApprovalController;
import com.pilot.server.store.InMemorySettingsStore;

/**
 * 验证浏览器子代理核心产品契约：
 * 1. 非白名单站点三档审批（仅本次允许 / 本次对话允许该域名 / 始终允许）；
 * 2. 专用轻量 browserModel 优先级解析与持久化。
 */
class BrowserDomainTrustAndApprovalTest {

    @Test
    void approvalControllerAppliesThreeTierBrowserDomainScopesAtomically() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings browserSettings = new BrowserSettings(store, "");
        BrowserDomainTrustStore domainTrust = new BrowserDomainTrustStore(store, browserSettings);
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        ApprovalController controller = new ApprovalController(broker);
        controller.setBrowserDomainTrust(domainTrust);

        // 1. 仅本次允许：放行当前调用，域名不加入白名单
        CompletableFuture<Boolean> onceFuture =
            broker.register("ses_a", "call_once", ToolNames.BROWSER, "访问 once.example",
                Map.of("browserAction", "navigate", "browserDomain", "once.example", "browserDomainApproval", true));
        controller.resolve("call_once", new ApprovalController.ApprovalRequest(true, null, "once"));
        assertTrue(onceFuture.join());
        assertFalse(domainTrust.isDomainAllowed("ses_a", "once.example"));

        // 2. 本次对话允许该域名：仅对当前会话生效，跨会话与重启后失效
        CompletableFuture<Boolean> sessionFuture =
            broker.register("ses_a", "call_ses", ToolNames.BROWSER, "访问 session.example",
                Map.of("browserAction", "navigate", "browserDomain", "session.example", "browserDomainApproval", true));
        controller.resolve("call_ses", new ApprovalController.ApprovalRequest(true, null, "session_domain"));
        assertTrue(sessionFuture.join());
        assertTrue(domainTrust.isDomainAllowed("ses_a", "session.example"));
        assertTrue(domainTrust.isDomainAllowed("ses_a::browser::bagent_1", "session.example"), "子代理通道自动继承父会话白名单");
        assertFalse(domainTrust.isDomainAllowed("ses_b", "session.example"), "其他会话不得共享会话级域名放行");
        domainTrust.clearSession("ses_a");
        assertFalse(domainTrust.isDomainAllowed("ses_a", "session.example"));

        // 3. 始终允许：持久化落盘，新会话与重启后依然有效
        CompletableFuture<Boolean> alwaysFuture = broker.register("ses_a", "call_always", ToolNames.BROWSER,
            "访问 docs.example.org",
            Map.of("browserAction", "navigate", "browserDomain", "docs.example.org", "browserDomainApproval", true));
        controller.resolve("call_always", new ApprovalController.ApprovalRequest(true, null, "always_domain"));
        assertTrue(alwaysFuture.join());
        assertTrue(domainTrust.isDomainAllowed("ses_b", "docs.example.org"));

        BrowserDomainTrustStore restarted = new BrowserDomainTrustStore(store, browserSettings);
        assertTrue(restarted.isDomainAllowed("ses_c", "docs.example.org"));
        assertEquals(List.of("docs.example.org"), restarted.trustedDomains());

        restarted.updateTrustedDomains("");
        assertFalse(restarted.isDomainAllowed("ses_c", "docs.example.org"));

        // 4. 私有局域网显式白名单放行（含 CIDR），裸 * 不放行私网，云元数据/链路本地/公网裸 IP 始终拒绝
        BrowserDomainTrustStore lanStore = new BrowserDomainTrustStore(new InMemorySettingsStore(),
            new BrowserSettings(new InMemorySettingsStore(), ""), "*, 192.168.1.0/24");
        assertTrue(lanStore.isDomainAllowed("ses_a", "192.168.1.130"));
        assertFalse(lanStore.isDomainAllowed("ses_a", "10.0.0.5"), "裸 * 不得放行未显式列出的私网 IP");
        assertFalse(lanStore.isDomainAllowed("ses_a", "169.254.169.254"));
        assertFalse(lanStore.isDomainAllowed("ses_a", "fe80::1"));
        assertFalse(lanStore.isDomainAllowed("ses_a", "::ffff:169.254.169.254"));
        assertFalse(lanStore.isDomainAllowed("ses_a", "93.184.216.34"));
    }

    @Test
    void modelSettingsPersistsDedicatedLightBrowserModelWithFallbackPriority() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        ModelProperties defaults =
            new ModelProperties("env-key", "https://api.example.com/v1", "claude-sonnet-4-5", List.of());
        ModelSettings settings = new ModelSettings(defaults, store);

        assertEquals("", settings.snapshot().browserModel());
        assertEquals("", settings.snapshot().effectiveBrowserModel());

        settings.updateChild("claude-haiku-4-5");
        assertEquals("claude-haiku-4-5", settings.snapshot().effectiveBrowserModel(),
            "未单独配 browserModel 时回退 childModel");

        settings.updateBrowserModel("gemini-2.5-flash");
        assertEquals("gemini-2.5-flash", settings.snapshot().browserModel());
        assertEquals("gemini-2.5-flash", settings.snapshot().effectiveBrowserModel(), "browserModel 优先于 childModel");

        ModelSettings restarted = new ModelSettings(defaults, store);
        assertEquals("gemini-2.5-flash", restarted.snapshot().browserModel());

        restarted.updateBrowserModel("");
        assertEquals("claude-haiku-4-5", restarted.snapshot().effectiveBrowserModel());
    }
}
