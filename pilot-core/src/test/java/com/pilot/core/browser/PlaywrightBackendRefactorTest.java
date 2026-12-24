package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 面向拆分后 {@link PlaywrightBackend} 协作类与 {@link BrowserHandoffBroker} 的无回环单测
 */
class PlaywrightBackendRefactorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void extractsFullMetadataAndFriendlyErrorInProtocol() throws Exception {
        JsonNode reply = MAPPER.readTree("""
                {
                  "ok": true,
                  "url": "https://example.org/app",
                  "title": "App",
                  "loading": false,
                  "canGoBack": true,
                  "canGoForward": false,
                  "sensitive": true,
                  "layoutPass": true,
                  "layoutSummary": "ok",
                  "observationFailed": false,
                  "consoleErrors": 1,
                  "pageErrors": 2,
                  "failedRequests": 3,
                  "tabId": "t1",
                  "activeTabId": "t1",
                  "tabs": [{"id": "t1", "title": "App", "url": "https://example.org/app", "active": true}],
                  "blockedOrigins": ["https://blocked.test"],
                  "gate": {"kind": "auth", "reason": "login required"},
                  "download": {"name": "a.pdf", "path": "/tmp/a.pdf", "mimeType": "application/pdf", "sizeBytes": 42, "basis": "link"},
                  "recording": {"path": "/tmp/r.webm", "frames": 10, "actions": 4, "durationMs": 500}
                }
                """);

        Map<String, Object> meta = PlaywrightBackendProtocol.extractMetadata(reply);
        assertEquals("https://example.org/app", meta.get("url"));
        assertEquals("App", meta.get("title"));
        assertEquals(true, meta.get("sensitive"));
        assertEquals(1, meta.get("consoleErrors"));
        assertEquals(2, meta.get("pageErrors"));
        assertEquals(3, meta.get("failedRequests"));
        assertEquals(List.of("https://blocked.test"), meta.get("blockedOrigins"));
        assertEquals(Map.of("kind", "auth", "reason", "login required"), meta.get("gate"));
        assertTrue(PlaywrightBackendProtocol.declaresMirror(MAPPER.readTree("[\"mirror\"]")));
        assertFalse(PlaywrightBackendProtocol.declaresMirror(MAPPER.readTree("{}")));
        assertTrue(PlaywrightBackendProtocol.friendlyError("Cannot find module 'playwright-core'")
                .contains("playwright-core 未就绪"));
    }

    @Test
    void verifiesProcessIpcClickFallbackScreenshotRetryAndMirrorCoalescing() throws Exception {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js，跳过 sidecar IPC 单测");

        Path home = Files.createDirectories(temp.resolve("ipc-home"));
        Path shotFile = temp.resolve("shot.png");
        Path logFile = temp.resolve("ipc.log");
        Path pidFile = temp.resolve("ipc.pid");
        Path script = temp.resolve("mock-ipc-sidecar.mjs");
        Files.writeString(script, """
                import fs from 'node:fs';
                import readline from 'node:readline';

                const logPath = process.env.PILOT_TEST_LOG;
                const shotPath = process.env.PILOT_TEST_SHOT;
                fs.writeFileSync(process.env.PILOT_TEST_PID, String(process.pid));
                fs.appendFileSync(logPath, `ENV_NODE_PATH=${process.env.NODE_PATH || ''}\\n`);
                let shotAttempts = 0;
                process.stdout.write(JSON.stringify({ id: 0, ok: true }) + '\\n');

                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  const req = JSON.parse(line);
                  fs.appendFileSync(logPath, req.op + ':' + Boolean(req.force) + '\\n');
                  if (req.op === 'probe') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ready', capabilities: ['mirror'] }) + '\\n');
                    return;
                  }
                  if (req.op === 'click' && !req.force) {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: false, error: '<span> intercepts pointer events' }) + '\\n');
                    return;
                  }
                  if (req.op === 'screenshot') {
                    shotAttempts += 1;
                    if (shotAttempts === 1) {
                      process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'empty' }) + '\\n');
                      return;
                    }
                    fs.writeFileSync(shotPath, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a]));
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: '已截图', screenshot: shotPath }) + '\\n');
                    return;
                  }
                  if (req.op === 'burst') {
                    for (let i = 1; i <= 30; i++) {
                      process.stdout.write(JSON.stringify({ event: 'mirror-frame', session: req.session, frame: 'f-' + i }) + '\\n');
                    }
                    process.stdout.write(JSON.stringify({ event: 'navigation', session: req.session, url: 'http://localhost/after-burst' }) + '\\n');
                    process.stdout.write(JSON.stringify({ event: 'control-state', session: req.session, agentControlled: true }) + '\\n');
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'burst-ok' }) + '\\n');
                    return;
                  }
                  if (req.op === 'crash') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'bye' }) + '\\n');
                    setTimeout(() => process.exit(1), 20);
                    return;
                  }
                  process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ok:' + req.op, url: req.url || '' }) + '\\n');
                });
                """, StandardCharsets.UTF_8);

        PlaywrightBackend backend = new PlaywrightBackend(node, script, home, MAPPER, 0L,
                Map.of("PILOT_TEST_LOG", logFile.toString(), "PILOT_TEST_SHOT", shotFile.toString(),
                        "PILOT_TEST_PID", pidFile.toString(), "NODE_PATH", temp.resolve("mods").toString()));
        try {
            assertTrue(backend.probe().available());
            assertTrue(backend.mirrorCapable());
            long firstPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).strip());

            backend.mirrorControl("s1", true, 1024, 70, true);
            BrowserBackend.Reply clickReply =
                    backend.execute("s1", Map.of("op", "click", "selector", "#go"), Duration.ofSeconds(5));
            assertEquals("ok:click", clickReply.text());

            BrowserBackend.Reply shotReply =
                    backend.execute("s1", Map.of("op", "screenshot", "path", shotFile.toString()), Duration.ofSeconds(5));
            assertEquals(shotFile.toString(), shotReply.screenshot());

            List<String> frames = new CopyOnWriteArrayList<>();
            CountDownLatch firstFrame = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch navSeen = new CountDownLatch(1);
            backend.setEventListener((sid, kind, payload) -> {
                if ("mirror-frame".equals(kind)) {
                    frames.add(payload.path("frame").asString(""));
                    if (frames.size() == 1) {
                        firstFrame.countDown();
                        try {
                            releaseFirst.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                } else if ("navigation".equals(kind)) {
                    navSeen.countDown();
                }
            });

            assertEquals("burst-ok", backend.execute("s1", Map.of("op", "burst"), Duration.ofSeconds(5)).text());
            assertTrue(firstFrame.await(3, TimeUnit.SECONDS));
            Thread.sleep(120);
            releaseFirst.countDown();
            assertTrue(navSeen.await(3, TimeUnit.SECONDS));
            waitFor(() -> frames.contains("f-30"));
            assertEquals("f-30", frames.getLast());
            assertEquals("http://localhost/after-burst", backend.currentUrl("s1"));
            assertTrue(backend.agentControlled("s1"));

            backend.execute("s1", Map.of("op", "crash"), Duration.ofSeconds(5));
            waitFor(() -> ProcessHandle.of(firstPid).map(ph -> !ph.isAlive()).orElse(true));

            BrowserBackend.Reply restarted =
                    backend.execute("s1", Map.of("op", "navigate", "url", "https://example.org/b"), Duration.ofSeconds(5));
            assertTrue(restarted.text().contains("重启过"));
            waitFor(() -> countMatches(logFile, "mirror-start:false") >= 2);
            List<String> logLines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            assertTrue(logLines.contains("click:false") && logLines.contains("scroll:false")
                    && logLines.contains("click:true"));
            assertTrue(logLines.stream().anyMatch(l -> l.startsWith("ENV_NODE_PATH=") && l.contains("mods")));
        } finally {
            backend.close();
        }
    }

    @Test
    void enforcesChineseChecksAndLifecycleOnBrowserHandoffBroker() throws Exception {
        IllegalArgumentException clockErr =
                assertThrows(IllegalArgumentException.class, () -> new BrowserHandoffBroker(null));
        assertTrue(clockErr.getMessage().contains("不能为空"));

        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        IllegalArgumentException blankErr = assertThrows(IllegalArgumentException.class,
                () -> broker.request(new BrowserHandoffBroker.PendingHandoff("h0", "s1", "  ", "", "auth", "", "",
                        Instant.now(), null), Duration.ofSeconds(10)));
        assertTrue(blankErr.getMessage().contains("不能为空"));

        List<BrowserHandoffBroker.EventKind> events = new CopyOnWriteArrayList<>();
        broker.addListener(ev -> events.add(ev.eventKind()));
        var f1 = broker.request(new BrowserHandoffBroker.PendingHandoff("h1", "s1", "bs1", "a1", "auth", "请登录",
                "https://example.org", null, null), Duration.ofMinutes(1));
        assertTrue(broker.pendingForBrowser("bs1").isPresent());
        assertEquals(1, broker.pending("s1").size());
        assertTrue(broker.resume("s1", "done"));
        BrowserHandoffBroker.Resolution res = f1.get(2, TimeUnit.SECONDS);
        assertTrue(res.completed());
        assertEquals("done", res.note());
        assertTrue(broker.pending("s1").isEmpty());
        assertEquals(List.of(BrowserHandoffBroker.EventKind.REQUESTED, BrowserHandoffBroker.EventKind.RESUMED), events);

        broker.setInteractiveSessionCheck("s1"::equals);
        assertTrue(broker.hasInteractiveClient("s1"));
        assertFalse(broker.hasInteractiveClient("s2"));
    }

    @Test
    void preservesInterruptFlagWhenReaperSleepInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(PlaywrightBackendProcess.sleepReaperInterval(1_000L));
            assertTrue(Thread.currentThread().isInterrupted(), "reaper 休眠被中断后必须恢复线程中断位");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void preservesInterruptFlagAndTerminatesSidecarWhenHandshakeInterrupted() throws Exception {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js，跳过 sidecar 握手中断单测");

        Path home = Files.createDirectories(temp.resolve("interrupt-home"));
        Path script = temp.resolve("silent-sidecar.mjs");
        Files.writeString(script, "setTimeout(() => {}, 15000);\n", StandardCharsets.UTF_8);

        PlaywrightBackendProcess backendProcess = new PlaywrightBackendProcess(node, script, home, MAPPER, 0L,
                Map.of(), event -> {}, () -> false, skip -> {});
        try {
            Thread.currentThread().interrupt();
            BrowserBackend.BrowserException error = assertThrows(BrowserBackend.BrowserException.class,
                    () -> backendProcess.request(null, "probe", Map.of(), Duration.ofSeconds(5)));
            assertTrue(Thread.currentThread().isInterrupted(), "sidecar 握手等待被中断后必须恢复线程中断位");
            assertTrue(error.getMessage().contains("握手被中断"), error.getMessage());
            assertFalse(backendProcess.isAlive(), "握手被中断后必须终止刚拉起的 sidecar 进程");
        } finally {
            Thread.interrupted();
            backendProcess.close();
        }
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(30);
        }
    }

    private static long countMatches(Path file, String needle) {
        try {
            if (!Files.isRegularFile(file)) {
                return 0;
            }
            return Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter(needle::equals).count();
        } catch (Exception e) {
            return 0;
        }
    }

    private static Path findNode() {
        Path direct = BrowserIntegrationTest.findNode();
        if (direct != null) {
            return direct;
        }
        for (Path dir : List.of(Path.of("/opt/homebrew/bin"), Path.of("/usr/local/bin"), Path.of("/usr/bin"))) {
            Path candidate = dir.resolve("node");
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
