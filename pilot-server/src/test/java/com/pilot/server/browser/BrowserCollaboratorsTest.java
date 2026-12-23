package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.Availability;
import com.pilot.server.store.InMemorySettingsStore;

import tools.jackson.databind.ObjectMapper;

/**
 * 浏览器拆分协作者与控制器的非回环单元测试：覆盖跨平台 CDP 定位、设置控制器边界、
 * 指针/键盘参数裁剪与 Ego 响应构建，确保在无本地监听端口环境下稳定执行。
 */
class BrowserCollaboratorsTest {

    @Test
    void cdpPlatformLocatorCoversCrossPlatformPathsAndPortParsing(@TempDir Path tempDir) throws Exception {
        Path fakeHome = tempDir.resolve("home");
        List<Path> macFiles = BrowserCdpPlatformLocator.devToolsActivePortFiles("Mac OS X", fakeHome, Map.of(), tempDir);
        assertTrue(macFiles.stream().anyMatch(p -> p.toString().contains("Chrome")));
        assertTrue(macFiles.stream().anyMatch(p -> p.toString().contains("chrome-debug-profile")));

        List<Path> winFiles = BrowserCdpPlatformLocator.devToolsActivePortFiles("Windows 11", fakeHome,
            Map.of("LOCALAPPDATA", tempDir.resolve("Local").toString()), tempDir);
        assertTrue(winFiles.stream().anyMatch(p -> p.toString().contains("User Data")));

        List<Path> linuxFiles = BrowserCdpPlatformLocator.devToolsActivePortFiles("Linux", fakeHome,
            Map.of("XDG_CONFIG_HOME", tempDir.resolve("xdg").toString()), tempDir);
        assertTrue(linuxFiles.stream().anyMatch(p -> p.toString().contains("google-chrome")));

        Path validPort = Files.writeString(tempDir.resolve("DevToolsActivePort"), "9222\n/devtools/browser/id\n");
        Path invalidPort = Files.writeString(tempDir.resolve("DevToolsActivePort-low"), "80\n");
        assertEquals(9222, BrowserCdpPlatformLocator.parseDevToolsActivePort(validPort));
        assertEquals(-1, BrowserCdpPlatformLocator.parseDevToolsActivePort(invalidPort));
        assertEquals(-1, BrowserCdpPlatformLocator.parseDevToolsActivePort(tempDir.resolve("missing")));

        List<Path> winBins = BrowserCdpPlatformLocator.localBrowserExecutableCandidates("Windows 11",
            Map.of("PROGRAMFILES", "C:\\Program Files", "LocalAppData", "C:\\Users\\u\\AppData\\Local"));
        assertTrue(winBins.stream().anyMatch(p -> p.toString().endsWith("chrome.exe")));
        assertTrue(winBins.stream().anyMatch(p -> p.toString().endsWith("msedge.exe")));
        List<Path> linuxBins =
            BrowserCdpPlatformLocator.localBrowserExecutableCandidates("Linux", Map.of("PATH", "/custom/bin:/usr/bin"));
        assertEquals(Path.of("/custom/bin/google-chrome"), linuxBins.getFirst());
    }

    @Test
    void cdpDiscoveryValidatesPortAndEndpointWithoutNetworkSockets(@TempDir Path tempDir) {
        BrowserCdpDiscovery discovery = new BrowserCdpDiscovery(new ObjectMapper());
        BrowserRuntime.CdpProbeResult blank = discovery.probe("   ");
        assertFalse(blank.ok());
        assertTrue(blank.error().contains("CDP"));

        BrowserRuntime.CdpProbeResult nonLoopback = discovery.probe("http://10.0.0.5:9222");
        assertFalse(nonLoopback.ok());
        assertTrue(nonLoopback.error().contains("回环"));

        BrowserCdpDiscovery.LaunchHooks noDesktop =
            new BrowserCdpDiscovery.LaunchHooks(() -> false, () -> null, cmd -> {
            }, () -> 10L, () -> 50L);
        BrowserRuntime.LaunchCdpResult lowPort = discovery.launchLocalDebugChrome(80, tempDir, noDesktop);
        assertFalse(lowPort.ok());
        assertTrue(lowPort.error().contains("1024"));

        BrowserRuntime.LaunchCdpResult headless = discovery.launchLocalDebugChrome(9222, tempDir, noDesktop);
        assertFalse(headless.ok());
        assertTrue(headless.error().contains("交互式桌面"));
        assertTrue(discovery.discover(Map.of()).isEmpty());
    }

    @Test
    void settingsControllerDirectEndpointsAndChecksGuards() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings settings = new BrowserSettings(store, "", false);
        BrowserDomainTrustStore trust = new BrowserDomainTrustStore(store, settings);
        BrowserRuntime runtime = mock(BrowserRuntime.class);
        when(runtime.availability()).thenReturn(Availability.ready());
        when(runtime.headless()).thenReturn(true);
        when(runtime.isDesktopAvailable()).thenReturn(true);
        when(runtime.isLazyDeferred()).thenReturn(false);
        when(runtime.cachedEgoProbe()).thenReturn(new EgoBrowserBackend.EgoProbeResult(true, "/bin/ego", "0.6.4", ""));
        when(runtime.probeEgo()).thenReturn(new EgoBrowserBackend.EgoProbeResult(true, "/bin/ego", "0.6.4", ""));
        when(runtime.probeCdpEndpoint("http://127.0.0.1:9222"))
            .thenReturn(new BrowserRuntime.CdpProbeResult(true, "http://127.0.0.1:9222", "Chrome/134", "1.3", ""));
        when(runtime.discoverCdpEndpoints()).thenReturn(
            List.of(new BrowserRuntime.CdpDiscoveryCandidate("http://127.0.0.1:9222", "Chrome/134", "1.3", 2, "scan")));
        when(runtime.launchLocalDebugChrome(BrowserRuntime.DEFAULT_CDP_PORT)).thenReturn(
            new BrowserRuntime.LaunchCdpResult(true, "http://127.0.0.1:9222", "Chrome/134", "1.3", false, ""));

        assertThrows(IllegalArgumentException.class, () -> new BrowserSettingsController(null, runtime));
        assertThrows(IllegalArgumentException.class, () -> new BrowserSettingsController(settings, null));

        BrowserSettingsController controller = new BrowserSettingsController(settings, runtime);
        controller.setDomainTrust(trust);

        BrowserSettingsController.BrowserSettingsResponse updated = controller.update(
            new BrowserSettingsController.UpdateBrowserSettingsRequest("http://127.0.0.1:9222/json/version", true,
                "GitHub.com", "cdp", "docs.example.org"));
        assertEquals("http://127.0.0.1:9222", updated.cdpEndpoint());
        assertEquals("cdp", updated.activeMode());
        assertTrue(updated.persistentProfile());
        assertEquals(List.of("docs.example.org"), updated.trustedDomains());
        verify(runtime).updateSettings("http://127.0.0.1:9222", true, "github.com", "cdp");

        ResponseStatusException badNull =
            assertThrows(ResponseStatusException.class, () -> controller.update(null));
        assertEquals(HttpStatus.BAD_REQUEST, badNull.getStatusCode());

        ResponseStatusException badMode = assertThrows(ResponseStatusException.class, () -> controller.update(
            new BrowserSettingsController.UpdateBrowserSettingsRequest(null, null, null, "invalid")));
        assertEquals(HttpStatus.BAD_REQUEST, badMode.getStatusCode());

        assertTrue(controller.probeEgo().ok());
        assertTrue(controller.probeCdp(new BrowserSettingsController.ProbeCdpRequest("http://127.0.0.1:9222")).ok());
        assertEquals(1, controller.discoverCdp().candidates().size());
        assertTrue(controller.launchCdp(null).ok());
        controller.prepare();
        verify(runtime).ensurePrepared();
    }

    @Test
    void controlHelperClampsDragCoordinatesAndSanitizesKeys() {
        Map<String, Object> dragArgs = BrowserControlHelper.buildPointerArgs(Map.of("action", "drag", "x", -20, "y",
            Double.NaN, "targetX", 9999, "targetY", 120.5, "deltaX", -9000, "deltaY", 9000));
        assertEquals("drag", dragArgs.get("action"));
        assertEquals(0.0, dragArgs.get("x"));
        assertEquals(0.0, dragArgs.get("y"));
        assertEquals(4096.0, dragArgs.get("targetX"));
        assertEquals(120.5, dragArgs.get("targetY"));
        assertEquals(-4000.0, dragArgs.get("deltaX"));
        assertEquals(4000.0, dragArgs.get("deltaY"));

        Map<String, Object> resizeArgs = BrowserControlHelper.buildResizeArgs(Map.of("width", 100, "height", 9999));
        assertEquals(280.0, resizeArgs.get("width"));
        assertEquals(1600.0, resizeArgs.get("height"));

        Map<String, Object> keysArgs =
            BrowserControlHelper.buildKeysArgs(Map.of("key", "Enter", "text", "a".repeat(2500)));
        assertEquals("Enter", keysArgs.get("key"));
        assertEquals(2000, String.valueOf(keysArgs.get("text")).length());
    }
}
