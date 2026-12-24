package com.pilot.server.security;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 远程工作台访问状态、一次性配对邀请与逐设备会话撤销接口；
 * 文件、模型凭据与任务执行严格留在本机，本控制器只管理可撤销的按设备会话令牌。
 */
@RestController
@RequestMapping("/api/access")
public class RemoteAccessController {

    private static final String LOCAL_MODE_NOTICE =
        "当前为本机模式（pilot.security.mode=local），外部设备需启用 pilot.security.mode=token 并配置访问令牌后才可使用此链接；文件与凭据始终留在本机。";

    private final SecurityProperties properties; // 安全模式与远程访问配置
    private final RemoteDeviceTokenService deviceTokens; // 按设备会话令牌与配对邀请服务

    public record AccessStatus(String mode, boolean remoteModeEnabled, boolean remoteDeviceAuthenticated,
        String currentDeviceId, String currentDeviceName, int activeDeviceCount, boolean localMachineOnly) {
    }

    public record InviteRequest(String deviceHint) {
    }

    public record InviteResponse(String code, String pairUrl, Instant expiresAt, String deviceHint, String mode,
        boolean remoteModeEnabled, String notice) {
    }

    public record DeviceListResponse(String mode, boolean remoteModeEnabled, int activeDeviceCount,
        List<RemoteDeviceTokenService.DeviceView> devices) {
    }

    public record RevokeResponse(boolean revoked, String deviceId, int activeDeviceCount) {
    }

    public RemoteAccessController(SecurityProperties properties, RemoteDeviceTokenService deviceTokens) {
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.deviceTokens = Checks.isNotNull(deviceTokens, "deviceTokens 不能为空");
    }

    /** 查询当前安全模式与当前请求的远程设备认证状态 */
    @GetMapping("/status")
    public ResponseEntity<AccessStatus> status(HttpServletRequest request) {
        Object attr = request.getAttribute(RemoteAccessFilter.ATTR_REMOTE_DEVICE);
        RemoteDeviceTokenService.DeviceView current =
            attr instanceof RemoteDeviceTokenService.DeviceView view ? view : null;
        AccessStatus body = new AccessStatus(properties.mode(), properties.tokenMode(), current != null,
            current == null ? null : current.deviceId(), current == null ? null : current.name(),
            deviceTokens.activeDeviceCount(), true);
        return noStoreOk(body);
    }

    /** 生成 5 分钟有效的一次性远程设备配对邀请码与配对链接 */
    @PostMapping("/remote/invite")
    public ResponseEntity<InviteResponse> createInvite(HttpServletRequest request,
        @RequestBody(required = false) InviteRequest body) {
        String hint = body == null ? "" : body.deviceHint();
        String baseUrl = resolveBaseUrl(request);
        RemoteDeviceTokenService.Invite invite = deviceTokens.createInvite(hint, baseUrl);
        String notice = properties.tokenMode() ? "" : LOCAL_MODE_NOTICE;
        InviteResponse response = new InviteResponse(invite.code(), invite.pairUrl(), invite.expiresAt(),
            invite.deviceHint(), properties.mode(), properties.tokenMode(), notice);
        return noStoreOk(response);
    }

    /** 列出已配对的远程设备会话列表及活跃设备数量 */
    @GetMapping("/remote/devices")
    public ResponseEntity<DeviceListResponse> listDevices() {
        List<RemoteDeviceTokenService.DeviceView> devices = deviceTokens.listDevices();
        int active = (int)devices.stream().filter(device -> !device.revoked()).count();
        DeviceListResponse response =
            new DeviceListResponse(properties.mode(), properties.tokenMode(), active, devices);
        return noStoreOk(response);
    }

    /** 撤销指定远程设备的会话令牌 */
    @DeleteMapping("/remote/devices/{deviceId}")
    public ResponseEntity<RevokeResponse> revokeDevice(@PathVariable String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备标识无效");
        }
        boolean revoked = deviceTokens.revokeDevice(deviceId);
        if (!revoked) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到该远程设备会话");
        }
        RevokeResponse response = new RevokeResponse(true, deviceId.strip(), deviceTokens.activeDeviceCount());
        return noStoreOk(response);
    }

    private static <T> ResponseEntity<T> noStoreOk(T body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }

    /** 根据浏览器实际访问的地址生成配对链接的开头。 */
    private static String resolveBaseUrl(HttpServletRequest request) {
        if (request == null) return "";
        String host = resolveHost(request);
        if (host.isEmpty()) return "";
        String scheme = resolveScheme(request);
        try {
            URI uri = URI.create(scheme + "://" + host.strip());
            // 只保留协议、主机和端口，混有登录信息或路径时不用这个地址。
            if (uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
                return "";
            }
            return uri.getScheme() + "://" + uri.getRawAuthority();
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    /** 优先保留请求里的 Host，取不到时再用服务名和端口拼出地址。 */
    private static String resolveHost(HttpServletRequest request) {
        String host = request.getHeader("Host");
        if (host != null && !host.isBlank()) return host;
        String serverName = request.getServerName();
        if (serverName == null || serverName.isBlank()) return "";
        int port = request.getServerPort();
        return port > 0 && port != 80 && port != 443 ? serverName + ":" + port : serverName;
    }

    /** 代理可能在前面一层处理了 HTTPS，读取原协议时只接受 HTTP 或 HTTPS。 */
    private static String resolveScheme(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Proto");
        if (forwarded == null || forwarded.isBlank()) return request.isSecure() ? "https" : "http";
        String first = forwarded.split(",", 2)[0].strip();
        if ("https".equalsIgnoreCase(first) || "http".equalsIgnoreCase(first)) {
            return first.toLowerCase(Locale.ROOT);
        }
        return request.isSecure() ? "https" : "http";
    }
}
