package com.pilot.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RemoteDeviceTokenTest {
    @TempDir
    Path data;

    private static final String MASTER_TOKEN = "master-static-secret";

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-11T09:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private record Fixture(MutableClock clock, InMemorySettingsStore store, RemoteDeviceTokenService tokens,
        RemoteAccessFilter filter, RemoteAccessController controller) {
    }

    private Fixture tokenFixture() {
        MutableClock clock = new MutableClock();
        InMemorySettingsStore store = new InMemorySettingsStore();
        RemoteDeviceTokenService tokens = new RemoteDeviceTokenService(store, JsonMapper.builder().build(), clock);
        SecurityProperties props = new SecurityProperties("token", MASTER_TOKEN, null, 0, false);
        RemoteAccessFilter filter = new RemoteAccessFilter(props,
            new AccessAudit(new PilotDataDir(data.toString()), props), new LocalControlGuard(false, false), tokens);
        return new Fixture(clock, store, tokens, filter, new RemoteAccessController(props, tokens));
    }

    private MockHttpServletRequest remoteRequest(String method, String path) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setRemoteAddr("192.168.1.42");
        req.setScheme("https");
        req.setSecure(true);
        req.addHeader("Host", "pilot.test");
        req.addHeader("Origin", "https://pilot.test");
        req.addHeader("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/131.0");
        return req;
    }

    private MockHttpServletResponse run(RemoteAccessFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private String pairViaConnect(Fixture fixture, String hint) throws Exception {
        RemoteDeviceTokenService.Invite invite = fixture.tokens().createInvite(hint, "https://pilot.test");
        MockHttpServletRequest connect = remoteRequest("GET", "/connect");
        connect.setParameter("code", invite.code());
        MockHttpServletResponse res = run(fixture.filter(), connect);
        assertEquals(302, res.getStatus());
        return extractCookieValue(res.getHeader("Set-Cookie"), RemoteAccessFilter.COOKIE_NAME);
    }

    private String pairViaExchangeApi(Fixture fixture, String deviceName) throws Exception {
        RemoteDeviceTokenService.Invite invite = fixture.tokens().createInvite("", "https://pilot.test");
        MockHttpServletRequest exchange = remoteRequest("POST", "/api/access/exchange");
        exchange.setContentType("application/json");
        exchange.setContent(("{\"code\":\"" + invite.code() + "\",\"deviceName\":\"" + deviceName + "\"}")
            .getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res = run(fixture.filter(), exchange);
        assertEquals(200, res.getStatus());
        return extractCookieValue(res.getHeader("Set-Cookie"), RemoteAccessFilter.COOKIE_NAME);
    }

    private void assertFilterAllows(RemoteAccessFilter filter, MockHttpServletRequest request) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertEquals(request, chain.getRequest());
    }

    private static String extractCookieValue(String setCookieHeader, String name) {
        assertNotNull(setCookieHeader, "Expected Set-Cookie header");
        String prefix = name + "=";
        int start = setCookieHeader.indexOf(prefix);
        assertTrue(start >= 0, "Cookie " + name + " missing in " + setCookieHeader);
        int valueStart = start + prefix.length();
        int end = setCookieHeader.indexOf(';', valueStart);
        return end < 0 ? setCookieHeader.substring(valueStart) : setCookieHeader.substring(valueStart, end);
    }

    @Test
    void oneTimeCodeExchangesForPerDeviceCookieAndPreventsReplayAndExpiry() throws Exception {
        Fixture fixture = tokenFixture();
        RemoteDeviceTokenService.Invite invite = fixture.tokens().createInvite("客厅 iPad", "https://pilot.test");
        assertTrue(invite.pairUrl().startsWith("https://pilot.test/connect?code="));
        assertEquals(fixture.clock().now.plus(Duration.ofMinutes(5)), invite.expiresAt());

        // 首次访问 /connect?code=... 交换独立可撤销的设备会话 Cookie 并重定向到首页
        MockHttpServletRequest connect = remoteRequest("GET", "/connect");
        connect.setParameter("code", invite.code());
        MockHttpServletResponse exchanged = run(fixture.filter(), connect);
        assertEquals(302, exchanged.getStatus());
        assertEquals("/", exchanged.getRedirectedUrl());
        String setCookie = exchanged.getHeader("Set-Cookie");
        assertTrue(setCookie.contains("HttpOnly; SameSite=Strict"));
        assertTrue(setCookie.contains("; Secure"));
        String deviceToken = extractCookieValue(setCookie, RemoteAccessFilter.COOKIE_NAME);
        assertTrue(deviceToken.startsWith(RemoteDeviceTokenService.TOKEN_PREFIX));
        assertNotEquals(MASTER_TOKEN, deviceToken);

        // SettingsStore 中仅存 SHA-256 哈希，不落明文令牌
        String persistedJson = fixture.store().find(RemoteDeviceTokenService.SETTINGS_KEY).orElse("");
        assertFalse(persistedJson.contains(deviceToken), "不得把设备明文令牌落盘");
        assertTrue(persistedJson.contains(RemoteDeviceTokenService.sha256Hex(deviceToken)));

        // 重放同一一次性配对码必须被拒绝
        MockHttpServletRequest replay = remoteRequest("GET", "/connect");
        replay.setParameter("code", invite.code());
        MockHttpServletResponse replayRes = run(fixture.filter(), replay);
        assertEquals(401, replayRes.getStatus());
        assertNull(replayRes.getHeader("Set-Cookie"));

        // 超过 5 分钟 TTL 的配对码通过 POST /api/access/exchange 也必须被拒绝
        RemoteDeviceTokenService.Invite expiring = fixture.tokens().createInvite("过期设备", "https://pilot.test");
        fixture.clock().now = fixture.clock().now.plus(Duration.ofMinutes(5));
        MockHttpServletRequest expiredReq = remoteRequest("POST", "/api/access/exchange");
        expiredReq.setContentType("application/json");
        expiredReq.setContent(
            ("{\"code\":\"" + expiring.code() + "\",\"deviceName\":\"Late\"}").getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse expiredRes = run(fixture.filter(), expiredReq);
        assertEquals(401, expiredRes.getStatus());
        assertNull(expiredRes.getHeader("Set-Cookie"));
    }

    @Test
    void perDeviceAuthSupportsAllTokenCarriersAndReportsStatus() throws Exception {
        Fixture fixture = tokenFixture();
        String tokenA = pairViaConnect(fixture, "办公室 MacBook");
        fixture.clock().now = fixture.clock().now.plusSeconds(30);

        MockHttpServletRequest viaCookie = remoteRequest("GET", "/api/sessions");
        viaCookie.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenA));
        assertFilterAllows(fixture.filter(), viaCookie);

        var statusA = fixture.controller().status(viaCookie).getBody();
        assertNotNull(statusA);
        assertEquals("token", statusA.mode());
        assertTrue(statusA.remoteModeEnabled());
        assertTrue(statusA.remoteDeviceAuthenticated());
        assertEquals("办公室 MacBook", statusA.currentDeviceName());
        assertEquals(1, statusA.activeDeviceCount());

        MockHttpServletRequest viaBearer = remoteRequest("GET", "/api/sessions");
        viaBearer.addHeader("Authorization", "Bearer " + tokenA);
        assertFilterAllows(fixture.filter(), viaBearer);

        MockHttpServletRequest viaHeader = remoteRequest("GET", "/api/sessions");
        viaHeader.addHeader("X-Pilot-Token", tokenA);
        assertFilterAllows(fixture.filter(), viaHeader);

        // ?token=<deviceToken> 访问首页应写入该设备自身令牌，绝不泄露主静态令牌
        MockHttpServletRequest viaQuery = remoteRequest("GET", "/");
        viaQuery.setParameter("token", tokenA);
        MockHttpServletResponse queryRes = run(fixture.filter(), viaQuery);
        assertEquals(302, queryRes.getStatus());
        assertEquals(tokenA, extractCookieValue(queryRes.getHeader("Set-Cookie"), RemoteAccessFilter.COOKIE_NAME));
    }

    @Test
    void revokingOneDeviceOrLoggingOutDoesNotDisruptOtherDevices() throws Exception {
        Fixture fixture = tokenFixture();
        String tokenA = pairViaConnect(fixture, "办公室 MacBook");
        String tokenB = pairViaExchangeApi(fixture, "测试手机");
        assertNotEquals(tokenA, tokenB);

        MockHttpServletRequest reqA = remoteRequest("GET", "/api/sessions");
        reqA.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenA));
        assertFilterAllows(fixture.filter(), reqA);
        String deviceIdA = fixture.controller().status(reqA).getBody().currentDeviceId();

        // 撤销设备 A 后，设备 A 下一跳立刻 401，设备 B 保持正常访问
        var revokeRes = fixture.controller().revokeDevice(deviceIdA).getBody();
        assertNotNull(revokeRes);
        assertTrue(revokeRes.revoked());
        assertEquals(1, revokeRes.activeDeviceCount());

        MockHttpServletRequest revokedA = remoteRequest("GET", "/api/sessions");
        revokedA.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenA));
        assertEquals(401, run(fixture.filter(), revokedA).getStatus());

        MockHttpServletRequest stillValidB = remoteRequest("GET", "/api/sessions");
        stillValidB.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenB));
        assertFilterAllows(fixture.filter(), stillValidB);

        // 设备 B 主动退出登录同时撤销自身会话并过期 Cookie
        MockHttpServletRequest logoutB = remoteRequest("POST", "/api/access/logout");
        logoutB.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenB));
        MockHttpServletResponse logoutRes = run(fixture.filter(), logoutB);
        assertEquals(204, logoutRes.getStatus());
        assertTrue(logoutRes.getHeader("Set-Cookie").contains("Max-Age=0"));
        assertEquals(0, fixture.tokens().activeDeviceCount());

        MockHttpServletRequest afterLogoutB = remoteRequest("GET", "/api/sessions");
        afterLogoutB.setCookies(new Cookie(RemoteAccessFilter.COOKIE_NAME, tokenB));
        assertEquals(401, run(fixture.filter(), afterLogoutB).getStatus());
    }

    @Test
    void localModeAllowsPreviewInviteAndStatusWhileGuardingRemoteExchange() throws Exception {
        MutableClock clock = new MutableClock();
        RemoteDeviceTokenService tokens =
            new RemoteDeviceTokenService(new InMemorySettingsStore(), JsonMapper.builder().build(), clock);
        SecurityProperties localProps = new SecurityProperties("local", "", null, 0, false);
        RemoteAccessFilter filter =
            new RemoteAccessFilter(localProps, new AccessAudit(new PilotDataDir(data.toString()), localProps),
                new LocalControlGuard(false, false), tokens);
        RemoteAccessController controller = new RemoteAccessController(localProps, tokens);

        MockHttpServletRequest localReq = new MockHttpServletRequest("POST", "/api/access/remote/invite");
        localReq.setRemoteAddr("127.0.0.1");
        localReq.addHeader("Host", "127.0.0.1:9999");

        var inviteRes = controller.createInvite(localReq, new RemoteAccessController.InviteRequest("测试预览")).getBody();
        assertNotNull(inviteRes);
        assertEquals("local", inviteRes.mode());
        assertFalse(inviteRes.remoteModeEnabled());
        assertTrue(inviteRes.pairUrl().contains("/connect?code=" + inviteRes.code()));
        assertFalse(inviteRes.notice().isBlank());

        var status = controller.status(localReq).getBody();
        assertNotNull(status);
        assertEquals("local", status.mode());
        assertFalse(status.remoteModeEnabled());
        assertTrue(status.localMachineOnly());

        // local 模式下无论本机回环还是远端地址都不能换取远程设备令牌
        MockHttpServletRequest localExchange = new MockHttpServletRequest("GET", "/connect");
        localExchange.setRemoteAddr("127.0.0.1");
        localExchange.addHeader("Host", "127.0.0.1:9999");
        localExchange.setParameter("code", inviteRes.code());
        MockHttpServletResponse localExchangeRes = run(filter, localExchange);
        assertEquals(403, localExchangeRes.getStatus());
        assertNull(localExchangeRes.getHeader("Set-Cookie"));

        MockHttpServletRequest remoteExchange = remoteRequest("POST", "/api/access/exchange");
        remoteExchange.setContentType("application/json");
        remoteExchange.setContent(("{\"code\":\"" + inviteRes.code() + "\"}").getBytes(StandardCharsets.UTF_8));
        assertEquals(403, run(filter, remoteExchange).getStatus());
    }

    @Test
    void persistedDevicesReloadAcrossInstancesAndExchangeResponsePreservesWireKeys() throws Exception {
        Fixture fixture = tokenFixture();
        RemoteDeviceTokenService.Invite invite = fixture.tokens().createInvite("", "https://pilot.test");
        MockHttpServletRequest exchange = remoteRequest("POST", "/api/access/exchange");
        exchange.setContentType("application/json");
        exchange.setContent(("{\"code\":\"" + invite.code() + "\",\"deviceName\":\"冷启验证机\"}")
            .getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse exchangeRes = run(fixture.filter(), exchange);
        assertEquals(200, exchangeRes.getStatus());

        JsonMapper mapper = JsonMapper.builder().build();
        JsonNode body = mapper.readTree(exchangeRes.getContentAsString());
        assertTrue(body.get("authenticated").asBoolean());
        assertEquals("/", body.get("redirect").asString());
        assertEquals("冷启验证机", body.get("device").get("name").asString());
        assertFalse(body.get("device").get("revoked").asBoolean());

        String token = extractCookieValue(exchangeRes.getHeader("Set-Cookie"), RemoteAccessFilter.COOKIE_NAME);
        String rawJson = fixture.store().find(RemoteDeviceTokenService.SETTINGS_KEY).orElseThrow();
        JsonNode persisted = mapper.readTree(rawJson);
        assertEquals(1, persisted.size());
        assertEquals("冷启验证机", persisted.get(0).get("name").asString());
        assertFalse(persisted.get(0).get("revoked").asBoolean());

        // 用新实例绕过内存缓存直接反序列化 SettingsStore 中的持久化 JSON
        RemoteDeviceTokenService reloaded = new RemoteDeviceTokenService(fixture.store(), mapper, fixture.clock());
        List<RemoteDeviceTokenService.DeviceView> devices = reloaded.listDevices();
        assertEquals(1, devices.size());
        assertEquals("冷启验证机", devices.get(0).name());
        assertTrue(reloaded.authenticate(token, "192.168.1.42", "Chrome/131.0").isPresent());
    }
}
