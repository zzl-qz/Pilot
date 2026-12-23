package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.Availability;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;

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

    @Test
    void runtimeConfigMergesHostsPersistentProfileAndTrustedDomainsWithoutLoopback(@TempDir Path tempDir) {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings settings = new BrowserSettings(store, "", false);
        settings.update("", true, "b.com, *.c.com");
        BrowserDomainTrustStore trust = new BrowserDomainTrustStore(store, settings);
        trust.updateTrustedDomains("trusted.example, b.com");

        BrowserHome home = new BrowserHome(new PilotDataDir(tempDir.toString()), "");
        BrowserRuntime rt = new BrowserRuntime(home, MAPPER, RuntimeMirrors.defaults(), true, false, false, true, true,
            "", -1, "a.com, *.b.com", "bad.com", "");
        rt.setBrowserSettings(settings);
        rt.setDomainTrust(trust);
        rt.setSensitiveRules("bank.example", "safe.bank.example", 1024L);

        Map<String, String> builtinEnv = rt.sidecarEnvironment(tempDir, true);
        assertEquals("true", builtinEnv.get("PILOT_BROWSER_PERSISTENT_PROFILE"));
        assertEquals(tempDir.resolve("profile").toAbsolutePath().normalize().toString(),
            builtinEnv.get("PILOT_BROWSER_PROFILE_DIR"));
        assertEquals("a.com,*.b.com,b.com,*.c.com,trusted.example", builtinEnv.get("PILOT_BROWSER_ALLOW_HOSTS"));
        assertEquals("bad.com", builtinEnv.get("PILOT_BROWSER_DENY_HOSTS"));
        assertEquals("bank.example", builtinEnv.get("PILOT_BROWSER_SENSITIVE_HOSTS"));
        assertEquals("safe.bank.example", builtinEnv.get("PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS"));
        assertEquals("1024", builtinEnv.get("PILOT_BROWSER_MAX_DOWNLOAD_BYTES"));

        // 外部 CDP 模式下不注入内置持久化档案环境变量
        Map<String, String> cdpEnv =
            rt.sidecarEnvironment(tempDir, false, null, null, "http://127.0.0.1:9222", true, "b.com");
        assertFalse(cdpEnv.containsKey("PILOT_BROWSER_PERSISTENT_PROFILE"));
        assertEquals("http://127.0.0.1:9222", cdpEnv.get("PILOT_BROWSER_CDP"));
        assertEquals("false", cdpEnv.get("PILOT_BROWSER_HEADLESS"));
    }

    @Test
    void runtimeHotSwitchReplaysMirrorDiscardsStaleGenerationAndManagesSessionTree(@TempDir Path tempDir)
        throws Exception {
        Path homeDir = Files.createDirectories(tempDir.resolve("rt-home"));
        Files.createDirectories(homeDir.resolve("node_modules").resolve("playwright-core"));
        Path fakeNode = Files.createFile(tempDir.resolve("fake-node"));

        List<PlaywrightBackend> created = new CopyOnWriteArrayList<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondProbing = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        CountDownLatch thirdReady = new CountDownLatch(1);
        AtomicInteger seq = new AtomicInteger();

        BrowserRuntime rt = new BrowserRuntime(new BrowserHome(new PilotDataDir(tempDir.toString()), homeDir.toString()),
            MAPPER, RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "") {
            @Override
            Path resolveNodeExecutable() {
                return fakeNode;
            }

            @Override
            PlaywrightBackend createBackend(Path node, Path script, Path dir, long idleMillis,
                Map<String, String> environment) {
                PlaywrightBackend backend = mock(PlaywrightBackend.class);
                int idx = seq.incrementAndGet();
                when(backend.availability()).thenReturn(Availability.ready());
                when(backend.probe()).thenAnswer(inv -> {
                    if (idx == 1) {
                        firstReady.countDown();
                    } else if (idx == 2) {
                        secondProbing.countDown();
                        try {
                            releaseSecond.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Availability.unavailable("stale");
                    } else if (idx == 3) {
                        thirdReady.countDown();
                    }
                    return Availability.ready();
                });
                created.add(backend);
                return backend;
            }
        };

        BrowserEventListener listener = mock(BrowserEventListener.class);
        rt.setEventListener(listener);
        try {
            rt.start();
            assertTrue(firstReady.await(5, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 5_000;
            while (!rt.availability().available() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(rt.availability().available());
            verify(created.get(0), atLeastOnce()).setEventListener(listener);

            // 会话泳道注册、父会话暂停态继承、控制态释放与子树关闭
            rt.registerChildSession("p1", "p1::browser::c1", "agent-1", "子代理");
            assertEquals("p1", rt.parentSessionOf("p1::browser::c1"));
            assertEquals(2, rt.activeLanes("p1").size());
            rt.setInteractionsPaused("p1", true);
            assertTrue(rt.interactionsPaused("p1::browser::c1"));
            rt.recordControlState("p1::browser::c1", true, "点击按钮");
            assertEquals("点击按钮", rt.agentControlStatus("p1::browser::c1"));
            rt.releaseSessionControls("p1");
            assertFalse(rt.agentControlled("p1::browser::c1"));
            rt.closeSessionTree("p1");
            assertEquals(1, rt.activeLanes("p1").size());
            verify(created.get(0)).closeSession("p1::browser::c1");
            verify(created.get(0)).closeSession("p1");

            // 活跃镜像订阅在连续热切换与陈旧代际丢弃后应自动重放到最新后端
            rt.mirrorControl("p2", true, 1280, 72);
            rt.updateCdpEndpoint("http://127.0.0.1:9222");
            assertTrue(secondProbing.await(5, TimeUnit.SECONDS));
            rt.updateCdpEndpoint("http://127.0.0.1:9333");
            releaseSecond.countDown();
            assertTrue(thirdReady.await(5, TimeUnit.SECONDS));
            deadline = System.currentTimeMillis() + 5_000;
            while (!rt.availability().available() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("http://127.0.0.1:9333", rt.activeCdpEndpoint());
            verify(created.get(0)).close();
            verify(created.get(1), timeout(3000)).close();
            verify(created.get(2), timeout(3000)).mirrorControl("p2", true, 1280, 72, true);
        } finally {
            rt.stop();
        }
    }

    @Test
    void runtimeLazyModeDefersPreparationAndDisabledRuntimeThrowsBrowserException(@TempDir Path tempDir)
        throws Exception {
        Path lazyHome = Files.createDirectories(tempDir.resolve("lazy-home"));
        AtomicInteger prepareCalls = new AtomicInteger();
        CountDownLatch prepared = new CountDownLatch(1);
        BrowserRuntime lazyRt = new BrowserRuntime(
            new BrowserHome(new PilotDataDir(tempDir.toString()), lazyHome.toString()), MAPPER,
            RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "") {
            @Override
            boolean isLocallyReadyWithoutDownload(String effectiveCdp) {
                return false;
            }

            @Override
            Path resolveNodeExecutable() {
                prepareCalls.incrementAndGet();
                prepared.countDown();
                return null;
            }
        };
        lazyRt.setLazy(true);
        try {
            lazyRt.start();
            assertTrue(lazyRt.isLazy());
            assertTrue(lazyRt.isLazyDeferred());
            assertEquals(0, prepareCalls.get());
            lazyRt.mirrorControl("ses-lazy", true, 1280, 72);
            assertTrue(prepared.await(3, TimeUnit.SECONDS));
            assertFalse(lazyRt.isLazyDeferred());
            assertEquals(1, prepareCalls.get());
        } finally {
            lazyRt.stop();
        }

        BrowserRuntime disabled = new BrowserRuntime(new BrowserHome(new PilotDataDir(tempDir.toString()), ""), MAPPER,
            RuntimeMirrors.defaults(), false, false, false, true, true, "", -1, "", "", "");
        disabled.start();
        assertFalse(disabled.availability().available());
        BrowserBackend.BrowserException error = assertThrows(BrowserBackend.BrowserException.class,
            () -> disabled.execute("s", Map.of("op", "snapshot"), Duration.ofSeconds(1)));
        assertTrue(error.getMessage().startsWith("浏览器当前不可用："));
        disabled.stop();
    }
}
