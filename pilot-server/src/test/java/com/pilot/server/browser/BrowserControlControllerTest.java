package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;

/** {@link BrowserControlController} 的指针动作/按键归一化与导航参数规范化测试。 */
class BrowserControlControllerTest {
    private SessionService sessions;
    private BrowserControlService browser;
    private BrowserControlController controller;

    @BeforeEach
    void setUp() {
        sessions = mock(SessionService.class);
        browser = mock(BrowserControlService.class);
        when(sessions.find("s1")).thenReturn(Optional.of(mock(Session.class)));
        controller = new BrowserControlController(sessions, browser);
    }

    @Test
    void normalizesPointerActionsAndRightClickContextmenu() {
        assertEquals("click", BrowserControlController.normalizePointerAction(null));
        assertEquals("click", BrowserControlController.normalizePointerAction("CLICK"));
        assertEquals("contextmenu", BrowserControlController.normalizePointerAction("contextmenu"));
        assertEquals("dblclick", BrowserControlController.normalizePointerAction("dblclick"));
        assertEquals("wheel", BrowserControlController.normalizePointerAction("wheel"));
        assertEquals("move", BrowserControlController.normalizePointerAction("move"));
        assertEquals("click", BrowserControlController.normalizePointerAction("weird"));

        assertEquals("right", BrowserControlController.normalizePointerButton("contextmenu", null));
        assertEquals("right", BrowserControlController.normalizePointerButton("contextmenu", "left"));
        assertEquals("right", BrowserControlController.normalizePointerButton("click", "right"));
        assertEquals("middle", BrowserControlController.normalizePointerButton("click", "MIDDLE"));
        assertEquals("left", BrowserControlController.normalizePointerButton("click", "left"));
        assertNull(BrowserControlController.normalizePointerButton("click", null));
        assertNull(BrowserControlController.normalizePointerButton("click", "other"));
    }

    @Test
    void forwardsContextmenuAsRightButtonAndNormalizesNavigateSchemeCaseInsensitively() {
        when(browser.userAction(eq("s1"), eq(""), eq("mouse"), ArgumentMatchers.anyMap()))
            .thenReturn(Map.of("ok", true));
        controller.pointer("s1", Map.of("action", "contextmenu", "x", 120, "y", 240));
        verify(browser).userAction("s1", "", "mouse",
            Map.of("action", "contextmenu", "button", "right", "x", 120.0, "y", 240.0, "deltaX", 0.0, "deltaY", 0.0));

        when(browser.userAction(eq("s1"), eq(""), eq("navigate"), ArgumentMatchers.anyMap()))
            .thenReturn(Map.of("ok", true));
        controller.navigate("s1", Map.of("url", "HTTPS://Example.COM/app"));
        verify(browser).userAction("s1", "", "navigate", Map.of("url", "HTTPS://Example.COM/app"));

        controller.navigate("s1", Map.of("url", "localhost:5173/demo"));
        verify(browser).userAction("s1", "", "navigate", Map.of("url", "http://localhost:5173/demo"));

        controller.navigate("s1", Map.of("url", "example.com/docs"));
        verify(browser).userAction("s1", "", "navigate", Map.of("url", "https://example.com/docs"));

        assertEquals("http://localhost:5173", BrowserControlController.withScheme("localhost:5173"));
        assertEquals("http://app.localhost:3000/a", BrowserControlController.withScheme("app.localhost:3000/a"));
        assertEquals("http://127.0.0.1:8080/health", BrowserControlController.withScheme("127.0.0.1:8080/health"));
        assertEquals("http://[::1]:5173/", BrowserControlController.withScheme("[::1]:5173/"));
        assertEquals("https://gitee.com/zzl-java", BrowserControlController.withScheme("gitee.com/zzl-java"));
        assertEquals("http://example.com/legacy", BrowserControlController.withScheme("http://example.com/legacy"));
    }

    @Test
    void handlesTabListCreateSwitchCloseAndValidatesRequiredTabId() {
        when(browser.userAction(eq("s1"), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
            ArgumentMatchers.anyMap())).thenReturn(Map.of("ok", true));

        controller.tabs("s1", null);
        verify(browser).userAction("s1", "", "tabs", Map.of());

        controller.tabs("s1", " s1::browser::c1 ");
        verify(browser).userAction("s1", "s1::browser::c1", "tabs", Map.of());

        controller.newTab("s1", Map.of());
        verify(browser).userAction("s1", "", "new_tab", Map.of());

        controller.newTab("s1", Map.of("url", "localhost:3000/home", "browserSessionId", "s1::browser::c1"));
        verify(browser).userAction("s1", "s1::browser::c1", "new_tab", Map.of("url", "http://localhost:3000/home"));

        controller.newTab("s1", Map.of("url", "https://example.org/docs"));
        verify(browser).userAction("s1", "", "new_tab", Map.of("url", "https://example.org/docs"));

        controller.switchTab("s1", Map.of("tabId", "tab-2", "browserSessionId", "s1::browser::c1"));
        verify(browser).userAction("s1", "s1::browser::c1", "switch_tab", Map.of("tabId", "tab-2"));

        controller.closeTab("s1", Map.of("tabId", "tab-2"));
        verify(browser).userAction("s1", "", "close_tab", Map.of("tabId", "tab-2"));

        BrowserControlService unusedBrowser = mock(BrowserControlService.class);
        BrowserControlController strictController = new BrowserControlController(sessions, unusedBrowser);
        assertFalse(Boolean.TRUE.equals(strictController.switchTab("s1", Map.of()).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.switchTab("s1", Map.of("tabId", "   ")).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.closeTab("s1", null).get("ok")));
        verifyNoInteractions(unusedBrowser);
    }

    @Test
    void validatesAndForwardsEmulateAndEnhancedLogsParameters() {
        when(browser.userAction(eq("s1"), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
            ArgumentMatchers.anyMap())).thenReturn(Map.of("ok", true));

        Map<String, Object> emulateBody = new LinkedHashMap<>();
        emulateBody.put("colorScheme", "DARK");
        emulateBody.put("reducedMotion", "Reduce");
        emulateBody.put("offline", true);
        emulateBody.put("device", "iPhone 14");
        emulateBody.put("browserSessionId", "s1::browser::c1");
        controller.emulate("s1", emulateBody);
        verify(browser).userAction("s1", "s1::browser::c1", "emulate",
            Map.of("colorScheme", "dark", "reducedMotion", "reduce", "offline", true, "device", "iPhone 14"));

        // 非法模拟参数必须直接返回 ok=false，不转发给 sidecar
        BrowserControlService unusedBrowser = mock(BrowserControlService.class);
        BrowserControlController strictController = new BrowserControlController(sessions, unusedBrowser);
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", null).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", Map.of()).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", Map.of("colorScheme", "neon")).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", Map.of("reducedMotion", "fast")).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", Map.of("offline", "yes")).get("ok")));
        assertFalse(Boolean.TRUE.equals(strictController.emulate("s1", Map.of("device", "<script>")).get("ok")));
        verifyNoInteractions(unusedBrowser);

        // 增强日志过滤参数转发
        Map<String, Object> netBody = new LinkedHashMap<>();
        netBody.put("network", true);
        netBody.put("clear", true);
        netBody.put("failedOnly", true);
        netBody.put("includeBody", true);
        netBody.put("filter", " /api/v1 ");
        controller.logs("s1", netBody);
        verify(browser).userAction("s1", "", "network",
            Map.of("clear", true, "failedOnly", true, "includeBody", true, "filter", "/api/v1"));

        controller.logs("s1", Map.of("level", "error", "clear", false));
        verify(browser).userAction("s1", "", "console", Map.of("level", "error"));
    }
}
