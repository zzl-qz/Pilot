package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.tool.Availability;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 镜像分发的瞬态行为：latest-wins、订阅联动（首连开帧/断连停帧）、异常订阅者被静默摘除。
 *
 * <p>BrowserRuntime 用 Mockito 假实现（真实的要拉起 Node sidecar）；
 * SseEmitter 同样 mock，只验证「向谁推了几次什么」，不关心 SSE 序列化细节。
 */
class BrowserControlServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BrowserRuntime runtime;
    private BrowserControlService service;

    @BeforeEach
    void setUp() {
        runtime = mock(BrowserRuntime.class);
        when(runtime.availability()).thenReturn(Availability.ready());
        when(runtime.interactionsPaused(any())).thenReturn(false);
        service = new BrowserControlService(runtime, MAPPER, true, 960, 55);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    private static JsonNode event(String kind) {
        return MAPPER.readTree("{\"event\":\"" + kind + "\",\"session\":\"s1\",\"frame\":\"<jpeg>\"}");
    }

    @Test
    void firstSubscriberTurnsMirrorOnAndGetsStateAndLatestFrame() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);

        // 首个订阅者出现 → 异步开启该会话的 screencast
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
        // 连接即补发 state（帧尚未到达时不强推）
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(runtime, never()).mirrorControl(any(), eq(false), anyInt(), anyInt());
    }

    @Test
    void stateSubscribersNeverEnableOrReceiveScreenshotsAndReplayNavigation() throws IOException {
        SseEmitter stateOnly = mock(SseEmitter.class);
        service.subscribeState("s1", stateOnly);
        verify(runtime, timeout(2000)).mirrorCapture("s1", false, 960, 55);
        verify(runtime, never()).mirrorControl("s1", true, 960, 55);
        service.onEvent("s1", "mirror-frame", event("mirror-frame"));
        verify(stateOnly).send(any(SseEmitter.SseEventBuilder.class));

        service.onEvent("s1", "nav", MAPPER.readTree("{\"url\":\"http://localhost:1234/\"}"));
        SseEmitter late = mock(SseEmitter.class);
        service.subscribeState("s1", late);
        verify(late, timeout(2000).times(2)).send(any(SseEmitter.SseEventBuilder.class));
        service.setCapture("s1", true);
        verify(runtime, never()).mirrorControl("s1", true, 960, 55);
    }

    @Test
    void mixedSubscribersOnlyCaptureWhileAFrameConsumerRemains() throws IOException {
        SseEmitter status = mock(SseEmitter.class);
        SseEmitter frames = mock(SseEmitter.class);
        service.subscribeState("s1", status);
        verify(runtime, timeout(2000)).mirrorCapture("s1", false, 960, 55);
        service.subscribe("s1", frames);
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
        clearInvocations(status, frames);
        service.onEvent("s1", "mirror-frame", event("mirror-frame"));
        verify(frames, timeout(2000)).send(any(SseEmitter.SseEventBuilder.class));
        verify(status, never()).send(any(SseEmitter.SseEventBuilder.class));

        service.unsubscribe("s1", frames);
        verify(runtime, timeout(2000).times(2)).mirrorCapture("s1", false, 960, 55);
        service.onEvent("s1", "mirror-frame", event("mirror-frame"));
        verify(status, never()).send(any(SseEmitter.SseEventBuilder.class));
        service.onEvent("s1", "nav", event("nav"));
        verify(status, timeout(2000)).send(any(SseEmitter.SseEventBuilder.class));
        service.unsubscribe("s1", status);
        verify(runtime, timeout(2000)).mirrorControl("s1", false, 960, 55);
    }

    @Test
    void brokenFrameConsumerStopsCaptureWhileStatusConnectionStaysAlive() throws IOException {
        SseEmitter status = mock(SseEmitter.class);
        service.subscribeState("s1", status);
        SseEmitter broken = mock(SseEmitter.class);
        doThrow(new IOException("连接断开")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
        service.subscribe("s1", broken);
        verify(runtime, timeout(2000).times(2)).mirrorCapture("s1", false, 960, 55);
        verify(runtime, never()).mirrorControl("s1", false, 960, 55);
        service.onEvent("s1", "nav", event("nav"));
        verify(status, timeout(2000).times(2)).send(any(SseEmitter.SseEventBuilder.class));
    }

    private static String renderSse(SseEmitter.SseEventBuilder builder) {
        return builder.build().stream().map(part -> String.valueOf(part.getData())).collect(Collectors.joining());
    }

    @Test
    void framesAreLatestWinsAndSlowSubscribersDoNotQueue() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        List<String> delivered = new CopyOnWriteArrayList<>();
        CountDownLatch firstFrameStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstFrame = new CountDownLatch(1);
        CountDownLatch latestFrameDelivered = new CountDownLatch(1);
        doAnswer(invocation -> {
            String rendered = renderSse(invocation.getArgument(0));
            delivered.add(rendered);
            if (rendered.contains("frame-1")) {
                firstFrameStarted.countDown();
                releaseFirstFrame.await(2, TimeUnit.SECONDS);
            } else if (rendered.contains("frame-4")) {
                latestFrameDelivered.countDown();
            }
            return null;
        }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        service.subscribe("s1", emitter);
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"frame-1\"}"));
        Assertions.assertTrue(firstFrameStarted.await(2, TimeUnit.SECONDS), "首帧应进入慢消费者发送中");

        // 慢消费者阻塞期间连续涌入 3 帧，队列内只保留最新一帧（frame-4），丢弃过期中间帧
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"frame-2\"}"));
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"frame-3\"}"));
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"frame-4\"}"));
        releaseFirstFrame.countDown();

        Assertions.assertTrue(latestFrameDelivered.await(2, TimeUnit.SECONDS), "释放后应投递最新帧 frame-4");
        verify(emitter, timeout(2000).times(3)).send(any(SseEmitter.SseEventBuilder.class));
        Assertions.assertFalse(delivered.stream().anyMatch(text -> text.contains("frame-2")));
        Assertions.assertFalse(delivered.stream().anyMatch(text -> text.contains("frame-3")));
        Assertions.assertTrue(delivered.stream().anyMatch(text -> text.contains("frame-4")));
    }

    @Test
    void disconnectedSubscriberAndContextCloseReleaseEmitterLocksAndQueues() throws IOException {
        SseEmitter broken = mock(SseEmitter.class);
        doThrow(new IOException("连接已关闭")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
        service.subscribe("s1", broken);
        Assertions.assertEquals(0, service.trackedEmitterLocks(), "首推失败摘除订阅者后不应残留 emitterLocks");
        Assertions.assertEquals(0, service.trackedEmitterQueues(), "首推失败摘除订阅者后不应残留 emitterQueues");

        SseEmitter alive = mock(SseEmitter.class);
        service.subscribe("s1", alive);
        Assertions.assertEquals(1, service.trackedEmitterLocks());
        service.onContextClosed();
        Assertions.assertEquals(0, service.trackedEmitterLocks(), "停机关闭连接后应清空 emitterLocks");
        Assertions.assertEquals(0, service.trackedEmitterQueues(), "停机关闭连接后应清空 emitterQueues");
    }

    @Test
    void frameBackpressureNeverEvictsQueuedControlEvents() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        List<String> delivered = new CopyOnWriteArrayList<>();
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch lastControlDelivered = new CountDownLatch(1);
        doAnswer(invocation -> {
            String rendered = renderSse(invocation.getArgument(0));
            delivered.add(rendered);
            if (rendered.contains("nav-0")) {
                blockerStarted.countDown();
                releaseBlocker.await(2, TimeUnit.SECONDS);
            } else if (rendered.contains("nav-16")) {
                lastControlDelivered.countDown();
            }
            return null;
        }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        service.subscribe("s1", emitter);
        service.onEvent("s1", "nav", MAPPER.readTree("{\"url\":\"https://example.test/nav-0\"}"));
        Assertions.assertTrue(blockerStarted.await(2, TimeUnit.SECONDS));

        // 塞满 16 条控制事件后再涌入多帧截图，不能挤掉任何一条已排队的 nav 控制事件
        for (int i = 1; i <= 16; i++) {
            service.onEvent("s1", "nav", MAPPER.readTree("{\"url\":\"https://example.test/nav-" + i + "\"}"));
        }
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"drop-me-1\"}"));
        service.onEvent("s1", "mirror-frame",
            MAPPER.readTree("{\"event\":\"mirror-frame\",\"session\":\"s1\",\"frame\":\"drop-me-2\"}"));
        releaseBlocker.countDown();

        Assertions.assertTrue(lastControlDelivered.await(2, TimeUnit.SECONDS));
        for (int i = 1; i <= 16; i++) {
            String marker = "nav-" + i;
            Assertions.assertTrue(delivered.stream().anyMatch(text -> text.contains(marker)),
                "控制事件不应被瞬态帧挤出队列: " + marker);
        }
    }

    @Test
    void secondSubscriberReplaysCachedFrameAndKeepsMirrorOn() throws IOException {
        service.subscribe("s1", mock(SseEmitter.class));
        service.onEvent("s1", "mirror-frame", event("mirror-frame"));
        SseEmitter late = mock(SseEmitter.class);

        service.subscribe("s1", late);

        // 断线重连/多端订阅：补发缓存的最新帧；不再重复开 screencast
        verify(late, timeout(2000).times(2)).send(any(SseEmitter.SseEventBuilder.class));
        // 帧补发是同步的，控制命令是异步的；收到帧不代表控制线程已经执行。
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
    }

    @Test
    void brokenSubscriberIsDroppedAndMirrorStopsWhenNobodyWatches() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IOException("对端断开")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        service.subscribe("s1", emitter);

        // 补发 state 就会失败 → 订阅被摘，最后一个断开联动停帧
        verify(runtime, timeout(2000)).mirrorControl("s1", false, 960, 55);
    }

    @Test
    void unsubscribeIsIdempotentAndLastLeaveStopsMirror() {
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);

        service.unsubscribe("s1", emitter);
        service.unsubscribe("s1", emitter); // 重复断开（completion + error 双回调）不二次停帧

        verify(runtime, timeout(2000)).mirrorControl("s1", false, 960, 55);
    }

    @Test
    void browserClosedEventClearsFramesAndNotifiesEverySession() throws IOException {
        SseEmitter one = mock(SseEmitter.class);
        SseEmitter two = mock(SseEmitter.class);
        service.subscribe("s1", one);
        service.subscribe("s2", two);
        service.onEvent("s1", "mirror-frame", event("mirror-frame"));

        // 进程级事件：浏览器断开，两个会话都收到 closed
        service.onEvent("", "browser-closed", event("browser-closed"));

        verify(one, timeout(2000).atLeastOnce()).send(any(SseEmitter.SseEventBuilder.class));
        verify(two, timeout(2000).atLeastOnce()).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void unknownEventsAreIgnoredForForwardCompatibility() {
        assertDoesNotThrow(() -> service.onEvent("s1", "whatever-new-event", event("whatever-new-event")));
        // 未知事件不触发任何镜像联动（构造时的 setEventListener 除外）
        verify(runtime, never()).mirrorControl(any(), anyBoolean(), anyInt(), anyInt());
        verify(runtime, never()).focusPage(any());
    }

    @Test
    void statusReflectsCapabilityAndPauseState() {
        when(runtime.mirrorCapable()).thenReturn(true);
        when(runtime.interactionsPaused("s1")).thenReturn(true);
        when(runtime.headless()).thenReturn(true);
        when(runtime.usingExternalCdp()).thenReturn(false);
        when(runtime.activeCdpEndpoint()).thenReturn("");

        var status = service.status("s1");

        Assertions.assertEquals(true, status.get("enabled"));
        Assertions.assertEquals(true, status.get("capable"));
        Assertions.assertEquals(true, status.get("available"));
        Assertions.assertEquals(true, status.get("paused"));
        // 后台模式标记：前端据此隐藏「置前窗口」（没有窗口可置前）
        Assertions.assertEquals(true, status.get("headless"));
        Assertions.assertEquals(false, status.get("externalCdp"));
        Assertions.assertEquals("", status.get("cdpEndpoint"));

        // 切入外部 Chrome CDP 接管模式后，状态同步暴露 externalCdp 与 cdpEndpoint
        when(runtime.usingExternalCdp()).thenReturn(true);
        when(runtime.activeCdpEndpoint()).thenReturn("http://127.0.0.1:9222");
        when(runtime.headless()).thenReturn(false);
        var cdpStatus = service.status("s1");
        Assertions.assertEquals(true, cdpStatus.get("externalCdp"));
        Assertions.assertEquals("http://127.0.0.1:9222", cdpStatus.get("cdpEndpoint"));
        Assertions.assertEquals(false, cdpStatus.get("headless"));
    }

    @Test
    void pauseFlowsToRuntimeAndStateEventGoesBackToSubscribers() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);

        service.setPaused("s1", true);

        verify(runtime).setInteractionsPaused("s1", true);
        // 状态变化回推给订阅者（前端按钮按这个翻转，双击不会不一致）
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        service.setPaused("s1", false);
        verify(runtime).setInteractionsPaused("s1", false);
    }

    @Test
    void takeoverFlagIsPreservedWhenTheLastSubscriberLeaves() {
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        service.setPaused("s1", true);
        when(runtime.interactionsPaused("s1")).thenReturn(true);

        service.unsubscribe("s1", emitter);

        // 用户接管属于浏览器状态，短暂 SSE 断开不应撤销。
        verify(runtime, never()).setInteractionsPaused("s1", false);
    }

    @Test
    void disconnectWhileHandoffPendingKeepsUserTakeoverPaused() {
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        service.setHandoffs(broker);
        when(runtime.parentSessionOf("s1::browser::b1")).thenReturn("s1");
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
        broker.request(new BrowserHandoffBroker.PendingHandoff("h1", "s1", "s1::browser::b1", "b1", "auth", "请登录",
            "https://accounts.example/login", Instant.now(), null), Duration.ofMinutes(1));
        verify(runtime, timeout(2000)).clearOverlay("s1::browser::b1");
        clearInvocations(runtime);

        service.unsubscribe("s1", emitter);

        verify(runtime, never()).setInteractionsPaused("s1", false);
        verify(runtime, never()).setInteractionsPaused("s1::browser::b1", false);
    }

    @Test
    void handoffAutoPausesClearsOverlayAndEvidenceEmitsToSubscribers(@TempDir Path temp) throws IOException {
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp.resolve("ev"), MAPPER);
        service.setHandoffs(broker);
        service.setEvidence(evidence);

        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        clearInvocations(emitter);

        when(runtime.parentSessionOf("s1::browser::b1")).thenReturn("s1");
        var future = broker.request(new BrowserHandoffBroker.PendingHandoff("h1", "s1", "s1::browser::b1", "b1", "auth",
            "请登录", "https://accounts.example/login", Instant.now(), null), Duration.ofSeconds(5));

        verify(runtime).setInteractionsPaused("s1::browser::b1", true);
        verify(runtime, timeout(2000)).clearOverlay("s1::browser::b1");
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        Map<String, Object> resumed = service.resumeHandoff("s1", "s1::browser::b1", "已登录");
        Assertions.assertEquals(true, resumed.get("ok"));
        Assertions.assertEquals(true, future.join().completed());
        verify(runtime).setInteractionsPaused("s1::browser::b1", false);

        evidence.record(new BrowserEvidenceRecord("ev_1", "s1", "s1", "r1", "", Instant.now(), "navigate", "ok",
            "http://127.0.0.1:5173/", "Demo", "已打开", "", "", "", "", 0L, List.of(), 0, 0, ""));
        verify(emitter, timeout(2000).atLeast(3)).send(any(SseEmitter.SseEventBuilder.class));

        Assertions.assertEquals(true, service.selectLane("s1", "s1").get("ok"));
        Assertions.assertEquals(false, service.selectLane("s1", "other-session").get("ok"));
    }

    @Test
    void handoffBrokerTracksInteractiveControlSubscribers() {
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        service.setHandoffs(broker);

        Assertions.assertFalse(service.hasActiveSubscribers("s1"));
        Assertions.assertFalse(broker.hasInteractiveClient("s1"));

        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribeState("s1", emitter);
        Assertions.assertTrue(service.hasActiveSubscribers("s1"));
        Assertions.assertTrue(broker.hasInteractiveClient("s1"));

        service.unsubscribe("s1", emitter);
        Assertions.assertFalse(service.hasActiveSubscribers("s1"));
        Assertions.assertFalse(broker.hasInteractiveClient("s1"));
    }

    @Test
    void controlEventsAndStopControlSyncStateAndResume() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        clearInvocations(emitter);

        service.onEvent("s1", "control-state",
            MAPPER.readTree("{\"event\":\"control-state\",\"agentControlled\":true,\"controlStatus\":\"填写 e3\"}"));
        verify(runtime).recordControlState("s1", true, "填写 e3");
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        when(runtime.agentControlled("s1")).thenReturn(true);
        when(runtime.agentControlStatus("s1")).thenReturn("填写 e3");
        var status = service.status("s1");
        Assertions.assertEquals(true, status.get("agentControlled"));
        Assertions.assertEquals("填写 e3", status.get("controlStatus"));

        var stopped = service.stopControl("s1", "s1");
        Assertions.assertEquals(true, stopped.get("ok"));
        Assertions.assertEquals(true, stopped.get("paused"));
        Assertions.assertEquals(false, stopped.get("agentControlled"));
        verify(runtime).stopControl("s1");

        clearInvocations(emitter);
        service.onEvent("s1", "control-stopped",
            MAPPER.readTree("{\"event\":\"control-stopped\",\"agentControlled\":false,\"source\":\"page\"}"));
        verify(runtime).recordControlState("s1", false, "");
        verify(runtime).setInteractionsPaused("s1", true);
        verify(emitter, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        service.setPaused("s1", false);
        verify(runtime).setInteractionsPaused("s1", false);
        verify(runtime, timeout(2000)).setAgentControl("s1", false, "", true);
    }

    @Test
    void resolvesEvidenceRecordingUnderManagedRootAndSummarizesCount(@TempDir Path temp) throws IOException {
        Path evRoot = temp.resolve("ev");
        BrowserEvidenceService evidence = new BrowserEvidenceService(evRoot, MAPPER);
        service.setEvidence(evidence);

        Path recDir = Files.createDirectories(evRoot.resolve("recordings"));
        Path recFile =
            Files.writeString(recDir.resolve("run-1.replay.json"), "{\"version\":1,\"frames\":[],\"actions\":[]}");
        Path outsideFile = Files.writeString(temp.resolve("escape.replay.json"), "{}");

        evidence.record(new BrowserEvidenceRecord("ev_rec", "s1", "s1", "r1", "ba_1", Instant.now(), "record", "ok",
            "http://127.0.0.1:5173/", "Demo", "已录制", "", "", "", "", 0L, List.of(), 0, 0, "", recFile.toString()));
        evidence.record(new BrowserEvidenceRecord("ev_escape", "s1", "s1", "r1", "ba_1", Instant.now(), "record", "ok",
            "http://127.0.0.1:5173/", "Demo", "越界路径", "", "", "", "", 0L, List.of(), 0, 0, "", outsideFile.toString()));

        Assertions.assertEquals(recFile.toAbsolutePath().normalize(),
            service.resolveEvidenceRecording("s1", "ev_rec").orElseThrow());
        Assertions.assertTrue(service.resolveEvidenceRecording("s1", "ev_escape").isEmpty(), "受控根目录之外的录像路径必须拒绝读取");
        Map<String, Object> resp = service.evidence("s1", "", 20);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>)resp.get("summary");
        Assertions.assertEquals(2, summary.get("recordings"));
    }

    @Test
    void navMetadataSurvivesReconnectLaneSwitchUserActionAndClearedOnBrowserClosed() throws IOException {
        SseEmitter first = mock(SseEmitter.class);
        service.subscribe("s1", first);
        clearInvocations(first);

        // nav 事件同步 title / loading / canGoBack / canGoForward 到 status 与 SSE 缓存
        service.onEvent("s1", "nav", MAPPER.readTree(
            "{\"url\":\"https://example.org/app\",\"title\":\"App Home\",\"loading\":true,\"canGoBack\":true,\"canGoForward\":false}"));
        Map<String, Object> status = service.status("s1");
        Assertions.assertEquals("https://example.org/app", status.get("url"));
        Assertions.assertEquals("App Home", status.get("title"));
        Assertions.assertEquals(true, status.get("loading"));
        Assertions.assertEquals(true, status.get("canGoBack"));
        Assertions.assertEquals(false, status.get("canGoForward"));

        // 全部订阅断开再重连，status 与 state-stream 仍能恢复最近一次导航元信息
        service.unsubscribe("s1", first);
        verify(runtime, timeout(2000)).mirrorControl("s1", false, 960, 55);
        Assertions.assertEquals("App Home", service.status("s1").get("title"));

        SseEmitter reconnected = mock(SseEmitter.class);
        service.subscribeState("s1", reconnected);
        verify(reconnected, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));

        // 兼容旧 mirror-nav 事件与子泳道隔离缓存 + selectLane 切换
        String childLane = "s1::browser::sub1";
        when(runtime.parentSessionOf(childLane)).thenReturn("s1");
        service.onEvent(childLane, "mirror-nav", MAPPER.readTree(
            "{\"url\":\"https://sub.example.org/docs\",\"title\":\"Sub Docs\",\"loading\":false,\"canGoBack\":false,\"canGoForward\":true}"));
        Assertions.assertEquals("App Home", service.status("s1").get("title"));

        Assertions.assertEquals(true, service.selectLane("s1", childLane).get("ok"));
        Map<String, Object> laneStatus = service.status("s1");
        Assertions.assertEquals(childLane, laneStatus.get("activeLane"));
        Assertions.assertEquals("https://sub.example.org/docs", laneStatus.get("url"));
        Assertions.assertEquals("Sub Docs", laneStatus.get("title"));
        Assertions.assertEquals(false, laneStatus.get("loading"));
        Assertions.assertEquals(false, laneStatus.get("canGoBack"));
        Assertions.assertEquals(true, laneStatus.get("canGoForward"));

        // userAction 返回的元信息直接合并进 HTTP 响应并刷新 status 缓存
        when(runtime.execute(eq(childLane), any(), any(Duration.class)))
            .thenReturn(new BrowserBackend.Reply("已跳转", null, Map.of("url", "https://sub.example.org/next", "title",
                "Next Page", "loading", false, "canGoBack", true, "canGoForward", false)));
        Map<String, Object> actionResult =
            service.userAction("s1", childLane, "navigate", Map.of("url", "https://sub.example.org/next"));
        Assertions.assertEquals(true, actionResult.get("ok"));
        Assertions.assertEquals("https://sub.example.org/next", actionResult.get("url"));
        Assertions.assertEquals("Next Page", actionResult.get("title"));
        Assertions.assertEquals(true, actionResult.get("canGoBack"));
        Assertions.assertEquals(false, actionResult.get("canGoForward"));
        Assertions.assertEquals("Next Page", service.status("s1").get("title"));

        // browser-closed 清理全部导航缓存
        service.onEvent("s1", "browser-closed", MAPPER.readTree("{\"reason\":\"closed\"}"));
        Assertions.assertEquals("", service.status("s1").get("url"));
        Assertions.assertEquals("", service.status("s1").get("title"));
        Assertions.assertEquals(false, service.status("s1").get("canGoBack"));
        Assertions.assertEquals(false, service.status("s1").get("canGoForward"));
    }

    @Test
    void defaultMirrorConfigUses1280WidthAnd78Quality(@TempDir Path temp) {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(PilotDataDir.class, () -> new PilotDataDir(temp.toString()))
            .withBean(ObjectMapper.class, ObjectMapper::new).withBean(RuntimeMirrors.class, RuntimeMirrors::defaults)
            .withUserConfiguration(BrowserHome.class, BrowserRuntime.class, BrowserControlService.class)
            .run(context -> {
                BrowserControlService defaultService = context.getBean(BrowserControlService.class);
                Assertions.assertTrue(defaultService.mirrorEnabled());
                BrowserRuntime rt = context.getBean(BrowserRuntime.class);
                // 验证装配默认值与 sidecar 默认分辨率/画质对齐（通过 ArgumentCaptor 无法直接捕获真 runtime，但可构造同等 Bean）
                Assertions.assertNotNull(rt);
            });

        BrowserRuntime mockRt = mock(BrowserRuntime.class);
        when(mockRt.availability()).thenReturn(Availability.ready());
        new ApplicationContextRunner().withBean(BrowserRuntime.class, () -> mockRt)
            .withBean(ObjectMapper.class, ObjectMapper::new).withUserConfiguration(BrowserControlService.class)
            .run(context -> {
                BrowserControlService defaultService = context.getBean(BrowserControlService.class);
                SseEmitter emitter = mock(SseEmitter.class);
                defaultService.subscribe("s1", emitter);
                ArgumentCaptor<Integer> width = ArgumentCaptor.forClass(Integer.class);
                ArgumentCaptor<Integer> quality = ArgumentCaptor.forClass(Integer.class);
                verify(mockRt, timeout(2000)).mirrorControl(eq("s1"), eq(true), width.capture(), quality.capture());
                Assertions.assertEquals(1280, width.getValue());
                Assertions.assertEquals(78, quality.getValue());
                defaultService.shutdown();
            });
    }

    @Test
    void autoFollowsNewlyRegisteredChildBrowserLaneAndNotifiesSubscribers() throws IOException {
        String childLane = "s1::browser::bagent_live";
        when(runtime.parentSessionOf(childLane)).thenReturn("s1");
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
        clearInvocations(runtime, emitter);

        service.onLaneChanged("s1", new BrowserRuntime.LaneInfo(childLane, "s1", "bagent_live", "首页巡检", Instant.now()));

        Assertions.assertEquals(childLane, service.status("s1").get("activeLane"));
        verify(runtime, timeout(2000)).mirrorControl("s1", false, 960, 55);
        verify(runtime, timeout(2000)).mirrorControl(childLane, true, 960, 55);
        verify(emitter, timeout(2000).atLeastOnce()).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void userActionPassesThroughTabsAndDiagnosticsMetadata() {
        List<Map<String, Object>> tabList =
            List.of(Map.of("id", "tab-1", "title", "Docs", "url", "http://127.0.0.1:5173/docs", "active", true));
        Map<String,
            Object> metadata = Map.of("url", "http://127.0.0.1:5173/docs", "title", "Docs", "tabs", tabList,
                "activeTabId", "tab-1", "tabId", "tab-1", "consoleErrors", 2, "failedRequests", 1, "blockedOrigins",
                List.of("https://blocked.example"));
        when(runtime.execute(eq("s1"), any(), any(Duration.class)))
            .thenReturn(new BrowserBackend.Reply("共 1 个标签页", null, metadata));

        Map<String, Object> result = service.userAction("s1", "", "tabs", Map.of());

        Assertions.assertEquals(true, result.get("ok"));
        Assertions.assertEquals(tabList, result.get("tabs"));
        Assertions.assertEquals("tab-1", result.get("activeTabId"));
        Assertions.assertEquals("tab-1", result.get("tabId"));
        Assertions.assertEquals(2, result.get("consoleErrors"));
        Assertions.assertEquals(1, result.get("failedRequests"));
        Assertions.assertEquals(List.of("https://blocked.example"), result.get("blockedOrigins"));
    }

    @Test
    void unregisteringActiveChildLaneAutomaticallyReturnsToParentLane() throws IOException {
        String childLane = "s1::browser::bagent_done";
        when(runtime.parentSessionOf(childLane)).thenReturn("s1");
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        service.onLaneChanged("s1", new BrowserRuntime.LaneInfo(childLane, "s1", "bagent_done", "子代理", Instant.now()));
        Assertions.assertEquals(childLane, service.status("s1").get("activeLane"));
        // 必须等单线程 controls 执行器排空前序 subscribe / switchMirrorLane 的 mirrorControl，
        // 避免 clearInvocations 之后延迟到达的旧 mirrorControl("s1", true) 造成间歇性双次计数抖动。
        verify(runtime, timeout(2000)).mirrorControl(childLane, true, 960, 55);
        clearInvocations(runtime, emitter);

        when(runtime.activeLanes("s1"))
            .thenReturn(List.of(new BrowserRuntime.LaneInfo("s1", "s1", "", "主会话", Instant.EPOCH)));
        service.onLaneChanged("s1", null);

        Assertions.assertEquals("s1", service.status("s1").get("activeLane"));
        verify(runtime, timeout(2000)).mirrorControl(childLane, false, 960, 55);
        verify(runtime, timeout(2000)).mirrorControl("s1", true, 960, 55);
    }

    @Test
    void propagatesBackendModeCapableAndTabsEventsAndAutoFollowsActiveLane() throws IOException {
        when(runtime.mirrorCapable()).thenReturn(true);
        SseEmitter emitter = mock(SseEmitter.class);
        service.subscribe("s1", emitter);
        clearInvocations(emitter);

        service.onEvent("s1", "control-state",
            MAPPER.readTree("{\"agentControlled\":true,\"controlStatus\":\"打开页面\",\"backendMode\":\"isolated\"}"));
        Assertions.assertEquals("isolated", service.status("s1").get("backendMode"));
        Assertions.assertEquals(true, service.status("s1").get("capable"));

        service.onEvent("s1", "tabs", MAPPER.readTree(
            "{\"activeTabId\":\"tab-2\",\"tabs\":[{\"id\":\"tab-2\",\"title\":\"TodoMVC\",\"url\":\"https://demo.playwright.dev\",\"active\":true}],\"backendMode\":\"isolated\"}"));
        verify(emitter, timeout(2000).atLeastOnce()).send(any(SseEmitter.SseEventBuilder.class));

        // 晚订阅者应收到缓存的 tabs 事件与状态快照
        SseEmitter late = mock(SseEmitter.class);
        service.subscribe("s1", late);
        verify(late, timeout(2000).atLeast(2)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void secondParallelChildLaneDoesNotHijackFirstActiveChildLaneAndFallbackPrefersRemainingChild() {
        String lane1 = "s1::browser::bagent_1";
        String lane2 = "s1::browser::bagent_2";
        when(runtime.parentSessionOf(lane1)).thenReturn("s1");
        when(runtime.parentSessionOf(lane2)).thenReturn("s1");
        var infoMain = new BrowserRuntime.LaneInfo("s1", "s1", "", "主会话", Instant.EPOCH);
        var info1 = new BrowserRuntime.LaneInfo(lane1, "s1", "bagent_1", "注册验证", Instant.now());
        var info2 = new BrowserRuntime.LaneInfo(lane2, "s1", "bagent_2", "定价巡检", Instant.now().plusMillis(10));

        when(runtime.activeLanes("s1")).thenReturn(List.of(infoMain, info1));
        service.onLaneChanged("s1", info1);
        Assertions.assertEquals(lane1, service.status("s1").get("activeLane"));

        // 第二个并行子代理启动时，不应抢走用户正在看的第一个子代理泳道
        when(runtime.activeLanes("s1")).thenReturn(List.of(infoMain, info1, info2));
        service.onLaneChanged("s1", info2);
        Assertions.assertEquals(lane1, service.status("s1").get("activeLane"));

        // 第一个子代理结束后，自动切到仍在运行的第二个子代理，而不是跳回空主会话
        when(runtime.activeLanes("s1")).thenReturn(List.of(infoMain, info2));
        service.onLaneChanged("s1", null);
        Assertions.assertEquals(lane2, service.status("s1").get("activeLane"));
    }
}
