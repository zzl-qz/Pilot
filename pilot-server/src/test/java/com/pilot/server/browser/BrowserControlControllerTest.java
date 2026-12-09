package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
    }
}
