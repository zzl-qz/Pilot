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
 * 进程启动时生成高熵内存令牌，通过工作台页、Header 交换接口或桌面壳私有环境变量下发到 HttpOnly SameSite=Strict Cookie，
 * 绝不暴露给沙箱子进程；除经审计的无提权工作流入口外，所有 /api/** 写操作默认需要令牌，
 * 并在端口就绪时将本机监听端口登记到 OsSandbox 形成纵深防御。
 */
@Component
public class LocalControlGuard {

    public static final String COOKIE_NAME = "PILOT_LOCAL_GUARD"; // 工作台控制令牌 Cookie 名
    public static final String HEADER_NAME = "X-Pilot-Control-Token"; // 控制令牌请求头名
    public static final String QUERY_PARAM = "controlToken"; // 桌面壳首次引导跳转参数名
    public static final String ENV_NAME = "PILOT_CONTROL_TOKEN"; // 传给 Tauri 桌面壳的私有环境变量名
    public static final String BOOTSTRAP_PATH = "/api/access/local-guard"; // Header 换取 HttpOnly Cookie 的引导路径

    private static final int TOKEN_BYTES = 24; // 每次启动生成的随机令牌字节数（192 bit）
    private static final Set<String> READ_ONLY_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE"); // 豁免保护的只读 HTTP 方法
    private static final Set<String> EXEMPT_EXACT_POST_PATHS = Set.of("/api/access/login", "/api/access/logout",
        BOOTSTRAP_PATH, "/api/sessions", "/api/submissions/ack", "/api/mobile/receipts/ack"); // 经审计豁免的精确 POST 入口
    private static final Pattern EXEMPT_SESSION_WORKFLOW_POST =
        Pattern.compile("^/api/sessions/[^/]+/(?:messages|continue|steer)$"); // 经审计豁免的会话对话 POST 路径
    private static final Pattern EXEMPT_RUN_CONTROL_POST =
        Pattern.compile("^/api/runs/[^/]+/(?:cancel|pause)$"); // 经审计豁免的运行控制 POST 路径
    private static final SecureRandom RANDOM = new SecureRandom(); // 高熵随机数生成器

    private final String token; // 当前进程内存中的高熵控制令牌
    private final boolean enabled; // 是否启用本地控制面防护
    private final boolean strict; // 严格模式下仅允许显式令牌引导，不向普通 GET / 自动种 Cookie
    private volatile int boundPort; // 已登记到 OsSandbox 的本机服务端口

    /** 每次启动都重新生成本机控制令牌，之前进程发出的令牌不会沿用。 */
    @Autowired
    public LocalControlGuard(@Value("${pilot.security.local-control-guard:true}") boolean enabled,
        @Value("${pilot.security.local-control-strict:false}") boolean strict) {
        this.enabled = enabled;
        this.strict = strict;
        byte[] bytes = new byte[TOKEN_BYTES];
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

    /** 常量时间校验请求携带的控制面令牌 */
    public boolean matches(String presented) {
        if (presented == null || presented.isBlank()) {
            return false;
        }
        byte[] expected = token.getBytes(StandardCharsets.UTF_8);
        byte[] actual = presented.strip().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** 判断请求是否受本地控制面令牌保护（Fail-Closed：除只读方法与显式审计豁免入口外一律受保护） */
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

    /** 仅放行 CLI、评测夹具与认证流程所需的无提权写入口，并拒绝含双斜杠或路径穿越的非规范路径 */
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

    /** Web 容器监听端口就绪后，向 OsSandbox 登记受保护的本机端口 */
    @EventListener(WebServerInitializedEvent.class)
    public void onServerStarted(WebServerInitializedEvent event) {
        int port = event.getWebServer().getPort();
        if (port > 0) {
            boundPort = port;
            OsSandbox.protectLocalPort(port);
        }
    }

    /** 容器关闭时注销登记在 OsSandbox 中的本机端口 */
    @PreDestroy
    public void onShutdown() {
        int port = boundPort;
        if (port > 0) {
            OsSandbox.unprotectLocalPort(port);
            boundPort = 0;
        }
    }
}
