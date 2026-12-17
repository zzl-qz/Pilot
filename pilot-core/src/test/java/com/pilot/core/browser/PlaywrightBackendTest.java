package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.WindowsJdkLoopbackSensitive;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link PlaywrightBackend} 的进程通信、元信息提取、环境合并与崩溃后镜像重放测试（通过轻量级模拟 sidecar 脚本）。
 */
@WindowsJdkLoopbackSensitive
class PlaywrightBackendTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void extractsNavigationMetadataAndReplaysMirrorsAfterSidecarRestart() throws Exception {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js，跳过 sidecar 协议单测");

        Path home = Files.createDirectories(temp.resolve("home"));
        Path logFile = temp.resolve("requests.log");
        Path pidFile = temp.resolve("sidecar.pid");
        Path script = temp.resolve("mock-sidecar.mjs");
        Files.writeString(script,
            """
                import fs from 'node:fs';
                import readline from 'node:readline';

                const logPath = process.env.PILOT_MOCK_LOG;
                fs.writeFileSync(process.env.PILOT_MOCK_PID, String(process.pid));
                fs.appendFileSync(logPath, `ENV_NODE_PATH=${process.env.NODE_PATH || ''}\\n`);
                process.stdout.write(JSON.stringify({ id: 0, ok: true, mirror: true }) + '\\n');

                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  const req = JSON.parse(line);
                  fs.appendFileSync(logPath, line + '\\n');
                  if (req.op === 'probe') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ready', capabilities: ['mirror'] }) + '\\n');
                    return;
                  }
                  if (req.op === 'crash') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'bye' }) + '\\n');
                    setTimeout(() => process.exit(1), 20);
                    return;
                  }
                  if (req.op === 'navigate') {
                    process.stdout.write(JSON.stringify({
                      id: req.id,
                      ok: true,
                      text: '已打开 ' + req.url,
                      url: req.url,
                      title: 'Demo Title',
                      loading: false,
                      canGoBack: true,
                      canGoForward: false,
                      activeTabId: 'tab-1',
                      tabs: [{ id: 'tab-1', title: 'Demo Title', url: req.url, active: true }]
                    }) + '\\n');
                    return;
                  }
                  process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ok' }) + '\\n');
                });
                """,
            StandardCharsets.UTF_8);

        PlaywrightBackend backend =
            new PlaywrightBackend(node, script, home, MAPPER, 0L, Map.of("PILOT_MOCK_LOG", logFile.toString(),
                "PILOT_MOCK_PID", pidFile.toString(), "NODE_PATH", temp.resolve("extra_modules").toString()));
        try {
            assertTrue(backend.probe().available());
            assertTrue(backend.mirrorCapable());
            long firstPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).strip());

            backend.mirrorControl("s1", true, 1280, 72, true);
            BrowserBackend.Reply first =
                backend.execute("s1", Map.of("op", "navigate", "url", "https://example.org/a"), Duration.ofSeconds(5));
            assertEquals("https://example.org/a", first.metadata().get("url"));
            assertEquals("Demo Title", first.metadata().get("title"));
            assertEquals(false, first.metadata().get("loading"));
            assertEquals(true, first.metadata().get("canGoBack"));
            assertEquals(false, first.metadata().get("canGoForward"));
            assertEquals("tab-1", first.metadata().get("activeTabId"));
            assertEquals(
                List.of(Map.of("id", "tab-1", "title", "Demo Title", "url", "https://example.org/a", "active", true)),
                first.metadata().get("tabs"));

            // 触发 sidecar 意外退出并等待 OS 确认进程终止，不提前触发重启以免消耗重启提示与状态
            backend.execute("s1", Map.of("op", "crash"), Duration.ofSeconds(5));
            waitFor(() -> ProcessHandle.of(firstPid).map(ph -> !ph.isAlive()).orElse(true));

            // 触发 restart + replayMirroredSessions（非 mirror/ping/probe 操作触发重放）
            BrowserBackend.Reply afterRestart =
                backend.execute("s1", Map.of("op", "navigate", "url", "https://example.org/b"), Duration.ofSeconds(5));
            assertTrue(afterRestart.text().contains("重启过"), "重启后首次业务调用应提示状态丢失");
            assertEquals("https://example.org/b", afterRestart.metadata().get("url"));

            waitFor(() -> countMatches(logFile, "\"op\":\"mirror-start\"") >= 2);
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            long mirrorStarts = lines.stream().filter(line -> line.contains("\"op\":\"mirror-start\"")).count();
            assertTrue(mirrorStarts >= 2, "sidecar 重启后应自动重放 mirror-start，实际 logs:\n" + String.join("\n", lines));
            assertTrue(lines.stream().anyMatch(line -> line.contains("\"op\":\"mirror-start\"")
                && line.contains("\"maxWidth\":1280") && line.contains("\"quality\":72")));
            assertTrue(
                lines.stream().anyMatch(line -> line.startsWith("ENV_NODE_PATH=") && line.contains("extra_modules")));
            assertFalse(lines.isEmpty());
        } finally {
            backend.close();
        }
    }

    @Test
    void coalescesBurstMirrorFramesLatestWinsWithoutDroppingControlEvents() throws Exception {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js，跳过镜像背压单测");

        Path home = Files.createDirectories(temp.resolve("mirror-home"));
        Path script = temp.resolve("burst-mirror-sidecar.mjs");
        Files.writeString(script,
            """
                import readline from 'node:readline';
                process.stdout.write(JSON.stringify({ id: 0, ok: true }) + '\\n');
                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  const req = JSON.parse(line);
                  if (req.op === 'probe') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ready', capabilities: ['mirror'] }) + '\\n');
                    return;
                  }
                  if (req.op === 'burst') {
                    for (let i = 1; i <= 40; i++) {
                      process.stdout.write(JSON.stringify({ event: 'mirror-frame', session: req.session, frame: 'frame-' + i, w: 800, h: 600 }) + '\\n');
                    }
                    process.stdout.write(JSON.stringify({ event: 'nav', session: req.session, url: 'http://localhost/done' }) + '\\n');
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'sent' }) + '\\n');
                    return;
                  }
                  process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ok' }) + '\\n');
                });
                """,
            StandardCharsets.UTF_8);

        PlaywrightBackend backend = new PlaywrightBackend(node, script, home, MAPPER, 0L, Map.of());
        try {
            assertTrue(backend.probe().available());
            List<String> frames = new CopyOnWriteArrayList<>();
            List<String> navs = new CopyOnWriteArrayList<>();
            CountDownLatch firstFrameStarted = new CountDownLatch(1);
            CountDownLatch releaseFirstFrame = new CountDownLatch(1);
            CountDownLatch navReceived = new CountDownLatch(1);

            backend.setEventListener((sessionId, event, payload) -> {
                if ("mirror-frame".equals(event)) {
                    frames.add(payload.path("frame").asString(""));
                    if (frames.size() == 1) {
                        firstFrameStarted.countDown();
                        try {
                            releaseFirstFrame.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                } else if ("nav".equals(event)) {
                    navs.add(payload.path("url").asString(""));
                    navReceived.countDown();
                }
            });

            BrowserBackend.Reply reply = backend.execute("s-burst", Map.of("op", "burst"), Duration.ofSeconds(5));
            assertEquals("sent", reply.text());
            assertTrue(firstFrameStarted.await(3, TimeUnit.SECONDS), "应收到首帧");
            // 留出时间让 40 帧全部被 reader 线程读完并在最新帧槽位合并
            Thread.sleep(150);
            releaseFirstFrame.countDown();
            assertTrue(navReceived.await(3, TimeUnit.SECONDS), "非镜像事件 nav 不能被丢弃");
            waitFor(() -> frames.contains("frame-40"));

            assertEquals(List.of("http://localhost/done"), navs);
            assertEquals("frame-40", frames.get(frames.size() - 1), "必须保留最新一帧");
            assertTrue(frames.size() < 20, "突发 40 帧在慢消费者下应被合并，实际投递数=" + frames.size());
        } finally {
            backend.close();
        }
    }

    @Test
    void reportsClearErrorWhenSidecarScriptIsMissing() {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js");
        PlaywrightBackend backend =
            new PlaywrightBackend(node, temp.resolve("missing.mjs"), temp, MAPPER, 0L, Map.of());
        try {
            var availability = backend.probe();
            assertFalse(availability.available());
            assertTrue(availability.reason().contains("missing.mjs"), availability.reason());
            BrowserBackend.BrowserException err = assertThrows(BrowserBackend.BrowserException.class,
                () -> backend.execute("s1", Map.of("op", "ping"), Duration.ofSeconds(2)));
            assertTrue(err.getMessage().contains("missing.mjs"), err.getMessage());
        } finally {
            backend.close();
        }
    }

    @Test
    void fallsBackOnPointerInterceptClickAndRetriesTransientScreenshotFailure() throws Exception {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "当前环境缺少 Node.js");

        Path home = Files.createDirectories(temp.resolve("stability-home"));
        Path shotFile = temp.resolve("recovered-shot.png");
        Path logFile = temp.resolve("stability.log");
        Path script = temp.resolve("stability-sidecar.mjs");
        Files.writeString(script,
            """
                import fs from 'node:fs';
                import readline from 'node:readline';

                const logPath = process.env.PILOT_STAB_LOG;
                const shotPath = process.env.PILOT_STAB_SHOT;
                let shotAttempts = 0;
                process.stdout.write(JSON.stringify({ id: 0, ok: true }) + '\\n');
                const rl = readline.createInterface({ input: process.stdin });
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  const req = JSON.parse(line);
                  fs.appendFileSync(logPath, req.op + ':' + Boolean(req.force) + '\\n');
                  if (req.op === 'probe') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ready' }) + '\\n');
                    return;
                  }
                  if (req.op === 'click') {
                    if (!req.force) {
                      process.stdout.write(JSON.stringify({
                        id: req.id, ok: false,
                        error: 'locator.click: Timeout 5000ms exceeded. <span> intercepts pointer events'
                      }) + '\\n');
                      return;
                    }
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: '已点击 #submit' }) + '\\n');
                    return;
                  }
                  if (req.op === 'scroll') {
                    process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: '已滚动' }) + '\\n');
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
                  process.stdout.write(JSON.stringify({ id: req.id, ok: true, text: 'ok' }) + '\\n');
                });
                """,
            StandardCharsets.UTF_8);

        PlaywrightBackend backend = new PlaywrightBackend(node, script, home, MAPPER, 0L,
            Map.of("PILOT_STAB_LOG", logFile.toString(), "PILOT_STAB_SHOT", shotFile.toString()));
        try {
            assertTrue(backend.probe().available());

            // 1. 点击遇 pointer-events 拦截 -> 自动滚动并带 force=true 回退成功
            BrowserBackend.Reply clickReply =
                backend.execute("s1", Map.of("op", "click", "selector", "#submit"), Duration.ofSeconds(5));
            assertEquals("已点击 #submit", clickReply.text());

            // 2. 首次截图未产出文件 -> 有界重试并在第 2 次成功取得截图
            BrowserBackend.Reply shotReply =
                backend.execute("s1", Map.of("op", "screenshot", "path", shotFile.toString()), Duration.ofSeconds(5));
            assertEquals(shotFile.toString(), shotReply.screenshot());

            List<String> ops = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            assertTrue(ops.contains("click:false") && ops.contains("scroll:false") && ops.contains("click:true"),
                ops.toString());
            assertEquals(2, ops.stream().filter("screenshot:false"::equals).count(), ops.toString());
        } finally {
            backend.close();
        }
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
    }

    private static long countMatches(Path file, String needle) {
        try {
            if (!Files.isRegularFile(file)) {
                return 0;
            }
            return Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter(line -> line.contains(needle))
                .count();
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
