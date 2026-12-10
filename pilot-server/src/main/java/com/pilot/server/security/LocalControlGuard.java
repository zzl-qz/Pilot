package com.pilot.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.OsSandbox;

/**
 * 本机回环模式下的高权限控制面会话防护：
 * <ul>
 *   <li>每次进程启动生成高熵随机令牌，仅保存在服务端内存并通过浏览器工作台页或 Electron 启动参数下发到
 *       {@code HttpOnly; SameSite=Strict} Cookie，绝不暴露给沙箱子进程环境；</li>
 *   <li>保护权限模式切换、审批决议、权限规则写入与技能安装等高权限变更接口，防止沙箱内脚本直接通过
 *       {@code curl 127.0.0.1} 自批审批或提权到 {@code AUTO}；</li>
 *   <li>在服务绑定端口就绪时将本机服务端口登记到 {@link OsSandbox#protectLocalPort(int)}，形成跨平台纵深防御。</li>
 * </ul>
 */
@Component
public class LocalControlGuard {
    public static final String COOKIE_NAME = "PILOT_LOCAL_GUARD";
    public static final String HEADER_NAME = "X-Pilot-Control-Token";
    public static final String QUERY_PARAM = "controlToken";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final String token;
    private final boolean enabled;
    private final boolean strict;
    private volatile int boundPort;

    @Autowired
    public LocalControlGuard(@Value("${pilot.security.local-control-guard:true}") boolean enabled,
        @Value("${pilot.security.local-control-strict:false}") boolean strict) {
        this.enabled = enabled;
        this.strict = strict;
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        this.token = HexFormat.of().formatHex(bytes);
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean strict() {
        return strict;
    }

    public String token() {
        return token;
    }

    public boolean matches(String presented) {
        if (presented == null || presented.isBlank()) {
            return false;
        }
        byte[] expected = token.getBytes(StandardCharsets.UTF_8);
        byte[] actual = presented.strip().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** 是否属于可提权或自批审批的高风险本机控制面变更接口。 */
    public static boolean isProtectedMutation(String method, String path) {
        if (method == null || path == null) {
            return false;
        }
        String upper = method.toUpperCase(Locale.ROOT);
        if ("POST".equals(upper) && (path.startsWith("/api/approvals/") || "/api/skills/install".equals(path)
            || path.startsWith("/api/permission-rules/") || "/api/settings/browser/launch-cdp".equals(path)
            || "/api/settings/browser/prepare".equals(path)
            || (path.startsWith("/api/sessions/") && path.endsWith("/commands/run")))) {
            return true;
        }
        return "PUT".equals(upper) && ("/api/settings/permission-mode".equals(path)
            || "/api/permission-rules".equals(path) || "/api/settings/browser".equals(path));
    }

    @EventListener(WebServerInitializedEvent.class)
    public void onServerStarted(WebServerInitializedEvent event) {
        int port = event.getWebServer().getPort();
        if (port > 0) {
            boundPort = port;
            OsSandbox.protectLocalPort(port);
        }
    }

    @PreDestroy
    public void onShutdown() {
        int port = boundPort;
        if (port > 0) {
            OsSandbox.unprotectLocalPort(port);
            boundPort = 0;
        }
    }
}
