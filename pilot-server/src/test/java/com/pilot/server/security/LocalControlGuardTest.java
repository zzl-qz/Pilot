package com.pilot.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockCookie;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.pilot.server.store.PilotDataDir;

class LocalControlGuardTest {
    @TempDir
    Path tempDir;

    private static SecurityProperties localProps() {
        return new SecurityProperties("local", "", null, 0, false);
    }

    private AccessAudit audit() {
        return new AccessAudit(new PilotDataDir(tempDir.toString()), localProps());
    }

    @Test
    void privilegedMutationsRequireLocalControlCookieOrHeader() throws Exception {
        LocalControlGuard guard = new LocalControlGuard(true, false);
        RemoteAccessFilter filter = new RemoteAccessFilter(localProps(), audit(), guard);

        for (String[] target : new String[][] {{"POST", "/api/approvals/c1"}, {"PUT", "/api/settings/permission-mode"},
            {"PUT", "/api/settings/browser"}, {"POST", "/api/settings/browser/launch-cdp"},
            {"POST", "/api/settings/browser/prepare"}, {"POST", "/api/sessions/ses_1/commands/run"},
            {"POST", "/api/sessions/ses_1/commands/t1/input"}, {"PUT", "/api/permission-rules"},
            {"POST", "/api/permission-rules/allow"}, {"POST", "/api/skills/install"}, {"PUT", "/api/skills/state"},
            {"DELETE", "/api/skills"}, {"POST", "/api/mcp/servers"}, {"POST", "/api/sessions/ses_1/mcp/trust"},
            {"POST", "/api/rpc"}, {"POST", "/api/schedules"}, {"POST", "/api/mobile/connection/pair"},
            {"POST", "/api/maintenance/purge"}, {"POST", "/api/sessions/ses_1/file/save"},
            {"POST", "/api/brand-new-unlisted-admin-action"}}) {
            MockHttpServletRequest req = new MockHttpServletRequest(target[0], target[1]);
            req.setRemoteAddr("127.0.0.1");
            req.addHeader("Host", "127.0.0.1:9999");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertEquals(403, res.getStatus(), target[0] + " " + target[1] + " 无令牌必须 403");
        }

        // 无提权 CLI / 评测工作流入口允许本地回环直接调用；双斜杠/路径穿越不得绕过
        for (String[] exempt : new String[][] {{"POST", "/api/sessions"}, {"POST", "/api/sessions/ses_1/messages"},
            {"POST", "/api/sessions/ses_1/continue"}, {"POST", "/api/sessions/ses_1/steer"},
            {"POST", "/api/runs/run_1/cancel"}, {"POST", "/api/runs/run_1/pause"}}) {
            MockHttpServletRequest req = new MockHttpServletRequest(exempt[0], exempt[1]);
            req.setRemoteAddr("127.0.0.1");
            req.addHeader("Host", "127.0.0.1:9999");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertEquals(200, res.getStatus(), exempt[0] + " " + exempt[1] + " 应作为无提权工作流入口放行");
        }
        MockHttpServletRequest traversal = new MockHttpServletRequest("POST", "/api/sessions//messages");
        traversal.setRemoteAddr("127.0.0.1");
        traversal.addHeader("Host", "127.0.0.1:9999");
        MockHttpServletResponse traversalRes = new MockHttpServletResponse();
        filter.doFilter(traversal, traversalRes, new MockFilterChain());
        assertEquals(403, traversalRes.getStatus(), "非规范路径必须默认拒绝");

        // 浏览器打开工作台页自动获得 HttpOnly SameSite=Strict Cookie，随后同源请求放行
        MockHttpServletRequest pageReq = new MockHttpServletRequest("GET", "/");
        pageReq.setRemoteAddr("127.0.0.1");
        pageReq.addHeader("Host", "127.0.0.1:9999");
        pageReq.addHeader("Accept", "text/html,application/xhtml+xml");
        MockHttpServletResponse pageRes = new MockHttpServletResponse();
        filter.doFilter(pageReq, pageRes, new MockFilterChain());
        assertEquals(200, pageRes.getStatus());
        String setCookie = pageRes.getHeader("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.contains(LocalControlGuard.COOKIE_NAME + "=" + guard.token()), setCookie);
        assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict"), setCookie);

        MockHttpServletRequest authed = new MockHttpServletRequest("PUT", "/api/settings/permission-mode");
        authed.setRemoteAddr("127.0.0.1");
        authed.addHeader("Host", "127.0.0.1:9999");
        authed.setCookies(new MockCookie(LocalControlGuard.COOKIE_NAME, guard.token()));
        MockHttpServletResponse authedRes = new MockHttpServletResponse();
        filter.doFilter(authed, authedRes, new MockFilterChain());
        assertEquals(200, authedRes.getStatus());
    }

    @Test
    void strictModeOnlyMintsCookieFromExplicitControlTokenRedirect() throws Exception {
        LocalControlGuard guard = new LocalControlGuard(true, true);
        RemoteAccessFilter filter = new RemoteAccessFilter(localProps(), audit(), guard);

        MockHttpServletRequest plainPage = new MockHttpServletRequest("GET", "/");
        plainPage.setRemoteAddr("127.0.0.1");
        plainPage.addHeader("Host", "127.0.0.1:9999");
        plainPage.addHeader("Accept", "text/html");
        MockHttpServletResponse plainRes = new MockHttpServletResponse();
        filter.doFilter(plainPage, plainRes, new MockFilterChain());
        assertNull(plainRes.getHeader("Set-Cookie"), "strict 模式下无 controlToken 的 GET / 不自动发 Cookie");

        MockHttpServletRequest bootstrap = new MockHttpServletRequest("GET", "/");
        bootstrap.setRemoteAddr("127.0.0.1");
        bootstrap.addHeader("Host", "127.0.0.1:9999");
        bootstrap.setParameter(LocalControlGuard.QUERY_PARAM, guard.token());
        MockHttpServletResponse bootRes = new MockHttpServletResponse();
        filter.doFilter(bootstrap, bootRes, new MockFilterChain());
        assertEquals(302, bootRes.getStatus());
        assertEquals("/", bootRes.getHeader("Location"));
        assertTrue(bootRes.getHeader("Set-Cookie").contains(LocalControlGuard.COOKIE_NAME + "=" + guard.token()));

        // Header 交换接口无需把令牌放进 URL，验证通过后返回 204 并种下 HttpOnly Cookie
        MockHttpServletRequest badExchange = new MockHttpServletRequest("POST", LocalControlGuard.BOOTSTRAP_PATH);
        badExchange.setRemoteAddr("127.0.0.1");
        badExchange.addHeader("Host", "127.0.0.1:9999");
        badExchange.addHeader(LocalControlGuard.HEADER_NAME, "wrong");
        MockHttpServletResponse badExchangeRes = new MockHttpServletResponse();
        filter.doFilter(badExchange, badExchangeRes, new MockFilterChain());
        assertEquals(403, badExchangeRes.getStatus());

        MockHttpServletRequest exchange = new MockHttpServletRequest("POST", LocalControlGuard.BOOTSTRAP_PATH);
        exchange.setRemoteAddr("127.0.0.1");
        exchange.addHeader("Host", "127.0.0.1:9999");
        exchange.addHeader(LocalControlGuard.HEADER_NAME, guard.token());
        MockHttpServletResponse exchangeRes = new MockHttpServletResponse();
        filter.doFilter(exchange, exchangeRes, new MockFilterChain());
        assertEquals(204, exchangeRes.getStatus());
        assertTrue(exchangeRes.getHeader("Set-Cookie").contains(LocalControlGuard.COOKIE_NAME + "=" + guard.token()));
    }

    @Test
    void duplicateLocalControlCookiesAcceptValidTokenAndRejectAllStale() throws Exception {
        LocalControlGuard guard = new LocalControlGuard(true, false);
        RemoteAccessFilter filter = new RemoteAccessFilter(localProps(), audit(), guard);

        MockHttpServletRequest withValidSecond = new MockHttpServletRequest("POST", "/api/settings/model/models");
        withValidSecond.setRemoteAddr("127.0.0.1");
        withValidSecond.addHeader("Host", "127.0.0.1:9999");
        withValidSecond.setCookies(new MockCookie(LocalControlGuard.COOKIE_NAME, "stale-old-token"),
            new MockCookie(LocalControlGuard.COOKIE_NAME, guard.token()));
        MockHttpServletResponse validRes = new MockHttpServletResponse();
        filter.doFilter(withValidSecond, validRes, new MockFilterChain());
        assertEquals(200, validRes.getStatus(), "存在旧同名 Cookie 时，后续有效令牌仍应放行");

        MockHttpServletRequest allStale = new MockHttpServletRequest("POST", "/api/settings/model/models");
        allStale.setRemoteAddr("127.0.0.1");
        allStale.addHeader("Host", "127.0.0.1:9999");
        allStale.setCookies(new MockCookie(LocalControlGuard.COOKIE_NAME, "stale-one"),
            new MockCookie(LocalControlGuard.COOKIE_NAME, "stale-two"));
        MockHttpServletResponse staleRes = new MockHttpServletResponse();
        filter.doFilter(allStale, staleRes, new MockFilterChain());
        assertEquals(403, staleRes.getStatus(), "全部为失效令牌时仍必须 403");
    }
}
