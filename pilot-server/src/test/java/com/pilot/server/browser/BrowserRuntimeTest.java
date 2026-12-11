package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

@com.pilot.server.WindowsJdkLoopbackSensitive
class BrowserRuntimeTest {
    @TempDir
    Path data;

    @Test
    void existingBrowserEnvironmentVariablesOverrideApplicationDefaults() {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
            .withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    Map.of("PILOT_BROWSER_ENABLED", "false", "PILOT_BROWSER_MIRROR_ENABLED", "false",
                        "PILOT_BROWSER_HOME", data.resolve("浏览器 缓存").toString()))))
            .withBean(PilotDataDir.class, () -> new PilotDataDir(data.toString()))
            .withBean(ObjectMapper.class, ObjectMapper::new).withBean(RuntimeMirrors.class, RuntimeMirrors::defaults)
            .withUserConfiguration(BrowserHome.class, BrowserRuntime.class, BrowserControlService.class)
            .run(context -> {
                assertEquals(data.resolve("浏览器 缓存"), context.getBean(BrowserHome.class).directory());
                assertTrue(context.getBean(BrowserRuntime.class).availability().reason().contains("enabled=false"));
                assertFalse(context.getBean(BrowserControlService.class).mirrorEnabled());
            });
    }

    @Test
    void installsBrowserDependenciesUsingTheConfiguredFallbackAfterFailure() throws Exception {
        Path home = Files.createDirectory(data.resolve("浏览器 runtime"));
        Path bin = Files.createDirectory(data.resolve("node bin"));
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path node = Files.createFile(bin.resolve(windows ? "node.exe" : "node"));
        Path npm = Files.createFile(bin.resolve(windows ? "npm.cmd" : "npm"));
        if (!windows) {
            assertTrue(npm.toFile().setExecutable(true));
        }
        Path dependency = home.resolve("node_modules/playwright-core");
        var environments = new ArrayList<Map<String, String>>();
        var commands = new ArrayList<List<String>>();
        var mirrors = new RuntimeMirrors("https://mirror.test/npm", "https://mirror.test/chromium/",
            "https://mirror.test/electron");
        BrowserRuntime runtime = new BrowserRuntime(browserHome(home.toString()), new ObjectMapper(), mirrors, true,
            true, true, true, true, "", -1, "", "", "") {
            @Override
            int run(Path directory, Path executable, Duration timeout, List<String> command,
                Map<String, String> environment) {
                environments.add(Map.copyOf(environment));
                commands.add(command);
                if (environments.size() == 2) {
                    assertTrue(dependency.toFile().mkdirs());
                } else if (environments.size() == 4) {
                    assertTrue(home.resolve("browsers/chromium-test").toFile().mkdirs());
                }
                return environments.size() % 2;
            }
        };

        assertTrue(runtime.install(home, node));
        Files.createFile(dependency.resolve("cli.js"));
        assertTrue(runtime.installChromium(home, node));
        assertEquals(commands.get(0), commands.get(1));
        assertEquals(commands.get(2), commands.get(3));
        assertEquals(Map.of(), environments.get(0));
        assertEquals(Map.of("npm_config_registry", "https://mirror.test/npm"), environments.get(1));
        assertEquals(Set.of("PLAYWRIGHT_BROWSERS_PATH"), environments.get(2).keySet());
        assertEquals("https://mirror.test/chromium", environments.get(3).get("PLAYWRIGHT_CHROMIUM_DOWNLOAD_HOST"));
        assertEquals("https://mirror.test/chromium", environments.get(3).get("PLAYWRIGHT_DOWNLOAD_HOST"));
    }

    /**
     * 主机清单和外部 CDP 端点靠环境变量传给 sidecar：留空不注入（保持保守默认），
     * 写了才注入，写错地址由 sidecar 自己当作没配。
     */
    @Test
    void sidecarEnvironmentPassesOnlyTheBrowserPolicyValuesThatWereSet() {
        BrowserRuntime plain = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(), true,
            false, true, true, true, "", -1, "", "", "");
        Map<String, String> defaults = plain.sidecarEnvironment(data, true);
        assertEquals(Set.of("PLAYWRIGHT_BROWSERS_PATH", "PILOT_BROWSER_HEADLESS"), defaults.keySet());
        assertEquals("true", defaults.get("PILOT_BROWSER_HEADLESS"));

        BrowserRuntime configured = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            true, false, true, true, true, "", -1, "a.com, *.b.com", "bad.com", "http://127.0.0.1:9223");
        Map<String, String> env = configured.sidecarEnvironment(data, false);
        assertEquals("a.com, *.b.com", env.get("PILOT_BROWSER_ALLOW_HOSTS"));
        assertEquals("bad.com", env.get("PILOT_BROWSER_DENY_HOSTS"));
        assertEquals("http://127.0.0.1:9223", env.get("PILOT_BROWSER_CDP"));
        assertEquals("false", env.get("PILOT_BROWSER_HEADLESS"));
    }

    @Test
    void disabledRuntimeDeclaresNoCapabilityAndExplainsWhy() {
        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            false, false, false, true, true, "", -1, "", "", "");
        runtime.start();

        Availability availability = runtime.availability();

        assertFalse(availability.available());
        assertTrue(availability.reason().contains("pilot.browser.enabled=false"), availability.reason());
        BrowserBackend.BrowserException error = assertThrows(BrowserBackend.BrowserException.class,
            () -> runtime.execute("s", Map.of("op", "snapshot"), Duration.ofSeconds(1)));
        assertTrue(error.getMessage().startsWith("浏览器当前不可用："));
        runtime.stop();
    }

    @Test
    void toolFactoryDoesNotExposeRawBrowserToMainAgentWhileMcpStaysHiddenUntilReady(@TempDir Path workspace) {
        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            false, false, false, true, true, "", -1, "", "", "");
        WorkspaceToolFactory factory = new WorkspaceToolFactory(
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 2, 60_000, true),
            new WebSearchProperties(false, "http://127.0.0.1:9", "", ""), SnapshotSink.none(), new ObjectMapper());
        factory.setMcp(new McpManager(new ObjectMapper(), null, null, () -> ""));

        List<Tool> extras = factory.sessionExtras("s1", workspace.toString());
        ToolRegistry registry = new ToolRegistry();
        extras.forEach(registry::register);

        assertEquals(Set.of("mcp_tools", "mcp_call"), extras.stream().map(Tool::name).collect(Collectors.toSet()),
            "主代理 sessionExtras 不得直接暴露裸 browser 工具（统一由 browser_agent 子代理封装）");
        assertTrue(registry.names().isEmpty(), "没有 .mcp.json 时模型什么都看不到：" + registry.names());
        assertTrue(runtime.availability().reason().contains("pilot.browser.enabled=false"));
        assertTrue(registry.unavailable().get("mcp_tools").contains(".mcp.json"));
    }

    /**
     * 桌面会话判定不能用 GraphicsEnvironment.isHeadless()（Spring Boot 启动时统一设
     * java.awt.headless=true，本地有桌面也误降级——实测踩过）。这里锁定真实信号：
     * Windows 会话类型、Linux 的 DISPLAY。
     */
    @Test
    void desktopDetectionUsesOsSignalsInsteadOfJvmHeadlessFlag() {
        // Windows：本地控制台 / RDP 会话有桌面，变量缺失按有桌面处理（本地 Web 应用是主流形态）
        assertTrue(BrowserRuntime.desktopAvailable("Windows 11", Map.of("SESSIONNAME", "Console")));
        assertTrue(BrowserRuntime.desktopAvailable("Windows 11", Map.of("SESSIONNAME", "RDP-Tcp#0")));
        assertTrue(BrowserRuntime.desktopAvailable("Windows 11", Map.of()));
        // Windows 服务会话（Session 0）没有交互桌面
        assertFalse(BrowserRuntime.desktopAvailable("Windows 11", Map.of("SESSIONNAME", "Services")));
        // Linux：有 X11 / Wayland 会话才有桌面，CI 与纯 SSH 环境正确降级
        assertTrue(BrowserRuntime.desktopAvailable("Linux", Map.of("DISPLAY", ":0")));
        assertTrue(BrowserRuntime.desktopAvailable("Linux", Map.of("WAYLAND_DISPLAY", "wayland-0")));
        assertFalse(BrowserRuntime.desktopAvailable("Linux", Map.of("DISPLAY", " ", "WAYLAND_DISPLAY", "")));
        // macOS 本地运行常在桌面
        assertTrue(BrowserRuntime.desktopAvailable("Mac OS X", Map.of()));
        assertFalse(BrowserRuntime.desktopAvailable("Darwin", Map.of("SSH_TTY", "/dev/ttys001")));
        assertFalse(BrowserRuntime.desktopAvailable("Darwin", Map.of("SSH_CONNECTION", "x", "DISPLAY", ":0")));
    }

    @Test
    void realRuntimeBecomesAvailableOnlyAfterTheHandshake() throws Exception {
        BrowserHome home = browserHome("");
        Assumptions.assumeTrue(Files.isDirectory(home.directory().resolve("node_modules").resolve("playwright-core")),
            "没有安装 playwright-core");
        BrowserRuntime runtime = new BrowserRuntime(home, new ObjectMapper(), RuntimeMirrors.defaults(), true, false,
            false, true, true, "", -1, "", "", "");
        try {
            assertFalse(runtime.availability().available(), "启动之前不能声明能力");
            runtime.start();
            long deadline = System.currentTimeMillis() + 60_000;
            while (!runtime.availability().available() && System.currentTimeMillis() < deadline
                && runtime.availability().reason().contains("正在准备")) {
                Thread.sleep(200);
            }
            Availability availability = runtime.availability();
            Assumptions.assumeTrue(availability.available(), "本机无法启动浏览器：" + availability.reason());
            assertTrue(availability.available());
        } finally {
            runtime.stop();
        }
    }

    @Test
    void sharedRepositoryRuntimeAndSidecarEnvironmentRespectExplicitHomeAndIsolation() throws Exception {
        Path repo = Files.createDirectory(data.resolve("repo"));
        Files.createFile(repo.resolve("pom.xml"));
        Path module = Files.createDirectory(repo.resolve("pilot-server"));
        Files.createFile(module.resolve("pom.xml"));
        Path repoPlaywright =
            repo.resolve(".pilot").resolve("browser").resolve("node_modules").resolve("playwright-core");
        Files.createDirectories(repoPlaywright);
        Path repoBrowsers = repo.resolve(".pilot").resolve("browser").resolve("browsers");
        Files.createDirectories(repoBrowsers.resolve("chromium-1140"));

        Path isolatedHome = data.resolve("isolated-data").resolve("browser");
        // 未显式指定 browserHome 时允许只读复用仓库 .pilot/browser
        BrowserRuntime implicitRuntime =
            new BrowserRuntime(new BrowserHome(new PilotDataDir(data.resolve("isolated-data").toString()), ""),
                new ObjectMapper(), RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "");
        assertEquals(repo.resolve(".pilot").resolve("browser").toAbsolutePath().normalize(),
            implicitRuntime.sharedRepositoryRuntime(isolatedHome, module));
        // 若 home 本身就是仓库 .pilot/browser，不应把自己算成共享目录
        assertEquals(null, implicitRuntime.sharedRepositoryRuntime(repo.resolve(".pilot").resolve("browser"), module));

        Map<String, String> sharedEnv = implicitRuntime.sidecarEnvironment(isolatedHome, true,
            repo.resolve(".pilot").resolve("browser").resolve("node_modules"), repoBrowsers);
        assertEquals(
            repo.resolve(".pilot").resolve("browser").resolve("node_modules").toAbsolutePath().normalize().toString(),
            sharedEnv.get("NODE_PATH"));
        assertEquals(repoBrowsers.toString(), sharedEnv.get("PLAYWRIGHT_BROWSERS_PATH"));

        // 显式指定 pilot.browser.home 且缺依赖+关闭自动安装：禁止偷用共享运行时，并给出清晰目录与引导提示
        BrowserHome explicitHome = new BrowserHome(new PilotDataDir(data.resolve("isolated-data").toString()),
            data.resolve("custom-missing").toString());
        BrowserRuntime explicitRuntime = new BrowserRuntime(explicitHome, new ObjectMapper(), RuntimeMirrors.defaults(),
            true, false, false, true, true, "", -1, "", "", "");
        assertEquals(null, explicitRuntime.sharedRepositoryRuntime(explicitHome.directory(), module));
        try {
            explicitRuntime.start();
            long deadline = System.currentTimeMillis() + 10_000;
            while (explicitRuntime.availability().reason().contains("正在准备") && System.currentTimeMillis() < deadline) {
                Thread.sleep(30);
            }
            String reason = explicitRuntime.availability().reason();
            assertFalse(explicitRuntime.availability().available());
            assertTrue(reason.contains("custom-missing") || reason.contains("Node.js"), reason);
            if (!reason.contains("Node.js")) {
                assertTrue(reason.contains("--pilot.browser.home"), reason);
            }
        } finally {
            explicitRuntime.stop();
        }
    }

    @Test
    void browserSettingsInjectionDrivesInitialCdpEndpointAndSidecarEnvironment() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save(BrowserSettings.KEY_CDP_ENDPOINT, "http://localhost:9222/json/version");
        BrowserSettings settings = new BrowserSettings(store, "");

        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            true, false, false, true, true, "", -1, "", "", "");
        assertEquals("", runtime.activeCdpEndpoint());
        assertFalse(runtime.usingExternalCdp());

        runtime.setBrowserSettings(settings);
        assertEquals("http://localhost:9222", runtime.activeCdpEndpoint());
        assertTrue(runtime.usingExternalCdp());
        assertEquals("http://localhost:9222", runtime.sidecarEnvironment(data, false).get("PILOT_BROWSER_CDP"));
    }

    @Test
    void hotSwitchingCdpEndpointClosesOldBackendClearsSessionStateAndReattachesListener() throws Exception {
        Path home = Files.createDirectories(data.resolve("hot-switch-home"));
        Files.createDirectories(home.resolve("node_modules").resolve("playwright-core"));
        Path fakeNode = Files.createFile(data.resolve("fake-node"));

        List<PlaywrightBackend> created = new CopyOnWriteArrayList<>();
        List<Map<String, String>> capturedEnvs = new CopyOnWriteArrayList<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        CountDownLatch thirdReady = new CountDownLatch(1);
        AtomicInteger seq = new AtomicInteger();

        BrowserRuntime runtime = new BrowserRuntime(browserHome(home.toString()), new ObjectMapper(),
            RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "") {
            @Override
            Path resolveNodeExecutable() {
                return fakeNode;
            }

            @Override
            PlaywrightBackend createBackend(Path node, Path script, Path dir, long idleMillis,
                Map<String, String> environment) {
                capturedEnvs.add(Map.copyOf(environment));
                PlaywrightBackend backend = mock(PlaywrightBackend.class);
                int index = seq.incrementAndGet();
                when(backend.availability()).thenReturn(Availability.ready());
                when(backend.probe()).thenAnswer(invocation -> {
                    if (index == 1) {
                        firstReady.countDown();
                    } else if (index == 2) {
                        secondReady.countDown();
                    } else if (index == 3) {
                        thirdReady.countDown();
                    }
                    return Availability.ready();
                });
                created.add(backend);
                return backend;
            }
        };

        BrowserEventListener listener = mock(BrowserEventListener.class);
        runtime.setEventListener(listener);
        try {
            runtime.start();
            assertTrue(firstReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals(1, created.size());
            assertFalse(capturedEnvs.get(0).containsKey("PILOT_BROWSER_CDP"));
            assertFalse(runtime.usingExternalCdp());
            verify(created.get(0), atLeastOnce()).setEventListener(listener);

            // 填充会话级瞬态状态与活跃镜像订阅：瞬态控制锁应清空，活跃镜像订阅必须自动重放到新 backend
            runtime.setInteractionsPaused("s1", true);
            runtime.registerChildSession("s1", "s1::browser::c1", "agent-1", "子代理");
            runtime.recordControlState("s1", true, "操作中");
            runtime.mirrorControl("s1", true, 1280, 72);
            assertTrue(runtime.interactionsPaused("s1"));
            assertTrue(runtime.agentControlled("s1"));
            assertEquals(2, runtime.activeLanes("s1").size());

            // 热切到本机外部 Chrome CDP
            runtime.updateCdpEndpoint("http://127.0.0.1:9222/json/version");
            verify(created.get(0)).close();
            assertFalse(runtime.interactionsPaused("s1"));
            assertFalse(runtime.agentControlled("s1"));
            assertEquals(1, runtime.activeLanes("s1").size());
            assertTrue(secondReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);

            assertEquals("http://127.0.0.1:9222", runtime.activeCdpEndpoint());
            assertTrue(runtime.usingExternalCdp());
            assertFalse(runtime.headless());
            assertEquals("http://127.0.0.1:9222", capturedEnvs.get(1).get("PILOT_BROWSER_CDP"));
            assertEquals("false", capturedEnvs.get(1).get("PILOT_BROWSER_HEADLESS"));
            verify(created.get(1), atLeastOnce()).setEventListener(listener);
            verify(created.get(1), Mockito.timeout(2000)).mirrorControl("s1", true, 1280, 72, true);

            // 热切回内置 Chromium
            runtime.updateCdpEndpoint("");
            verify(created.get(1)).close();
            assertTrue(thirdReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals("", runtime.activeCdpEndpoint());
            assertFalse(runtime.usingExternalCdp());
            assertFalse(capturedEnvs.get(2).containsKey("PILOT_BROWSER_CDP"));
            verify(created.get(2), atLeastOnce()).setEventListener(listener);
            verify(created.get(2), Mockito.timeout(2000)).mirrorControl("s1", true, 1280, 72, true);
        } finally {
            runtime.stop();
        }
    }

    @Test
    void concurrentCdpUpdatesDiscardStalePreparationWithoutRace() throws Exception {
        Path home = Files.createDirectories(data.resolve("concurrent-switch-home"));
        Files.createDirectories(home.resolve("node_modules").resolve("playwright-core"));
        Path fakeNode = Files.createFile(data.resolve("fake-node-race"));

        CountDownLatch firstProbing = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        List<PlaywrightBackend> created = new CopyOnWriteArrayList<>();
        AtomicInteger seq = new AtomicInteger();

        BrowserRuntime runtime = new BrowserRuntime(browserHome(home.toString()), new ObjectMapper(),
            RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "") {
            @Override
            Path resolveNodeExecutable() {
                return fakeNode;
            }

            @Override
            PlaywrightBackend createBackend(Path node, Path script, Path dir, long idleMillis,
                Map<String, String> environment) {
                PlaywrightBackend backend = mock(PlaywrightBackend.class);
                int index = seq.incrementAndGet();
                when(backend.availability())
                    .thenReturn(index == 1 ? Availability.unavailable("旧后端") : Availability.ready());
                when(backend.probe()).thenAnswer(invocation -> {
                    if (index == 1) {
                        firstProbing.countDown();
                        try {
                            releaseFirst.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Availability.unavailable("旧后端");
                    }
                    secondDone.countDown();
                    return Availability.ready();
                });
                created.add(backend);
                return backend;
            }
        };

        try {
            runtime.start();
            assertTrue(firstProbing.await(5, TimeUnit.SECONDS));

            // 首个 backend 仍在探测时发起热切换，旧探测结果必须被丢弃并关闭
            runtime.updateCdpEndpoint("http://127.0.0.1:9333");
            releaseFirst.countDown();

            assertTrue(secondDone.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals("http://127.0.0.1:9333", runtime.activeCdpEndpoint());
            assertTrue(runtime.availability().available());
            verify(created.get(0)).close();
        } finally {
            runtime.stop();
        }
    }

    @Test
    void probeCdpEndpointParsesVersionAndHandlesFailureCases() throws Exception {
        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            false, false, false, true, true, "", -1, "", "", "");

        // 空白与非法端点直接返回失败
        BrowserRuntime.CdpProbeResult empty = runtime.probeCdpEndpoint("   ");
        assertFalse(empty.ok());
        assertFalse(empty.error().isBlank());

        BrowserRuntime.CdpProbeResult ssrf = runtime.probeCdpEndpoint("http://10.0.0.5:9222");
        assertFalse(ssrf.ok());
        assertTrue(ssrf.error().contains("回环"));

        BrowserRuntime.CdpProbeResult badScheme = runtime.probeCdpEndpoint("ws://127.0.0.1:9222");
        assertFalse(badScheme.ok());
        assertTrue(badScheme.error().contains("http"));

        // 模拟正常 Chrome /json/version 与异常响应
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger mode = new AtomicInteger(0);
        server.createContext("/json/version", exchange -> {
            int current = mode.get();
            if (current == 0) {
                byte[] body = """
                    {"Browser":"Chrome/132.0.0.0","Protocol-Version":"1.3"}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else if (current == 1) {
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            BrowserRuntime.CdpProbeResult ok = runtime.probeCdpEndpoint(endpoint + "/devtools");
            assertTrue(ok.ok(), ok.error());
            assertEquals(endpoint, ok.endpoint());
            assertEquals("Chrome/132.0.0.0", ok.browser());
            assertEquals("1.3", ok.protocolVersion());
            assertEquals("", ok.error());

            mode.set(1);
            BrowserRuntime.CdpProbeResult missingFields = runtime.probeCdpEndpoint(endpoint);
            assertFalse(missingFields.ok());
            assertTrue(missingFields.error().contains("Browser"));

            mode.set(2);
            BrowserRuntime.CdpProbeResult notFound = runtime.probeCdpEndpoint(endpoint);
            assertFalse(notFound.ok());
            assertTrue(notFound.error().contains("404"));
        } finally {
            server.stop(0);
        }

        // 端口关闭后连接被拒，返回明确中文排查提示
        BrowserRuntime.CdpProbeResult refused = runtime.probeCdpEndpoint(endpoint);
        assertFalse(refused.ok());
        assertTrue(refused.error().contains("--remote-debugging-port=9222"), refused.error());
    }

    @Test
    void sidecarEnvironmentInjectsPersistentProfileOnlyInBuiltinModeAndMergesAllowHosts() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        BrowserSettings settings = new BrowserSettings(store, "", false);
        settings.update("", true, "b.com, *.c.com, a.com");

        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            true, false, false, true, true, "", -1, "a.com, *.b.com", "", "");
        runtime.setBrowserSettings(settings);

        Map<String, String> builtinEnv = runtime.sidecarEnvironment(data, true);
        assertEquals("true", builtinEnv.get("PILOT_BROWSER_PERSISTENT_PROFILE"));
        assertEquals(data.resolve("profile").toAbsolutePath().normalize().toString(),
            builtinEnv.get("PILOT_BROWSER_PROFILE_DIR"));
        assertEquals("a.com,*.b.com,b.com,*.c.com", builtinEnv.get("PILOT_BROWSER_ALLOW_HOSTS"));

        // 切到外部 CDP 模式时不应注入内置持久化档案环境变量
        Map<String, String> cdpEnv =
            runtime.sidecarEnvironment(data, false, null, null, "http://127.0.0.1:9222", true, "b.com,*.c.com");
        assertFalse(cdpEnv.containsKey("PILOT_BROWSER_PERSISTENT_PROFILE"));
        assertFalse(cdpEnv.containsKey("PILOT_BROWSER_PROFILE_DIR"));
        assertEquals("http://127.0.0.1:9222", cdpEnv.get("PILOT_BROWSER_CDP"));
        assertEquals("a.com,*.b.com,b.com,*.c.com", cdpEnv.get("PILOT_BROWSER_ALLOW_HOSTS"));
    }

    @Test
    void updateSettingsHotSwitchesOnPersistentProfileOrAllowHostsChangeAndSkipsNoOp() throws Exception {
        Path home = Files.createDirectories(data.resolve("hot-settings-home"));
        Files.createDirectories(home.resolve("node_modules").resolve("playwright-core"));
        Path fakeNode = Files.createFile(data.resolve("fake-node-settings"));

        List<Map<String, String>> capturedEnvs = new CopyOnWriteArrayList<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        CountDownLatch thirdReady = new CountDownLatch(1);
        AtomicInteger seq = new AtomicInteger();

        BrowserRuntime runtime = new BrowserRuntime(browserHome(home.toString()), new ObjectMapper(),
            RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "base.example.com", "", "") {
            @Override
            Path resolveNodeExecutable() {
                return fakeNode;
            }

            @Override
            PlaywrightBackend createBackend(Path node, Path script, Path dir, long idleMillis,
                Map<String, String> environment) {
                capturedEnvs.add(Map.copyOf(environment));
                PlaywrightBackend backend = mock(PlaywrightBackend.class);
                int index = seq.incrementAndGet();
                when(backend.availability()).thenReturn(Availability.ready());
                when(backend.probe()).thenAnswer(invocation -> {
                    if (index == 1) {
                        firstReady.countDown();
                    } else if (index == 2) {
                        secondReady.countDown();
                    } else if (index == 3) {
                        thirdReady.countDown();
                    }
                    return Availability.ready();
                });
                return backend;
            }
        };

        try {
            runtime.start();
            assertTrue(firstReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals(1, capturedEnvs.size());
            assertFalse(capturedEnvs.get(0).containsKey("PILOT_BROWSER_PERSISTENT_PROFILE"));

            // 未变化时不触发重复重启
            runtime.updateSettings("", false, "");
            assertEquals(1, seq.get());

            // 打开持久化档案触发热切换
            runtime.updateSettings("", true, "");
            assertTrue(secondReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals("true", capturedEnvs.get(1).get("PILOT_BROWSER_PERSISTENT_PROFILE"));
            assertEquals(home.resolve("profile").toAbsolutePath().normalize().toString(),
                capturedEnvs.get(1).get("PILOT_BROWSER_PROFILE_DIR"));

            // 修改放行主机清单触发热切换并合并去重
            runtime.updateSettings("", true, "github.com, base.example.com");
            assertTrue(thirdReady.await(5, TimeUnit.SECONDS));
            waitUntilReady(runtime);
            assertEquals("base.example.com,github.com", capturedEnvs.get(2).get("PILOT_BROWSER_ALLOW_HOSTS"));
        } finally {
            runtime.stop();
        }
    }

    @Test
    void devToolsActivePortParsingAndCrossPlatformDiscoveryWorkAsExpected() throws Exception {
        Path fakeHome = data.resolve("fake-user-home");
        List<Path> macPaths = BrowserRuntime.devToolsActivePortFiles("Mac OS X", fakeHome, Map.of(), data);
        assertTrue(macPaths.stream().anyMatch(p -> p.toString().contains("Application Support")
            && p.toString().contains("Chrome") && p.getFileName().toString().equals("DevToolsActivePort")));
        assertTrue(macPaths.stream().anyMatch(p -> p.toString().contains("chrome-debug-profile")));

        List<Path> winPaths = BrowserRuntime.devToolsActivePortFiles("Windows 11", fakeHome,
            Map.of("LOCALAPPDATA", "C:\\Users\\demo\\AppData\\Local"), data);
        assertTrue(
            winPaths.stream().anyMatch(p -> p.toString().contains("Chrome") && p.toString().contains("User Data")));
        assertTrue(
            winPaths.stream().anyMatch(p -> p.toString().contains("Edge") && p.toString().contains("User Data")));

        List<Path> linuxPaths =
            BrowserRuntime.devToolsActivePortFiles("Linux", fakeHome, Map.of("XDG_CONFIG_HOME", "/tmp/xdg"), data);
        assertTrue(linuxPaths.stream().anyMatch(p -> p.toString().contains("google-chrome")));
        assertTrue(linuxPaths.stream().anyMatch(p -> p.toString().contains("chromium")));

        // DevToolsActivePort 解析：合法端口、越界端口、非法文本、缺失文件
        Path validPortFile =
            Files.writeString(data.resolve("DevToolsActivePort-valid"), "9222\n/devtools/browser/abc\n");
        Path lowPortFile = Files.writeString(data.resolve("DevToolsActivePort-low"), "80\n/devtools/browser/abc\n");
        Path badPortFile = Files.writeString(data.resolve("DevToolsActivePort-bad"), "not-a-port\n");
        assertEquals(9222, BrowserRuntime.parseDevToolsActivePort(validPortFile));
        assertEquals(-1, BrowserRuntime.parseDevToolsActivePort(lowPortFile));
        assertEquals(-1, BrowserRuntime.parseDevToolsActivePort(badPortFile));
        assertEquals(-1, BrowserRuntime.parseDevToolsActivePort(data.resolve("nonexistent")));

        // 模拟本机 CDP 服务：返回 /json/version 与 /json/list（仅统计 type == "page"）
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/json/version", exchange -> {
            byte[] body = """
                {"Browser":"Chrome/134.0.0.0","Protocol-Version":"1.3"}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/json/list", exchange -> {
            byte[] body = """
                [
                  {"type":"page","title":"App"},
                  {"type":"service_worker","title":"SW"},
                  {"type":"page","title":"Docs"},
                  {"type":"background_page","title":"Ext"}
                ]
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String liveEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        int closedPort = freeLoopbackPort();
        try {
            BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
                false, false, false, true, true, "", -1, "", "", "");
            Map<String, String> candidates = new LinkedHashMap<>();
            candidates.put(liveEndpoint, "devtools-active-port");
            candidates.put("http://127.0.0.1:" + closedPort, "port-scan");

            List<BrowserRuntime.CdpDiscoveryCandidate> found = runtime.discoverCdpEndpoints(candidates);
            assertEquals(1, found.size());
            BrowserRuntime.CdpDiscoveryCandidate hit = found.getFirst();
            assertEquals(liveEndpoint, hit.endpoint());
            assertEquals("Chrome/134.0.0.0", hit.browser());
            assertEquals("1.3", hit.protocolVersion());
            assertEquals(2, hit.tabCount());
            assertEquals("devtools-active-port", hit.source());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localBrowserExecutableCandidatesCoverMacWindowsAndLinux() {
        List<Path> mac = BrowserRuntime.localBrowserExecutableCandidates("Mac OS X", Map.of());
        assertEquals(Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"), mac.getFirst());
        assertTrue(mac.contains(Path.of("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")));
        assertTrue(mac.contains(Path.of("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser")));
        assertTrue(mac.contains(Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium")));

        List<Path> win =
            BrowserRuntime.localBrowserExecutableCandidates("Windows 11", Map.of("PROGRAMFILES", "C:\\Program Files",
                "ProgramFiles(x86)", "C:\\Program Files (x86)", "LocalAppData", "C:\\Users\\u\\AppData\\Local"));
        assertTrue(win.getFirst().toString().endsWith("chrome.exe"));
        assertTrue(win.stream().anyMatch(p -> p.toString().endsWith("msedge.exe")));
        assertTrue(win.stream().anyMatch(p -> p.toString().endsWith("brave.exe")));

        List<Path> linux =
            BrowserRuntime.localBrowserExecutableCandidates("Linux", Map.of("PATH", "/custom/bin:/usr/bin"));
        assertEquals(Path.of("/custom/bin/google-chrome"), linux.getFirst());
        assertTrue(linux.contains(Path.of("/usr/bin/google-chrome-stable")));
        assertTrue(linux.contains(Path.of("/usr/local/bin/chromium")));
        assertTrue(linux.contains(Path.of("/snap/bin/chromium-browser")));
        assertTrue(linux.contains(Path.of("/usr/bin/microsoft-edge")));
    }

    @Test
    void launchLocalDebugChromeHandlesValidationNoDesktopAlreadyRunningLaunchAndTimeout() throws Exception {
        Path home = Files.createDirectories(data.resolve("launch-cdp-home"));
        Path fakeChrome = Files.createFile(data.resolve("fake-chrome"));
        AtomicBoolean desktop = new AtomicBoolean(false);
        AtomicReference<Path> executableRef = new AtomicReference<>(fakeChrome);
        List<List<String>> launchedCommands = new CopyOnWriteArrayList<>();
        AtomicReference<Runnable> onLaunch = new AtomicReference<>();

        BrowserRuntime runtime = new BrowserRuntime(browserHome(home.toString()), new ObjectMapper(),
            RuntimeMirrors.defaults(), false, false, false, true, true, "", -1, "", "", "") {
            @Override
            boolean isDesktopAvailable() {
                return desktop.get();
            }

            @Override
            Path resolveLocalBrowserExecutable() {
                return executableRef.get();
            }

            @Override
            void startDetachedProcess(List<String> command) throws IOException {
                launchedCommands.add(List.copyOf(command));
                Runnable hook = onLaunch.get();
                if (hook != null) {
                    hook.run();
                }
            }

            @Override
            long cdpLaunchTimeoutMs() {
                return 300L;
            }

            @Override
            long cdpLaunchPollIntervalMs() {
                return 30L;
            }
        };

        // 非法端口
        BrowserRuntime.LaunchCdpResult lowPort = runtime.launchLocalDebugChrome(80);
        assertFalse(lowPort.ok());
        assertTrue(lowPort.error().contains("1024"));
        BrowserRuntime.LaunchCdpResult highPort = runtime.launchLocalDebugChrome(70000);
        assertFalse(highPort.ok());

        // 无交互桌面会话
        BrowserRuntime.LaunchCdpResult noDesktop = runtime.launchLocalDebugChrome(9222);
        assertFalse(noDesktop.ok());
        assertEquals("当前运行环境没有交互式桌面会话，无法直接拉起本机 Chrome 窗口。", noDesktop.error());
        assertTrue(launchedCommands.isEmpty());

        desktop.set(true);

        // 端口已有 Chrome 调试服务：直接复用，不重复拉起
        HttpServer existing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        existing.createContext("/json/version", exchange -> {
            byte[] body = """
                {"Browser":"Edge/134.0.0.0","Protocol-Version":"1.3"}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        existing.start();
        int existingPort = existing.getAddress().getPort();
        try {
            BrowserRuntime.LaunchCdpResult reused = runtime.launchLocalDebugChrome(existingPort);
            assertTrue(reused.ok(), reused.error());
            assertTrue(reused.alreadyRunning());
            assertEquals("http://127.0.0.1:" + existingPort, reused.endpoint());
            assertEquals("Edge/134.0.0.0", reused.browser());
            assertTrue(launchedCommands.isEmpty());
        } finally {
            existing.stop(0);
        }

        // 未找到浏览器可执行文件
        int missingPort = freeLoopbackPort();
        executableRef.set(null);
        BrowserRuntime.LaunchCdpResult missing = runtime.launchLocalDebugChrome(missingPort);
        assertFalse(missing.ok());
        assertTrue(missing.error().contains("Chrome"));
        executableRef.set(fakeChrome);

        // 成功拉起并轮询连通（启动回调里再监听端口）
        int launchPort = freeLoopbackPort();
        AtomicReference<HttpServer> startedServer = new AtomicReference<>();
        onLaunch.set(() -> {
            try {
                HttpServer live = HttpServer.create(new InetSocketAddress("127.0.0.1", launchPort), 0);
                live.createContext("/json/version", exchange -> {
                    byte[] body = """
                        {"Browser":"Chrome/135.0.0.0","Protocol-Version":"1.3"}
                        """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                live.start();
                startedServer.set(live);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        try {
            BrowserRuntime.LaunchCdpResult launched = runtime.launchLocalDebugChrome(launchPort);
            assertTrue(launched.ok(), launched.error());
            assertFalse(launched.alreadyRunning());
            assertEquals("http://127.0.0.1:" + launchPort, launched.endpoint());
            assertEquals("Chrome/135.0.0.0", launched.browser());
            assertEquals(1, launchedCommands.size());
            Path expectedProfile = home.resolve("chrome-debug-profile").toAbsolutePath().normalize();
            assertTrue(Files.isDirectory(expectedProfile));
            assertEquals(
                List.of(fakeChrome.toString(), "--remote-debugging-port=" + launchPort,
                    "--user-data-dir=" + expectedProfile, "--no-first-run", "--no-default-browser-check"),
                launchedCommands.getFirst());
        } finally {
            HttpServer live = startedServer.get();
            if (live != null) {
                live.stop(0);
            }
            onLaunch.set(null);
        }

        // 启动后端口始终不就绪 -> 超时返回友好错误
        int timeoutPort = freeLoopbackPort();
        BrowserRuntime.LaunchCdpResult timedOut = runtime.launchLocalDebugChrome(timeoutPort);
        assertFalse(timedOut.ok());
        assertFalse(timedOut.alreadyRunning());
        assertTrue(timedOut.error().contains("http://127.0.0.1:" + timeoutPort), timedOut.error());
    }

    @Test
    void lazyModeDefersPreparationOnStartAndTriggersOnDemand() throws Exception {
        Path isolatedHome = Files.createDirectories(data.resolve("lazy-browser-home"));
        AtomicInteger prepareCount = new AtomicInteger();
        CountDownLatch prepared = new CountDownLatch(1);
        BrowserRuntime runtime = new BrowserRuntime(browserHome(isolatedHome.toString()), new ObjectMapper(),
            RuntimeMirrors.defaults(), true, false, false, true, true, "", -1, "", "", "") {
            @Override
            boolean isLocallyReadyWithoutDownload(String effectiveCdp) {
                return false;
            }

            @Override
            Path resolveNodeExecutable() {
                prepareCount.incrementAndGet();
                prepared.countDown();
                return null;
            }
        };
        runtime.setLazy(true);
        try {
            runtime.start();
            assertTrue(runtime.isLazyDeferred());
            assertEquals(0, prepareCount.get(), "懒下载模式启动时不应拉起准备线程");
            assertTrue(runtime.availability().reason().contains("按需待命"), runtime.availability().reason());

            runtime.mirrorControl("ses_lazy", true, 1280, 72);
            assertTrue(prepared.await(3, TimeUnit.SECONDS), "打开浏览器镜像后应立即按需触发准备");
            assertFalse(runtime.isLazyDeferred());
            assertEquals(1, prepareCount.get());
        } finally {
            runtime.stop();
        }
    }

    private static int freeLoopbackPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static void waitUntilReady(BrowserRuntime runtime) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!runtime.availability().available() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(runtime.availability().available(), "等待运行时就绪超时：" + runtime.availability().reason());
    }

    private BrowserHome browserHome(String configured) {
        return new BrowserHome(new PilotDataDir(data.toString()), configured);
    }
}
