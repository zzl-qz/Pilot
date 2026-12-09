package com.pilot.server.browser;

import java.net.URI;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时持久化设置：管理本机外部 Chrome CDP 接管端点。
 *
 * <p>优先级：库中保存的用户设置 &gt; 配置文件 {@code pilot.browser.cdp-endpoint}（默认空字符串，
 * 表示使用内置 Chromium）。通过 {@code PUT /api/settings/browser} 修改后立即落盘并热切换，
 * 无需重启服务。
 */
@Component
@Slf4j
public class BrowserSettings {
    static final String KEY_CDP_ENDPOINT = "browser.cdp-endpoint";

    private final SettingsStore store;
    private final AtomicReference<String> cdpEndpoint;

    public BrowserSettings(SettingsStore store, @Value("${pilot.browser.cdp-endpoint:}") String defaultCdpEndpoint) {
        this.store = store;
        this.cdpEndpoint = new AtomicReference<>(restore(defaultCdpEndpoint));
    }

    /** 当前生效的已归一化外部 CDP 端点；空字符串表示使用内置 Chromium。 */
    public String cdpEndpoint() {
        return cdpEndpoint.get();
    }

    /** 校验、持久化并更新内存态中的外部 CDP 端点；返回归一化后的端点值。 */
    public String updateCdpEndpoint(String raw) {
        String normalized = normalizeCdpEndpoint(raw);
        store.save(KEY_CDP_ENDPOINT, normalized);
        String previous = cdpEndpoint.getAndSet(normalized);
        if (!previous.equals(normalized)) {
            log.info("外部 Chrome CDP 端点已更新: {} -> {}", previous.isEmpty() ? "<builtin>" : previous,
                normalized.isEmpty() ? "<builtin>" : normalized);
        }
        return normalized;
    }

    /**
     * 校验并归一化外部 CDP 端点，仅允许本机回环地址的 {@code http}/{@code https} 协议，防止 SSRF。
     *
     * <p>规则与 sidecar 的 {@code cdpEndpoint} 对齐：空白输入返回 {@code ""}；有效输入只保留
     * {@code scheme://host[:port]}（省略默认端口，去除尾部路径、查询串与片段）。
     */
    public static String normalizeCdpEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.strip();
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("CDP 端点格式无效，请填写如 http://127.0.0.1:9222 的本机地址", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("CDP 端点必须包含 http:// 或 https:// 协议");
        }
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) {
            throw new IllegalArgumentException("CDP 端点仅支持 http 或 https 协议，不支持：" + scheme);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("CDP 端点不允许包含用户名或密码");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("CDP 端点缺少有效主机名，请填写如 http://127.0.0.1:9222");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("CDP 端点端口必须在 1 到 65535 之间");
        }
        String normalizedHost = normalizeLoopbackHost(rawHost);
        if (normalizedHost == null) {
            throw new IllegalArgumentException("出于安全限制，外部 CDP 端点仅允许本机回环地址（127.0.0.1、localhost、[::1]），已拒绝：" + rawHost);
        }
        boolean defaultPort = port == -1 || ("http".equals(normalizedScheme) && port == 80)
            || ("https".equals(normalizedScheme) && port == 443);
        return defaultPort ? normalizedScheme + "://" + normalizedHost
            : normalizedScheme + "://" + normalizedHost + ":" + port;
    }

    private String restore(String fallbackRaw) {
        String fallback = safeNormalize(fallbackRaw, "配置文件默认值");
        return store.find(KEY_CDP_ENDPOINT).map(saved -> {
            if (saved == null || saved.isBlank()) {
                log.info("外部 Chrome CDP 端点使用库中保存的值: <builtin>");
                return "";
            }
            try {
                String normalized = normalizeCdpEndpoint(saved);
                log.info("外部 Chrome CDP 端点使用库中保存的值: {}", normalized);
                return normalized;
            } catch (IllegalArgumentException e) {
                log.warn("库中保存的外部 CDP 端点无效（{}），回退到配置默认值：{}", saved, e.getMessage());
                return fallback;
            }
        }).orElseGet(() -> {
            if (!fallback.isEmpty()) {
                log.info("外部 Chrome CDP 端点使用配置文件默认值: {}", fallback);
            }
            return fallback;
        });
    }

    private static String safeNormalize(String raw, String source) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return normalizeCdpEndpoint(raw);
        } catch (IllegalArgumentException e) {
            log.warn("{}中的外部 CDP 端点无效（{}），已忽略：{}", source, raw, e.getMessage());
            return "";
        }
    }

    private static String normalizeLoopbackHost(String rawHost) {
        String lower = rawHost.toLowerCase(Locale.ROOT);
        String stripped = lower.startsWith("[") && lower.endsWith("]") ? lower.substring(1, lower.length() - 1) : lower;
        if ("localhost".equals(stripped)) {
            return "localhost";
        }
        if ("::1".equals(stripped) || "0:0:0:0:0:0:0:1".equals(stripped)) {
            return "[::1]";
        }
        if (isLoopbackIpv4(stripped)) {
            return stripped;
        }
        return null;
    }

    private static boolean isLoopbackIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4 || !"127".equals(parts[0])) {
            return false;
        }
        for (int i = 1; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return false;
                }
                value = value * 10 + (c - '0');
            }
            // 拒绝前导零（例如 01）与越界八位组，避免与各平台解析差异产生绕过
            if (value > 255 || (part.length() > 1 && part.charAt(0) == '0')) {
                return false;
            }
        }
        return true;
    }
}
