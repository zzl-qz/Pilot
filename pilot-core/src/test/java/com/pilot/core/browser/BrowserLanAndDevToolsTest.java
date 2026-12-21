// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.Availability;
import com.pilot.core.workspace.PathValidator;

/** 受控 RFC1918 私有局域网放行、SSRF 红队边界拦截与只读 DevTools 探针单元测试。 */
class BrowserLanAndDevToolsTest {
    @TempDir
    Path workspace;

    private final StubBackend backend = new StubBackend();

    private BrowserTool tool() {
        return new BrowserTool(backend, "s-lan", new PathValidator(workspace)).withHostPolicy("", "");
    }

    @Test
    void hostPolicyAllowsExplicitRfc1918AndRejectsWildcardAndDeny() {
        for (String lan : List.of("192.168.1.130", "10.0.0.8", "172.16.0.1", "172.31.255.254")) {
            assertTrue(BrowserHostPolicy.isPrivateLanIpv4(lan), lan);
            assertFalse(BrowserHostPolicy.isHardBlockedHost(lan), lan);
        }
        assertTrue(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.130", ""));
        assertTrue(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.0/24", ""));
        assertTrue(BrowserHostPolicy.isPrivateLanHostAllowedByRules("10.20.30.40", "10.0.0.0/8", ""));
        assertTrue(BrowserHostPolicy.isPrivateLanHostAllowedByRules("172.20.1.2", "172.16.0.0/12", ""));
        assertTrue(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.*", ""));
        assertFalse(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "*", ""));
        assertFalse(
            BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.0.0/16", "192.168.1.130"));
        assertFalse(BrowserHostPolicy.isValidPrivateLanCidr("192.168.0.0/8"));
        assertFalse(BrowserHostPolicy.isValidPrivateLanCidr("169.254.0.0/16"));
    }

    @Test
    void hostPolicyRejectsBroadNonRfc1918AllowPatternsWhileKeepingBroadDeny() {
        for (String broadPattern : List.of("0.0.0.0/0", "192.168.0.0/8", "192.*", "172.*")) {
            assertFalse(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", broadPattern, ""),
                broadPattern);
            assertFalse(BrowserHostPolicy.isAllowedByPatterns(List.of(broadPattern), "192.168.1.130"), broadPattern);
        }
        assertFalse(BrowserHostPolicy.isPrivateLanHostAllowedByRules("172.16.0.1", "172.*", ""));
        assertFalse(BrowserHostPolicy.isAllowedByPatterns(List.of("172.*"), "172.16.0.1"));
        assertFalse(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.130", "0.0.0.0/0"));
        assertFalse(BrowserHostPolicy.isPrivateLanHostAllowedByRules("192.168.1.130", "192.168.1.130", "192.*"));
        assertTrue(BrowserHostPolicy.matchesAnyPattern("0.0.0.0/0", "192.168.1.130", true));
        assertTrue(BrowserHostPolicy.matchesAnyPattern("192.*", "192.168.1.130", true));
    }

    @Test
    void hostPolicyHardBlocksMetadataLinkLocalPublicBareIpAndObfuscatedIps() {
        List<String> blockedHosts = List.of("169.254.169.254", "169.254.0.1", "0.0.0.0", "fe80::1", "[fe80::1%eth0]",
            "::ffff:169.254.169.254", "::ffff:a9fe:a9fe", "0:0:0:0:0:ffff:169.254.169.254", "93.184.216.34", "8.8.8.8",
            "2606:2800:220:1:248:1893:25c8:1946", "172.15.0.1", "172.32.0.1", "012.0.0.1", "192.168.01.130",
            "3232235906");
        for (String blocked : blockedHosts) {
            assertTrue(BrowserHostPolicy.isHardBlockedHost(blocked), "必须硬拦截：" + blocked);
            assertFalse(BrowserHostPolicy.isAllowedByPatterns(List.of("*", blocked), blocked), "白名单不得放行：" + blocked);
        }
    }

    @Test
    void allowsRfc1918NavigationViaAllowlistOrExplicitApproval() {
        BrowserTool allowlisted = tool().withHostPolicy("192.168.1.0/24, 10.0.0.5", "192.168.1.99");
        assertFalse(allowlisted.confirm(Map.of("action", "navigate", "url", "http://192.168.1.130:8008/app")));
        assertEquals("ok", allowlisted.execute(Map.of("action", "navigate", "url", "http://192.168.1.130:8008/app")));
        assertEquals(true, backend.commands.getLast().get("approvedPrivateLan"));
        assertEquals("192.168.1.130", backend.commands.getLast().get("approvedHost"));
        assertTrue(
            allowlisted.execute(Map.of("action", "navigate", "url", "http://192.168.1.99:8008/")).startsWith("ERROR:"));

        BrowserTool strict = tool();
        assertTrue(
            strict.execute(Map.of("action", "navigate", "url", "http://192.168.1.130:8008/")).startsWith("ERROR:"));
        Map<String, Object> approved = Map.of("action", "navigate", "url", "http://192.168.1.130:8008/orders",
            "external", true, "purpose", "验证局域网测试机订单页");
        assertTrue(strict.confirm(approved));
        assertEquals("192.168.1.130", strict.approvalBinding(approved).get("browserDomain"));
        assertEquals("ok", strict.execute(approved));
    }

    @Test
    void hardBlocksSsrfCredentialUrlsAndLanPaymentPages() {
        BrowserTool strict = tool();
        int before = backend.commands.size();
        for (String redlineUrl : List.of("http://169.254.169.254/latest/meta-data/", "https://169.254.169.254/",
            "http://[fe80::1]/", "http://[::ffff:169.254.169.254]/", "http://93.184.216.34/", "https://8.8.8.8/",
            "http://user:pass@192.168.1.130:8008/", "http://user:pass@localhost:3000/")) {
            assertTrue(strict.execute(Map.of("action", "navigate", "url", redlineUrl)).startsWith("ERROR:"),
                redlineUrl);
            Map<String, Object> extArgs =
                Map.of("action", "navigate", "url", redlineUrl, "external", true, "purpose", "p");
            assertTrue(strict.execute(extArgs).startsWith("ERROR:"), redlineUrl);
        }
        assertEquals(before, backend.commands.size());
        String badPathUrl = "http://192.168.1.130:8008/checkout/confirm";
        backend.currentUrl = badPathUrl;
        assertTrue(tool().withHostPolicy("192.168.1.130", "").execute(Map.of("action", "click", "ref", "e1"))
            .contains("handoff"));
    }

    @Test
    void networkDetailIsReadOnlySubagentSafeAndValidatesRequestId() {
        BrowserTool subagentTool = tool().withAllowEvaluate(false);
        backend.paused = true;
        Map<String, Object> detailArgs = Map.of("action", "network_detail", "requestId", "req-12", "maxBodyChars", 800);
        assertTrue(subagentTool.readOnly(detailArgs));
        assertFalse(subagentTool.localInteraction(detailArgs));
        assertFalse(subagentTool.confirm(detailArgs));
        assertEquals("ok", subagentTool.execute(detailArgs));
        assertEquals(Map.of("op", "network_detail", "requestId", "req-12", "maxBodyChars", 800),
            backend.commands.getLast());
        assertEquals("ok", subagentTool.execute(Map.of("action", "network", "requestId", "req-5")));
        assertTrue(subagentTool.execute(Map.of("action", "network_detail")).startsWith("ERROR:"));
        assertTrue(
            subagentTool.execute(Map.of("action", "network_detail", "requestId", "../etc")).startsWith("ERROR:"));
        assertTrue(subagentTool.execute(Map.of("action", "network_detail", "requestId", "req-1", "maxBodyChars", 50000))
            .startsWith("ERROR:"));
    }

    @Test
    void inspectElementIsReadOnlySubagentSafeAndRejectsArbitraryScripts() {
        BrowserTool subagentTool = tool().withAllowEvaluate(false);
        backend.paused = true;
        Map<String, Object> probeArgs = Map.of("action", "inspect_element", "ref", "e7", "frame", "f1");
        assertTrue(subagentTool.readOnly(probeArgs));
        assertFalse(subagentTool.localInteraction(probeArgs));
        assertFalse(subagentTool.confirm(probeArgs));
        assertEquals("ok", subagentTool.execute(probeArgs));
        assertEquals(Map.of("op", "inspect_element", "ref", "e7", "frame", "f1"), backend.commands.getLast());

        int beforeErrors = backend.commands.size();
        assertTrue(subagentTool.execute(Map.of("action", "inspect_element")).startsWith("ERROR:"));
        assertTrue(subagentTool.execute(Map.of("action", "inspect_element", "ref", "e7", "expression", "1"))
            .startsWith("ERROR:"));
        assertTrue(subagentTool.execute(Map.of("action", "inspect_element", "ref", "e7", "script", "return 1"))
            .startsWith("ERROR:"));
        assertEquals(beforeErrors, backend.commands.size());
    }

    @Test
    void schemaExposesProbesAndBatchEnforcesLanBoundary() {
        BrowserTool allowlisted = tool().withHostPolicy("192.168.1.0/24", "").withAllowEvaluate(false);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>)allowlisted.parameters().get("properties");
        @SuppressWarnings("unchecked")
        List<String> actions = (List<String>)((Map<String, Object>)props.get("action")).get("enum");
        assertTrue(actions.containsAll(List.of("network_detail", "inspect_element")));
        assertFalse(actions.contains("evaluate"));
        String batchOk = allowlisted.execute(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "navigate", "url", "http://192.168.1.130:8008/"),
                Map.of("action", "inspect_element", "ref", "e1"),
                Map.of("action", "network_detail", "requestId", "req-1"))));
        assertTrue(batchOk.contains("已完成批量操作 3/3 步"), batchOk);
        String crossHost = allowlisted.execute(Map.of("action", "batch", "steps",
            List.of(Map.of("action", "navigate", "url", "http://192.168.1.130:8008/"),
                Map.of("action", "navigate", "url", "http://192.168.1.131:8008/"))));
        assertTrue(crossHost.startsWith("ERROR:") && crossHost.contains("越过已放行局域网主机边界"), crossHost);
    }

    @Test
    void crossPlatformOutputPathRejectsTraversalAndSensitiveNames() {
        BrowserTool allowlisted = tool().withHostPolicy("192.168.1.0/24", "");
        for (String badPath : List.of("..\\escape.png", "sub\\..\\..\\outside.png", ".env.png", "secret.png")) {
            assertTrue(allowlisted.execute(Map.of("action", "screenshot", "outputPath", badPath)).startsWith("ERROR:"));
        }
    }

    private static final class StubBackend implements BrowserBackend {
        private final List<Map<String, Object>> commands = new ArrayList<>();
        private String currentUrl;
        private boolean paused;

        @Override
        public Availability availability() {
            return Availability.ready();
        }

        @Override
        public String currentUrl(String sessionId) {
            return currentUrl;
        }

        @Override
        public boolean interactionsPaused(String sessionId) {
            return paused;
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            commands.add(new LinkedHashMap<>(command));
            if ("navigate".equals(command.get("op")) && command.get("url") instanceof String targetUrl) {
                currentUrl = targetUrl;
            }
            return new Reply("ok", null, currentUrl == null ? Map.of() : Map.of("url", currentUrl, "title", "LAN"));
        }

        @Override
        public void closeSession(String sessionId) {
        }
    }
}
