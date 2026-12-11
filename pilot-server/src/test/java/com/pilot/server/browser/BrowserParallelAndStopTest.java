package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.Availability;

import tools.jackson.databind.ObjectMapper;

/** 验证并行标签所有权透传、后台不抢焦点参数校验以及独立子代理泳道/单标签停止控制。 */
class BrowserParallelAndStopTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BrowserRuntime runtime;
    private BrowserControlService service;

    @BeforeEach
    void setUp() {
        runtime = mock(BrowserRuntime.class);
        when(runtime.availability()).thenReturn(Availability.ready());
        when(runtime.interactionsPaused(any())).thenReturn(false);
        service = new BrowserControlService(runtime, MAPPER, true, 1280, 78);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void browserCommandValidatesAndAttachesOwnershipMetadataAndStopCommands() {
        Map<String, Object> cmd = new LinkedHashMap<>();
        String err = BrowserCommand.applyOwnership(Map.of("background", true, "openedBy", "SUBAGENT", "agentId",
            "research-1", "profileId", "work-prof", "lane", "lane-1", "busy", true), cmd);
        assertNull(err);
        assertEquals(true, cmd.get("background"));
        assertEquals("subagent", cmd.get("openedBy"));
        assertEquals("research-1", cmd.get("agentId"));
        assertEquals("work-prof", cmd.get("profileId"));
        assertEquals("lane-1", cmd.get("lane"));
        assertEquals(true, cmd.get("busy"));

        assertNotNull(BrowserCommand.applyOwnership(Map.of("openedBy", "unknown"), new LinkedHashMap<>()));
        assertNotNull(BrowserCommand.applyOwnership(Map.of("background", "yes"), new LinkedHashMap<>()));

        Map<String, Object> base = Map.of("op", "new_tab", "url", "http://127.0.0.1:5173/");
        Map<String, Object> enriched = BrowserCommand.withOwnership(base, true, "agent", "agent-a", "prof-a", "lane-a");
        assertEquals("agent", enriched.get("openedBy"));
        assertEquals(true, enriched.get("background"));
        assertEquals("prof-a", enriched.get("profileId"));
        assertFalse(base.containsKey("openedBy"));

        Map<String, Object> stopLaneCmd = BrowserCommand.stopLaneCommand("lane-a");
        assertEquals("stop_lane", stopLaneCmd.get("op"));
        assertEquals("lane-a", stopLaneCmd.get("lane"));

        Map<String, Object> stopTabCmd = BrowserCommand.stopTabCommand("tab-2", "lane-a");
        assertEquals("stop_tab", stopTabCmd.get("op"));
        assertEquals("tab-2", stopTabCmd.get("tabId"));
        assertEquals("lane-a", stopTabCmd.get("lane"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopLaneCancelsOnlyTargetedChildLaneWithoutPausingParentOrSiblings() throws IOException {
        String childA = "s1::browser::agent-a";
        String childB = "s1::browser::agent-b";
        when(runtime.parentSessionOf(childA)).thenReturn("s1");
        when(runtime.parentSessionOf(childB)).thenReturn("s1");
        when(runtime.parentSessionOf("s2::browser::evil")).thenReturn("s2");
        when(runtime.activeLanes("s1"))
            .thenReturn(List.of(new BrowserRuntime.LaneInfo("s1", "s1", "", "主会话", Instant.EPOCH),
                new BrowserRuntime.LaneInfo(childA, "s1", "agent-a", "调研子代理", Instant.now()),
                new BrowserRuntime.LaneInfo(childB, "s1", "agent-b", "编码子代理", Instant.now())));
        when(runtime.execute(eq(childA), anyMap(), any(Duration.class)))
            .thenReturn(new BrowserBackend.Reply("已停止子代理通道", null, Map.of("stopped", true, "lane", childA)));

        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribeState("s1", emitter);

        // 通过短 agentId 定位并仅停止 childA
        Map<String, Object> res = service.stopLane("s1", "agent-a");
        assertEquals(true, res.get("ok"));
        assertEquals(true, res.get("stopped"));
        assertEquals(childA, res.get("browserSessionId"));

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(runtime).execute(eq(childA), captor.capture(), any(Duration.class));
        assertEquals("stop_lane", captor.getValue().get("op"));
        assertEquals(childA, captor.getValue().get("lane"));

        verify(runtime).recordControlState(childA, false, "");
        verify(runtime).setInteractionsPaused(childA, true);
        // 主会话与并行兄弟泳道绝对不能被误暂停或误停
        verify(runtime, never()).setInteractionsPaused("s1", true);
        verify(runtime, never()).setInteractionsPaused(childB, true);
        verify(runtime, never()).execute(eq(childB), anyMap(), any(Duration.class));
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        // 跨会话越权停止被拒绝
        Map<String, Object> denied = service.stopLane("s1", "s2::browser::evil");
        assertEquals(false, denied.get("ok"));
        verify(runtime, never()).execute(eq("s2::browser::evil"), anyMap(), any(Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopTabRoutesToOwningLaneWithoutPausingUnrelatedLanesAndPreservesOwnershipTabs() throws IOException {
        String childA = "s1::browser::agent-a";
        when(runtime.parentSessionOf(childA)).thenReturn("s1");
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribeState("s1", emitter);

        // sidecar 上报并行子代理标签所有权快照
        service.onEvent(childA, "tabs", MAPPER.readTree("""
            {
              "event": "tabs",
              "activeTabId": "tab-2",
              "tabs": [
                {
                  "id": "tab-2",
                  "title": "文档检索",
                  "url": "http://127.0.0.1:5173/docs",
                  "active": true,
                  "openedBy": "subagent",
                  "agentId": "agent-a",
                  "lane": "s1::browser::agent-a",
                  "profileId": "research-prof",
                  "background": true,
                  "busy": true
                }
              ]
            }
            """));

        List<Map<String, Object>> updatedTabs = List.of(Map.of("id", "tab-2", "title", "文档检索", "url",
            "http://127.0.0.1:5173/docs", "active", false, "openedBy", "subagent", "agentId", "agent-a", "lane", childA,
            "profileId", "research-prof", "background", true, "busy", false));
        when(runtime.execute(eq(childA), anyMap(), any(Duration.class)))
            .thenReturn(new BrowserBackend.Reply("已停止标签 tab-2", null,
                Map.of("tabId", "tab-2", "activeTabId", "tab-1", "tabs", updatedTabs, "stopped", true)));

        Map<String, Object> res = service.stopTab("s1", "tab-2");
        assertEquals(true, res.get("ok"));
        assertEquals(true, res.get("stopped"));
        assertEquals("tab-2", res.get("tabId"));
        assertEquals(childA, res.get("browserSessionId"));
        assertEquals(updatedTabs, res.get("tabs"));

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(runtime).execute(eq(childA), captor.capture(), any(Duration.class));
        assertEquals("stop_tab", captor.getValue().get("op"));
        assertEquals("tab-2", captor.getValue().get("tabId"));

        // 单标签停止不得暂停任何通道
        verify(runtime, never()).setInteractionsPaused(any(), eq(true));
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void controllerExposesStopLaneAndStopTabRoutesAndForwardsOwnershipOnNewTab() throws Exception {
        SessionService sessions = mock(SessionService.class);
        BrowserControlService control = mock(BrowserControlService.class);
        when(sessions.find("s1")).thenReturn(Optional.of(mock(Session.class)));
        when(control.stopLane("s1", "lane-research"))
            .thenReturn(Map.of("ok", true, "stopped", true, "lane", "lane-research"));
        when(control.stopTab("s1", "tab-9", "s1::browser::a1"))
            .thenReturn(Map.of("ok", true, "stopped", true, "tabId", "tab-9"));
        when(control.userAction(eq("s1"), eq("s1::browser::a1"), eq("new_tab"), anyMap()))
            .thenReturn(Map.of("ok", true, "tabId", "tab-10", "background", true));

        BrowserControlController controller = new BrowserControlController(sessions, control);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/api/sessions/s1/browser/lanes/lane-research/stop")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.stopped").value(true))
            .andExpect(jsonPath("$.lane").value("lane-research"));
        verify(control).stopLane("s1", "lane-research");

        mvc.perform(post("/api/sessions/s1/browser/tabs/tab-9/stop").contentType(MediaType.APPLICATION_JSON)
            .content("{\"browserSessionId\":\"s1::browser::a1\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.tabId").value("tab-9"));
        verify(control).stopTab("s1", "tab-9", "s1::browser::a1");

        mvc.perform(post("/api/sessions/s1/browser/tabs/new").contentType(MediaType.APPLICATION_JSON).content("""
            {
              "url": "localhost:5173/bg",
              "browserSessionId": "s1::browser::a1",
              "background": true,
              "openedBy": "subagent",
              "agentId": "a1",
              "profileId": "prof-1",
              "lane": "lane-1"
            }
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.background").value(true));
        verify(control).userAction("s1", "s1::browser::a1", "new_tab", Map.of("url", "http://localhost:5173/bg",
            "background", true, "openedBy", "subagent", "agentId", "a1", "profileId", "prof-1", "lane", "lane-1"));

        BrowserControlService unused = mock(BrowserControlService.class);
        BrowserControlController strict = new BrowserControlController(sessions, unused);
        Map<String, Object> bad = strict.newTab("s1", Map.of("openedBy", "bot"));
        assertTrue(Boolean.FALSE.equals(bad.get("ok")));
        verifyNoInteractions(unused);
    }
}
