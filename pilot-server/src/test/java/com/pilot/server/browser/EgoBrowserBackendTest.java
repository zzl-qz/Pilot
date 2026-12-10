package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.browser.BrowserBackend;

import tools.jackson.databind.ObjectMapper;

/** {@link EgoBrowserBackend} 跨平台可执行探测、安全护栏、会话空间复用与协议解析测试。 */
class EgoBrowserBackendTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void locatesCrossPlatformExecutablesAndHandlesMissingBinary(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve(".local").resolve("bin").resolve("ego-browser");
        Files.createDirectories(fakeBin.getParent());
        Files.writeString(fakeBin, "#!/bin/sh\necho ok\n");
        fakeBin.toFile().setExecutable(true);

        Path macFound = EgoBrowserBackend.locateExecutable("Mac OS X", tempDir, Map.of(), null);
        assertEquals(fakeBin.toRealPath(), macFound.toRealPath());

        List<Path> winCandidates = EgoBrowserBackend.standardInstallCandidates("Windows 11", tempDir,
            Map.of("LOCALAPPDATA", tempDir.resolve("Local").toString()));
        assertTrue(winCandidates.stream().anyMatch(p -> p.toString().endsWith("ego-browser.exe")));

        Path missing = EgoBrowserBackend.locateExecutable("Linux", tempDir.resolve("empty"), Map.of(), null);
        assertNull(missing);
    }

    @Test
    void probesVersionIgnoresNoticeBannerAndExecutesCommandsWithPersistentSpaceId(@TempDir Path tempDir)
        throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        List<String> capturedScripts = new ArrayList<>();
        EgoBrowserBackend.CommandRunner runner = (cmd, stdin, timeout) -> {
            if (cmd.contains("--version")) {
                return new EgoBrowserBackend.CommandOutput(0,
                    "ego-browser 0.6.4.31\n  chromium 158.0.8127.89\n  node v26.13.0\n"
                        + "[ego-browser:notice] Ego Lite update is available\n",
                    "");
            }
            capturedScripts.add(stdin);
            String body = stdin.contains("\"op\":\"navigate\"")
                ? "{\"ok\":true,\"text\":\"已打开\",\"url\":\"https://example.com\",\"title\":\"Example\",\"spaceId\":42,\"activePageLabel\":\"p1\"}"
                : "{\"ok\":true,\"text\":\"[snapshot] ok\",\"url\":\"https://example.com\",\"title\":\"Example\",\"spaceId\":42,\"activePageLabel\":\"p1\"}";
            return new EgoBrowserBackend.CommandOutput(0,
                "[ego-browser:notice] update hint\nuser log line\n" + EgoBrowserBackend.RESULT_MARKER + body + "\n",
                "");
        };

        EgoBrowserBackend backend = new EgoBrowserBackend(mapper, runner, fakeBin);
        EgoBrowserBackend.EgoProbeResult probe = backend.probe();
        assertTrue(probe.ok());
        assertEquals("ego-browser 0.6.4.31 · chromium 158.0.8127.89 · node v26.13.0", probe.version());
        assertTrue(backend.availability().available());

        BrowserBackend.Reply nav =
            backend.execute("sess-1", Map.of("op", "navigate", "url", "https://example.com"), Duration.ofSeconds(15));
        assertEquals("已打开", nav.text());
        assertEquals("ego", nav.metadata().get("engine"));
        assertEquals("https://example.com", nav.metadata().get("url"));
        assertEquals(42L, nav.metadata().get("spaceId"));
        assertEquals("https://example.com", backend.currentUrl("sess-1"));

        BrowserBackend.Reply snap = backend.execute("sess-1", Map.of("op", "snapshot"), Duration.ofSeconds(15));
        assertEquals("[snapshot] ok", snap.text());
        assertTrue(capturedScripts.get(1).contains("\"spaceId\":42"), "二次调用应复用同一个 Ego TaskSpace id");

        backend.closeSession("sess-1");
        assertNull(backend.currentUrl("sess-1"));
        assertEquals(3, capturedScripts.size(), "closeSession 应向 Ego 发送 close 清理空间");
    }

    @Test
    void parsesStructuredMarkerEmittedOnStderrByRealEgoLite(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        EgoBrowserBackend backend = new EgoBrowserBackend(mapper, (cmd, stdin,
            timeout) -> new EgoBrowserBackend.CommandOutput(0, "", "[ego-browser:notice] Ego Lite update is available\n"
                + EgoBrowserBackend.RESULT_MARKER
                + "{\"ok\":true,\"text\":\"stderr结果\",\"url\":\"http://127.0.0.1:8080/\",\"title\":\"Demo\",\"spaceId\":99,\"activePageLabel\":\"p1\"}\n"),
            fakeBin);

        BrowserBackend.Reply reply = backend.execute("sess-err",
            Map.of("op", "navigate", "url", "http://127.0.0.1:8080/"), Duration.ofSeconds(10));
        assertEquals("stderr结果", reply.text());
        assertEquals(99L, reply.metadata().get("spaceId"));
        assertEquals("http://127.0.0.1:8080/", backend.currentUrl("sess-err"));
    }

    @Test
    void enforcesCdpSecurityGuardrailsBeforeInvokingEgo(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        EgoBrowserBackend backend = new EgoBrowserBackend(mapper, (cmd, stdin, timeout) -> {
            throw new AssertionError("被安全守卫拦下的命令绝不应启动 ego-browser 子进程");
        }, fakeBin);

        assertThrows(BrowserBackend.BrowserException.class, () -> backend.execute("s1",
            Map.of("op", "cdp", "method", "Network.clearBrowserCookies"), Duration.ofSeconds(5)));
        assertThrows(BrowserBackend.BrowserException.class, () -> backend.execute("s1",
            Map.of("op", "cdp", "method", "Network.clearBrowserCache"), Duration.ofSeconds(5)));
        assertThrows(BrowserBackend.BrowserException.class, () -> backend.execute("s1",
            Map.of("op", "cdp", "method", "Storage.clearCookies", "params", Map.of()), Duration.ofSeconds(5)));
        assertThrows(BrowserBackend.BrowserException.class,
            () -> backend.execute("s1", Map.of("op", "cdp", "method", "Browser.close"), Duration.ofSeconds(5)));
        assertThrows(BrowserBackend.BrowserException.class,
            () -> backend.execute("s1",
                Map.of("op", "cdp", "method", "Page.reload", "params", Map.of("sessionId", "hijack")),
                Duration.ofSeconds(5)));

        // 允许带 browserContextId 限定的 Storage.clearCookies 或显式 allowProfileClear
        EgoBrowserBackend.enforceSecurityGuardrails(
            Map.of("op", "cdp", "method", "Storage.clearCookies", "params", Map.of("browserContextId", "ctx-1")));
        EgoBrowserBackend.enforceSecurityGuardrails(
            Map.of("op", "cdp", "method", "Network.clearBrowserCookies", "allowProfileClear", true));
    }

    @Test
    void liveLocalEgoBinaryHandshakeWhenInstalled() {
        Path detected = EgoBrowserBackend.locateExecutable(System.getProperty("os.name", ""),
            Path.of(System.getProperty("user.home", ".")), System.getenv(), null);
        Assumptions.assumeTrue(detected != null, "本机未安装 ego-browser，跳过实机版本握手测试");
        EgoBrowserBackend backend = new EgoBrowserBackend(mapper);
        EgoBrowserBackend.EgoProbeResult probe = backend.probe();
        assertTrue(probe.ok(), probe.error());
        assertNotNull(probe.version());
        assertFalse(probe.version().isBlank());
        assertFalse("unknown".equals(probe.version()), "实机 ego-browser --version 不应回退为 unknown");
    }
}
