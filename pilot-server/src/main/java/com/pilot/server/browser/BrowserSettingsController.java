package com.pilot.server.browser;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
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

/**
 * 浏览器运行时设置、本机 Chrome CDP 探测/扫描与一键拉起接口：
 * 支持在内置 Chromium（含持久化档案）、外部 Chrome CDP 与 Ego Lite 之间热切换并持久化，无需重启服务。
 */
@RestController
@RequestMapping("/api/settings/browser")
public class BrowserSettingsController {

    private final BrowserSettings settings; // 持久化浏览器设置
    private final BrowserRuntime runtime; // 浏览器运行时热切换入口
    private BrowserDomainTrustStore domainTrust; // 永久域名白名单存储（可选注入）

    public BrowserSettingsController(BrowserSettings settings, BrowserRuntime runtime) {
        this.settings = Checks.isNotNull(settings, "BrowserSettings 不能为空");
        this.runtime = Checks.isNotNull(runtime, "BrowserRuntime 不能为空");
    }

    @Autowired(required = false)
    public void setDomainTrust(BrowserDomainTrustStore domainTrust) {
        this.domainTrust = domainTrust;
    }

    /** 查询当前生效的浏览器接管配置与运行时可用状态 */
    @GetMapping
    public BrowserSettingsResponse get() {
        return current();
    }

    /** 保存浏览器运行时设置（引擎模式、CDP 端点、持久化档案、放行主机清单）并立即触发运行时热切换 */
    @PutMapping
    public BrowserSettingsResponse update(@RequestBody(required = false) UpdateBrowserSettingsRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        try {
            settings.update(request.cdpEndpoint(), request.persistentProfile(), request.cdpAllowHosts(),
                request.engineMode());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        // 切换前先存好信任站点，新启动的浏览器马上就要读取它。
        if (domainTrust != null && request.trustedDomains() != null) {
            domainTrust.updateTrustedDomains(request.trustedDomains());
        }
        // 请求里可能只改了一项，通知浏览器时要带上合并后的整份设置。
        runtime.updateSettings(settings.cdpEndpoint(), settings.persistentProfile(), settings.cdpAllowHosts(),
            settings.engineMode());
        return current();
    }

    /** 只读探测本机 Ego Lite 可执行程序与版本，不修改当前设置 */
    @PostMapping("/probe-ego")
    public ProbeEgoResponse probeEgo() {
        EgoBrowserBackend.EgoProbeResult result = runtime.probeEgo();
        return new ProbeEgoResponse(result.ok(), result.executable(), result.version(), result.error());
    }

    /** 只读探测本机 Chrome/Edge CDP 调试端口，不落盘、不修改当前运行时配置 */
    @PostMapping("/probe-cdp")
    public ProbeCdpResponse probeCdp(@RequestBody(required = false) ProbeCdpRequest request) {
        String raw = request == null ? "" : request.cdpEndpoint();
        BrowserRuntime.CdpProbeResult result = runtime.probeCdpEndpoint(raw);
        return new ProbeCdpResponse(result.ok(), result.endpoint(), result.browser(), result.protocolVersion(),
            result.error());
    }

    /** 只读扫描本机常见调试端口与 DevToolsActivePort，列出当前可接管的本机 Chrome/Edge 实例 */
    @PostMapping("/discover-cdp")
    public DiscoverCdpResponse discoverCdp() {
        List<CdpCandidateResponse> candidates =
            runtime.discoverCdpEndpoints().stream().map(item -> new CdpCandidateResponse(item.endpoint(),
                item.browser(), item.protocolVersion(), item.tabCount(), item.source())).toList();
        return new DiscoverCdpResponse(candidates);
    }

    /** 一键拉起本机带远程调试端口的 Chrome/Edge 进程（受本地控制面令牌保护） */
    @PostMapping("/launch-cdp")
    public LaunchCdpResponse launchCdp(@RequestBody(required = false) LaunchCdpRequest request) {
        int port = request == null || request.port() == null ? BrowserRuntime.DEFAULT_CDP_PORT : request.port();
        BrowserRuntime.LaunchCdpResult result = runtime.launchLocalDebugChrome(port);
        return new LaunchCdpResponse(result.ok(), result.endpoint(), result.browser(), result.protocolVersion(),
            result.alreadyRunning(), result.error());
    }

    /** 手动触发按需待命状态的内置浏览器运行时准备（异步下载并启动 sidecar） */
    @PostMapping("/prepare")
    public BrowserSettingsResponse prepare() {
        runtime.ensurePrepared();
        return current();
    }

    /** 设置页既要知道用户选了什么，也要知道本机当前能用什么。 */
    private BrowserSettingsResponse current() {
        String endpoint = settings.cdpEndpoint();
        String activeEndpoint = endpoint == null ? "" : endpoint;
        String activeMode = settings.engineMode();
        Availability availability = runtime.availability();
        boolean available = availability != null && availability.available();
        String reason = availability == null ? "" : availability.reason();
        String allowHosts = settings.cdpAllowHosts();
        EgoBrowserBackend.EgoProbeResult ego = runtime.cachedEgoProbe();
        List<String> trusted = domainTrust == null ? List.of() : domainTrust.trustedDomains();
        return new BrowserSettingsResponse(activeEndpoint, activeMode, available, reason, runtime.headless(),
            settings.persistentProfile(), allowHosts == null ? "" : allowHosts, runtime.isDesktopAvailable(),
            runtime.isLazyDeferred(), ego.ok(), ego.version(), ego.executable(), trusted);
    }

    /** 浏览器运行时设置与状态快照 */
    public record BrowserSettingsResponse(String cdpEndpoint, String activeMode, boolean available, String reason,
        boolean headless, boolean persistentProfile, String cdpAllowHosts, boolean desktopAvailable,
        boolean lazyDeferred, boolean egoAvailable, String egoVersion, String egoPath, List<String> trustedDomains) {
    }

    /** 更新浏览器运行时设置请求体；为 null 的字段保持原值不变 */
    public record UpdateBrowserSettingsRequest(String cdpEndpoint, Boolean persistentProfile, String cdpAllowHosts,
        String engineMode, String trustedDomains) {
        public UpdateBrowserSettingsRequest(String cdpEndpoint, Boolean persistentProfile, String cdpAllowHosts,
            String engineMode) {
            this(cdpEndpoint, persistentProfile, cdpAllowHosts, engineMode, null);
        }
    }

    /** 本机 Ego Lite 只读探测响应体 */
    public record ProbeEgoResponse(boolean ok, String executable, String version, String error) {
    }

    /** 本机 CDP 端口连通性探测请求体 */
    public record ProbeCdpRequest(String cdpEndpoint) {
    }

    /** 本机 CDP 端口连通性探测响应体 */
    public record ProbeCdpResponse(boolean ok, String endpoint, String browser, String protocolVersion, String error) {
    }

    /** 本机 CDP 调试端口自动扫描响应体 */
    public record DiscoverCdpResponse(List<CdpCandidateResponse> candidates) {
    }

    /** 单个被发现的本机 CDP 调试端口候选 */
    public record CdpCandidateResponse(String endpoint, String browser, String protocolVersion, int tabCount,
        String source) {
    }

    /** 一键拉起本机调试 Chrome/Edge 请求体；port 省略时默认 9222 */
    public record LaunchCdpRequest(Integer port) {
    }

    /** 一键拉起本机调试 Chrome/Edge 响应体 */
    public record LaunchCdpResponse(boolean ok, String endpoint, String browser, String protocolVersion,
        boolean alreadyRunning, String error) {
    }
}
