package com.pilot.server.browser;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 浏览器镜像面板 HTTP 入口：提供瞬态 SSE 帧流、导航与鼠标键盘交互、标签页管理、泳道切换和证据读取接口。
 * 镜像帧不落库、无游标，断线重连由 {@link BrowserControlService} 补发缓存帧。
 */
@RestController
@RequestMapping("/api/sessions")
public class BrowserControlController {

    private final SessionService sessions; // 会话存在性校验服务
    private final BrowserControlService browser; // 浏览器镜像与上行控制服务

    public BrowserControlController(SessionService sessions, BrowserControlService browser) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.browser = Checks.isNotNull(browser, "BrowserControlService 不能为空");
    }

    /** 镜像面板状态；前端据此决定 tab 显隐与是否连流 */
    @GetMapping("/{id}/browser/status")
    public Map<String, Object> status(@PathVariable String id) {
        requireSession(id);
        return browser.status(id);
    }

    /** 实时镜像帧流（只下行）；连接建立即补发最新一帧 */
    @GetMapping(value = "/{id}/browser/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stream(@PathVariable String id) {
        requireSession(id);
        return BrowserControlHelper.openMirrorStream(browser, id, true);
    }

    /** 仅订阅导航、运行状态与关闭事件，不生产或传输截图 */
    @GetMapping(value = "/{id}/browser/state-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stateStream(@PathVariable String id) {
        requireSession(id);
        return BrowserControlHelper.openMirrorStream(browser, id, false);
    }

    /** 把该会话的浏览器窗口置前；用户不点不抢焦点 */
    @PostMapping("/{id}/browser/focus")
    public ResponseEntity<Void> focus(@PathVariable String id) {
        requireSession(id);
        if (browser.mirrorEnabled()) {
            browser.focus(id);
        }
        return ResponseEntity.noContent().build();
    }

    /** 用户接管：把页面留给用户，智能体的交互/导航动作被温和拦截（观察类放行） */
    @PostMapping("/{id}/browser/pause")
    public ResponseEntity<Void> pause(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        browser.setPaused(id, true);
        return ResponseEntity.noContent().build();
    }

    /** 直接嵌页面时关掉截图流；页面禁止被嵌入时再打开 */
    @PostMapping("/{id}/browser/capture")
    public ResponseEntity<Void> capture(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        boolean on = body != null && Boolean.TRUE.equals(body.get("capture"));
        browser.setCapture(id, on);
        return ResponseEntity.noContent().build();
    }

    /** 恢复智能体的页面操作 */
    @PostMapping("/{id}/browser/resume")
    public ResponseEntity<Void> resume(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        browser.setPaused(id, false);
        return ResponseEntity.noContent().build();
    }

    /** 立即终止智能体对页面的自动控制，清除蓝色控制框并暂停后续自动动作 */
    @PostMapping("/{id}/browser/stop-control")
    public Map<String, Object> stopControl(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.stopControl(id, BrowserControlHelper.browserSessionId(body));
    }

    /** 完成接管并唤醒等待中的浏览器或子代理操作 */
    @PostMapping("/{id}/browser/handoff/resume")
    public Map<String, Object> resumeHandoff(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String target = BrowserControlHelper.browserSessionId(body);
        String note = body == null ? "" : BrowserControlHelper.text(body.get("note"), 500);
        return browser.resumeHandoff(id, target, note);
    }

    /** 取消正在等待的接管请求 */
    @PostMapping("/{id}/browser/handoff/cancel")
    public Map<String, Object> cancelHandoff(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String target = BrowserControlHelper.browserSessionId(body);
        String reason = body == null ? "" : BrowserControlHelper.text(body.get("reason"), 500);
        return browser.cancelHandoff(id, target, reason);
    }

    /** 切换镜像控制面板聚焦的浏览器泳道（主会话或某个子代理） */
    @PostMapping("/{id}/browser/lane")
    public Map<String, Object> selectLane(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.selectLane(id, BrowserControlHelper.browserSessionId(body));
    }

    /** 独立停止指定浏览器子代理泳道，不影响用户前台标签与其他并行通道 */
    @PostMapping("/{id}/browser/lanes/{lane}/stop")
    public Map<String, Object> stopLane(@PathVariable String id, @PathVariable String lane) {
        requireSession(id);
        return browser.stopLane(id, lane);
    }

    /** 查询本会话的浏览器宿主机证据清单 */
    @GetMapping("/{id}/browser/evidence")
    public Map<String, Object> evidence(@PathVariable String id, @RequestParam(required = false) String runId,
        @RequestParam(defaultValue = "80") int limit) {
        requireSession(id);
        return browser.evidence(id, runId, Math.max(1, Math.min(limit, 200)));
    }

    /** 按证据编号读取受控目录下的真实截图文件 */
    @GetMapping("/{id}/browser/evidence/{evidenceId}/image")
    public ResponseEntity<FileSystemResource> evidenceImage(@PathVariable String id, @PathVariable String evidenceId) {
        requireSession(id);
        Optional<Path> resolved = browser.resolveEvidenceImage(id, evidenceId);
        if (resolved.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Path file = resolved.get();
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        MediaType type = name.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG;
        return ResponseEntity.ok().contentType(type).header("Cache-Control", "private, max-age=60")
            .body(new FileSystemResource(file));
    }

    /** 按证据编号读取受控目录下的可回放过程录像 JSON */
    @GetMapping("/{id}/browser/evidence/{evidenceId}/recording")
    public ResponseEntity<FileSystemResource> evidenceRecording(@PathVariable String id,
        @PathVariable String evidenceId) {
        requireSession(id);
        Optional<Path> resolved = browser.resolveEvidenceRecording(id, evidenceId);
        if (resolved.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "private, max-age=60").body(new FileSystemResource(resolved.get()));
    }

    /** 地址栏：用户直接输入地址打开页面（简写 localhost:5173 会自动补 http://） */
    @PostMapping("/{id}/browser/navigate")
    public Map<String, Object> navigate(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String raw = body == null ? null : String.valueOf(body.getOrDefault("url", "")).strip();
        if (raw == null || raw.isEmpty()) {
            return Map.of("ok", false, "error", "请先输入要打开的地址");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "navigate",
            Map.of("url", BrowserControlHelper.withScheme(raw)));
    }

    @PostMapping("/{id}/browser/back")
    public Map<String, Object> back(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "back", Map.of());
    }

    @PostMapping("/{id}/browser/forward")
    public Map<String, Object> forward(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "forward", Map.of());
    }

    @PostMapping("/{id}/browser/reload")
    public Map<String, Object> reload(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "reload", Map.of());
    }

    /** 面板鼠标动作（click / wheel / drag 等），服务端对坐标与滚动量做安全裁剪 */
    @PostMapping("/{id}/browser/pointer")
    public Map<String, Object> pointer(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        if (body == null) {
            return Map.of("ok", false, "error", "缺少指针参数");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "mouse",
            BrowserControlHelper.buildPointerArgs(body));
    }

    /** 面板里的「选择元素」：把点到的东西描述成一段可粘贴的引用 */
    @PostMapping("/{id}/browser/pick")
    public Map<String, Object> pick(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        if (body == null) {
            return Map.of("ok", false, "error", "缺少点击坐标");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "pick",
            BrowserControlHelper.buildPickArgs(body));
    }

    /** 面板尺寸变化：把页面视口设成面板大小，保证画面铺满且点击坐标 1:1 */
    @PostMapping("/{id}/browser/resize")
    public Map<String, Object> resize(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        if (body == null) {
            return Map.of("ok", false, "error", "缺少尺寸");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "resize",
            BrowserControlHelper.buildResizeArgs(body));
    }

    /** 面板里的「停止加载」：中断当前导航，页面停在当前状态 */
    @PostMapping("/{id}/browser/stop")
    public Map<String, Object> stop(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "stop", Map.of());
    }

    /** 面板里的「控制台 / 网络」：读页面 console 或 network 记录（支持过滤与清空） */
    @PostMapping("/{id}/browser/logs")
    public Map<String, Object> logs(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String op = body != null && Boolean.TRUE.equals(body.get("network")) ? "network" : "console";
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), op,
            BrowserControlHelper.buildLogsArgs(body));
    }

    /** 查询当前浏览器会话打开的标签页列表 */
    @GetMapping("/{id}/browser/tabs")
    public Map<String, Object> tabs(@PathVariable String id, @RequestParam(required = false) String browserSessionId) {
        requireSession(id);
        String target = browserSessionId == null ? "" : browserSessionId.strip();
        return browser.userAction(id, target, "tabs", Map.of());
    }

    /** 在当前浏览器会话中新建标签页；传入 url 时自动补齐协议并打开，支持后台打开与所有权透传 */
    @PostMapping("/{id}/browser/tabs/new")
    public Map<String, Object> newTab(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        Map<String, Object> args = new LinkedHashMap<>();
        String rawUrl = body == null || body.get("url") == null ? "" : String.valueOf(body.get("url")).strip();
        if (!rawUrl.isEmpty()) {
            args.put("url", BrowserControlHelper.withScheme(rawUrl));
        }
        String ownershipError = BrowserCommand.applyOwnership(body, args);
        if (ownershipError != null) {
            return Map.of("ok", false, "error", ownershipError);
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "new_tab", args);
    }

    /** 独立停止指定标签页上的智能体操作，不影响用户前台与其他并行标签 */
    @PostMapping("/{id}/browser/tabs/{tabId}/stop")
    public Map<String, Object> stopTab(@PathVariable String id, @PathVariable String tabId,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        return browser.stopTab(id, tabId, BrowserControlHelper.browserSessionId(body));
    }

    /** 切换到指定标签页 */
    @PostMapping("/{id}/browser/tabs/switch")
    public Map<String, Object> switchTab(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String tabId = BrowserControlHelper.tabId(body);
        if (tabId.isEmpty()) {
            return Map.of("ok", false, "error", "请先指定要切换的标签页 tabId");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "switch_tab",
            Map.of("tabId", tabId));
    }

    /** 关闭指定标签页 */
    @PostMapping("/{id}/browser/tabs/close")
    public Map<String, Object> closeTab(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        String tabId = BrowserControlHelper.tabId(body);
        if (tabId.isEmpty()) {
            return Map.of("ok", false, "error", "请先指定要关闭的标签页 tabId");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "close_tab",
            Map.of("tabId", tabId));
    }

    /** 模拟媒体偏好、离线网络或设备预设（校验参数合法性后转发给 sidecar emulate） */
    @PostMapping("/{id}/browser/emulate")
    public Map<String, Object> emulate(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        Map<String, Object> args = new LinkedHashMap<>();
        String error = BrowserControlHelper.fillEmulateArgs(body, args);
        if (error != null) {
            return Map.of("ok", false, "error", error);
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "emulate", args);
    }

    /** 面板里的键盘动作：key 单键（Enter / Backspace / ArrowDown…）或 text 整段文本 */
    @PostMapping("/{id}/browser/keys")
    public Map<String, Object> keys(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        requireSession(id);
        if (body == null) {
            return Map.of("ok", false, "error", "缺少键盘参数");
        }
        Map<String, Object> args = BrowserControlHelper.buildKeysArgs(body);
        if (args.isEmpty()) {
            return Map.of("ok", false, "error", "缺少按键内容");
        }
        return browser.userAction(id, BrowserControlHelper.browserSessionId(body), "keys", args);
    }

    static String normalizePointerAction(Object value) {
        return BrowserControlHelper.normalizePointerAction(value);
    }

    static String normalizePointerButton(String action, Object rawButton) {
        return BrowserControlHelper.normalizePointerButton(action, rawButton);
    }

    static String withScheme(String raw) {
        return BrowserControlHelper.withScheme(raw);
    }

    private void requireSession(String id) {
        SessionLookup.require(sessions, id);
    }
}
