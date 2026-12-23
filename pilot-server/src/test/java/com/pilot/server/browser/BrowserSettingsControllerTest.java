package com.pilot.server.browser;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlGuard;
import com.sun.net.httpserver.HttpServer;

/** {@link BrowserSettingsController} 接口契约测试：读取、热更新、SSRF 拦截与只读 CDP 探测。 */
@SpringBootTest(properties = {"pilot.store=memory", "pilot.browser.enabled=false", "pilot.web-search.local=false"})
@AutoConfigureMockMvc
@WindowsJdkLoopbackSensitive
class BrowserSettingsControllerTest {
    private static final Path DATA = Path.of(System.getProperty("java.io.tmpdir"), "pilot-browser-settings-api-test");

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BrowserSettings settings;

    @Autowired
    private BrowserRuntime runtime;

    @Autowired
    private LocalControlGuard controlGuard;

    @BeforeEach
    void resetState() {
        settings.update("", false, "");
        runtime.updateSettings("", false, "");
    }

    @Test
    void readsUpdatesClearsAndRejectsInvalidCdpEndpoints() throws Exception {
        mvc.perform(get("/api/settings/browser")).andExpect(status().isOk())
            .andExpect(jsonPath("$.cdpEndpoint").value("")).andExpect(jsonPath("$.activeMode").value("builtin"))
            .andExpect(jsonPath("$.available").value(false))
            .andExpect(jsonPath("$.reason", containsString("pilot.browser.enabled=false")))
            .andExpect(jsonPath("$.headless").isBoolean()).andExpect(jsonPath("$.persistentProfile").value(false))
            .andExpect(jsonPath("$.cdpAllowHosts").value("")).andExpect(jsonPath("$.desktopAvailable").isBoolean());

        // 无控制面令牌时修改 CDP 端点必须被拒绝，防止沙箱内脚本劫持本机 Chrome
        mvc.perform(put("/api/settings/browser").contentType(MediaType.APPLICATION_JSON)
            .content("{\"cdpEndpoint\":\"http://127.0.0.1:9222\"}")).andExpect(status().isForbidden());

        // 保存合法本机回环端点：自动归一化去除尾部路径，切换为 cdp 模式并同步到 BrowserRuntime
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"cdpEndpoint\":\"http://127.0.0.1:9222/json/version\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.cdpEndpoint").value("http://127.0.0.1:9222"))
            .andExpect(jsonPath("$.activeMode").value("cdp")).andExpect(jsonPath("$.headless").value(false));
        assertEquals("http://127.0.0.1:9222", runtime.activeCdpEndpoint());

        // 仅更新持久化档案与放行主机清单：未传 cdpEndpoint 时保留原值
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"persistentProfile\":true,\"cdpAllowHosts\":\"GitHub.COM, *.Example.com., bad!host\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.cdpEndpoint").value("http://127.0.0.1:9222"))
            .andExpect(jsonPath("$.persistentProfile").value(true))
            .andExpect(jsonPath("$.cdpAllowHosts").value("github.com,*.example.com"));
        assertEquals(true, runtime.activePersistentProfile());
        assertEquals("github.com,*.example.com", runtime.activeCdpAllowHosts());

        // 拒绝非回环地址、非法协议、空请求体，并保持原配置不变
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"http://10.0.0.5:9222\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"ws://127.0.0.1:9222\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"file:///etc/passwd\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest());
        assertEquals("http://127.0.0.1:9222", settings.cdpEndpoint());
        assertEquals("http://127.0.0.1:9222", runtime.activeCdpEndpoint());

        // 留空切回内置 Chromium
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.cdpEndpoint").value("")).andExpect(jsonPath("$.activeMode").value("builtin"))
            .andExpect(jsonPath("$.persistentProfile").value(true))
            .andExpect(jsonPath("$.cdpAllowHosts").value("github.com,*.example.com"))
            .andExpect(jsonPath("$.egoAvailable").isBoolean());
        assertEquals("", runtime.activeCdpEndpoint());

        // 切换至 Ego Lite 桥接模式与非法引擎模式校验，以及只读 probe-ego 接口
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"engineMode\":\"ego\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.activeMode").value("ego")).andExpect(jsonPath("$.headless").value(false));
        assertEquals("ego", runtime.activeEngineMode());
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"engineMode\":\"invalid\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/settings/browser/probe-ego").header(LocalControlGuard.HEADER_NAME, controlGuard.token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").isBoolean());
        mvc.perform(put("/api/settings/browser").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"engineMode\":\"builtin\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.activeMode").value("builtin"));
    }

    @Test
    void probeCdpInspectsLocalVersionEndpointWithoutPersistingSettings() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/json/version", exchange -> {
            byte[] body = """
                {"Browser":"Chrome/131.0.6778.108","Protocol-Version":"1.3"}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            mvc.perform(post("/api/settings/browser/probe-cdp")
                .header(LocalControlGuard.HEADER_NAME, controlGuard.token()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"cdpEndpoint\":\"" + endpoint + "/devtools/browser\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.endpoint").value(endpoint))
                .andExpect(jsonPath("$.browser").value("Chrome/131.0.6778.108"))
                .andExpect(jsonPath("$.protocolVersion").value("1.3")).andExpect(jsonPath("$.error").value(""));
            // 探测为只读操作，不得修改已保存设置
            assertEquals("", settings.cdpEndpoint());
        } finally {
            server.stop(0);
        }

        // 端口关闭后应返回连接被拒排查提示
        mvc.perform(post("/api/settings/browser/probe-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"" + endpoint + "\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.endpoint").value(endpoint))
            .andExpect(jsonPath("$.error", containsString("--remote-debugging-port=9222")));

        // 非法或空白端点返回失败结果
        mvc.perform(post("/api/settings/browser/probe-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"http://10.0.0.5:9222\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.error", containsString("回环")));
        mvc.perform(post("/api/settings/browser/probe-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"cdpEndpoint\":\"\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.error", containsString("CDP")));
    }

    @Test
    void discoverAndLaunchCdpEnforceGuardAndValidatePorts() throws Exception {
        // 自动扫描需持本地控制面令牌，返回 candidates 数组
        mvc.perform(
            post("/api/settings/browser/discover-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.candidates").isArray());

        // 一键拉起本机 Chrome 属于高权限变更，无控制面令牌必须 403
        mvc.perform(
            post("/api/settings/browser/launch-cdp").contentType(MediaType.APPLICATION_JSON).content("{\"port\":9222}"))
            .andExpect(status().isForbidden());

        // 非法端口返回错误结果
        mvc.perform(post("/api/settings/browser/launch-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content("{\"port\":80}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.error", containsString("1024")));

        // 端口已有 CDP 服务响应时直接复用（不重复拉起进程）
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/json/version", exchange -> {
            byte[] body = """
                {"Browser":"Chrome/133.0.0.0","Protocol-Version":"1.3"}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        String endpoint = "http://127.0.0.1:" + port;
        try {
            if (BrowserRuntime.desktopAvailable()) {
                mvc.perform(
                    post("/api/settings/browser/launch-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"port\":" + port + "}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.endpoint").value(endpoint))
                    .andExpect(jsonPath("$.browser").value("Chrome/133.0.0.0"))
                    .andExpect(jsonPath("$.protocolVersion").value("1.3"))
                    .andExpect(jsonPath("$.alreadyRunning").value(true)).andExpect(jsonPath("$.error").value(""));
            } else {
                mvc.perform(
                    post("/api/settings/browser/launch-cdp").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"port\":" + port + "}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
                    .andExpect(jsonPath("$.error", containsString("交互式桌面")));
            }
        } finally {
            server.stop(0);
        }
    }
}
