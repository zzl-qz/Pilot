package com.pilot.server.browser;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;

import lombok.RequiredArgsConstructor;

/**
 * 浏览器运行时设置与本机 Chrome CDP 探测接口。
 *
 * <p>支持在内置 Chromium 与本机外部 Chrome 调试端口之间热切换并持久化，无需重启服务。
 */
@RestController
@RequestMapping("/api/settings/browser")
@RequiredArgsConstructor
public class BrowserSettingsController {
    private final BrowserSettings settings;
    private final BrowserRuntime runtime;

    /** 查询当前生效的浏览器接管配置与运行时可用状态。 */
    @GetMapping
    public BrowserSettingsResponse get() {
        return current();
    }

    /** 保存外部 Chrome CDP 端点并立即触发运行时热切换；留空切回内置 Chromium。 */
    @PutMapping
    public BrowserSettingsResponse update(@RequestBody(required = false) UpdateBrowserSettingsRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        String normalized;
        try {
            normalized = settings.updateCdpEndpoint(request.cdpEndpoint());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        runtime.updateCdpEndpoint(normalized);
        return current();
    }

    /** 只读探测本机 Chrome/Edge CDP 调试端口，不落盘、不修改当前运行时配置。 */
    @PostMapping("/probe-cdp")
    public ProbeCdpResponse probeCdp(@RequestBody(required = false) ProbeCdpRequest request) {
        String raw = request == null ? "" : request.cdpEndpoint();
        BrowserRuntime.CdpProbeResult result = runtime.probeCdpEndpoint(raw);
        return new ProbeCdpResponse(result.ok(), result.endpoint(), result.browser(), result.protocolVersion(),
            result.error());
    }

    private BrowserSettingsResponse current() {
        String endpoint = settings.cdpEndpoint();
        String activeEndpoint = endpoint == null ? "" : endpoint;
        String activeMode = activeEndpoint.isEmpty() ? "builtin" : "cdp";
        Availability availability = runtime.availability();
        boolean available = availability != null && availability.available();
        String reason = availability == null ? "" : availability.reason();
        return new BrowserSettingsResponse(activeEndpoint, activeMode, available, reason, runtime.headless());
    }

    /** 浏览器运行时设置与状态快照。 */
    public record BrowserSettingsResponse(String cdpEndpoint, String activeMode, boolean available, String reason,
        boolean headless) {
    }

    /** 更新外部 CDP 端点请求体；字段留空或缺失视为切回内置浏览器。 */
    public record UpdateBrowserSettingsRequest(String cdpEndpoint) {
    }

    /** 本机 CDP 端口连通性探测请求体。 */
    public record ProbeCdpRequest(String cdpEndpoint) {
    }

    /** 本机 CDP 端口连通性探测响应体。 */
    public record ProbeCdpResponse(boolean ok, String endpoint, String browser, String protocolVersion, String error) {
    }
}
