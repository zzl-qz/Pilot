package com.pilot.server.desktop;

import java.time.Duration;
import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserRuntime;

/**
 * 网页端浏览器窗口控制接口：由工作台按钮触发拉起内置 Chromium 窗口（原生桌面壳不经由该接口）。
 */
@RestController
@RequestMapping("/api/desktop")
public class DesktopWindowController {

    private static final Duration OPEN_WINDOW_TIMEOUT = Duration.ofSeconds(60); // 首次拉起可能含浏览器安装，预留较宽超时

    private final BrowserRuntime browser; // 浏览器运行时门面

    public DesktopWindowController(BrowserRuntime browser) {
        this.browser = Checks.isNotNull(browser, "BrowserRuntime 不能为空");
    }

    /** 拉起内置 Chromium 窗口并返回执行结果。 */
    @PostMapping("/browser-window")
    public Map<String, Object> browserWindow() {
        try {
            var reply = browser.execute("user-window", Map.of("op", "open_window"), OPEN_WINDOW_TIMEOUT);
            String text = reply.text() == null ? "已打开浏览器窗口。" : reply.text();
            return Map.of("ok", true, "message", text);
        } catch (RuntimeException e) {
            return Map.of("ok", false, "message", e.getMessage() == null ? "没能打开浏览器窗口" : e.getMessage());
        }
    }
}
