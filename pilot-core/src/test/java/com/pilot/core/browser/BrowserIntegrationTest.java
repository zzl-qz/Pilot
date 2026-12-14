package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 真实浏览器验收：Pilot 的 browser 工具打开一个本机页面，输入文字、上传两张图片、提交，
 * 刷新后恢复，再用页面文字、控制台和网络记录作证据。
 *
 * <p>缺少 Node、playwright-core 或 Chrome 的环境直接跳过。
 * 运行时目录默认取仓库的 {@code .pilot/browser}（服务启动时由 BrowserRuntime 安装），
 * 也可用 {@code -Dpilot.browser.home=...} 指定。
 */
@WindowsJdkLoopbackSensitive
class BrowserIntegrationTest {
    private static final String PAGE = """
        <!doctype html><html><head><meta charset="utf-8"><title>Pilot Demo</title></head><body>
        <h1>消息队列</h1>
        <input id="title" placeholder="消息内容">
        <input id="files" type="file" multiple accept="image/*">
        <button id="send">发送到队列</button>
        <ul id="queue"></ul>
        <script>
          console.error('boot-warning');
          const queue = document.getElementById('queue');
          function show(text) { const li = document.createElement('li'); li.textContent = text; queue.appendChild(li); }
          const saved = localStorage.getItem('queue');
          if (saved) show('已恢复: ' + saved);
          document.getElementById('send').onclick = async () => {
            const text = document.getElementById('title').value;
            const count = document.getElementById('files').files.length;
            const entry = text + ' / 图片 ' + count;
            show('已入队: ' + entry);
            localStorage.setItem('queue', entry);
            await fetch('/api/queue', { method: 'POST' });
          };
        </script></body></html>
        """;

    @TempDir
    Path workspace;
    @TempDir
    Path artifacts;

    private HttpServer server;
    private PlaywrightBackend backend;
    private BrowserTool tool;
    private String previousArtifacts;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        Path home = home();
        Assumptions.assumeTrue(
            home != null && Files.isDirectory(home.resolve("node_modules").resolve("playwright-core")),
            "没有安装 playwright-core（.pilot/browser）");
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "没有找到 Node.js");
        // 将 sidecar 脚本复制到临时目录，避免在只读 .pilot 沙箱下直接改写仓库 .pilot/browser。
        Path sidecarDir = Files.createDirectories(artifacts.resolve("sidecar"));
        Path script = sidecarDir.resolve("browser-sidecar.mjs");
        List<String> files = new ArrayList<>();
        files.add("browser-sidecar.mjs");
        files.addAll(PlaywrightBackend.SIDECAR_SUPPORT_FILES);
        for (String name : files) {
            try (InputStream in = getClass().getResourceAsStream("/browser/" + name)) {
                Files.copy(in, sidecarDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        String nodeModules = home.resolve("node_modules").toAbsolutePath().normalize().toString();
        String existingNodePath = System.getenv("NODE_PATH");
        String nodePath = existingNodePath == null || existingNodePath.isBlank() ? nodeModules
            : nodeModules + File.pathSeparator + existingNodePath;
        // 测试只操作独立浏览器，不能捡到真实桌面壳遗留的 CDP 连接信息。
        backend = new PlaywrightBackend(node, script, artifacts, new ObjectMapper(), 120_000,
            Map.of("NODE_PATH", nodePath, "PILOT_DESKTOP_ENDPOINT", artifacts.resolve("no-desktop.json").toString(),
                "PILOT_BROWSER_PREFER_BUNDLED", "false", "PILOT_BROWSER_HEADLESS", "true", "PILOT_BROWSER_SAVE_ROOTS",
                workspace.toAbsolutePath().normalize().toString()));
        Assumptions.assumeTrue(backend.probe().available(), "本机没有可用的 Chrome：" + backend.availability().reason());

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (exchange.getRequestURI().getPath().equals("/api/queue")) {
                byte[] body = "queue unavailable".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, body.length);
                exchange.getResponseBody().write(body);
            } else {
                byte[] body = PAGE.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";

        previousArtifacts = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        tool = new BrowserTool(backend, "it-session", new PathValidator(workspace));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (backend != null) {
            backend.close();
        }
        if (previousArtifacts == null) {
            System.clearProperty("pilot.artifacts.dir");
        } else {
            System.setProperty("pilot.artifacts.dir", previousArtifacts);
        }
    }

    @Test
    void readsLayoutAndVerifiesThreeViewportsWithoutArbitraryScripts() throws IOException {
        run("navigate", "url", base);
        ObjectMapper mapper = new ObjectMapper();
        for (int width : List.of(1440, 768, 390)) {
            assertTrue(run("resize", "width", width, "height", 840).contains(width + "×840"));
            JsonNode info = mapper.readTree(run("inspect", "selector", "#title"));
            assertEquals(width, info.path("viewport").path("width").asInt());
            assertEquals(840, info.path("viewport").path("height").asInt());
            assertTrue(info.path("element").path("rect").path("width").asDouble() > 0);
            assertEquals("input", info.path("element").path("tag").asText());
            assertTrue(info.path("element").path("hitTest").path("ok").asBoolean(), info.toString());
            assertTrue(info.path("elements").size() >= 3, "概览包含可见表单控件的布局");
            assertTrue(info.path("hint").asText().contains("不需要 evaluate"));
            ToolResult shot = tool.executeResult(Map.of("action", "screenshot"));
            BufferedImage png = ImageIO.read(Path.of(shot.images().getFirst().path()).toFile());
            assertEquals(width, png.getWidth());
            assertEquals(840, png.getHeight());
        }
        run("evaluate", "expression", """
            (() => {
              document.querySelector('#title').focus();
              const cover = document.createElement('div');
              cover.style.cssText = 'position:fixed;inset:0;background:#fff;z-index:100';
              document.body.append(cover);
            })()
            """);
        JsonNode covered = mapper.readTree(run("inspect", "selector", "#title")).path("element");
        assertTrue(covered.path("focused").asBoolean(), covered.toString());
        assertFalse(covered.path("hitTest").path("ok").asBoolean(true), covered.toString());
        assertFalse(covered.path("hitTest").path("occludedBy").asText().isBlank());
        assertTrue(run("inspect", "selector", "#missing").startsWith("ERROR:"));
    }

    @Test
    void separatesACompletedClickFromFailedSaveAndSuccessfulRetry() {
        AtomicInteger writes = new AtomicInteger();
        server.createContext("/api/save", exchange -> {
            int status = "POST".equals(exchange.getRequestMethod()) && writes.incrementAndGet() == 1 ? 500 : 200;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        run("navigate", "url", base);
        run("evaluate", "expression", """
            (() => {
              const button = document.querySelector('#send');
              const result = document.createElement('div');
              result.setAttribute('role', 'status');
              document.body.append(result);
              button.onclick = async () => {
                button.disabled = true;
                await fetch('/api/save');
                const response = await fetch('/api/save', {method:'POST'});
                result.textContent = response.ok ? '保存完成' : '保存失败，请重试';
                button.disabled = false;
              };
            })()
            """);
        run("fill", "selector", "#title", "text", "重试时保留");
        String first = run("click", "selector", "#send");
        assertTrue(first.contains("写请求 1 条") && first.contains("POST " + base + "api/save → 500"), first);
        assertTrue(run("wait", "text", "保存失败，请重试").startsWith("文本状态已达成"));
        assertTrue(run("snapshot").contains("重试时保留"));
        String retry = run("click", "selector", "#send");
        assertTrue(retry.contains("写请求 1 条") && retry.contains("POST " + base + "api/save → 200"), retry);
        assertFalse(retry.contains("→ 500"), retry);
        assertTrue(run("wait", "text", "保存完成").startsWith("文本状态已达成"));
        String requests = run("network", "filter", "/api/save", "method", "POST");
        assertTrue(requests.contains("网络请求 2 条"), requests);
        assertFalse(requests.contains("GET "), requests);
        assertEquals(2, writes.get());
    }

    @Test
    void verifiesAPageEndToEndWithEvidence() throws IOException {
        for (String name : List.of("one.png", "two.png")) {
            ImageIO.write(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png",
                workspace.resolve(name).toFile());
        }

        String navigation = run("navigate", "url", base);
        assertTrue(navigation.startsWith("已打开，HTTP 200"), navigation);
        String snapshot = run("snapshot");
        assertTrue(snapshot.contains("消息队列"), snapshot);
        String titleRef = ref(snapshot, "textbox|input", "消息内容");
        String fileRef = ref(snapshot, "input", "type=file");
        String sendRef = ref(snapshot, "button", "发送到队列");

        run("fill", "ref", titleRef, "text", "你好 Pilot");
        assertTrue(run("upload", "ref", fileRef, "files", List.of("one.png", "two.png")).contains("上传 2 个文件"));
        run("click", "ref", sendRef);
        run("wait", "text", "已入队: 你好 Pilot / 图片 2");

        run("wait", "ms", 500); // 让 POST /api/queue 先落定，验证失败请求捕获后再刷新
        String failed = run("network", "failedOnly", true);
        assertTrue(failed.contains("POST " + base + "api/queue → 500"), failed);
        // 刷新后从 localStorage 恢复，同时顶层整页文档刷新重置诊断窗口
        assertTrue(run("reload").startsWith("已刷新"));
        assertTrue(run("snapshot").contains("已恢复: 你好 Pilot / 图片 2"));

        ToolResult shot = tool.executeResult(Map.of("action", "screenshot"));
        assertEquals(1, shot.images().size(), shot.text());
        Path file = Path.of(shot.images().getFirst().path());
        assertTrue(Files.size(file) > 1000);
        assertTrue(file.startsWith(artifacts));

        String console = run("console");
        assertTrue(console.contains("[error] boot-warning"), console);
        assertTrue(run("network", "failedOnly", true).contains("没有匹配的网络请求"), "刷新整页后应清空上一页遗留的失败请求诊断窗口");

        assertEquals("Pilot Demo", run("evaluate", "expression", "document.title"));
    }

    @Test
    void modelSnapshotAndScreenshotHideAgentOverlayAndSensitivePageFields() throws IOException {
        run("navigate", "url", base);
        run("evaluate", "expression",
            """
                (() => {
                  const field = document.createElement('input');
                  field.name = 'apiToken'; field.value = 'secret-token-value';
                  field.style.cssText = 'position:fixed;left:100px;top:100px;width:200px;height:40px;background:#00ff00;color:#00ff00';
                  document.body.append(field);
                  const frame = document.createElement('iframe');
                  frame.srcdoc = '<body style="margin:0;background:#00ff00"></body>';
                  frame.style.cssText = 'position:fixed;left:350px;top:100px;width:100px;height:60px;border:0';
                  document.body.append(frame);
                  return 'ready';
                })()
                """);

        String snapshot = run("snapshot");
        assertTrue(snapshot.contains("value=[已遮挡]"), snapshot);
        assertFalse(snapshot.contains("secret-token-value"), snapshot);

        String sendRef = ref(snapshot, "button", "发送到队列");
        run("click", "ref", sendRef);
        assertTrue(run("evaluate", "expression", "document.querySelector('[data-pilot-agent-overlay]')?.textContent")
            .contains("点击"));
        assertFalse(run("snapshot").contains("正在点击"));

        ToolResult result = tool.executeResult(Map.of("action", "screenshot"));
        BufferedImage screenshot = ImageIO.read(Path.of(result.images().getFirst().path()).toFile());
        assertEquals(0xFF171717, screenshot.getRGB(150, 120), "敏感输入框应被遮挡");
        assertEquals(0xFF171717, screenshot.getRGB(400, 130), "srcdoc iframe 应被遮挡");
        var audit = tool.executeResult(Map.of("action", "inspect", "layout", true, "observeAfter", true));
        assertFalse(audit.text().contains("secret-token-value"), audit.text());
        BufferedImage auditImage = ImageIO.read(Path.of(audit.images().getFirst().path()).toFile());
        assertEquals(0xFF171717, auditImage.getRGB(150, 120), "布局检查截图也必须遮挡敏感输入框");
        assertEquals(0xFF171717, auditImage.getRGB(400, 130), "布局检查截图也必须遮挡 srcdoc iframe");
    }

    @Test
    void withholdsSensitivePagesScrubsDiagnosticsAndReviewsDownloads() throws IOException {
        String login = run("navigate", "url", base + "login?token=login-secret-value");
        assertFalse(login.contains("login-secret-value"), login);
        assertTrue(run("snapshot").contains("敏感登录或支付页面已隐藏"));
        assertTrue(run("text").contains("敏感登录或支付页面已隐藏"));
        assertTrue(run("inspect").contains("敏感登录或支付页面已隐藏"));
        assertTrue(run("links").contains("敏感登录或支付页面已隐藏"));

        run("navigate", "url", base);
        run("evaluate", "expression",
            "console.error('Authorization: Bearer diagnostic-secret-123456'); fetch('/api/queue?access_token=oauth-secret-value')");
        String console = run("console");
        String network = run("network", "failedOnly", true);
        assertFalse(console.contains("diagnostic-secret-123456"), console);
        assertFalse(network.contains("oauth-secret-value"), network);
        assertTrue(network.contains("access_token"), network);

        run("evaluate", "expression", """
            (() => {
              let top = 10;
              for (const [id, name, data] of [
                ['good-download', 'report.txt', 'data:text/plain,hello'],
                ['bad-download', 'payload.exe', 'data:application/octet-stream,blocked'],
                ['disguised-download', 'disguised.txt', 'data:text/plain;base64,TVqQAA==']
              ]) {
                const link = document.createElement('a');
                link.id = id; link.href = data; link.download = name; link.textContent = name;
                link.style.cssText = `position:fixed;left:10px;top:${top}px`;
                top += 40;
                document.body.append(link);
              }
              return 'ready';
            })()
            """);
        String safeDownload = run("download", "selector", "#good-download");
        assertTrue(safeDownload.contains("report.txt"), safeDownload);
        Matcher savedPath = Pattern.compile("保存位置：(.+)").matcher(safeDownload);
        assertTrue(savedPath.find(), safeDownload);
        assertTrue(Files.isRegularFile(Path.of(savedPath.group(1))), safeDownload);
        assertTrue(run("download", "selector", "#bad-download").contains("已阻止下载危险文件类型"));
        assertTrue(run("download", "selector", "#disguised-download").contains("PE executable"));

        String checkout = run("navigate", "url", base + "checkout");
        assertTrue(checkout.contains("敏感登录或支付页面已隐藏") || checkout.contains("已打开"), checkout);
        assertTrue(run("evaluate", "expression", "document.title").contains("敏感"), "敏感页面禁止执行 evaluate");
        ToolResult sensitiveShot = tool.executeResult(Map.of("action", "screenshot", "selector", "body"));
        assertTrue(sensitiveShot.text().contains("敏感"), "敏感页面元素截图应受保护");
    }

    @Test
    void supportsMultiTabIsolatesLoopbackPortsClearsOverlayAndInvalidatesRefs() throws Exception {
        HttpServer otherPortServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        otherPortServer.createContext("/", exchange -> {
            byte[] body = "<html><body>other port</body></html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        otherPortServer.start();
        List<BrowserEvidenceRecord> evidence = new ArrayList<>();
        tool.withEvidenceRecorder(evidence::add);
        int otherPort = otherPortServer.getAddress().getPort();
        server.createContext("/redirect-cross-port", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + otherPort + "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        try {
            assertTrue(run("navigate", "url", base).startsWith("已打开"));
            String secondTab = run("new_tab", "url", base + "second");
            assertTrue(secondTab.contains("tab-2"), secondTab);
            run("screenshot");
            assertEquals("tab-2", evidence.getLast().tabId());
            assertEquals(base + "second", evidence.getLast().url());
            String tabList = run("tabs");
            assertTrue(tabList.contains("tab-1") && tabList.contains("tab-2"), tabList);
            assertTrue(run("switch_tab", "tabId", "tab-1").contains("tab-1"));
            run("observe");
            assertEquals("tab-1", evidence.getLast().tabId());
            assertEquals(base, evidence.getLast().url());
            assertTrue(run("close_tab", "tabId", "tab-2").contains("已关闭标签 tab-2"));

            String snap = run("snapshot");
            String sendRef = ref(snap, "button", "发送到队列");
            backend.clearOverlay("it-session");
            backend.invalidateRefs("it-session");
            String staleClick = run("click", "ref", sendRef);
            assertTrue(staleClick.startsWith("ERROR:"), "invalidateRefs 后旧 ref 必须失效：" + staleClick);
            String fresh = run("snapshot", "diff", true);
            assertTrue(run("click", "ref", ref(fresh, "button", "发送到队列")).startsWith("已点击"));

            String crossRedirect = run("navigate", "url", base + "redirect-cross-port");
            assertTrue(crossRedirect.startsWith("ERROR:") || !crossRedirect.contains("other port"),
                "跨端口回环重定向必须被拦截：" + crossRedirect);
        } finally {
            otherPortServer.stop(0);
        }
    }

    @Test
    void sessionsAreIsolatedAndNonLoopbackNavigationIsRefused() {
        assertTrue(run("navigate", "url", base).startsWith("已打开"));
        run("evaluate", "expression", "localStorage.setItem('secret','a')");
        BrowserTool other = new BrowserTool(backend, "other-session", new PathValidator(workspace));
        assertTrue(other.execute(Map.of("action", "navigate", "url", base)).startsWith("已打开"));
        assertEquals("null",
            other.execute(Map.of("action", "evaluate", "expression", "localStorage.getItem('secret')")).strip());

        String refused = run("navigate", "url", "https://example.com/");
        assertTrue(refused.startsWith("ERROR: browser 只能打开本机地址"), refused);
        assertFalse(run("snapshot").isBlank());
    }

    @Test
    void permissionsDifferentiateObservationFromInteraction() {
        BrowserTool probe = tool;
        for (PermissionMode mode : PermissionMode.values()) {
            PolicyPermissionGate gate = new PolicyPermissionGate(mode);
            assertEquals(PermissionDecision.ALLOW,
                gate.check(new ToolCall("1", "browser", Map.of("action", "snapshot")), probe).decision());
        }
        ToolCall click = new ToolCall("2", "browser", Map.of("action", "click", "ref", "e1"));
        assertEquals(PermissionDecision.DENY,
            new PolicyPermissionGate(PermissionMode.READ_ONLY).check(click, probe).decision());
        assertEquals(PermissionDecision.ASK,
            new PolicyPermissionGate(PermissionMode.ASK).check(click, probe).decision());
        assertEquals(PermissionDecision.ALLOW,
            new PolicyPermissionGate(PermissionMode.AUTO_EDIT).check(click, probe).decision());
        ToolCall evaluate = new ToolCall("3", "browser", Map.of("action", "evaluate", "expression", "1"));
        assertEquals(PermissionDecision.ASK,
            new PolicyPermissionGate(PermissionMode.AUTO_EDIT).check(evaluate, probe).decision());
        // 完全权限下脚本注入与 ASK/READ_ONLY 分开：AUTO 不套沙箱、减少确认
        assertEquals(PermissionDecision.ALLOW,
            new PolicyPermissionGate(PermissionMode.AUTO).check(evaluate, probe).decision());
    }

    /** 镜像链路全流程：握手声明能力 → 首帧到达 → 交互坐标上报 → 停帧后不再产帧。 */
    @Test
    void mirrorStreamDeliversFramesActionsAndStopsCleanly() throws Exception {
        assertTrue(backend.mirrorCapable(), "sidecar 未声明镜像能力（ping capabilities）");

        ConcurrentLinkedQueue<String> kinds = new ConcurrentLinkedQueue<>();
        CountDownLatch firstFrame = new CountDownLatch(1);
        CountDownLatch action = new CountDownLatch(1);
        AtomicReference<JsonNode> framePayload = new AtomicReference<>();
        backend.setEventListener((sessionId, kind, payload) -> {
            kinds.add(kind);
            if ("mirror-frame".equals(kind) && framePayload.compareAndSet(null, payload)) {
                firstFrame.countDown();
            }
            if ("agent-action".equals(kind)) {
                action.countDown();
            }
        });

        assertTrue(run("navigate", "url", base).startsWith("已打开"));
        backend.mirrorControl("it-session", true, 960, 55);

        assertTrue(firstFrame.await(15, TimeUnit.SECONDS), "镜像首帧没有到达，收到的事件：" + kinds);
        JsonNode payload = framePayload.get();
        assertTrue(payload.path("frame").asString("").length() > 100, "帧体太小，不像真实 JPEG");
        assertTrue(payload.path("url").asString("").contains("127.0.0.1"), "帧里没有带上页面地址");
        assertTrue(kinds.contains("nav"), "导航事件缺失：" + kinds);

        // 镜像开着时智能体交互会上报坐标（前端涟漪用）
        String snapshot = run("snapshot");
        run("click", "ref", ref(snapshot, "button", "发送到队列"));
        assertTrue(action.await(10, TimeUnit.SECONDS), "交互坐标事件没有到达：" + kinds);

        // 停帧：最后一个订阅者断开的场景，此后不应再收到新帧
        backend.mirrorControl("it-session", false, 0, 0);
        int seen = kinds.size();
        run("fill", "ref", ref(snapshot, "textbox|input", "消息内容"), "text", "停帧后还能操作");
        Thread.sleep(1500);
        assertTrue(kinds.stream().skip(seen).noneMatch("mirror-frame"::equals), "mirror-stop 之后不应再有帧：" + kinds);

        // 置前不抛异常（无头环境下静默成功）
        backend.focusPage("it-session");
    }

    private String run(String action, Object... pairs) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("action", action);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            args.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return tool.execute(args);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void subscriptionsBeforePageCreationRespectCaptureAndStopWithoutLeaking(boolean captureInitially) throws Exception {
        AtomicInteger frames = new AtomicInteger();
        CountDownLatch firstFrame = new CountDownLatch(1);
        ConcurrentLinkedQueue<String> urls = new ConcurrentLinkedQueue<>();
        backend.setEventListener((sessionId, kind, payload) -> {
            if ("mirror-frame".equals(kind)) {
                frames.incrementAndGet();
                firstFrame.countDown();
            }
            if ("nav".equals(kind)) {
                urls.add(payload.path("url").asString(""));
            }
        });
        backend.mirrorControl("it-session", true, 960, 55, captureInitially);
        assertTrue(run("navigate", "url", base).startsWith("已打开"));
        run("evaluate", "expression",
            "document.body.animate([{background:'#06f'},{background:'#f60'}],{duration:200,iterations:Infinity}); 'animated'");
        Thread.sleep(1000);
        assertTrue(urls.contains(base), "只订阅状态也必须获得当前网址");
        if (!captureInitially) {
            assertEquals(0, frames.get(), "只订阅状态时不能提前启动截图");
        }
        backend.mirrorControl("it-session", true, 960, 55, true);
        assertTrue(firstFrame.await(10, TimeUnit.SECONDS), "显式画面订阅应启动截图");
        backend.mirrorControl("it-session", true, 960, 55, false);
        Thread.sleep(300); // 排空已经传输的帧，再验证停帧后的稳定窗口。
        frames.set(0);
        Thread.sleep(1200);
        assertEquals(0, frames.get(), "停止后不得残留第二个 CDP 录屏会话");
    }

    @Test
    void automatesLongScrollableStickyFormShadowDomAndOcclusionCheck() {
        String formHtml = """
            <!doctype html><html><head><meta charset="utf-8"><title>Sticky Form</title></head>
            <body style="margin:0;font-family:sans-serif">
              <header id="sticky-header"
                style="position:fixed;top:0;left:0;right:0;height:80px;background:#111;color:#fff;z-index:20"
                onclick="window.__stickyClicks = (window.__stickyClicks || 0) + 1">粘性顶栏</header>
              <div style="height:1250px">长页面占位</div>
              <form onsubmit="return false" style="padding:20px">
                <input id="username" placeholder="用户名" value="旧值">
                <div id="rich-bio" contenteditable="true" role="textbox" aria-label="个人简介"
                  style="min-height:32px;border:1px solid #999;margin:8px 0"></div>
                <select id="plan"><option value="free">免费</option><option value="pro">专业版</option></select>
                <label><input id="agree" type="checkbox"> 同意协议</label>
                <div id="shadow-host"></div>
                <button id="submit-btn" type="button"
                  onclick="document.getElementById('result').textContent = '提交成功:'
                    + document.getElementById('username').value + ':'
                    + document.getElementById('rich-bio').textContent.trim() + ':'
                    + document.getElementById('plan').value + ':'
                    + document.getElementById('agree').checked">提交表单</button>
              </form>
              <div id="result"></div>
              <div id="blocker" style="display:none;position:fixed;inset:0;background:rgba(0,0,0,.5);z-index:50">
                遮罩弹窗
              </div>
              <script>
                window.__stickyClicks = 0;
                const host = document.getElementById('shadow-host');
                const root = host.attachShadow({ mode: 'open' });
                const btn = document.createElement('button');
                btn.id = 'shadow-btn';
                btn.textContent = '影子按钮';
                btn.onclick = () => { window.__shadowClicked = true; };
                root.appendChild(btn);
              </script>
            </body></html>
            """;
        server.createContext("/sticky-form", exchange -> {
            byte[] body = formHtml.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        assertTrue(run("navigate", "url", base + "sticky-form").startsWith("已打开"));
        String snap = run("snapshot");
        assertTrue(snap.contains("影子按钮"), "快照必须穿透开放 Shadow DOM：" + snap);

        run("type", "ref", ref(snap, "textbox|input", "用户名"), "text", "张三_pilot", "clear", true);
        run("fill", "ref", ref(snap, "textbox", "个人简介"), "text", "自动化测试简介");
        run("select", "ref", ref(snap, "combobox|select", "免费"), "values", List.of("pro"));
        String agreeRef = ref(snap, "checkbox|input", "agree");
        assertTrue(run("check", "ref", agreeRef).contains("checked=true"));
        assertTrue(run("uncheck", "ref", agreeRef).contains("checked=false"));
        assertTrue(run("check", "ref", agreeRef).contains("checked=true"));

        run("click", "ref", ref(snap, "button", "影子按钮"));
        assertEquals("true", run("evaluate", "expression", "String(window.__shadowClicked)"));

        // 弹窗遮挡提交按钮时必须报错阻止盲点
        run("evaluate", "expression", "document.getElementById('blocker').style.display='block'");
        String occluded = run("click", "ref", ref(snap, "button", "提交表单"));
        assertTrue(occluded.contains("被遮挡"), "弹窗遮挡必须被命中校验拦截：" + occluded);

        run("evaluate", "expression", "document.getElementById('blocker').style.display='none'");
        assertTrue(run("scroll", "direction", "up", "amount", 120).contains("已向 up 滚动"));
        assertTrue(run("click", "ref", ref(snap, "button", "提交表单")).startsWith("已点击"));
        assertTrue(run("wait", "text", "提交成功:张三_pilot:自动化测试简介:pro:true").contains("文本状态已达成"));
        assertEquals("0", run("evaluate", "expression", "String(window.__stickyClicks)"), "居中滚动后不得误点粘性顶栏");
    }

    @Test
    void takeControlPersistsAcrossNavigationAndStopsOnTrustedStopButtonClick() throws Exception {
        CountDownLatch stoppedEvent = new CountDownLatch(1);
        backend.setEventListener((sessionId, kind, payload) -> {
            if ("control-stopped".equals(kind) && "it-session".equals(sessionId)) {
                stoppedEvent.countDown();
            }
        });

        assertTrue(run("navigate", "url", base).startsWith("已打开"));
        Thread.sleep(1600);
        assertEquals("true", run("evaluate", "expression",
            "String(Boolean(document.querySelector('[data-pilot-agent-overlay]') && document.querySelector('[data-pilot-stop-btn]')))"),
            "Take Control 蓝框与 Stop 按钮不能再在 1.4s 后自动消失");

        assertTrue(run("navigate", "url", base + "second").startsWith("已打开"));
        assertEquals("true", run("evaluate", "expression",
            "String(Boolean(document.querySelector('[data-pilot-agent-overlay]') && document.querySelector('[data-pilot-stop-btn]')))"),
            "跨页面导航后必须自动重新挂载控制锁框");

        String coords = run("evaluate", "expression",
            "(() => { const r = document.querySelector('[data-pilot-stop-btn]').getBoundingClientRect(); "
                + "return Math.round(r.left + r.width / 2) + ',' + Math.round(r.top + r.height / 2); })()");
        String[] parts = coords.replace("\"", "").trim().split(",");
        int bx = Integer.parseInt(parts[0]);
        int by = Integer.parseInt(parts[1]);
        backend.execute("it-session", Map.of("op", "mouse", "action", "click", "x", bx, "y", by, "userInitiated", true),
            Duration.ofSeconds(5));

        assertTrue(stoppedEvent.await(5, TimeUnit.SECONDS), "点击页内 Stop 按钮必须触发 control-stopped 事件");
        String overlayAfterStop = backend.execute("it-session",
            Map.of("op", "evaluate", "expression",
                "String(Boolean(document.querySelector('[data-pilot-agent-overlay]')))", "userInitiated", true),
            Duration.ofSeconds(5)).text();
        assertEquals("false", overlayAfterStop, "点击 Stop 后必须立即移除页面蓝框和按钮");

        String blockedAfterStop = run("click", "selector", "body");
        assertTrue(blockedAfterStop.contains("停止自动控制"), "Stop 后后续驱动操作必须被锁定拦截：" + blockedAfterStop);
        String evalBlockedAfterStop = run("evaluate", "expression", "1");
        assertTrue(evalBlockedAfterStop.contains("停止自动控制"), "Stop 后任意脚本同样必须被拦截：" + evalBlockedAfterStop);

        backend.setAgentControl("it-session", false, "", true);
        assertTrue(run("click", "selector", "body").startsWith("已点击"), "用户恢复后应允许再次接管操作");
    }

    @Test
    void interactsInsideNestedSameOriginIframesAndHandlesDialogsAndFileChooser() throws IOException {
        registerHtml("/iframe-inner", """
            <!doctype html><html><meta charset="utf-8"><body>
              <input id="inner-name" placeholder="内层姓名">
              <label><input id="inner-agree" type="checkbox"> 同意条款</label>
              <button id="inner-ok" onclick="document.getElementById('inner-res').textContent =
                'INNER:' + document.getElementById('inner-name').value
                + ':' + document.getElementById('inner-agree').checked">确认提交</button>
              <div id="inner-res">idle</div>
            </body></html>
            """);
        registerHtml("/iframe-outer", """
            <!doctype html><html><meta charset="utf-8"><body>
              <h2>外层框架</h2>
              <iframe id="f-inner" title="内层窗口" src="/iframe-inner"
                style="width:420px;height:180px;border:1px solid #888"></iframe>
            </body></html>
            """);
        registerHtml("/nested-host", """
            <!doctype html><html><meta charset="utf-8"><body>
              <iframe id="f-outer" title="外层窗口" src="/iframe-outer"
                style="width:480px;height:240px;border:1px solid #888"></iframe>
              <div>
                <button id="btn-confirm"
                  onclick="document.getElementById('dlg-res').textContent = 'confirm:' + confirm('确认删除？')">
                  触发确认框</button>
                <button id="btn-prompt"
                  onclick="document.getElementById('dlg-res').textContent = 'prompt:' + prompt('输入口令', '')">
                  触发输入框</button>
                <div id="dlg-res">none</div>
              </div>
              <div>
                <button id="pick-upload">动态选择附件</button>
                <div id="upload-res">no-file</div>
              </div>
              <script>
                document.getElementById('pick-upload').addEventListener('click', () => {
                  const inp = document.createElement('input');
                  inp.type = 'file';
                  inp.onchange = () => {
                    document.getElementById('upload-res').textContent =
                      'uploaded:' + Array.from(inp.files).map((f) => f.name).join(',');
                  };
                  inp.click();
                });
              </script>
            </body></html>
            """);

        run("navigate", "url", base + "nested-host");
        run("wait", "ms", 250);
        String snap = run("snapshot");
        assertTrue(snap.contains("frame=f1") && snap.contains("frame=f2"), "快照必须展开双层同源 iframe：\n" + snap);

        String nameRef = ref(snap, "textbox|input", "内层姓名");
        String agreeRef = ref(snap, "checkbox|input", "type=checkbox");
        String okRef = ref(snap, "button", "确认提交");
        run("fill", "ref", nameRef, "text", "NestedOk");
        run("check", "ref", agreeRef);
        run("click", "ref", okRef);
        String innerRes = run("evaluate", "expression", "document.getElementById('f-outer').contentDocument"
            + ".getElementById('f-inner').contentDocument.getElementById('inner-res').textContent");
        assertEquals("INNER:NestedOk:true", innerRes);

        String confirmRef = ref(snap, "button", "触发确认框");
        String promptRef = ref(snap, "button", "触发输入框");
        run("dialog", "accept", false);
        run("click", "ref", confirmRef);
        assertEquals("confirm:false", run("evaluate", "expression", "document.getElementById('dlg-res').textContent"));

        run("dialog", "accept", true);
        run("click", "ref", confirmRef);
        assertEquals("confirm:true", run("evaluate", "expression", "document.getElementById('dlg-res').textContent"));

        run("dialog", "accept", true, "promptText", "pilot-ok");
        run("click", "ref", promptRef);
        assertEquals("prompt:pilot-ok",
            run("evaluate", "expression", "document.getElementById('dlg-res').textContent"));

        String dialogHistory = run("dialog");
        assertTrue(dialogHistory.contains("[confirm] dismissed"), dialogHistory);
        assertTrue(dialogHistory.contains("[confirm] accepted"), dialogHistory);
        assertTrue(dialogHistory.contains("pilot-ok"), dialogHistory);

        ImageIO.write(new BufferedImage(24, 24, BufferedImage.TYPE_INT_RGB), "png",
            workspace.resolve("chooser.png").toFile());
        String pickRef = ref(snap, "button", "动态选择附件");
        assertTrue(run("upload", "ref", pickRef, "files", List.of("chooser.png")).contains("上传 1 个文件"));
        assertEquals("uploaded:chooser.png",
            run("evaluate", "expression", "document.getElementById('upload-res').textContent"));
    }

    @Test
    void supportsDragCoordinateFallbackBatchAndProcessRecording() throws Exception {
        StringBuilder checks = new StringBuilder();
        for (int i = 1; i <= 12; i++) {
            checks.append("<label><input type=\"checkbox\" id=\"cb").append(i).append("\">项").append(i)
                .append("</label>");
        }
        registerHtml("/phase-c-lab", """
            <!doctype html><html><meta charset="utf-8"><body style="margin:0">
              <div id="drag-src" draggable="true"
                style="position:fixed;left:40px;top:30px;width:100px;height:40px;background:#3b82f6">源卡片</div>
              <div id="drag-dst"
                style="position:fixed;left:220px;top:30px;width:120px;height:50px;border:2px dashed #666">放置区</div>
              <div id="drag-res" style="position:fixed;left:360px;top:30px">not-dropped</div>

              <div id="track" style="position:fixed;left:40px;top:110px;width:240px;height:30px;background:#eee"></div>
              <div id="knob" style="position:fixed;left:40px;top:110px;width:30px;height:30px;background:#10b981"></div>
              <div id="pointer-res" style="position:fixed;left:300px;top:110px">0</div>

              <canvas id="paint" width="120" height="60"
                style="position:fixed;left:40px;top:170px;width:120px;height:60px;background:#f59e0b"></canvas>
              <div id="canvas-res" style="position:fixed;left:180px;top:170px">canvas-idle</div>

              <div style="margin-top:260px">""" + checks + """
              </div>
              <script>
                const src = document.getElementById('drag-src');
                const dst = document.getElementById('drag-dst');
                src.addEventListener('dragstart', (e) => e.dataTransfer.setData('text/plain', 'card'));
                dst.addEventListener('dragover', (e) => e.preventDefault());
                dst.addEventListener('drop', (e) => {
                  e.preventDefault();
                  document.getElementById('drag-res').textContent = 'dropped:' + e.dataTransfer.getData('text/plain');
                });
                let dragging = false;
                document.getElementById('knob').addEventListener('mousedown', () => { dragging = true; });
                window.addEventListener('mousemove', (e) => {
                  if (!dragging) return;
                  document.getElementById('knob').style.left = Math.max(40, Math.round(e.clientX) - 15) + 'px';
                  document.getElementById('pointer-res').textContent = 'moved:' + Math.round(e.clientX);
                });
                window.addEventListener('mouseup', () => { dragging = false; });
                document.getElementById('paint').addEventListener('click', (e) => {
                  const r = e.currentTarget.getBoundingClientRect();
                  document.getElementById('canvas-res').textContent =
                    'canvas:' + Math.round(e.clientX - r.left) + ',' + Math.round(e.clientY - r.top);
                });
              </script>
            </body></html>
            """);
        registerHtml("/checkout", """
            <!doctype html><html><meta charset="utf-8"><body>
              <h1>敏感收银台</h1><input type="password" id="pin">
            </body></html>
            """);

        assertTrue(run("navigate", "url", base + "phase-c-lab").startsWith("已打开"));
        assertTrue(run("record", "mode", "start").startsWith("已开始录制"));

        assertTrue(run("drag", "selector", "#drag-src", "targetSelector", "#drag-dst").startsWith("已从"));
        assertEquals("dropped:card", run("evaluate", "expression", "document.getElementById('drag-res').textContent"));

        assertTrue(run("drag", "x", 55, "y", 125, "targetX", 210, "targetY", 125, "dragSteps", 8).startsWith("已从"));
        String pointerText = run("evaluate", "expression", "document.getElementById('pointer-res').textContent");
        assertTrue(pointerText.startsWith("moved:"), pointerText);
        assertTrue(Integer.parseInt(pointerText.substring("moved:".length())) >= 180, pointerText);

        assertTrue(run("click", "x", 90, "y", 200).startsWith("已按坐标点击"));
        assertTrue(
            run("evaluate", "expression", "document.getElementById('canvas-res').textContent").startsWith("canvas:"));

        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            steps.add(Map.of("action", "check", "selector", "#cb" + i));
        }
        String batchText = run("batch", "steps", steps);
        assertTrue(batchText.contains("已完成批量操作 12 步"), batchText);
        assertEquals("12",
            run("evaluate", "expression", "String(document.querySelectorAll('input[type=checkbox]:checked').length)"));

        assertTrue(run("navigate", "url", base + "checkout").startsWith("已打开"));
        run("wait", "ms", 200);
        assertTrue(run("navigate", "url", base + "phase-c-lab").startsWith("已打开"));
        String stopOut = run("record", "mode", "stop");
        assertTrue(stopOut.contains("已保存过程录像"), stopOut);
        String replayLine = stopOut.lines().filter(l -> l.startsWith("录像文件: ")).findFirst().orElseThrow();
        Path replayPath = Path.of(replayLine.substring("录像文件: ".length()).strip());
        assertTrue(Files.isRegularFile(replayPath));
        JsonNode replay = new ObjectMapper().readTree(replayPath.toFile());
        assertTrue(replay.path("frames").size() >= 2, "录像必须至少采集 2 帧：" + replay.path("frames").size());
        assertTrue(replay.path("actions").size() >= 3, "录像必须包含动作标记：" + replay.path("actions").size());
        for (JsonNode frame : replay.path("frames")) {
            assertFalse(frame.path("data").asText().isBlank());
            assertFalse(frame.path("url").asText().contains("/checkout"), "敏感页面帧必须被跳过：" + frame.path("url").asText());
        }

        List<Map<String, Object>> longBatch = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            longBatch.add(Map.of("action", "wait", "ms", 120));
        }
        CompletableFuture<String> asyncBatch =
            CompletableFuture.supplyAsync(() -> run("batch", "steps", longBatch, "delayMs", 80));
        Thread.sleep(220);
        backend.stopControl("it-session");
        String aborted = asyncBatch.get(5, TimeUnit.SECONDS);
        assertTrue(aborted.startsWith("ERROR:") && (aborted.contains("停止") || aborted.contains("中止")), aborted);
        String blocked = run("click", "selector", "#cb1");
        assertTrue(blocked.contains("停止自动控制"), blocked);
        backend.setAgentControl("it-session", false, "", true);
        assertTrue(run("click", "selector", "#cb1").startsWith("已点击"));
    }

    @Test
    void auditsLayoutGeometryForCleanDefectiveAndSensitivePages() throws IOException {
        ObjectMapper mapper = new ObjectMapper();

        // 1) 正常页对照：含刻意单行 ellipsis、固定导航、sr-only、渐变背景卡片、被祖先裁切的装饰块——必须零误报
        registerHtml("/layout-clean",
            """
                <!doctype html><html><head><meta charset="utf-8"><title>Clean Layout</title><style>
                  * { box-sizing: border-box; }
                  body { margin: 0; font-family: sans-serif; background: #ffffff; color: #111827; padding-top: 56px; }
                  header { position: fixed; top: 0; left: 0; right: 0; height: 48px; background: #0f172a; color: #f8fafc;
                    display: flex; align-items: center; padding: 0 16px; }
                  main { max-width: 720px; margin: 0 auto; padding: 16px; }
                  .ellipsis { width: 140px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                  .clipped-wrap { width: 200px; overflow-x: hidden; }
                  .clipped-inner { width: 1200px; height: 24px; }
                  .gradient-card { background-image: linear-gradient(135deg, #0ea5e9, #1e293b); color: #e2e8f0; padding: 12px; }
                  .sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0, 0, 0, 0); }
                  .actions { display: flex; gap: 12px; margin-top: 12px; }
                  .actions button { padding: 8px 16px; background: #1d4ed8; color: #ffffff; border: 0; }
                </style></head><body>
                  <header><span>Pilot Console</span></header>
                  <main>
                    <h1>系统概览</h1>
                    <p class="ellipsis">这是一段刻意单行省略展示的长标题文本用于防误报验证</p>
                    <div class="clipped-wrap"><div class="clipped-inner">被容器裁切</div></div>
                    <div class="gradient-card">渐变背景上的文字应跳过不确定背景检测</div>
                    <span class="sr-only">屏幕阅读器辅助说明</span>
                    <div class="actions"><button id="ok-a">确认</button><button id="ok-b">取消</button></div>
                  </main>
                </body></html>
                """);

        // 2) 404 断链图片与失败 API 桩
        server.createContext("/missing-banner.png", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        // 3) 综合缺陷页：水平溢出 + 文本截断 + 兄弟按钮重叠 + 断链图片 + 零尺寸主容器 + 低对比度 + Console/PageError/404
        registerHtml("/layout-broken",
            """
                <!doctype html><html><head><meta charset="utf-8"><title>Broken Layout</title><style>
                  body { margin: 0; background: #ffffff; color: #111827; font-family: sans-serif; }
                  #wide-offender { width: 1600px; height: 32px; background: #e2e8f0; }
                  #clipped-label { width: 90px; height: 24px; overflow: hidden; white-space: nowrap; }
                  .overlap-box { position: relative; height: 60px; margin-top: 12px; }
                  #btn-a { position: absolute; left: 10px; top: 10px; width: 120px; height: 36px; background: #1d4ed8; color: #fff; border: 0; }
                  #btn-b { position: absolute; left: 40px; top: 14px; width: 120px; height: 36px; background: #dc2626; color: #fff; border: 0; }
                  #empty-main { height: 0; overflow: hidden; }
                  #low-contrast-note { color: #d1d5db; background: #ffffff; font-size: 14px; margin-top: 12px; }
                </style></head><body>
                  <div id="wide-offender">超宽横幅撑出视口导致水平滚动溢出</div>
                  <div id="clipped-label">这段隐藏溢出的按钮文案被容器硬截断了</div>
                  <div class="overlap-box">
                    <button id="btn-a">主操作按钮</button>
                    <button id="btn-b">重叠冲突按钮</button>
                  </div>
                  <img id="broken-hero" src="/missing-banner.png?token=secret123" alt="缺失头图" width="180" height="90">
                  <main id="empty-main"><p>零高度主容器</p></main>
                  <p id="low-contrast-note">浅灰低对比度说明文字</p>
                  <script>
                    console.error('layout-audit-console-error');
                    setTimeout(() => { throw new Error('layout-audit-pageerror'); }, 0);
                  </script>
                </body></html>
                """);

        // 4) 敏感登录页：必须禁止布局探测
        registerHtml("/login",
            "<!doctype html><html><head><title>Login</title></head><body><input type='password'></body></html>");

        // 验证正常页（新会话，未加载过带 console.error 的默认页）
        run("resize", "width", 1024, "height", 768);
        run("navigate", "url", base + "layout-clean");
        JsonNode cleanInfo = mapper.readTree(run("inspect", "layout", true));
        JsonNode cleanAudit = cleanInfo.path("layoutAudit");
        assertTrue(cleanAudit.path("pass").asBoolean(), "正常页应零误报通过：" + cleanInfo);
        assertEquals(0, cleanAudit.path("counts").path("overflow").asInt());
        assertEquals(0, cleanAudit.path("counts").path("clippedText").asInt());
        assertEquals(0, cleanAudit.path("counts").path("overlap").asInt());
        assertEquals(0, cleanAudit.path("counts").path("brokenImages").asInt());
        assertEquals(0, cleanAudit.path("counts").path("zeroContainers").asInt());
        assertEquals(0, cleanAudit.path("counts").path("lowContrast").asInt());
        assertTrue(cleanInfo.path("summary").asText().startsWith("pass=true"));

        // 验证不传 layout 时保持历史结构，不附带 layoutAudit
        JsonNode legacyInfo = mapper.readTree(run("inspect"));
        assertTrue(legacyInfo.path("layoutAudit").isMissingNode(), "未传 layout=true 不应附带 layoutAudit");

        // 验证综合缺陷页（并先点一次触发 Pilot 控制覆盖层，确认覆盖层不产生误报）
        run("navigate", "url", base + "layout-broken");
        run("wait", "ms", 250);
        run("click", "selector", "#btn-b");
        JsonNode brokenInfo = mapper.readTree(run("inspect", "layout", true));
        JsonNode brokenAudit = brokenInfo.path("layoutAudit");
        JsonNode counts = brokenAudit.path("counts");
        JsonNode issues = brokenAudit.path("issues");
        assertFalse(brokenAudit.path("pass").asBoolean(), "缺陷页不应通过：" + brokenInfo);
        assertTrue(counts.path("overflow").asInt() >= 1, "应检出水平溢出：" + brokenAudit);
        assertTrue(counts.path("clippedText").asInt() >= 1, "应检出文本截断：" + brokenAudit);
        assertTrue(counts.path("overlap").asInt() >= 1, "应检出按钮重叠：" + brokenAudit);
        assertTrue(counts.path("brokenImages").asInt() >= 1, "应检出断链图片：" + brokenAudit);
        assertTrue(counts.path("zeroContainers").asInt() >= 1, "应检出零尺寸主容器：" + brokenAudit);
        assertTrue(counts.path("lowContrast").asInt() >= 1, "应检出低对比度文本：" + brokenAudit);
        assertTrue(counts.path("consoleErrors").asInt() >= 1, "应汇总 console.error：" + brokenAudit);
        assertTrue(counts.path("pageErrors").asInt() >= 1, "应汇总 pageerror：" + brokenAudit);
        assertTrue(counts.path("failedRequests").asInt() >= 1, "应汇总失败网络请求：" + brokenAudit);

        String auditJson = brokenAudit.toString();
        assertTrue(auditJson.contains("#wide-offender"), auditJson);
        assertTrue(auditJson.contains("#clipped-label"), auditJson);
        assertTrue(auditJson.contains("#broken-hero"), auditJson);
        assertTrue(auditJson.contains("#empty-main"), auditJson);
        assertTrue(auditJson.contains("#low-contrast-note"), auditJson);
        assertFalse(auditJson.contains("secret123"), "断链图片 URL 中的敏感 query 参数必须脱敏：" + auditJson);
        assertFalse(auditJson.contains("pilot-agent-overlay") || auditJson.contains("停止控制"),
            "Pilot 控制覆盖层不得污染审计结果：" + auditJson);
        assertTrue(issues.path("runtime").path("pageErrors").toString().contains("layout-audit-pageerror"), auditJson);

        var evidence = new ArrayList<BrowserEvidenceRecord>();
        tool.withEvidenceRecorder(evidence::add);
        var inspect = Map.<String, Object>of("action", "inspect", "layout", true, "observeAfter", true);
        var brokenShot = tool.executeResult(inspect);
        var failed = evidence.getLast();
        assertEquals("error", failed.status(), failed.toString());
        assertEquals(1, brokenShot.images().size(), brokenShot.text());
        assertEquals(failed.screenshotPath(), brokenShot.images().getFirst().path());
        assertTrue(brokenShot.text().contains(failed.id()), brokenShot.text());
        assertTrue(failed.summary().contains("未通过"), failed.summary());
        assertTrue(failed.summary().contains("溢出"), failed.summary());
        assertTrue(failed.failedRequests() >= 1, failed.toString());
        assertFalse(failed.tabId().isBlank());

        run("navigate", "url", base + "layout-clean");
        var corrected = tool.executeResult(inspect);
        var checked = evidence.getLast();
        assertEquals("ok", checked.status(), checked.toString());
        assertEquals(failed.tabId(), checked.tabId());
        assertEquals(1, corrected.images().size(), corrected.text());
        assertFalse(failed.screenshotPath().equals(checked.screenshotPath()));
        assertTrue(checked.summary().contains("未做视觉核验"), checked.summary());
        assertEquals(0, checked.consoleErrors());
        assertEquals(0, checked.failedRequests());

        // 验证敏感登录页拦截布局探测
        run("navigate", "url", base + "login");
        var hidden = tool.executeResult(inspect);
        String blocked = hidden.text();
        assertTrue(hidden.images().isEmpty());
        assertEquals("blocked", evidence.getLast().status());
        assertTrue(blocked.contains("已隐藏布局和元素信息"), "敏感页必须拦截布局审计：" + blocked);
        assertFalse(blocked.contains("layoutAudit"), "敏感页不得返回布局审计 JSON：" + blocked);
    }

    @Test
    void supportsVisualSomObserveReactPointerCardsLinkNavigationSemanticTargetAndStaleRefRecovery() throws IOException {
        registerHtml("/som-home", """
            <!doctype html><html><meta charset="utf-8"><title>SoM Home</title>
            <body style="margin:20px;font-family:sans-serif;background:#fff">
              <h1>视觉感知测试页</h1>
              <div id="react-card" style="cursor:pointer;display:inline-block;padding:12px 18px;border:1px solid #ccc">
                React 卡片入口
              </div>
              <div id="card-state">idle</div>
              <button id="rerender-btn" style="margin-top:12px;padding:8px 14px"
                onclick="document.getElementById('rerender-state').textContent='recovered-ok'">重绘恢复按钮</button>
              <div id="rerender-state">wait</div>
              <a id="go-next" href="/som-next" style="display:inline-block;margin-top:12px;padding:8px 14px">前往下一页</a>
              <script>
                document.getElementById('react-card').addEventListener('click', () => {
                  document.getElementById('card-state').textContent = 'card-clicked';
                });
              </script>
            </body></html>
            """);
        registerHtml("/som-next",
            """
                <!doctype html><html><meta charset="utf-8"><title>SoM Next</title>
                <body style="margin:20px;font-family:sans-serif">
                  <h1>已到达下一页</h1>
                  <button id="semantic-btn" onclick="document.getElementById('sem-res').textContent='semantic-hit'">立即确认</button>
                  <div id="sem-res">pending</div>
                </body></html>
                """);

        // 1) navigate + observeAfter=true 一步拿到页面、SoM 编号标注截图与视口交互元素（含 React cursor:pointer）
        ToolResult navObs =
            tool.executeResult(Map.of("action", "navigate", "url", base + "som-home", "observeAfter", true));
        assertTrue(navObs.text().contains("视觉标注"), navObs.text());
        assertTrue(navObs.text().contains("React 卡片入口"), "必须识别 cursor:pointer 卡片：" + navObs.text());
        assertEquals(1, navObs.images().size(), "observeAfter=true 必须一步附带标注截图");
        assertTrue(Files.size(Path.of(navObs.images().getFirst().path())) > 1000);
        // 截完图后 SoM 覆盖层必须立即清理，绝不残留在真实 DOM 中
        assertEquals("false",
            run("evaluate", "expression", "String(Boolean(document.querySelector('[data-pilot-som-overlay]')))"));

        // 2) 点击 React cursor:pointer 卡片
        String cardRef = ref(navObs.text(), "clickable", "React 卡片入口");
        assertTrue(run("click", "ref", cardRef).startsWith("已点击"));
        assertEquals("card-clicked",
            run("evaluate", "expression", "document.getElementById('card-state').textContent"));

        // 3) 模拟 React/SPA 局部重绘清掉 data-pilot-ref 后，靠指纹自动恢复点击
        String rerenderRef = ref(navObs.text(), "button", "重绘恢复按钮");
        run("evaluate", "expression", "document.getElementById('rerender-btn').removeAttribute('data-pilot-ref')");
        assertTrue(run("click", "ref", rerenderRef).startsWith("已点击"), "同页局部重绘丢失 ref 后应自动指纹恢复");
        assertEquals("recovered-ok",
            run("evaluate", "expression", "document.getElementById('rerender-state').textContent"));

        // 4) 点击真正触发整页导航的 <a> 链接，验证 stopIfPageGone 不再误杀正常导航并输出动作变化
        String linkRef = ref(navObs.text(), "a|link", "前往下一页");
        ToolResult navClick = tool.executeResult(Map.of("action", "click", "ref", linkRef, "observeAfter", true));
        assertTrue(navClick.text().startsWith("已点击"), "点击链接触发导航绝不能被误杀：" + navClick.text());
        assertTrue(navClick.text().contains("页面跳转:"), "应汇报跳转变化：" + navClick.text());
        assertTrue(navClick.text().contains("已到达下一页"), navClick.text());
        assertEquals(1, navClick.images().size());

        // 5) 直接用语义定位 targetText + role 点击，无需查 ref
        assertTrue(run("click", "role", "button", "targetText", "立即确认").startsWith("已点击"));
        assertEquals("semantic-hit", run("evaluate", "expression", "document.getElementById('sem-res').textContent"));
    }

    @Test
    void supportsEngineV2ScriptPasteStealthCdpFetchAndTaskSpace() throws Exception {
        registerHtml("/v2-lab", """
            <!doctype html><html><head><meta charset="utf-8"><title>Engine V2 Lab</title></head><body>
            <input id="item" placeholder="任务名">
            <button id="add">新增</button>
            <div id="editor" contenteditable="true" style="min-height:40px;border:1px solid #888"></div>
            <p id="out"></p>
            <script>
              document.getElementById('add').onclick = () => {
                document.getElementById('out').textContent = 'added:' + document.getElementById('item').value;
              };
            </script></body></html>
            """);
        server.createContext("/api/v2-echo", exchange -> {
            byte[] body = "{\"engine\":\"pilot-v2\",\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        // 1) 单轮脚本编排：一轮内完成导航 + 填表 + 点击 + 页内 fetch + 返回值
        String scriptOut = run("script", "script", """
            await page.goto(%s);
            await page.fill('#item', '单轮编排验证');
            await page.click('#add', { label: '点击新增按钮' });
            const apiRes = await page.fetch('/api/v2-echo');
            const outText = await page.evaluate(() => document.getElementById('out').textContent);
            return { outText, status: apiRes.status, apiBody: JSON.parse(apiRes.body) };
            """.formatted("\"" + base + "v2-lab\""));
        assertTrue(scriptOut.contains("added:单轮编排验证"), scriptOut);
        assertTrue(scriptOut.contains("pilot-v2"), scriptOut);

        // 2) 事务型富文本粘贴（无头模式自动降级页内富文本 ClipboardEvent）
        String pasteOut = run("paste", "selector", "#editor", "text", "富文本条目", "html", "<strong>富文本条目</strong>");
        assertTrue(pasteOut.contains("已完成粘贴"), pasteOut);
        assertTrue(run("evaluate", "expression", "document.getElementById('editor').textContent").contains("富文本条目"));

        // 3) Stealth CDP 隐身验证：去 webdriver / HeadlessChrome，隔离世界求值主世界零泄漏，且拦下整档清空 cookies 与未解锁 Runtime.enable
        String uaAndDriver = run("evaluate", "expression",
            "JSON.stringify({ wd: navigator.webdriver, ua: navigator.userAgent, cdc: Object.keys(window).filter(k => /^cdc_/i.test(k)).length })");
        assertFalse(uaAndDriver.contains("\"wd\":true"), uaAndDriver);
        assertFalse(uaAndDriver.contains("HeadlessChrome"), uaAndDriver);
        assertTrue(uaAndDriver.contains("\"cdc\":0"), uaAndDriver);
        String stealthStatus = run("cdp", "method", "pilotStealth.status");
        assertTrue(stealthStatus.contains("\"stealth\": true"), stealthStatus);
        assertTrue(stealthStatus.contains("\"runtimeEnabled\": false"), stealthStatus);
        String isoEval = run("cdp", "method", "pilotStealth.evaluateIsolated", "params", Map.of("expression",
            "(() => { window.__pilotIsoOnly = 1; return document.title + '|' + document.getElementById('out').textContent; })()"));
        assertTrue(isoEval.contains("Engine V2 Lab|added:单轮编排验证"), isoEval);
        assertTrue(isoEval.contains("\"runtimeEnabled\": false"), isoEval);
        assertEquals("undefined", run("evaluate", "expression", "typeof window.__pilotIsoOnly"),
            "隔离世界写入的全局属性绝不能泄漏到页面主世界");
        String blockedClear = run("cdp", "method", "Network.clearBrowserCookies");
        assertTrue(blockedClear.contains("ERROR") && blockedClear.contains("已拦截整档破坏性命令"), blockedClear);
        String blockedRuntime = run("cdp", "method", "Runtime.enable");
        assertTrue(blockedRuntime.contains("ERROR") && blockedRuntime.contains("Stealth"), blockedRuntime);

        // 4) fetch saveAs 写入工作区二进制文件 + task_space 状态与收尾
        String fetchOut = run("fetch", "url", "/api/v2-echo", "saveAs", "v2-echo.json");
        assertTrue(fetchOut.contains("savedPath"), fetchOut);
        assertTrue(Files.readString(workspace.resolve("v2-echo.json")).contains("pilot-v2"));
        String spaceStatus = run("task_space", "mode", "status");
        assertTrue(spaceStatus.contains("openedBy"), spaceStatus);
        String finished = run("task_space", "mode", "finish");
        assertTrue(finished.contains("\"finished\": true"), finished);
    }

    private void registerHtml(String path, String html) {
        server.createContext(path, exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    /** 在快照里找 `kind ... [ref=eN]` 且该行包含 needle 的元素。 */
    private static String ref(String snapshot, String kindPattern, String needle) {
        Pattern pattern = Pattern.compile("^\\s*- (?:" + kindPattern + ")\\b.*\\[ref=(e\\d+)].*$", Pattern.MULTILINE);
        Matcher matcher = pattern.matcher(snapshot);
        while (matcher.find()) {
            if (matcher.group().contains(needle)) {
                return matcher.group(1);
            }
        }
        throw new AssertionError("快照里找不到 " + kindPattern + " / " + needle + "：\n" + snapshot);
    }

    private static Path home() {
        String configured = System.getProperty("pilot.browser.home");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 5 && dir != null; i++) {
            Path candidate = dir.resolve(".pilot").resolve("browser");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        return null;
    }

    static Path findNode() {
        String runtime = System.getProperty("pilot.runtime.bin", "");
        String path = System.getenv("PATH") == null ? "" : System.getenv("PATH");
        for (String dir : (runtime + File.pathSeparator + path).split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String name : List.of("node", "node.exe")) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }
}
