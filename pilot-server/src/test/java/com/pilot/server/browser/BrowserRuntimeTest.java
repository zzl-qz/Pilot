package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;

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
    void toolFactoryRegistersSessionExtrasButTheyStayHiddenUntilTheirCapabilityIsReady(@TempDir Path workspace) {
        BrowserRuntime runtime = new BrowserRuntime(browserHome(""), new ObjectMapper(), RuntimeMirrors.defaults(),
            false, false, false, true, true, "", -1, "", "", "");
        WorkspaceToolFactory factory = new WorkspaceToolFactory(
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 2, 60_000, true),
            new WebSearchProperties(false, "http://127.0.0.1:9", "", ""), SnapshotSink.none(), new ObjectMapper());
        factory.setBrowser(runtime);
        factory.setMcp(new McpManager(new ObjectMapper(), null, null, () -> ""));

        List<Tool> extras = factory.sessionExtras("s1", workspace.toString());
        ToolRegistry registry = new ToolRegistry();
        extras.forEach(registry::register);

        assertEquals(Set.of("browser", "mcp_tools", "mcp_call"),
            extras.stream().map(Tool::name).collect(Collectors.toSet()));
        assertTrue(registry.names().isEmpty(), "没有浏览器、没有 .mcp.json 时模型什么都看不到：" + registry.names());
        assertTrue(registry.unavailable().get("browser").contains("pilot.browser.enabled=false"));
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

    private BrowserHome browserHome(String configured) {
        return new BrowserHome(new PilotDataDir(data.toString()), configured);
    }
}
