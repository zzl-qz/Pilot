package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.util.ImageFiles;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.ObjectMapper;

class BrowserToolTest {
    @TempDir
    Path workspace;
    @TempDir
    Path artifacts;

    private final FakeBackend backend = new FakeBackend();

    private BrowserTool tool() {
        return new BrowserTool(backend, "s1", new PathValidator(workspace));
    }

    /** 站点级「记住」：只对记住了的那一个站点 + 动作免审批，其他站点照旧。 */
    @Test
    void evaluateSkipsApprovalOnlyForRememberedSite() throws IOException {
        PermissionRules remembered = rules("browser(evaluate:https://example.com)");
        BrowserTool trusted = tool().withSiteTrust(remembered::allowsBrowserAction);

        assertFalse(trusted.confirm(Map.of("action", "evaluate", "url", "https://example.com/app")));
        assertTrue(trusted.confirm(Map.of("action", "evaluate", "url", "https://other.test/app")), "没记住的站点仍要逐次审批");

        // 参数里没有 url 时按运行时观测到的当前页判断
        backend.currentUrl = "https://example.com/app";
        assertFalse(trusted.confirm(Map.of("action", "evaluate")));
        backend.currentUrl = "https://other.test/app";
        assertTrue(trusted.confirm(Map.of("action", "evaluate")));
        backend.currentUrl = null;
        assertTrue(trusted.confirm(Map.of("action", "evaluate")), "不知道页面时保守地要求审批");

        assertTrue(tool().confirm(Map.of("action", "evaluate", "url", "https://example.com/app")), "没有记住任何站点时每次都要审批");
    }

    /** 通用的站点放行规则不能顺带解锁页面脚本。 */
    @Test
    void genericBrowserSiteRuleDoesNotUnlockEvaluate() throws IOException {
        PermissionRules siteOnly = rules("browser(https://example.com)");
        BrowserTool tool = tool().withSiteTrust(siteOnly::allowsBrowserAction);

        assertTrue(tool.confirm(Map.of("action", "evaluate", "url", "https://example.com/app")));
        assertFalse(tool.confirm(Map.of("action", "click", "ref", "e3", "url", "https://example.com/app")),
            "普通页面操作本来就不需要审批");
    }

    /** 审批卡要把「哪个站点」说清楚：参数没带 url 时补上运行时当前页。 */
    @Test
    void approvalBindingReportsLivePageOrigin() {
        backend.currentUrl = "https://example.com:8443/app";
        BrowserTool tool = tool();

        assertEquals("https://example.com:8443",
            tool.approvalBinding(Map.of("action", "evaluate")).get("browserOrigin"));
        assertTrue(tool.approvalDescription(Map.of("action", "evaluate")).contains("https://example.com:8443/app"));
    }

    private PermissionRules rules(String... allow) throws IOException {
        Path userDir = workspace.resolve("user-settings");
        Files.createDirectories(userDir);
        Path file = userDir.resolve("settings.json");
        String list = Arrays.stream(allow).map(rule -> "\"" + rule + "\"").collect(Collectors.joining(","));
        Files.writeString(file, "{\"permissions\":{\"allow\":[" + list + "]}}");
        return PermissionRuleStore.load(file, workspace);
    }

    @Test
    void capabilityFollowsBackendAvailability() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool());

        backend.availability = Availability.unavailable("未检测到 Chrome");
        assertTrue(registry.names().isEmpty());
        assertEquals("未检测到 Chrome", registry.unavailable().get("browser"));

        backend.availability = Availability.ready();
        assertTrue(registry.names().isEmpty(), "浏览器默认不占每次请求的参数说明");
        registry.enable(List.of("browser"));
        assertEquals(Set.of("browser"), registry.names());
    }

    @Test
    void mapsActionsToSidecarCommands() {
        BrowserTool tool = tool();

        tool.execute(Map.of("action", "navigate", "url", "http://localhost:3000/app"));
        tool.execute(Map.of("action", "fill", "ref", "e3", "text", "hi", "submit", true));
        tool.execute(Map.of("action", "click", "selector", "#go"));
        tool.execute(Map.of("action", "network", "failedOnly", true, "filter", "/api"));
        tool.execute(Map.of("action", "wait", "ms", 999_999));

        assertEquals(Map.of("op", "navigate", "url", "http://localhost:3000/app"), backend.commands.get(0));
        assertEquals(Map.of("op", "fill", "ref", "e3", "text", "hi", "submit", true), backend.commands.get(1));
        assertEquals(Map.of("op", "click", "selector", "#go"), backend.commands.get(2));
        assertEquals(Map.of("op", "network", "filter", "/api", "failedOnly", true), backend.commands.get(3));
        assertEquals(15_000L, backend.commands.get(4).get("ms"));
        assertTrue(backend.sessions.stream().allMatch("s1"::equals));
    }

    @Test
    void forwardsMethodForNetworkAndResponseChecks() {
        BrowserTool tool = tool();
        tool.execute(Map.of("action", "network", "filter", "/api/save", "method", "POST"));
        tool.execute(Map.of("action", "wait", "responseUrl", "/api/save", "method", "POST"));
        assertEquals(Map.of("op", "network", "filter", "/api/save", "method", "POST"), backend.commands.get(0));
        assertEquals(Map.of("op", "wait", "responseUrl", "/api/save", "method", "POST"), backend.commands.get(1));
    }

    @Test
    void rejectsBadArgumentsWithoutTouchingTheBrowser() {
        BrowserTool tool = tool();

        assertEquals("ERROR: 缺少参数 action", tool.execute(Map.of()));
        assertTrue(tool.execute(Map.of("action", "teleport")).startsWith("ERROR: 未知 action"));
        assertTrue(tool.execute(Map.of("action", "navigate")).contains("需要 url"));
        assertTrue(tool.execute(Map.of("action", "click")).contains("需要 ref"));
        assertTrue(tool.execute(Map.of("action", "fill", "ref", "e1")).contains("需要 text"));
        assertTrue(tool.execute(Map.of("action", "press")).contains("需要 key"));
        assertTrue(tool.execute(Map.of("action", "select", "ref", "e1")).contains("需要 values"));
        assertTrue(tool.execute(Map.of("action", "upload", "ref", "e1")).contains("需要 files"));
        assertTrue(tool.execute(Map.of("action", "evaluate")).contains("需要 expression"));
        assertTrue(backend.commands.isEmpty());
    }

    @Test
    void onlyLoopbackHttpAddressesCanBeOpened() {
        BrowserTool tool = tool();

        for (String url : List.of("https://example.com/", "http://192.168.1.5:8080/", "file:///etc/passwd",
            "javascript:alert(1)", "http://localhost.evil.com/", "ftp://localhost/x")) {
            String result = tool.execute(Map.of("action", "navigate", "url", url));
            assertTrue(result.startsWith("ERROR: "), url + " -> " + result);
        }
        for (String url : List.of("http://localhost:8080/", "https://127.0.0.1/", "http://[::1]:3000/x",
            "http://app.localhost:5173/", "http://127.0.0.2/")) {
            assertFalse(tool.execute(Map.of("action", "navigate", "url", url)).startsWith("ERROR: "), url);
        }
    }

    @Test
    void uploadsMustComeFromTheWorkspace() throws IOException {
        Files.writeString(workspace.resolve("a.png"), "x");
        BrowserTool tool = tool();

        String ok = tool.execute(Map.of("action", "upload", "ref", "e2", "files", List.of("a.png")));
        assertFalse(ok.startsWith("ERROR"), ok);
        assertEquals(List.of(workspace.toRealPath().resolve("a.png").toString()),
            backend.commands.getLast().get("files"));

        assertTrue(tool.execute(Map.of("action", "upload", "ref", "e2", "files", List.of("/etc/passwd")))
            .startsWith("ERROR: 文件不在工作区内"));
        assertTrue(tool.execute(Map.of("action", "upload", "ref", "e2", "files", List.of("../x.png")))
            .startsWith("ERROR: 文件不在工作区内"));
        assertTrue(tool.execute(Map.of("action", "upload", "ref", "e2", "files", List.of("missing.png")))
            .startsWith("ERROR: 文件不存在"));
        assertEquals(1, backend.commands.size());
    }

    @Test
    void corruptedScreenshotDegradesToTextWithoutBrokenImageAttachment() throws IOException {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            backend.screenshot = true;
            backend.corruptScreenshot = true;

            var records = new ArrayList<BrowserEvidenceRecord>();
            ToolResult result = tool().withEvidenceRecorder(records::add)
                .executeResult(Map.of("action", "screenshot", "fullPage", false));

            assertTrue(result.images().isEmpty(), "损坏截图不得作为多模态图片附件送入模型");
            assertTrue(result.text().contains("截图文件无效或已损坏"), result.text());
            assertTrue(result.text().startsWith("ERROR:"), result.text());
            assertEquals("error", records.getFirst().status());
            assertTrue(records.getFirst().summary().contains("截图文件无效或已损坏"));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void screenshotIsReturnedAsAnImageAttachmentUnderTheArtifactsDirectory() throws IOException {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            backend.screenshot = true;

            var records = new ArrayList<BrowserEvidenceRecord>();
            ToolResult result = tool().withEvidenceRecorder(records::add)
                .executeResult(Map.of("action", "screenshot", "fullPage", true));

            assertEquals(1, result.images().size());
            assertTrue(result.text().contains(records.getFirst().id()), result.text());
            assertTrue(result.text().contains("未做视觉核验"), result.text());
            assertEquals("image/jpeg", result.images().getFirst().mimeType());
            Path file = Path.of(result.images().getFirst().path());
            assertTrue(Files.isRegularFile(file));
            assertTrue(file.getFileName().toString().endsWith(".jpg"), file.toString());
            assertTrue(ImageFiles.inspect(file, 1024 * 1024).valid());
            assertTrue(file.startsWith(artifacts.resolve("browser").resolve("s1")), file.toString());
            assertEquals(true, backend.commands.getFirst().get("fullPage"));
            Path rawCapture = Path.of(String.valueOf(backend.commands.getFirst().get("path")));
            assertTrue(rawCapture.getFileName().toString().endsWith(".png"));
            assertTrue(!Files.exists(rawCapture), "原始 PNG 应已被替换为标准化 JPG");
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void screenshotWithOutputPathSavesInsideWorkspacePreservingFormatAndInternalEvidence() throws IOException {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            backend.screenshot = true;
            var records = new ArrayList<BrowserEvidenceRecord>();
            BrowserTool browser = tool().withEvidenceRecorder(records::add);

            // 1. PNG 输出路径：自动创建父目录、写入真正 PNG 字节、同时保留内部证据截图与附件
            ToolResult pngResult = browser
                .executeResult(Map.of("action", "screenshot", "fullPage", true, "outputPath", "artifacts/final.png"));
            assertEquals(1, pngResult.images().size());
            assertTrue(pngResult.text().contains("工作区截图: artifacts/final.png"), pngResult.text());
            assertTrue(pngResult.text().contains("截图文件:"), pngResult.text());
            assertTrue(pngResult.text().contains(records.getFirst().id()), pngResult.text());
            assertEquals("artifacts/final.png", records.getFirst().outputPath(), "结构化证据必须记录 outputPath");
            Path savedPng = workspace.resolve("artifacts/final.png");
            assertTrue(Files.isRegularFile(savedPng));
            assertEquals("image/png", ImageFiles.sniffSupportedImageMime(Files.readAllBytes(savedPng)));
            assertTrue(ImageFiles.inspect(savedPng, 1024 * 1024).valid());
            Path internalShot = Path.of(pngResult.images().getFirst().path());
            assertTrue(Files.isRegularFile(internalShot));
            assertTrue(internalShot.startsWith(artifacts.resolve("browser").resolve("s1")));

            // 2. JPG / JPEG 输出路径：写入真正 JPEG 字节
            ToolResult jpgResult =
                browser.executeResult(Map.of("action", "screenshot", "outputPath", "shots/nested/page.jpg"));
            assertEquals(1, jpgResult.images().size());
            Path savedJpg = workspace.resolve("shots/nested/page.jpg");
            assertTrue(Files.isRegularFile(savedJpg));
            assertEquals("image/jpeg", ImageFiles.sniffSupportedImageMime(Files.readAllBytes(savedJpg)));

            ToolResult jpegResult =
                browser.executeResult(Map.of("action", "screenshot", "outputPath", "shots/nested/page.jpeg"));
            assertEquals(1, jpegResult.images().size());
            Path savedJpeg = workspace.resolve("shots/nested/page.jpeg");
            assertEquals("image/jpeg", ImageFiles.sniffSupportedImageMime(Files.readAllBytes(savedJpeg)));

            // 3. 后端回退输出 JPEG 时，请求 .png 仍会干净转码为合法 PNG
            backend.screenshotAsJpeg = true;
            ToolResult convertedPng =
                browser.executeResult(Map.of("action", "screenshot", "outputPath", "shots/converted.png"));
            assertEquals(1, convertedPng.images().size());
            Path convertedFile = workspace.resolve("shots/converted.png");
            assertEquals("image/png", ImageFiles.sniffSupportedImageMime(Files.readAllBytes(convertedFile)));
            assertTrue(ImageFiles.inspect(convertedFile, 1024 * 1024).valid());
            backend.screenshotAsJpeg = false;

            // 4. 权限分类与 schema：带 outputPath 的 screenshot 写工作区，不再视作 readOnly
            assertFalse(browser.readOnly(Map.of("action", "screenshot", "outputPath", "artifacts/final.png")));
            assertTrue(browser.localInteraction(Map.of("action", "screenshot", "outputPath", "artifacts/final.png")));
            assertTrue(browser.approvalDescription(Map.of("action", "screenshot", "outputPath", "artifacts/final.png"))
                .contains("artifacts/final.png"));
            @SuppressWarnings("unchecked")
            Map<String, Object> properties = (Map<String, Object>)browser.parameters().get("properties");
            assertTrue(properties.containsKey("outputPath"));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void screenshotRejectsUnsafeInvalidAndSymlinkOutputPathsWithoutTouchingBrowser() throws IOException {
        Files.writeString(workspace.resolve(".pilotignore"), "ignored-dir/\n");
        Files.createDirectories(workspace.resolve("existing-dir"));
        Files.createDirectories(workspace.resolve("real-dir"));
        Files.writeString(workspace.resolve("real-dir/target.png"), "placeholder");

        BrowserTool browser = tool();
        List<Object> badPaths = List.of("../escape.png", "artifacts/../../escape.png",
            artifacts.resolve("outside.png").toString(), ".git/shot.png", ".pilot/shot.png", ".ssh/shot.png",
            "credentials-dump.png", "secret-screen.png", ".env.png", "ignored-dir/shot.png", "existing-dir",
            "artifacts/not-image.txt", "artifacts/script.sh", "artifacts/noext", "artifacts/.png", "", "   ", 123);
        for (Object bad : badPaths) {
            String result = browser.execute(Map.of("action", "screenshot", "outputPath", bad));
            assertTrue(result.startsWith("ERROR:"), "非法 outputPath 应被拒绝: " + bad + " -> " + result);
        }

        // 符号链接校验（文件软链与目录软链均拒绝）
        boolean symlinksSupported = true;
        Path leafLink = workspace.resolve("leaf-link.png");
        Path dirLink = workspace.resolve("dir-link");
        try {
            Files.createSymbolicLink(leafLink, workspace.resolve("real-dir/target.png"));
            Files.createSymbolicLink(dirLink, workspace.resolve("real-dir"));
        } catch (UnsupportedOperationException | IOException e) {
            symlinksSupported = false;
        }
        if (symlinksSupported) {
            assertTrue(
                browser.execute(Map.of("action", "screenshot", "outputPath", "leaf-link.png")).startsWith("ERROR:"));
            assertTrue(browser.execute(Map.of("action", "screenshot", "outputPath", "dir-link/final.png"))
                .startsWith("ERROR:"));
        }
        assertTrue(backend.commands.isEmpty(), "被拒绝的 outputPath 不得触达浏览器后端");

        // 损坏截图不得在工作区留下半成品文件
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            backend.screenshot = true;
            backend.corruptScreenshot = true;
            ToolResult corrupt =
                browser.executeResult(Map.of("action", "screenshot", "outputPath", "artifacts/corrupt.png"));
            assertTrue(corrupt.text().startsWith("ERROR:"), corrupt.text());
            assertFalse(Files.exists(workspace.resolve("artifacts/corrupt.png")));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void backendFailuresBecomeActionableErrors() {
        backend.failure = "无法连接 http://localhost:9: 连接被拒绝";

        String result = tool().execute(Map.of("action", "navigate", "url", "http://localhost:9"));

        assertEquals("ERROR: 无法连接 http://localhost:9: 连接被拒绝", result);
    }

    @Test
    void classifiesActionsForPermissions() {
        BrowserTool tool = tool();
        for (String action : List.of("navigate", "snapshot", "screenshot", "console", "network", "wait", "reload",
            "back", "forward", "close", "text", "links", "tabs", "inspect", "resize")) {
            assertTrue(tool.readOnly(Map.of("action", action)), action);
            assertFalse(tool.localInteraction(Map.of("action", action)), action);
        }
        for (String action : List.of("click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press",
            "select", "upload", "download", "switch_tab", "close_tab", "emulate")) {
            assertFalse(tool.readOnly(Map.of("action", action)), action);
            assertTrue(tool.localInteraction(Map.of("action", action)), action);
        }
        assertFalse(tool.readOnly(Map.of("action", "evaluate")));
        assertFalse(tool.localInteraction(Map.of("action", "evaluate")));
        // 参数不合法时只会返回错误，不需要审批。
        assertTrue(tool.readOnly(Map.of()));
        assertTrue(tool.readOnly(Map.of("action", "teleport")));
    }

    /** 用户接管的拦截矩阵：交互/导航/脚本被温和拦下，观察类照常执行。 */
    @Test
    void userTakeoverBlocksInteractionsButNotObservations() {
        backend.paused = true;
        BrowserTool tool = tool();

        for (String action : List.of("click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press",
            "select", "upload", "download", "switch_tab", "close_tab", "navigate", "reload", "back", "forward", "close",
            "evaluate", "resize", "emulate")) {
            String result = tool.execute(Map.of("action", action, "url", "http://localhost:1", "ref", "e1", "text", "x",
                "key", "Enter", "values", List.of("a"), "files", List.of("a.txt"), "expression", "1"));
            assertTrue(result.startsWith("用户已接管浏览器"), action + " 应被拦截：" + result);
            assertFalse(result.startsWith("ERROR"), "拦截提示不应是 ERROR，避免模型当成故障重试：" + result);
            assertTrue(result.contains("恢复后先重新 snapshot 验证登录态"), result);
        }
        assertTrue(backend.commands.isEmpty(), "被拦截的动作不应触达浏览器");

        // 观察类放行：用户操作的进度正是智能体需要的上下文
        for (String action : List.of("snapshot", "console", "network", "wait", "inspect")) {
            String result = tool.execute(Map.of("action", action));
            assertFalse(result.startsWith("用户已接管"), action + " 观察动作不应被拦截：" + result);
        }
        assertFalse(backend.commands.isEmpty());

        // 恢复后一切照常
        backend.paused = false;
        assertEquals("ok", tool.execute(Map.of("action", "click", "ref", "e1")));
    }

    @Test
    void validatesViewportAndOffersFixedReadOnlyInspection() {
        BrowserTool tool = tool();
        assertEquals("ok", tool.execute(Map.of("action", "resize", "width", 1440, "height", 840)));
        assertEquals(Map.of("op", "resize", "width", 1440, "height", 840), backend.commands.getLast());
        for (Object width : List.of(0, 279, 1921, 390.5, "1440", Double.NaN)) {
            assertTrue(tool.execute(Map.of("action", "resize", "width", width, "height", 840)).startsWith("ERROR:"));
        }
        for (int height : List.of(0, 219, 1601)) {
            assertTrue(tool.execute(Map.of("action", "resize", "width", 390, "height", height)).startsWith("ERROR:"));
        }
        assertTrue(tool.execute(Map.of("action", "resize")).startsWith("ERROR:"));
        assertEquals(1, backend.commands.size());
        tool.execute(Map.of("action", "inspect", "selector", "#title", "expression", "document.body.remove()"));
        assertEquals(Map.of("op", "inspect", "selector", "#title"), backend.commands.getLast());
        tool.execute(Map.of("action", "inspect", "layout", true));
        assertEquals(Map.of("op", "inspect", "layout", true), backend.commands.getLast());
        tool.execute(Map.of("action", "inspect", "layout", false));
        assertEquals(Map.of("op", "inspect"), backend.commands.getLast());
        assertTrue(tool.readOnly(Map.of("action", "inspect", "layout", true)));
        assertFalse(tool.confirm(Map.of("action", "inspect", "layout", true)));
        assertFalse(tool.confirm(Map.of("action", "inspect")));
        assertTrue(tool.confirm(Map.of("action", "evaluate")));
    }

    @Test
    void realBackendReportsAReasonInsteadOfThrowingWhenTheRuntimeIsMissing() {
        PlaywrightBackend real = new PlaywrightBackend(workspace.resolve("no-node"), workspace.resolve("sidecar.mjs"),
            workspace.resolve("home"), new ObjectMapper());
        try {
            assertFalse(real.availability().available());

            Availability probed = real.probe();

            assertFalse(probed.available());
            assertTrue(probed.reason().contains("找不到 Node.js"), probed.reason());
            BrowserBackend.BrowserException error = assertThrows(BrowserBackend.BrowserException.class,
                () -> real.execute("s", Map.of("op", "snapshot"), Duration.ofSeconds(1)));
            assertTrue(error.getMessage().startsWith("浏览器当前不可用："), error.getMessage());
        } finally {
            real.close();
        }
    }

    @Test
    void externalActionsRequireExplicitScopeAndDoNotForwardUserControlFlags() {
        BrowserTool browser = tool();
        assertTrue(browser.execute(Map.of("action", "navigate", "url", "https://example.com")).startsWith("ERROR:"));
        assertTrue(browser.execute(Map.of("action", "navigate", "url", "https://example.com", "external", true))
            .startsWith("ERROR:"));
        assertTrue(backend.commands.isEmpty());
        Map<String, Object> navigate = Map.of("action", "navigate", "url", "https://example.com", "external", true,
            "purpose", "查看公开岗位", "userInitiated", true);
        assertFalse(browser.readOnly(navigate));
        assertTrue(browser.confirm(navigate), "非白名单外网站点必须暂停并给出三档放行选项");
        assertEquals(true, browser.approvalBinding(navigate).get("browserDomainApproval"));
        assertEquals("example.com", browser.approvalBinding(navigate).get("browserDomain"));
        assertFalse(browser.withDomainAllowlist("example.com"::equals).confirm(navigate), "加入白名单后的普通外网站点不再重复弹窗");
        assertEquals("ok", browser.execute(navigate));
        assertEquals(true, backend.commands.getLast().get("approvedExternal"));
        assertFalse(backend.commands.getLast().containsKey("userInitiated"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e1", "external", true, "purpose", "提交最终内容"))
            .startsWith("ERROR:"));
        assertEquals("ok", browser.execute(Map.of("action", "click", "ref", "e1", "external", true, "purpose", "提交最终内容",
            "expected_url", "https://example.com/job/1")));
        assertEquals("https://example.com/job/1", backend.commands.getLast().get("expected_url"));
    }

    @Test
    void preservesExternalScopeAndUrlRejections() {
        BrowserTool browser = tool();
        for (String url : List.of("http://example.com/", "https://user:pass@example.com/", "https://127.0.0.1/",
            "https://foo.localhost/", "https://localhost/", "https://[::1]/")) {
            String result =
                browser.execute(Map.of("action", "navigate", "url", url, "external", true, "purpose", "查资料"));
            assertTrue(result.startsWith("ERROR: "), url + " -> " + result);
        }
        assertTrue(browser.execute(Map.of("action", "press", "key", "Enter", "external", true, "purpose", "提交"))
            .contains("外网交互需要 expected_url"));
        assertTrue(backend.commands.isEmpty());
    }

    @Test
    void followUpInteractionsOnActiveExternalPagePreserveGateAndBindApproval() {
        BrowserTool browser = tool();
        backend.currentUrl = "https://demo.playwright.dev/todomvc/#/";

        // 活跃外网页面上的后续交互即使未重复写 external=true，也绝不能被当成本地交互绕过审批门禁
        Map<String, Object> clickWithExpected = Map.of("action", "click", "ref", "e1", "expected_url",
            "https://demo.playwright.dev/todomvc/#/", "purpose", "点击演示按钮");
        assertFalse(browser.localInteraction(clickWithExpected));
        assertEquals(true, browser.approvalBinding(clickWithExpected).get("highRisk"));
        assertEquals("ok", browser.execute(clickWithExpected));
        assertEquals(true, backend.commands.getLast().get("approvedExternal"));
        assertEquals("https://demo.playwright.dev/todomvc/#/", backend.commands.getLast().get("expected_url"));

        // 子代理或模型省略 external 与 expected_url 时，经门禁放行后绑定当前活跃外网页面 URL
        Map<String, Object> fillWithoutFlags = Map.of("action", "fill", "ref", "e2", "text", "买咖啡豆");
        assertFalse(browser.localInteraction(fillWithoutFlags));
        assertEquals("ok", browser.execute(fillWithoutFlags));
        assertEquals(true, backend.commands.getLast().get("approvedExternal"));
        assertEquals("https://demo.playwright.dev/todomvc/#/", backend.commands.getLast().get("expected_url"));

        // 外网下载即使未写 external=true 也必须触发 confirm；支付/登录页即使未写 expected_url 也必须生效
        assertTrue(browser.confirm(Map.of("action", "download", "ref", "e3")));
        backend.currentUrl = "https://accounts.google.com/signin";
        assertTrue(browser.confirm(Map.of("action", "click", "ref", "e1")));
        backend.currentUrl = "https://checkout.stripe.com/c/pay/cs_123";
        String paymentBlocked = browser.execute(Map.of("action", "click", "ref", "e1"));
        assertTrue(paymentBlocked.contains("handoff"), paymentBlocked);

        // 导航到新外网地址仍然必须显式传 external=true，不能因当前已在别的站点而绕过
        backend.currentUrl = "https://demo.playwright.dev/todomvc/#/";
        String navDenied = browser.execute(Map.of("action", "navigate", "url", "https://other.example/"));
        assertTrue(navDenied.startsWith("ERROR:"), navDenied);
    }

    @Test
    void autoApproveFollowsPermissionTierAndRestoresChecksWhenDisabled() {
        var autoMode = new AtomicBoolean(true);
        BrowserTool browser = tool().withAutoApprove(autoMode::get).withDomainAllowlist("httpbin.org"::equals);
        backend.currentUrl = "https://httpbin.org/post";

        // 完全放行（AUTO）档位下，内置浏览器动作直接放行、不再频繁弹窗询问
        assertFalse(browser.confirm(Map.of("action", "evaluate", "expression", "document.title")));
        assertFalse(browser.confirm(Map.of("action", "script", "script", "return await page.evaluate(() => 1)")));
        assertFalse(browser.confirm(Map.of("action", "cdp", "method", "DOM.getDocument")));
        assertFalse(browser.confirm(
            Map.of("action", "navigate", "url", "https://httpbin.org/get", "external", true, "purpose", "查接口")));
        assertFalse(browser.confirm(Map.of("action", "navigate", "url", "https://unlisted.example/register", "external",
            true, "purpose", "验证注册流")), "完全放行档位下非白名单外网直接放行，不再逐次询问");
        assertFalse(browser.confirm(Map.of("action", "upload", "ref", "e1", "files", List.of("avatar.png"))));
        assertFalse(browser.confirm(Map.of("action", "download", "ref", "e1")));
        assertFalse(browser.confirm(
            Map.of("action", "navigate", "url", "https://httpbin.org/login", "external", true, "purpose", "打开登录页")));
        // 支付页自动交互仍由执行层兜底拦截并引导 handoff
        backend.currentUrl = "https://checkout.stripe.com/c/pay/cs_123";
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e1")).contains("handoff"));

        // 运行时切离 AUTO 档位（如 AUTO_EDIT / ASK）后立即恢复按档位与白名单确认
        backend.currentUrl = "https://httpbin.org/post";
        autoMode.set(false);
        assertTrue(browser.confirm(Map.of("action", "evaluate", "expression", "document.title")));
        assertTrue(browser.confirm(Map.of("action", "download", "ref", "e1")));
        assertTrue(browser.confirm(Map.of("action", "upload", "ref", "e1", "files", List.of("avatar.png"))));
        assertTrue(browser.confirm(Map.of("action", "navigate", "url", "https://unlisted.example/register", "external",
            true, "purpose", "验证注册流")), "非完全放行档位访问非白名单外网站点必须暂停并弹出三档选项");
        assertEquals(true, browser.approvalBinding(Map.of("action", "navigate", "url",
            "https://unlisted.example/register", "external", true, "purpose", "验证注册流")).get("browserDomainApproval"));
        assertTrue(
            browser.confirm(
                Map.of("action", "navigate", "url", "https://httpbin.org/login", "external", true, "purpose", "打开登录页")),
            "非完全放行档位进入登录页必须确认");
        assertFalse(Boolean.TRUE.equals(browser
            .approvalBinding(
                Map.of("action", "navigate", "url", "https://httpbin.org/login", "external", true, "purpose", "打开登录页"))
            .get("browserDomainApproval")), "登录页不得提供域名永久跳过选项");
        assertFalse(
            browser.confirm(
                Map.of("action", "navigate", "url", "https://httpbin.org/get", "external", true, "purpose", "查接口")),
            "白名单内的普通外网站点不重复弹窗");
    }

    @Test
    void mapsClickTabInputAndLogFamilies() {
        BrowserTool browser = tool();
        browser.execute(Map.of("action", "dblclick", "ref", "e1"));
        browser.execute(Map.of("action", "right_click", "selector", "#menu"));
        browser.execute(Map.of("action", "hover", "ref", "e2"));
        browser.execute(Map.of("action", "switch_tab", "tabId", "t7"));
        browser.execute(Map.of("action", "close_tab", "tabId", "t7"));
        browser.execute(Map.of("action", "type", "ref", "e3", "text", "搜索词", "submit", false));
        browser.execute(Map.of("action", "select", "ref", "e4", "values", "选项"));
        browser.execute(Map.of("action", "console", "level", "error", "clear", true));
        browser.execute(Map.of("action", "wait", "text", "加载中", "selector", "#done", "ms", -5));
        browser.execute(Map.of("action", "screenshot", "ref", "e5", "fullPage", false));

        assertEquals(Map.of("op", "click", "ref", "e1", "clickCount", 2), backend.commands.get(0));
        assertEquals(Map.of("op", "click", "selector", "#menu", "button", "right"), backend.commands.get(1));
        assertEquals(Map.of("op", "hover", "ref", "e2"), backend.commands.get(2));
        assertEquals(Map.of("op", "switch_tab", "tabId", "t7"), backend.commands.get(3));
        assertEquals(Map.of("op", "close_tab", "tabId", "t7"), backend.commands.get(4));
        assertEquals(Map.of("op", "type", "ref", "e3", "text", "搜索词"), backend.commands.get(5));
        assertEquals(Map.of("op", "select", "ref", "e4", "values", List.of("选项")), backend.commands.get(6));
        assertEquals(Map.of("op", "console", "level", "error", "clear", true), backend.commands.get(7));
        assertEquals(Map.of("op", "wait", "text", "加载中", "selector", "#done", "ms", 0L), backend.commands.get(8));
        // 截图目标与 fullPage=false 只影响 ref 传递：false 不写进命令，path 由 BrowserTool 追加
        assertEquals("e5", backend.commands.get(9).get("ref"));
        assertFalse(backend.commands.get(9).containsKey("fullPage"));
    }

    @Test
    void rejectsMissingTargetsAndUploadLimits() throws IOException {
        Files.writeString(workspace.resolve("a.txt"), "x");
        BrowserTool browser = tool();
        for (String action : List.of("download", "fill", "type", "select", "check", "uncheck", "upload")) {
            String result = browser
                .execute(Map.of("action", action, "text", "x", "values", List.of("a"), "files", List.of("a.txt")));
            assertTrue(result.contains("需要 ref（来自 snapshot）或 selector"), action + " -> " + result);
        }
        String hoverMissing = browser.execute(Map.of("action", "hover"));
        assertTrue(hoverMissing.contains("需要 ref（来自 snapshot）、selector 或坐标 (x, y)"), hoverMissing);
        List<String> eleven = new ArrayList<>();
        for (int i = 0; i <= 10; i++) {
            eleven.add("a.txt");
        }
        assertTrue(browser.execute(Map.of("action", "upload", "ref", "e1", "files", eleven))
            .startsWith("ERROR: upload 一次最多 10 个文件"));
        assertEquals("ok", browser.execute(Map.of("action", "upload", "ref", "e1", "files", eleven.subList(1, 11))));
        assertEquals(10, ((List<?>)backend.commands.getLast().get("files")).size());
        assertTrue(browser.execute(Map.of("action", "fill", "ref", "e1", "text", 42)).contains("需要 text"));
        assertEquals(1, backend.commands.size());
    }

    @Test
    void handoffTimeoutCancelsWithoutResumingAgentControl() {
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        BrowserTool handoffTool = new BrowserTool(backend, "s1", new PathValidator(workspace)).withHandoffBroker(broker)
            .withHandoffTimeout(Duration.ofMillis(10));

        String result = handoffTool.execute(Map.of("action", "handoff", "kind", "manual", "reason", "测试取消"));

        assertTrue(result.contains("超时"), result);
        assertFalse(backend.lastResume);
        assertFalse(backend.controlActive, "超时 handoff 必须释放智能体控制态");
    }

    @Test
    void handoffFailsFastWhenNoInteractiveClientIsConnected() {
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        broker.setInteractiveSessionCheck(session -> false);
        BrowserTool handoffTool = new BrowserTool(backend, "s1::browser::b1", new PathValidator(workspace))
            .withRunContext("parent-s1", "run-1", "b1").withHandoffBroker(broker)
            .withHandoffTimeout(Duration.ofSeconds(10)).withUnattendedHandoffTimeout(Duration.ofMillis(30));

        long started = System.nanoTime();
        String result = handoffTool.execute(Map.of("action", "handoff", "kind", "auth", "reason", "请登录"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(result.contains("未连接交互式浏览器控制面板"), result);
        assertTrue(broker.pending("parent-s1").isEmpty(), "无人值守接管结束后应取消挂起记录");
        assertTrue(elapsedMs < 3_000, "无人值守接管应按宽限超时快速返回，实际耗时 " + elapsedMs + "ms");
    }

    @Test
    void handoffUpgradesToFullWaitWhenInteractiveClientConnectsDuringGraceWindow() {
        AtomicBoolean connected = new AtomicBoolean(false);
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        broker.setInteractiveSessionCheck(session -> connected.get());
        BrowserTool handoffTool = new BrowserTool(backend, "s1::browser::b2", new PathValidator(workspace))
            .withRunContext("parent-s1", "run-1", "b2").withHandoffBroker(broker)
            .withHandoffTimeout(Duration.ofSeconds(3)).withUnattendedHandoffTimeout(Duration.ofMillis(60));

        Thread lateClient = new Thread(() -> {
            try {
                Thread.sleep(25);
                connected.set(true);
                Thread.sleep(90);
                broker.resume("s1::browser::b2", "前端接入后已完成登录");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        lateClient.start();

        String result = handoffTool.execute(Map.of("action", "handoff", "kind", "auth", "reason", "请登录"));
        assertTrue(result.contains("用户已完成浏览器接管"), result);
        assertTrue(result.contains("前端接入后已完成登录"), result);
    }

    @Test
    void enforcesSubagentEvaluateLockPaymentHardBlockHandoffBrokerAndEvidence() {
        List<BrowserEvidenceRecord> captured = new ArrayList<>();
        BrowserHandoffBroker broker = new BrowserHandoffBroker();
        BrowserTool restricted = new BrowserTool(backend, "s1", new PathValidator(workspace))
            .withRunContext("parent-s1", "run-1", "bagent-1").withAllowEvaluate(false).withHandoffBroker(broker)
            .withEvidenceRecorder(captured::add).withHandoffTimeout(Duration.ofSeconds(5));

        assertTrue(restricted.execute(Map.of("action", "evaluate", "expression", "1+1")).contains("不允许执行 evaluate"));

        String blocked = restricted.execute(Map.of("action", "click", "ref", "e1", "external", true, "expected_url",
            "https://checkout.stripe.com/c/pay/cs_test", "purpose", "自动付款"));
        assertTrue(blocked.contains("handoff"), blocked);
        assertTrue(backend.commands.isEmpty(), "支付页自动点击不得发往后端");

        Thread responder = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                if (!broker.pending("parent-s1").isEmpty()) {
                    broker.resume("s1", "用户已完成登录");
                    return;
                }
                try {
                    Thread.sleep(15);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        });
        responder.start();
        String resumed = restricted.execute(Map.of("action", "handoff", "kind", "auth", "reason", "请完成登录"));
        assertTrue(resumed.contains("用户已完成浏览器接管"), resumed);
        assertTrue(resumed.contains("用户已完成登录"), resumed);
        assertTrue(backend.clearedOverlay);
        assertTrue(backend.invalidatedRefs);
        assertTrue(backend.commands.stream().anyMatch(cmd -> "describe".equals(cmd.get("op"))));
        assertTrue(captured.stream().anyMatch(rec -> "payment".equals(rec.gateKind())));
        assertTrue(captured.stream().anyMatch(rec -> "handoff".equals(rec.action()) && "ok".equals(rec.status())));

        BrowserTool full = tool();
        assertEquals("ok", full.execute(Map.of("action", "new_tab", "url", "http://127.0.0.1:5173/next")));
        assertEquals("new_tab", backend.commands.getLast().get("op"));
    }

    @Test
    void forwardsCheckUncheckScrollWaitUrlStateTypeClearAndTracksControlLock() {
        BrowserTool browser = tool();
        assertEquals("ok", browser.execute(Map.of("action", "check", "ref", "e1")));
        assertEquals("ok", browser.execute(Map.of("action", "uncheck", "selector", "#agree")));
        assertEquals("ok", browser.execute(Map.of("action", "scroll", "direction", "down", "amount", 420)));
        assertEquals("ok", browser.execute(Map.of("action", "type", "ref", "e2", "text", "新内容", "clear", true)));
        assertEquals("ok", browser.execute(
            Map.of("action", "wait", "url", "/dashboard", "selector", ".spinner", "state", "hidden", "ms", 1200)));

        assertEquals(Map.of("op", "check", "ref", "e1"), backend.commands.get(0));
        assertEquals(Map.of("op", "uncheck", "selector", "#agree"), backend.commands.get(1));
        assertEquals(Map.of("op", "scroll", "direction", "down", "amount", 420), backend.commands.get(2));
        assertEquals(Map.of("op", "type", "ref", "e2", "text", "新内容", "clear", true), backend.commands.get(3));
        assertEquals(Map.of("op", "wait", "url", "/dashboard", "selector", ".spinner", "state", "hidden", "ms", 1200L),
            backend.commands.get(4));

        assertEquals("ok", backend.execute("s1", Map.of("op", "snapshot"), Duration.ofSeconds(1)).text());
        assertTrue(backend.controlActive);
        assertEquals("输入文本", backend.controlStatus);

        assertTrue(browser.execute(Map.of("action", "scroll", "direction", "diagonal")).startsWith("ERROR:"));
        assertTrue(browser.execute(Map.of("action", "wait", "state", "invalid")).startsWith("ERROR:"));
        assertEquals("ok", browser.execute(
            Map.of("action", "wait", "text", "已加载", "frame", "f1", "state", "attached", "ms", 1500)));
        assertEquals(Map.of("op", "wait", "text", "已加载", "frame", "f1", "state", "attached", "ms", 1500L),
            backend.commands.getLast());
        assertEquals("ok",
            browser.execute(Map.of("action", "wait", "selector", ".loading", "frame", "f1>f2", "state", "detached")));
        assertEquals(Map.of("op", "wait", "selector", ".loading", "frame", "f1>f2", "state", "detached"),
            backend.commands.getLast());
        @SuppressWarnings("unchecked")
        Map<String, Object> waitStateSchema =
            (Map<String, Object>)((Map<String, Object>)browser.parameters().get("properties")).get("state");
        assertEquals(List.of("visible", "hidden", "attached", "detached"), waitStateSchema.get("enum"));

        assertEquals("ok", browser.execute(Map.of("action", "close")));
        assertFalse(backend.controlActive);
    }

    @Test
    void validatesAndForwardsStorageStateMockRouteNetworkBodyAndAriaSnapshot() {
        BrowserTool browser = tool();
        assertEquals("ok", browser.execute(Map.of("action", "storage_state", "mode", "save", "name", "qa_user-1")));
        assertEquals(Map.of("op", "storage_state", "mode", "save", "name", "qa_user-1"), backend.commands.getLast());
        assertTrue(
            browser.execute(Map.of("action", "storage_state", "mode", "save", "name", "../evil")).startsWith("ERROR:"));

        assertEquals("ok", browser.execute(Map.of("action", "mock_route", "mode", "add", "urlPattern", "*/api/user*",
            "method", "GET", "status", 503, "contentType", "application/json", "body", "{\"err\":true}")));
        assertEquals(503, backend.commands.getLast().get("status"));
        assertEquals("*/api/user*", backend.commands.getLast().get("urlPattern"));
        assertTrue(browser.execute(Map.of("action", "mock_route", "mode", "add")).startsWith("ERROR:"));

        assertEquals("ok", browser.execute(Map.of("action", "network", "filter", "/api", "includeBody", true)));
        assertEquals(Boolean.TRUE, backend.commands.getLast().get("includeBody"));

        assertEquals("ok", browser.execute(Map.of("action", "snapshot", "aria", false)));
        assertEquals(Boolean.FALSE, backend.commands.getLast().get("aria"));
    }

    @Test
    void computesNavigationTimeoutForForwardAndDynamicTimeoutForBatch() {
        assertEquals(Duration.ofSeconds(45), BrowserTool.timeout("forward", Map.of()));
        assertEquals(Duration.ofSeconds(30), BrowserTool.timeout("download", Map.of()));
        assertEquals(Duration.ofSeconds(45),
            BrowserTool.timeout("batch", Map.of("steps", List.of(Map.of(), Map.of()))));
        assertEquals(Duration.ofSeconds(115),
            BrowserTool.timeout("batch", Map.of("steps", Collections.nCopies(10, Map.of()))));
        assertEquals(Duration.ofSeconds(300),
            BrowserTool.timeout("batch", Map.of("steps", Collections.nCopies(50, Map.of()))));
    }

    @Test
    void forwardsDragCoordinatesDialogBatchAndProcessRecording() {
        List<BrowserEvidenceRecord> captured = new ArrayList<>();
        backend.recording = true;
        BrowserTool browser = tool().withEvidenceRecorder(captured::add);

        assertEquals("ok", browser.execute(Map.of("action", "click", "x", 180, "y", 240)));
        assertEquals("ok", browser.execute(Map.of("action", "hover", "x", 90, "y", 110)));
        assertEquals("ok",
            browser.execute(Map.of("action", "scroll", "x", 200, "y", 300, "direction", "down", "amount", 160)));
        assertEquals("ok",
            browser.execute(Map.of("action", "drag", "ref", "e1", "targetRef", "e2", "frame", "f1", "dragSteps", 10)));
        assertEquals("ok", browser.execute(Map.of("action", "drag", "x", 40, "y", 50, "targetX", 220, "targetY", 150)));
        assertEquals("ok", browser.execute(Map.of("action", "dialog", "accept", true, "promptText", "确认口令")));
        assertEquals("ok", browser.execute(Map.of("action", "dialog")));

        assertEquals(Map.of("op", "click", "x", 180, "y", 240), backend.commands.get(0));
        assertEquals(Map.of("op", "hover", "x", 90, "y", 110), backend.commands.get(1));
        assertEquals(Map.of("op", "scroll", "direction", "down", "amount", 160, "x", 200, "y", 300),
            backend.commands.get(2));
        assertEquals(Map.of("op", "drag", "ref", "e1", "targetRef", "e2", "frame", "f1", "steps", 10),
            backend.commands.get(3));
        assertEquals(Map.of("op", "drag", "x", 40, "y", 50, "targetX", 220, "targetY", 150), backend.commands.get(4));
        assertEquals(Map.of("op", "dialog", "accept", true, "promptText", "确认口令"), backend.commands.get(5));
        assertEquals(Map.of("op", "dialog"), backend.commands.get(6));

        assertEquals("ok",
            browser.execute(Map.of("action", "batch", "stopOnError", false, "delayMs", 30, "steps",
                List.of(Map.of("action", "fill", "ref", "e3", "text", "batch-val"),
                    Map.of("action", "dblclick", "ref", "e4"), Map.of("action", "wait", "ms", 20)))));
        Map<String, Object> batchCmd = backend.commands.get(7);
        assertEquals("batch", batchCmd.get("op"));
        assertEquals(false, batchCmd.get("stopOnError"));
        assertEquals(30, batchCmd.get("delayMs"));

        assertTrue(browser.execute(Map.of("action", "batch", "steps", List.of())).startsWith("ERROR:"));
        assertTrue(browser
            .execute(Map.of("action", "batch", "steps", List.of(Map.of("action", "evaluate", "expression", "1+1"))))
            .startsWith("ERROR:"));
        assertTrue(browser
            .execute(
                Map.of("action", "batch", "steps", List.of(Map.of("action", "click", "ref", "e1", "external", true))))
            .startsWith("ERROR:"));

        String prevArtifacts = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            assertEquals("ok", browser.execute(Map.of("action", "record", "mode", "start")));
            String stopText = browser.execute(Map.of("action", "record", "mode", "stop"));
            assertTrue(stopText.contains("replay.json") || "ok".equals(stopText), stopText);
            String recPath = String.valueOf(backend.commands.getLast().get("path"));
            assertTrue(recPath.startsWith(artifacts.toString()), recPath);
            assertTrue(recPath.endsWith(".replay.json"), recPath);
            assertTrue(captured.stream()
                .anyMatch(rec -> "record".equals(rec.action()) && recPath.equals(rec.recordingPath())));
        } finally {
            if (prevArtifacts == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", prevArtifacts);
            }
        }
    }

    @Test
    void supportsObserveSemanticTargetingObserveAfterAndReadOnlyExternalScroll() throws IOException {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            BrowserTool tool = tool();
            assertTrue(tool.readOnly(Map.of("action", "observe")));
            assertFalse(tool.localInteraction(Map.of("action", "observe")));

            backend.screenshot = true;
            ToolResult observed =
                tool.executeResult(Map.of("action", "observe", "annotate", true, "viewportOnly", true));
            assertEquals(1, observed.images().size());
            assertEquals("observe", backend.commands.getLast().get("op"));
            assertEquals(true, backend.commands.getLast().get("annotate"));
            assertEquals(true, backend.commands.getLast().get("viewportOnly"));
            assertTrue(String.valueOf(backend.commands.getLast().get("path")).endsWith(".png"));

            backend.screenshot = false;
            assertEquals("ok", tool.execute(
                Map.of("action", "click", "role", "button", "targetText", "提交", "exact", true, "observeAfter", true)));
            Map<String, Object> clickCmd = backend.commands.getLast();
            assertEquals("button", clickCmd.get("role"));
            assertEquals("提交", clickCmd.get("targetText"));
            assertEquals(true, clickCmd.get("exact"));
            assertEquals(true, clickCmd.get("observeAfter"));
            assertTrue(String.valueOf(clickCmd.get("observePath")).endsWith(".png"));

            // 外网只读/视口动作（observe/scroll/hover）不再强求 expected_url
            assertEquals("ok",
                tool.execute(Map.of("action", "scroll", "direction", "down", "external", true, "purpose", "向下浏览页面")));
            backend.screenshot = true;
            assertEquals(1,
                tool.executeResult(Map.of("action", "observe", "external", true, "purpose", "查看页面元素")).images().size());
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void validatesAndForwardsFillFormWithTimeoutExternalScopeAndControlLabel() {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            BrowserTool tool = tool();
            List<Map<String, Object>> fields = List.of(Map.of("ref", "e1", "value", "张三", "frame", "f1"),
                Map.of("selector", "#age", "value", 28), Map.of("label", "同意协议", "value", true, "kind", "Checkbox"),
                Map.of("role", "combobox", "targetText", "城市", "value", "上海", "exact", true),
                Map.of("selector", "#note", "value", ""), Map.of("selector", "#subscribe", "value", false));
            assertEquals("ok", tool.execute(Map.of("action", "fill_form", "fields", fields, "submit", true, "submitRef",
                "e9", "submitSelector", "#submit-btn", "observeAfter", true)));

            Map<String, Object> cmd = backend.commands.getLast();
            assertEquals("fill_form", cmd.get("op"));
            assertEquals(true, cmd.get("submit"));
            assertEquals("e9", cmd.get("submitRef"));
            assertEquals("#submit-btn", cmd.get("submitSelector"));
            assertEquals(true, cmd.get("observeAfter"));
            assertTrue(String.valueOf(cmd.get("observePath")).endsWith(".png"));
            assertEquals("批量填写表单", backend.controlStatus);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> sent = (List<Map<String, Object>>)cmd.get("fields");
            assertEquals(6, sent.size());
            assertEquals(Map.of("ref", "e1", "value", "张三", "frame", "f1"), sent.get(0));
            assertEquals(Map.of("selector", "#age", "value", "28"), sent.get(1));
            assertEquals(Map.of("label", "同意协议", "value", true, "kind", "checkbox"), sent.get(2));
            assertEquals(Map.of("targetText", "城市", "role", "combobox", "value", "上海", "exact", true), sent.get(3));
            assertEquals(Map.of("selector", "#note", "value", ""), sent.get(4));
            assertEquals(Map.of("selector", "#subscribe", "value", false), sent.get(5));

            assertEquals(Duration.ofSeconds(30), BrowserTool.timeout("fill_form", Map.of("fields", List.of(Map.of()))));
            assertEquals(Duration.ofSeconds(45),
                BrowserTool.timeout("fill_form", Map.of("fields", Collections.nCopies(5, Map.of()))));
            assertEquals(Duration.ofSeconds(120),
                BrowserTool.timeout("fill_form", Map.of("fields", Collections.nCopies(20, Map.of()))));
            assertEquals(Duration.ofSeconds(120),
                BrowserTool.timeout("fill_form", Map.of("fields", Collections.nCopies(40, Map.of()))));

            int countBeforeErrors = backend.commands.size();
            assertTrue(tool.execute(Map.of("action", "fill_form")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "fill_form", "fields", List.of())).startsWith("ERROR:"));
            assertTrue(tool
                .execute(
                    Map.of("action", "fill_form", "fields", Collections.nCopies(41, Map.of("ref", "e1", "value", "x"))))
                .startsWith("ERROR:"));
            assertTrue(
                tool.execute(Map.of("action", "fill_form", "fields", List.of("not-an-object"))).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("value", "缺定位"))))
                .startsWith("ERROR:"));
            assertTrue(
                tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "   ", "value", "x"))))
                    .startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "e1"))))
                .startsWith("ERROR:"));
            assertTrue(tool
                .execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "e1", "value", List.of("a")))))
                .startsWith("ERROR:"));
            assertTrue(
                tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "e1", "value", Double.NaN))))
                    .startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "e1", "value", "x")),
                "external", true, "purpose", "提交公开表单")).contains("外网交互需要 expected_url"));
            assertEquals(countBeforeErrors, backend.commands.size());

            assertEquals("ok",
                tool.execute(Map.of("action", "fill_form", "fields", List.of(Map.of("ref", "e1", "value", "x")),
                    "external", true, "purpose", "提交公开表单", "expected_url", "https://example.com/form")));
            assertEquals(true, backend.commands.getLast().get("approvedExternal"));
            assertEquals("https://example.com/form", backend.commands.getLast().get("expected_url"));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void validatesAndForwardsEmulateOptionsAndRejectsInvalidOrEmptyArgs() {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            BrowserTool tool = tool();
            assertEquals("ok", tool.execute(Map.of("action", "emulate", "colorScheme", "DARK", "reducedMotion",
                "reduce", "offline", true, "device", "Mobile", "observeAfter", true)));
            Map<String, Object> cmd = backend.commands.getLast();
            assertEquals("emulate", cmd.get("op"));
            assertEquals("dark", cmd.get("colorScheme"));
            assertEquals("reduce", cmd.get("reducedMotion"));
            assertEquals(true, cmd.get("offline"));
            assertEquals("mobile", cmd.get("device"));
            assertEquals(true, cmd.get("observeAfter"));
            assertTrue(String.valueOf(cmd.get("observePath")).endsWith(".png"));
            assertEquals("模拟设备/主题", backend.controlStatus);

            // offline=false 必须保留转发，以便恢复联机
            assertEquals("ok", tool.execute(Map.of("action", "emulate", "offline", false)));
            assertEquals(Map.of("op", "emulate", "offline", false), backend.commands.getLast());

            assertEquals("ok", tool.execute(Map.of("action", "emulate", "colorScheme", "no-preference", "reducedMotion",
                "no-preference", "device", "tablet")));
            assertEquals(Map.of("op", "emulate", "colorScheme", "no-preference", "reducedMotion", "no-preference",
                "device", "tablet"), backend.commands.getLast());

            int countBeforeErrors = backend.commands.size();
            assertTrue(tool.execute(Map.of("action", "emulate")).contains("至少需要提供"));
            assertTrue(tool.execute(Map.of("action", "emulate", "observeAfter", true)).contains("至少需要提供"));
            assertTrue(tool.execute(Map.of("action", "emulate", "colorScheme", "sepia")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "emulate", "colorScheme", "")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "emulate", "reducedMotion", "fast")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "emulate", "offline", "true")).startsWith("ERROR:"));
            assertTrue(tool.execute(Map.of("action", "emulate", "device", "watch")).startsWith("ERROR:"));
            assertEquals(countBeforeErrors, backend.commands.size());
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void validatesAndForwardsWaitLoadStateResponseUrlDiffSnapshotsAndSchema() {
        String previous = System.getProperty("pilot.artifacts.dir");
        System.setProperty("pilot.artifacts.dir", artifacts.toString());
        try {
            BrowserTool tool = tool();
            for (String state : List.of("domcontentloaded", "load", "networkidle", "NETWORKIDLE")) {
                assertEquals("ok", tool.execute(Map.of("action", "wait", "loadState", state)));
                assertEquals(state.toLowerCase(Locale.ROOT), backend.commands.getLast().get("loadState"));
            }
            assertEquals("ok",
                tool.execute(Map.of("action", "wait", "responseUrl", " /api/orders ", "loadState", "networkidle")));
            assertEquals(Map.of("op", "wait", "responseUrl", "/api/orders", "loadState", "networkidle"),
                backend.commands.getLast());

            assertEquals("ok", tool.execute(Map.of("action", "batch", "steps",
                List.of(Map.of("action", "wait", "loadState", "networkidle", "responseUrl", "/api/ready")))));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> steps = (List<Map<String, Object>>)backend.commands.getLast().get("steps");
            assertEquals(Map.of("op", "wait", "responseUrl", "/api/ready", "loadState", "networkidle"),
                steps.getFirst());

            int countBeforeErrors = backend.commands.size();
            for (Object badState : List.of("complete", "", 123)) {
                assertTrue(tool.execute(Map.of("action", "wait", "loadState", badState)).startsWith("ERROR:"));
            }
            for (Object badResponseUrl : List.of("", "   ", 123)) {
                assertTrue(tool.execute(Map.of("action", "wait", "responseUrl", badResponseUrl)).startsWith("ERROR:"));
            }
            assertTrue(
                tool.execute(Map.of("action", "batch", "steps", List.of(Map.of("action", "wait", "loadState", "bad"))))
                    .startsWith("ERROR:"));
            assertEquals(countBeforeErrors, backend.commands.size());

            assertEquals("ok", tool.execute(Map.of("action", "snapshot", "diff", true)));
            assertEquals(Map.of("op", "snapshot", "diff", true), backend.commands.getLast());
            assertEquals("ok", tool.execute(Map.of("action", "snapshot", "diff", false)));
            assertFalse(backend.commands.getLast().containsKey("diff"));

            backend.screenshot = true;
            assertEquals(1, tool.executeResult(Map.of("action", "observe", "diff", true)).images().size());
            assertEquals(true, backend.commands.getLast().get("diff"));
            assertEquals(1, tool.executeResult(Map.of("action", "observe", "diff", false)).images().size());
            assertFalse(backend.commands.getLast().containsKey("diff"));
            backend.screenshot = false;
            assertTrue(tool.execute(Map.of("action", "observe")).startsWith("ERROR: 未取得截图"));

            @SuppressWarnings("unchecked")
            Map<String, Object> properties = (Map<String, Object>)tool.parameters().get("properties");
            for (String key : List.of("diff", "loadState", "responseUrl", "fields", "submitRef", "submitSelector",
                "colorScheme", "reducedMotion", "offline", "device")) {
                assertTrue(properties.containsKey(key), "schema 缺少参数: " + key);
            }
            @SuppressWarnings("unchecked")
            List<String> actionEnum = (List<String>)((Map<String, Object>)properties.get("action")).get("enum");
            assertTrue(actionEnum.contains("fill_form"));
            assertTrue(actionEnum.contains("emulate"));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.artifacts.dir");
            } else {
                System.setProperty("pilot.artifacts.dir", previous);
            }
        }
    }

    @Test
    void triggersAntiSpinHintAndCircuitBreakerOnConsecutiveErrorsAndStagnantPage() {
        BrowserTool browser = tool();
        backend.failure = "element not interactable";
        assertFalse(browser.execute(Map.of("action", "click", "ref", "e1")).contains("浏览器防空转"));
        assertFalse(browser.execute(Map.of("action", "click", "ref", "e1")).contains("浏览器防空转"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e1")).contains("[浏览器防空转提示]"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e1")).contains("[浏览器防空转提示]"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e1")).contains("[浏览器防空转熔断]"));

        // 成功后清零连续错误计数，并在真实页面连续无进展时触发停滞提示与熔断
        backend.failure = null;
        backend.replyUrl = "https://doubao.example/chat";
        assertFalse(browser.execute(Map.of("action", "observe")).contains("浏览器防空转"));
        assertFalse(browser.execute(Map.of("action", "click", "ref", "e2")).contains("浏览器防空转"));
        assertFalse(browser.execute(Map.of("action", "observe")).contains("浏览器防空转"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e3")).contains("[浏览器防空转提示]"));
        assertTrue(browser.execute(Map.of("action", "observe")).contains("[浏览器防空转提示]"));
        assertTrue(browser.execute(Map.of("action", "click", "ref", "e4")).contains("[浏览器防空转熔断]"));

        // 页面导航变化或 handoff 后重置空转计数
        backend.replyUrl = "https://doubao.example/answer";
        assertFalse(browser.execute(Map.of("action", "observe")).contains("浏览器防空转"));
    }

    @Test
    void autonomousLocalFenceAllowsLoopbackEvaluateScriptAndSafeWorkspaceUpload() throws IOException {
        Files.createDirectories(workspace.resolve("fixtures"));
        Files.writeString(workspace.resolve("fixtures/sample.png"), "png-bytes");

        var fenceEnabled = new AtomicBoolean(false);
        BrowserTool browser = tool().withAutonomousLocalFence(fenceEnabled::get);
        backend.currentUrl = "http://127.0.0.1:3000/dashboard";

        Map<String, Object> evalArgs = Map.of("action", "evaluate", "expression", "document.title");
        Map<String, Object> scriptArgs = Map.of("action", "script", "script", "return await page.evaluate(() => 1)");
        Map<String, Object> uploadSafe =
            Map.of("action", "upload", "ref", "e1", "files", List.of("fixtures/sample.png"));

        // 默认关闭自治围栏：保持完全向后兼容，均要求确认
        assertTrue(browser.confirm(evalArgs));
        assertFalse(browser.localInteraction(evalArgs));
        assertTrue(browser.confirm(scriptArgs));
        assertTrue(browser.confirm(uploadSafe));

        // 开启本地自治围栏：严格本机回环页的 evaluate / script / 工作区内非敏感 upload 免审批弹窗
        fenceEnabled.set(true);
        PolicyPermissionGate autoEdit = new PolicyPermissionGate(PermissionMode.AUTO_EDIT);
        PolicyPermissionGate readOnly = new PolicyPermissionGate(PermissionMode.READ_ONLY);
        PolicyPermissionGate ask = new PolicyPermissionGate(PermissionMode.ASK);
        for (String loopback : List.of("http://127.0.0.1:3000/dashboard", "http://localhost:5173/app",
            "http://[::1]:8080/preview")) {
            backend.currentUrl = loopback;
            assertFalse(browser.confirm(evalArgs), loopback);
            assertTrue(browser.localInteraction(evalArgs), loopback);
            assertEquals(PermissionDecision.ALLOW,
                autoEdit.check(new ToolCall("c1", "browser", evalArgs), browser).decision(), loopback);
            assertEquals(PermissionDecision.DENY,
                readOnly.check(new ToolCall("c1", "browser", evalArgs), browser).decision(), loopback);
            assertEquals(PermissionDecision.ASK, ask.check(new ToolCall("c1", "browser", evalArgs), browser).decision(),
                loopback);
            assertFalse(browser.confirm(scriptArgs), loopback);
            assertFalse(browser.confirm(uploadSafe), loopback);
            assertEquals(PermissionDecision.ALLOW,
                autoEdit.check(new ToolCall("c2", "browser", uploadSafe), browser).decision(), loopback);
        }
    }

    @Test
    void autonomousLocalFenceStillEnforcesExternalAuthPaymentSensitiveUploadAndProfileClear() throws IOException {
        Files.createDirectories(workspace.resolve("fixtures"));
        Files.writeString(workspace.resolve("fixtures/sample.png"), "png-bytes");
        Files.writeString(workspace.resolve(".env"), "SECRET=1");
        Files.createDirectories(workspace.resolve(".ssh"));
        Files.writeString(workspace.resolve(".ssh/config"), "Host *");

        BrowserTool browser = tool().withAutonomousLocalFence(() -> true);
        Map<String, Object> evalArgs = Map.of("action", "evaluate", "expression", "document.title");
        Map<String, Object> scriptArgs = Map.of("action", "script", "script", "return await page.evaluate(() => 1)");
        Map<String, Object> uploadSafe =
            Map.of("action", "upload", "ref", "e1", "files", List.of("fixtures/sample.png"));

        // 未知页面、外网页面、登录页与支付页（哪怕在 localhost 上）均绝不豁免
        for (String restricted : List.of("", "https://example.com/app", "http://127.0.0.1:3000/login",
            "http://127.0.0.1:3000/checkout")) {
            backend.currentUrl = restricted.isEmpty() ? null : restricted;
            assertTrue(browser.confirm(evalArgs), restricted);
            assertTrue(browser.confirm(scriptArgs), restricted);
            assertTrue(browser.confirm(uploadSafe), restricted);
        }
        backend.currentUrl = "https://example.com/app";
        assertFalse(browser.localInteraction(Map.of("action", "click", "ref", "e1")));
        backend.currentUrl = "http://127.0.0.1:3000/checkout";
        assertTrue(browser.execute(evalArgs).contains("handoff"));

        // 防止通过伪造 url=http://127.0.0.1 参数绕过当前外网/登录/未知活跃页面的审批围栏
        Map<String, Object> spoofedEval =
            Map.of("action", "evaluate", "expression", "document.cookie", "url", "http://127.0.0.1:3000/fake");
        backend.currentUrl = "https://example.com/bank";
        assertTrue(browser.confirm(spoofedEval));
        backend.currentUrl = "http://127.0.0.1:3000/login";
        assertTrue(browser.confirm(spoofedEval));
        backend.currentUrl = null;
        assertTrue(browser.confirm(spoofedEval));

        // 敏感文件上传与工作区外文件上传绝不豁免
        backend.currentUrl = "http://127.0.0.1:3000/dashboard";
        for (String sensitive : List.of(".env", ".ssh/config", "/etc/passwd", "../outside.png", "secrets.json")) {
            assertTrue(browser.confirm(Map.of("action", "upload", "ref", "e1", "files", List.of(sensitive))),
                "敏感或越界上传不得免审批: " + sensitive);
        }

        // 整档清缓存与任何脚本内 CDP 调用（含动态拼接绕过）及禁 evaluate 时均强制确认
        assertTrue(browser
            .confirm(Map.of("action", "cdp", "method", "Network.clearBrowserCookies", "allowProfileClear", true)));
        assertTrue(browser.confirm(Map.of("action", "cdp", "method", "DOM.getDocument")));
        assertTrue(browser.confirm(Map.of("action", "script", "script", "await page.cdp('DOM.getDocument')")));
        assertTrue(browser
            .confirm(Map.of("action", "script", "script", "await page.cdp('Network.' + 'clearBrowserCookies')")));
        assertTrue(browser.confirm(Map.of("action", "script", "script", "return 1", "allowProfileClear", true)));
        BrowserTool noEval = tool().withAllowEvaluate(false).withAutonomousLocalFence(() -> true);
        assertTrue(noEval.confirm(evalArgs));
        assertTrue(noEval.confirm(scriptArgs));
    }

    @Test
    void extractsAndEmitsStructuredBrowserRuntimeHealth() {
        List<BrowserTool.BrowserRuntimeHealth> emitted = new ArrayList<>();
        List<BrowserEvidenceRecord> records = new ArrayList<>();
        BrowserTool browser = tool().withRuntimeHealthListener(emitted::add).withEvidenceRecorder(records::add);

        backend.replyMetadata = Map.of("url", "http://127.0.0.1:3000/app", "title", "App", "layoutPass", true,
            "layoutSummary", "1440x840 通过", "consoleErrors", 0, "pageErrors", 0, "failedRequests", 0);
        assertEquals("ok", browser.execute(Map.of("action", "inspect", "layout", true)));
        BrowserTool.BrowserRuntimeHealth okHealth = browser.lastRuntimeHealth().orElseThrow();
        assertTrue(okHealth.inspected());
        assertEquals(Boolean.TRUE, okHealth.layoutPass());
        assertTrue(okHealth.healthy());
        assertEquals(List.of(okHealth), emitted);
        assertEquals(Boolean.TRUE, records.getLast().layoutPass());
        assertTrue(records.getLast().inspected());
        assertTrue(records.getLast().runtimeHealth().healthy());

        backend.replyMetadata = Map.of("url", "http://127.0.0.1:3000/broken", "layoutPass", false, "layoutSummary",
            "检测到 2 项布局问题", "counts", Map.of("consoleErrors", 2, "pageErrors", 1, "failedRequests", 3));
        assertEquals("ok", browser.execute(Map.of("action", "inspect", "layout", true)));
        BrowserTool.BrowserRuntimeHealth badHealth = browser.lastRuntimeHealth().orElseThrow();
        assertTrue(badHealth.inspected());
        assertEquals(Boolean.FALSE, badHealth.layoutPass());
        assertEquals(2, badHealth.consoleErrors());
        assertEquals(1, badHealth.pageErrors());
        assertEquals(3, badHealth.failedRequests());
        assertTrue(badHealth.hasRuntimeErrors());
        assertTrue(badHealth.layoutFailed());
        assertFalse(badHealth.healthy());
        assertEquals(1, records.getLast().pageErrors());

        BrowserTool resilient = tool().withRuntimeHealthListener(h -> {
            throw new IllegalStateException("boom");
        });
        backend.replyMetadata = Map.of("url", "http://127.0.0.1:3000/ok", "consoleErrors", 0, "failedRequests", 0);
        assertEquals("ok", resilient.execute(Map.of("action", "snapshot")));
        assertTrue(resilient.lastRuntimeHealth().isPresent());
    }

    @Test
    void deserializesLegacyBrowserEvidenceRecordJsonWithoutHealthFields() throws Exception {
        String legacyJson = """
            {
              "id": "ev_legacy1",
              "sessionId": "s1",
              "browserSessionId": "s1",
              "runId": "r1",
              "agentId": "",
              "timestamp": "2026-01-01T00:00:00Z",
              "action": "observe",
              "status": "ok",
              "url": "http://127.0.0.1:3000/",
              "title": "Home",
              "summary": "ok",
              "screenshotPath": "",
              "downloadPath": "",
              "downloadName": "",
              "downloadMime": "",
              "downloadBytes": 0,
              "blockedOrigins": [],
              "consoleErrors": 1,
              "failedRequests": 2,
              "gateKind": "",
              "recordingPath": "",
              "tabId": "t1"
            }
            """;
        BrowserEvidenceRecord legacy = new ObjectMapper().readValue(legacyJson, BrowserEvidenceRecord.class);
        assertEquals(1, legacy.consoleErrors());
        assertEquals(2, legacy.failedRequests());
        assertEquals(0, legacy.pageErrors());
        assertEquals(null, legacy.layoutPass());
        assertFalse(legacy.inspected());
        assertFalse(legacy.runtimeHealth().healthy());
    }

    private static final class FakeBackend implements BrowserBackend {
        private Availability availability = Availability.ready();
        private final List<Map<String, Object>> commands = new ArrayList<>();
        private final List<String> sessions = new ArrayList<>();
        private String failure;
        private String replyUrl;
        private Map<String, Object> replyMetadata;
        private boolean screenshot;
        private boolean screenshotAsJpeg;
        private boolean corruptScreenshot;
        private boolean recording;
        private boolean paused;
        private boolean clearedOverlay;
        private boolean invalidatedRefs;
        private boolean controlActive;
        private boolean lastResume;
        private String controlStatus = "";
        private String currentUrl;

        @Override
        public String currentUrl(String sessionId) {
            return currentUrl;
        }

        @Override
        public Availability availability() {
            return availability;
        }

        @Override
        public boolean interactionsPaused(String sessionId) {
            return paused;
        }

        @Override
        public void clearOverlay(String sessionId) {
            clearedOverlay = true;
            controlActive = false;
            controlStatus = "";
        }

        @Override
        public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
            controlActive = active;
            lastResume = resume;
            controlStatus = status == null ? "" : status;
        }

        @Override
        public boolean agentControlled(String sessionId) {
            return controlActive;
        }

        @Override
        public void invalidateRefs(String sessionId) {
            invalidatedRefs = true;
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            if (failure != null) {
                throw new BrowserException(failure);
            }
            commands.add(new java.util.LinkedHashMap<>(command));
            sessions.add(sessionId);
            if (screenshot) {
                try {
                    Path path = Path.of(String.valueOf(command.get("path")));
                    Files.createDirectories(path.getParent());
                    if (corruptScreenshot) {
                        Files.write(path, new byte[] {1, 2, 3});
                    } else if (screenshotAsJpeg) {
                        path = path.resolveSibling(path.getFileName().toString().replace(".png", ".jpg"));
                        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "jpg", path.toFile());
                    } else {
                        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", path.toFile());
                    }
                    return new Reply("已截图", path.toString());
                } catch (IOException e) {
                    throw new BrowserException(e.getMessage());
                }
            }
            if (recording && "record".equals(command.get("op")) && "stop".equals(command.get("mode"))) {
                try {
                    Path path = Path.of(String.valueOf(command.get("path")));
                    Files.createDirectories(path.getParent());
                    Files.writeString(path, "{\"version\":1,\"frames\":[],\"actions\":[]}");
                    return new Reply("ok", null, Map.of("recording", Map.of("path", path.toString())));
                } catch (IOException e) {
                    throw new BrowserException(e.getMessage());
                }
            }
            if (replyMetadata != null) {
                return new Reply("ok", null, replyMetadata);
            }
            return replyUrl == null ? new Reply("ok", null)
                : new Reply("ok", null, Map.of("url", replyUrl, "title", "Page"));
        }

        @Override
        public void closeSession(String sessionId) {
        }
    }
}
