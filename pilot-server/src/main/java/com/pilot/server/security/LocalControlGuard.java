package com.pilot.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.OsSandbox;

/**
 * 本机回环模式下的写接口控制面防护（Fail-Closed）：
 * <ul>
 *   <li>每次进程启动生成高熵随机令牌，仅保存在服务端内存，并通过工作台页、Header 交换接口或 Electron 私有环境变量下发到
 *       {@code HttpOnly; SameSite=Strict} Cookie，绝不暴露给沙箱子进程环境；</li>
 *   <li>默认保护所有非只读 {@code /api/**} 写接口，仅对经审计的无提权工作流入口（如 CLI 会话发消息、续跑、取消/暂停、
 *       登录登出与送达回执）显式豁免，防止新增管理/执行接口遗漏防护导致沙箱内脚本通过 {@code curl 127.0.0.1} 越权；</li>
 *   <li>在服务绑定端口就绪时将本机服务端口登记到 {@link OsSandbox#protectLocalPort(int)}，形成跨平台纵深防御。</li>
 * </ul>
 */
@Component
public class LocalControlGuard {
    public static final String COOKIE_NAME = "PILOT_LOCAL_GUARD";
    public static final String HEADER_NAME = "X-Pilot-Control-Token";
    public static final String QUERY_PARAM = "controlToken";
    public static final String ENV_NAME = "PILOT_CONTROL_TOKEN";
    public static final String BOOTSTRAP_PATH = "/api/access/local-guard";

    private static final Set<String> READ_ONLY_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private static final Set<String> EXEMPT_EXACT_POST_PATHS = Set.of("/api/access/login", "/api/access/logout",
        BOOTSTRAP_PATH, "/api/sessions", "/api/submissions/ack", "/api/mobile/receipts/ack");
    private static final Pattern EXEMPT_SESSION_WORKFLOW_POST =
        Pattern.compile("^/api/sessions/[^/]+/(?:messages|continue|steer)$");
    private static final Pattern EXEMPT_RUN_CONTROL_POST = Pattern.compile("^/api/runs/[^/]+/(?:cancel|pause)$");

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

    /**
     * 判断请求是否受本地控制面令牌保护（Fail-Closed）。
     *
     * <p>除只读方法与显式审计通过的无提权工作流入口外，所有 {@code /api/**} 写操作默认需要令牌。
     */
    public static boolean isProtectedMutation(String method, String path) {
        if (method == null || path == null) {
            return false;
        }
        String upper = method.strip().toUpperCase(Locale.ROOT);
        if (upper.isEmpty() || READ_ONLY_METHODS.contains(upper)) {
            return false;
        }
        if (!path.startsWith("/api/")) {
            return false;
        }
        return !isExemptWorkflowMutation(upper, path);
    }

    /** 仅放行 CLI / 评测夹具 / 认证流程所需的无提权写入口；路径必须精确匹配且拒绝规范化异常。 */
    public static boolean isExemptWorkflowMutation(String method, String path) {
        if (method == null || path == null || path.contains("//") || path.contains("..")) {
            return false;
        }
        if (!"POST".equals(method.strip().toUpperCase(Locale.ROOT))) {
            return false;
        }
        return EXEMPT_EXACT_POST_PATHS.contains(path) || EXEMPT_SESSION_WORKFLOW_POST.matcher(path).matches()
            || EXEMPT_RUN_CONTROL_POST.matcher(path).matches();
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
