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
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.PilotDataDir;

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

    @Test
    void runtimeEgoSessionViewRoutesWithoutMutatingGlobalEngineMode(@TempDir Path tempDir) {
        BrowserHome home = new BrowserHome(new PilotDataDir(tempDir.toString()), "");
        BrowserRuntime runtime = new BrowserRuntime(home, mapper, RuntimeMirrors.defaults(), true, false, false, true,
            true, "", -1, "", "", "");
        assertEquals("builtin", runtime.activeEngineMode());

        BrowserBackend egoView = runtime.forEgoSession();
        assertEquals(runtime, BrowserRuntime.unwrap(egoView));
        assertEquals(runtime, BrowserRuntime.unwrap(runtime));
        assertEquals(null, BrowserRuntime.unwrap(null));
        assertFalse(egoView.supportsProcessRecording());

        egoView.setAgentControl("sess-ego", true, "navigating");
        assertTrue(runtime.agentControlled("sess-ego"));
        egoView.stopControl("sess-ego");
        assertFalse(runtime.agentControlled("sess-ego"));
        assertTrue(egoView.interactionsPaused("sess-ego"));
        assertEquals("builtin", runtime.activeEngineMode(), "单轮 Ego 视图不得改写全局默认引擎模式");
    }

    @Test
    void releasesTurnControlHandsOffDetectsTakeoverAndUsesReadableSpaceName(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        List<String> capturedScripts = new ArrayList<>();
        EgoBrowserBackend backend = new EgoBrowserBackend(mapper, (cmd, stdin, timeout) -> {
            capturedScripts.add(stdin);
            if (stdin.contains("\"op\":\"navigate\"")) {
                return new EgoBrowserBackend.CommandOutput(0, EgoBrowserBackend.RESULT_MARKER
                    + "{\"ok\":true,\"text\":\"nav ok\",\"url\":\"https://crm.example.com/189\",\"title\":\"CRM\",\"spaceId\":77,\"activePageLabel\":\"p1\"}\n",
                    "");
            }
            if (stdin.contains("\"op\":\"release_control\"")) {
                return new EgoBrowserBackend.CommandOutput(0,
                    EgoBrowserBackend.RESULT_MARKER + "{\"ok\":true,\"text\":\"released\",\"spaceId\":77}\n", "");
            }
            if (stdin.contains("\"op\":\"handoff\"")) {
                return new EgoBrowserBackend.CommandOutput(0,
                    EgoBrowserBackend.RESULT_MARKER + "{\"ok\":true,\"text\":\"handed off\",\"spaceId\":77}\n", "");
            }
            if (stdin.contains("\"op\":\"click\"")) {
                return new EgoBrowserBackend.CommandOutput(1, EgoBrowserBackend.RESULT_MARKER
                    + "{\"ok\":false,\"userTookOver\":true,\"error\":\"用户已在 Ego Lite 窗口接管\"}\n", "");
            }
            return new EgoBrowserBackend.CommandOutput(0,
                EgoBrowserBackend.RESULT_MARKER + "{\"ok\":true,\"text\":\"ok\",\"spaceId\":77}\n", "");
        }, fakeBin);

        backend.registerSessionLabel("sess-crm", "瑞思特 CRM 客户创建");
        backend.execute("sess-crm", Map.of("op", "navigate", "url", "https://crm.example.com/189"),
            Duration.ofSeconds(10));
        assertTrue(capturedScripts.get(0).contains("Pilot · 瑞思特 CRM 客户创建 ("), "应使用可读任务空间名而非原始哈希");
        assertTrue(capturedScripts.get(0).contains("\"reclaim\":false"));
        assertEquals(List.of("sess-crm"), backend.activeSessionsMatching(s -> true));

        // 1) 单轮任务结束释放占用态：发送 release_control，幂等不重复拉起子进程
        backend.releaseTurnControl("sess-crm");
        assertEquals(2, capturedScripts.size());
        assertTrue(capturedScripts.get(1).contains("\"op\":\"release_control\""));
        assertTrue(backend.activeSessionsMatching(s -> true).isEmpty(), "释放后不应仍标记为活跃占用态");
        backend.releaseTurnControl("sess-crm");
        assertEquals(2, capturedScripts.size(), "重复释放应为无副作用空操作");

        // 2) 新一轮续跑自动携带 reclaim=true 以便 claimTaskSpace 复用原空间
        backend.execute("sess-crm", Map.of("op", "snapshot"), Duration.ofSeconds(10));
        assertTrue(capturedScripts.get(2).contains("\"reclaim\":true"), "释放后下一轮续跑应允许 reclaim");

        // 3) 人工接管 clearOverlay 发送 handoff；接管完成 invalidateRefs 后下次调用允许 reclaim
        backend.clearOverlay("sess-crm");
        assertTrue(capturedScripts.get(3).contains("\"op\":\"handoff\""));
        backend.invalidateRefs("sess-crm");
        backend.execute("sess-crm", Map.of("op", "describe"), Duration.ofSeconds(10));
        assertTrue(capturedScripts.get(4).contains("\"reclaim\":true"), "接管完成后应允许 takeOverTaskSpace 恢复");

        // 4) 运行中途用户在 Ego Lite 点「接管」：识别 userTookOver 并退出活跃态
        assertThrows(BrowserBackend.BrowserException.class,
            () -> backend.execute("sess-crm", Map.of("op", "click", "ref", "@1"), Duration.ofSeconds(10)));
        assertTrue(backend.activeSessionsMatching(s -> true).isEmpty(), "用户接管后不得继续视为 Agent 占有");
    }

    @Test
    void enforcesHostAllowAndDenyGuardrailsAndFocusPage(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        List<String> scripts = new ArrayList<>();
        EgoBrowserBackend backend = new EgoBrowserBackend(mapper, (cmd, stdin, timeout) -> {
            scripts.add(stdin);
            return new EgoBrowserBackend.CommandOutput(0, EgoBrowserBackend.RESULT_MARKER
                + "{\"ok\":true,\"text\":\"ok\",\"url\":\"https://app.example.com\",\"title\":\"App\",\"spaceId\":88,\"activePageLabel\":\"p1\"}\n",
                "");
        }, fakeBin, () -> new EgoBrowserBackend.HostPolicy("*.example.com", "evil.example.com,blocked.test"));

        // deny 优先于 allow
        assertThrows(BrowserBackend.BrowserException.class, () -> backend.execute("s-host",
            Map.of("op", "navigate", "url", "https://evil.example.com/x"), Duration.ofSeconds(5)));
        // 非白名单外网拒绝
        assertThrows(BrowserBackend.BrowserException.class,
            () -> backend.execute("s-host", Map.of("op", "open", "url", "https://other.org/"), Duration.ofSeconds(5)));
        assertTrue(scripts.isEmpty(), "被主机清单拦下的请求不得拉起 ego-browser 子进程");

        // 白名单命中与本机回环放行，相对路径 fetch 放行
        backend.execute("s-host", Map.of("op", "navigate", "url", "https://app.example.com"), Duration.ofSeconds(5));
        backend.execute("s-host", Map.of("op", "navigate", "url", "http://127.0.0.1:5173/"), Duration.ofSeconds(5));
        backend.execute("s-host", Map.of("op", "fetch", "url", "/api/customers"), Duration.ofSeconds(5));
        backend.focusPage("s-host");
        assertEquals(4, scripts.size());
        assertTrue(scripts.get(3).contains("\"op\":\"focus\""), "focusPage 应发送 focus 命令置前 Ego Lite 窗口");
    }

    @Test
    void enforcesRfc1918AllowlistApprovalAndHardBlocksMetadataPublicIpAndCredentialUrls(@TempDir Path tempDir)
        throws Exception {
        Path fakeBin = tempDir.resolve("ego-browser");
        Files.writeString(fakeBin, "stub");
        fakeBin.toFile().setExecutable(true);

        List<String> scripts = new ArrayList<>();
        EgoBrowserBackend.CommandRunner runner = (cmd, stdin, timeout) -> {
            scripts.add(stdin);
            return new EgoBrowserBackend.CommandOutput(0, EgoBrowserBackend.RESULT_MARKER
                + "{\"ok\":true,\"text\":\"ok\",\"url\":\"http://192.168.1.130:8008\",\"title\":\"LAN\",\"spaceId\":101,\"activePageLabel\":\"p1\"}\n",
                "");
        };

        // 1. 显式配置 RFC1918 白名单（含 CIDR）放行私网，deny 优先拦截
        EgoBrowserBackend lanBackend = new EgoBrowserBackend(mapper, runner, fakeBin,
            () -> new EgoBrowserBackend.HostPolicy("192.168.1.0/24, 10.0.0.5", "192.168.1.99"));
        lanBackend.execute("s-lan", Map.of("op", "navigate", "url", "http://192.168.1.130:8008/login"),
            Duration.ofSeconds(5));
        lanBackend.execute("s-lan", Map.of("op", "navigate", "url", "https://10.0.0.5:8443/app"),
            Duration.ofSeconds(5));
        assertEquals(2, scripts.size());

        assertThrows(BrowserBackend.BrowserException.class, () -> lanBackend.execute("s-lan",
            Map.of("op", "navigate", "url", "http://192.168.1.99:8008/"), Duration.ofSeconds(5)));

        // 2. 未加白名单的 RFC1918 需显式审批才放行；裸 * 不放行私有局域网
        EgoBrowserBackend unrestricted =
            new EgoBrowserBackend(mapper, runner, fakeBin, () -> new EgoBrowserBackend.HostPolicy("*", ""));
        assertThrows(BrowserBackend.BrowserException.class, () -> unrestricted.execute("s-lan2",
            Map.of("op", "navigate", "url", "http://192.168.1.130:8008/"), Duration.ofSeconds(5)));
        unrestricted.execute("s-lan2", Map.of("op", "navigate", "url", "http://192.168.1.130:8008/", "approvedExternal",
            true, "approvedHost", "192.168.1.130"), Duration.ofSeconds(5));
        assertEquals(3, scripts.size());

        // 3. 安全红线：云元数据、链路本地、IPv4 映射 IPv6、公网裸 IP、凭据 URL 始终硬拒绝
        int beforeRedline = scripts.size();
        for (String blocked : List.of("http://169.254.169.254/latest/meta-data/", "http://[fe80::1]/",
            "http://[::ffff:169.254.169.254]/", "http://93.184.216.34/", "https://8.8.8.8/",
            "http://admin:pass@192.168.1.130:8008/", "file:///etc/passwd")) {
            assertThrows(
                BrowserBackend.BrowserException.class, () -> unrestricted.execute("s-red",
                    Map.of("op", "navigate", "url", blocked, "approvedExternal", true), Duration.ofSeconds(5)),
                "必须硬拒绝：" + blocked);
        }
        assertEquals(beforeRedline, scripts.size(), "被硬红线拦下的请求绝不得拉起 ego-browser");
    }
}
