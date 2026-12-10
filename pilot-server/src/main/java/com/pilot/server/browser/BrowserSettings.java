package com.pilot.server.browser;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时持久化设置：管理本机外部 Chrome CDP 接管端点、持久化登录档案与外网放行主机清单。
 *
 * <p>优先级：库中保存的用户设置 &gt; 配置文件默认值。通过 {@code PUT /api/settings/browser} 修改后
 * 立即落盘并热切换，无需重启服务。
 */
@Component
@Slf4j
public class BrowserSettings {
    static final String KEY_CDP_ENDPOINT = "browser.cdp-endpoint";
    static final String KEY_PERSISTENT_PROFILE = "browser.persistent-profile";
    static final String KEY_CDP_ALLOW_HOSTS = "browser.cdp-allow-hosts";
    static final String KEY_ENGINE_MODE = "browser.engine-mode";
    static final String MODE_BUILTIN = "builtin";
    static final String MODE_CDP = "cdp";
    static final String MODE_EGO = "ego";
    private static final int MAX_ALLOW_HOSTS = 64;

    private final SettingsStore store;
    private final AtomicReference<String> cdpEndpoint;
    private final AtomicBoolean persistentProfile;
    private final AtomicReference<String> cdpAllowHosts;
    private final AtomicReference<String> engineMode;

    @Autowired
    public BrowserSettings(SettingsStore store, @Value("${pilot.browser.cdp-endpoint:}") String defaultCdpEndpoint,
        @Value("${pilot.browser.persistent-profile:false}") boolean defaultPersistentProfile) {
        this.store = store;
        String restoredEndpoint = restore(defaultCdpEndpoint);
        this.cdpEndpoint = new AtomicReference<>(restoredEndpoint);
        this.persistentProfile = new AtomicBoolean(restorePersistentProfile(defaultPersistentProfile));
        this.cdpAllowHosts = new AtomicReference<>(restoreCdpAllowHosts());
        this.engineMode = new AtomicReference<>(restoreEngineMode(restoredEndpoint));
    }

    public BrowserSettings(SettingsStore store, String defaultCdpEndpoint) {
        this(store, defaultCdpEndpoint, false);
    }

    /** 当前生效的已归一化外部 CDP 端点；空字符串表示使用内置 Chromium。 */
    public String cdpEndpoint() {
        return cdpEndpoint.get();
    }

    /** 内置浏览器是否启用持久化用户档案（重启后保留登录态）。 */
    public boolean persistentProfile() {
        return persistentProfile.get();
    }

    /** 用户配置的外部 CDP / 浏览器补充放行主机清单（已归一化，逗号分隔）。 */
    public String cdpAllowHosts() {
        return cdpAllowHosts.get();
    }

    /** 当前生效的浏览器引擎模式：{@code builtin}、{@code cdp} 或 {@code ego}。 */
    public String engineMode() {
        return engineMode.get();
    }

    /** 校验并归一化浏览器引擎模式；空白或 null 返回 null，非法值抛出异常。 */
    public static String normalizeEngineMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String mode = raw.strip().toLowerCase(Locale.ROOT);
        if (MODE_BUILTIN.equals(mode) || MODE_CDP.equals(mode) || MODE_EGO.equals(mode)) {
            return mode;
        }
        throw new IllegalArgumentException("浏览器引擎模式仅支持 builtin、cdp 或 ego，不支持：" + raw);
    }

    /** 校验、持久化并更新内存态中的外部 CDP 端点；返回归一化后的端点值。 */
    public String updateCdpEndpoint(String raw) {
        String normalized = normalizeCdpEndpoint(raw);
        applyCdpEndpoint(normalized);
        applyEngineMode(normalized.isEmpty() ? MODE_BUILTIN : MODE_CDP);
        return normalized;
    }

    /** 持久化并更新内置浏览器的持久化档案开关。 */
    public boolean updatePersistentProfile(boolean enabled) {
        store.save(KEY_PERSISTENT_PROFILE, Boolean.toString(enabled));
        boolean previous = persistentProfile.getAndSet(enabled);
        if (previous != enabled) {
            log.info("内置浏览器持久化档案开关已更新: {} -> {}", previous, enabled);
        }
        return enabled;
    }

    /** 归一化、持久化并更新补充放行主机清单；返回归一化后的逗号分隔清单。 */
    public String updateCdpAllowHosts(String raw) {
        String normalized = normalizeAllowHosts(raw);
        applyCdpAllowHosts(normalized);
        return normalized;
    }

    /**
     * 批量更新浏览器设置；仅更新非 {@code null} 字段。
     *
     * <p>先校验所有字段再落盘，避免部分写入导致配置不一致。
     */
    public void update(String rawEndpoint, Boolean persistentProfile, String rawAllowHosts) {
        update(rawEndpoint, persistentProfile, rawAllowHosts, null);
    }

    /**
     * 批量更新浏览器设置（含显式多引擎模式 {@code builtin}/{@code cdp}/{@code ego}）。
     *
     * <p>先校验所有字段再落盘；未显式传入 {@code rawEngineMode} 时按 {@code rawEndpoint} 自动推断，
     * 保持与旧客户端 100% 兼容。
     */
    public void update(String rawEndpoint, Boolean persistentProfile, String rawAllowHosts, String rawEngineMode) {
        String normalizedEndpoint = rawEndpoint != null ? normalizeCdpEndpoint(rawEndpoint) : null;
        String normalizedAllowHosts = rawAllowHosts != null ? normalizeAllowHosts(rawAllowHosts) : null;
        String explicitMode = normalizeEngineMode(rawEngineMode);
        String nextEndpoint = normalizedEndpoint != null ? normalizedEndpoint : cdpEndpoint.get();
        if (MODE_CDP.equals(explicitMode) && nextEndpoint.isEmpty()) {
            throw new IllegalArgumentException("切换至本机 Chrome (CDP) 模式前请先填写有效的本机回环 CDP 端点");
        }
        if (normalizedEndpoint != null) {
            applyCdpEndpoint(normalizedEndpoint);
        }
        if (persistentProfile != null) {
            updatePersistentProfile(persistentProfile);
        }
        if (normalizedAllowHosts != null) {
            applyCdpAllowHosts(normalizedAllowHosts);
        }
        if (explicitMode != null) {
            applyEngineMode(explicitMode);
        } else if (normalizedEndpoint != null) {
            applyEngineMode(normalizedEndpoint.isEmpty() ? MODE_BUILTIN : MODE_CDP);
        }
    }

    /**
     * 归一化放行主机清单：按逗号/空白切分、小写去尾点、过滤非法条目仅保留主机名或通配
     * {@code *.domain}/{@code *}、去重后以逗号拼接，最多保留 64 项。
     */
    public static String normalizeAllowHosts(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        Set<String> hosts = new LinkedHashSet<>();
        for (String token : raw.split("[\\s,，]+")) {
            if (hosts.size() >= MAX_ALLOW_HOSTS) {
                break;
            }
            String candidate = sanitizeAllowHostToken(token);
            if (candidate != null) {
                hosts.add(candidate);
            }
        }
        return String.join(",", hosts);
    }

    private void applyCdpEndpoint(String normalized) {
        store.save(KEY_CDP_ENDPOINT, normalized);
        String previous = cdpEndpoint.getAndSet(normalized);
        if (!previous.equals(normalized)) {
            log.info("外部 Chrome CDP 端点已更新: {} -> {}", previous.isEmpty() ? "<builtin>" : previous,
                normalized.isEmpty() ? "<builtin>" : normalized);
        }
    }

    private void applyCdpAllowHosts(String normalized) {
        store.save(KEY_CDP_ALLOW_HOSTS, normalized);
        String previous = cdpAllowHosts.getAndSet(normalized);
        if (!previous.equals(normalized)) {
            log.info("浏览器放行主机清单已更新: {} -> {}", previous.isEmpty() ? "<empty>" : previous,
                normalized.isEmpty() ? "<empty>" : normalized);
        }
    }

    private void applyEngineMode(String normalized) {
        store.save(KEY_ENGINE_MODE, normalized);
        String previous = engineMode.getAndSet(normalized);
        if (!previous.equals(normalized)) {
            log.info("浏览器引擎模式已更新: {} -> {}", previous, normalized);
        }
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

    private boolean restorePersistentProfile(boolean fallback) {
        return store.find(KEY_PERSISTENT_PROFILE).map(saved -> {
            if (saved == null || saved.isBlank()) {
                return fallback;
            }
            String text = saved.strip().toLowerCase(Locale.ROOT);
            if ("true".equals(text) || "1".equals(text)) {
                return true;
            }
            if ("false".equals(text) || "0".equals(text)) {
                return false;
            }
            log.warn("库中保存的持久化档案开关无效（{}），回退到配置默认值：{}", saved, fallback);
            return fallback;
        }).orElse(fallback);
    }

    private String restoreCdpAllowHosts() {
        return store.find(KEY_CDP_ALLOW_HOSTS).map(BrowserSettings::normalizeAllowHosts).orElse("");
    }

    private String restoreEngineMode(String restoredEndpoint) {
        String inferred = restoredEndpoint == null || restoredEndpoint.isEmpty() ? MODE_BUILTIN : MODE_CDP;
        return store.find(KEY_ENGINE_MODE).map(saved -> {
            try {
                String mode = normalizeEngineMode(saved);
                if (mode == null) {
                    return inferred;
                }
                if (MODE_CDP.equals(mode) && (restoredEndpoint == null || restoredEndpoint.isEmpty())) {
                    return MODE_BUILTIN;
                }
                return mode;
            } catch (IllegalArgumentException e) {
                log.warn("库中保存的浏览器引擎模式无效（{}），回退到推断值：{}", saved, inferred);
                return inferred;
            }
        }).orElse(inferred);
    }

    private static String sanitizeAllowHostToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String token = raw.strip().toLowerCase(Locale.ROOT);
        if ("*".equals(token)) {
            return "*";
        }
        if (token.startsWith("*.")) {
            String base = stripTrailingDots(token.substring(2));
            return isValidHostname(base) ? "*." + base : null;
        }
        String host = stripTrailingDots(token);
        return isValidHostname(host) ? host : null;
    }

    private static String stripTrailingDots(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '.') {
            end--;
        }
        return value.substring(0, end);
    }

    private static boolean isValidHostname(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                return false;
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                return false;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    return false;
                }
            }
        }
        return true;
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
