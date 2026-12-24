package com.pilot.server.mobile.connection;

import java.net.URI;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;
import com.pilot.server.security.AccessControl;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * 手机连接本机管理入口：远程配对手机不能转授其他设备，并禁止跨来源网页创建配对凭证。
 */
@RestController
@RequestMapping("/api/mobile/connection")
public class MobileConnectionController {

    private static final Pattern DEVICE_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{20,128}"); // 已配对设备标识格式

    private final MobileConnectionService service; // 手机连接桥生命周期与代理调用服务

    public MobileConnectionController(MobileConnectionService service) {
        this.service = Checks.isNotNull(service, "service 不能为空");
    }

    /** 查询连接桥当前状态、配对信息与已授权设备列表 */
    @GetMapping
    public ResponseEntity<JsonNode> status(HttpServletRequest request) {
        return call(request, "status", null);
    }

    /** 申请新的手机配对码与二维码载荷 */
    @PostMapping("/pair")
    public ResponseEntity<JsonNode> pair(HttpServletRequest request, @RequestBody(required = false) JsonNode body) {
        return call(request, "pair", body);
    }

    /** 触发移动端连接运行环境的异步检查与自动补全 */
    @PostMapping("/repair")
    public ResponseEntity<JsonNode> repair(HttpServletRequest request) {
        return call(request, "repair", null);
    }

    /** 撤销指定已配对移动设备的访问授权 */
    @PostMapping("/revoke")
    public ResponseEntity<JsonNode> revoke(HttpServletRequest request, @RequestBody JsonNode body) {
        String deviceId = body == null ? "" : body.path("id").asText("");
        Checks.isTrue(DEVICE_ID_PATTERN.matcher(deviceId).matches(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备标识无效"));
        return call(request, "revoke", body);
    }

    /** 本机管理接口可能返回配对信息，成功或失败都不让浏览器缓存。 */
    private ResponseEntity<JsonNode> call(HttpServletRequest request, String operation, JsonNode body) {
        verifyLocalOrigin(request);
        try {
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(service.request(operation, body));
        } catch (IllegalStateException e) {
            // 默认 Spring 错误页可能不包含异常原因；本机管理接口显式返回经过服务层控制的提示
            JsonNode failure = JsonNodeFactory.instance.objectNode().put("code", "MOBILE_CONNECTION_UNAVAILABLE")
                .put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Cache-Control", "no-store")
                .body(failure);
        }
    }

    /** 只允许从运行 Pilot 的电脑管理手机配对，还要排除其他网站代发的请求。 */
    private static void verifyLocalOrigin(HttpServletRequest request) {
        Checks.isTrue(AccessControl.isLoopback(request.getRemoteAddr()),
            () -> new ResponseStatusException(HttpStatus.FORBIDDEN, "请在运行 Pilot 的电脑上管理配对设备"));
        // 访问本机端口的也可能是外部网页，再核对浏览器实际访问的地址和来源。
        String origin = request.getHeader("Origin");
        try {
            URI host = URI.create(request.getRequestURL().toString());
            Checks.isTrue("localhost".equals(host.getHost()) || AccessControl.isLoopback(host.getHost()),
                () -> new IllegalArgumentException("host"));
            Checks.isTrue(origin == null || origin.equals(host.getScheme() + "://" + host.getRawAuthority()),
                () -> new IllegalArgumentException("origin"));
            Checks.isTrue(!"cross-site".equals(request.getHeader("Sec-Fetch-Site")),
                () -> new IllegalArgumentException("site"));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请从 Pilot 工作台管理设备");
        }
    }
}
