package com.pilot.server.browser;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserHostPolicy;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时持久化设置：管理外部 Chrome CDP 接管端点、持久化登录档案、多引擎模式与外网放行主机清单。
 * 优先级：库中保存的用户设置 &gt; 配置文件默认值，通过 PUT /api/settings/browser 修改后立即落盘并热切换。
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

    private static final int MAX_ALLOW_HOSTS = 64; // 允许保存的最大放行主机条目数
    private static final Pattern ALLOW_HOST_SPLIT = Pattern.compile("[\\s,，]+"); // 放行主机分隔符
    private static final Pattern DOT_SPLIT = Pattern.compile("\\."); // IPv4 点分切分

    private final SettingsStore store; // 持久化设置存储
    private final AtomicReference<String> cdpEndpoint; // 当前归一化外部 CDP 端点
    private final AtomicBoolean persistentProfile; // 内置浏览器是否启用持久化档案
    private final AtomicReference<String> cdpAllowHosts; // 补充放行主机清单（逗号分隔）
    private final AtomicReference<String> engineMode; // 当前引擎模式（builtin / cdp / ego）

    @Autowired
    public BrowserSettings(SettingsStore store, @Value("${pilot.browser.cdp-endpoint:}") String defaultCdpEndpoint,
        @Value("${pilot.browser.persistent-profile:true}") boolean defaultPersistentProfile) {
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        String restoredEndpoint = restore(defaultCdpEndpoint);
        this.cdpEndpoint = new AtomicReference<>(restoredEndpoint);
        this.persistentProfile = new AtomicBoolean(restorePersistentProfile(defaultPersistentProfile));
        this.cdpAllowHosts = new AtomicReference<>(restoreCdpAllowHosts());
        this.engineMode = new AtomicReference<>(restoreEngineMode(restoredEndpoint));
    }

    public BrowserSettings(SettingsStore store, String defaultCdpEndpoint) {
        this(store, defaultCdpEndpoint, true);
    }

    /** 当前生效的已归一化外部 CDP 端点；空字符串表示使用内置 Chromium */
    public String cdpEndpoint() {
        return cdpEndpoint.get();
    }

    /** 内置浏览器是否启用持久化用户档案（重启后保留登录态） */
    public boolean persistentProfile() {
        return persistentProfile.get();
    }

    /** 用户配置的外部 CDP / 浏览器补充放行主机清单（已归一化，逗号分隔） */
    public String cdpAllowHosts() {
        return cdpAllowHosts.get();
    }

    /** 当前生效的浏览器引擎模式：builtin、cdp 或 ego */
    public String engineMode() {
        return engineMode.get();
    }

    /** 校验并归一化浏览器引擎模式；空白或 null 返回 null，非法值抛出异常 */
    public static String normalizeEngineMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String mode = raw.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(MODE_BUILTIN.equals(mode) || MODE_CDP.equals(mode) || MODE_EGO.equals(mode),
            "浏览器引擎模式仅支持 builtin、cdp 或 ego，不支持：" + raw);
        return mode;
    }

    /** 校验、持久化并更新内存态中的外部 CDP 端点；返回归一化后的端点值 */
    public String updateCdpEndpoint(String raw) {
        String normalized = normalizeCdpEndpoint(raw);
        applyCdpEndpoint(normalized);
        applyEngineMode(normalized.isEmpty() ? MODE_BUILTIN : MODE_CDP);
        return normalized;
    }

    /** 持久化并更新内置浏览器的持久化档案开关 */
    public boolean updatePersistentProfile(boolean enabled) {
        store.save(KEY_PERSISTENT_PROFILE, Boolean.toString(enabled));
        boolean previous = persistentProfile.getAndSet(enabled);
        if (previous != enabled) {
            log.info("内置浏览器持久化档案开关已更新: {} -> {}", previous, enabled);
        }
        return enabled;
    }

    /** 批量更新浏览器设置（仅更新非 null 字段），先校验全部字段再落盘 */
    public void update(String rawEndpoint, Boolean persistentProfile, String rawAllowHosts) {
        update(rawEndpoint, persistentProfile, rawAllowHosts, null);
    }

    /** 批量更新浏览器设置（含显式多引擎模式 builtin/cdp/ego）；未传引擎模式时按端点自动推断 */
    public void update(String rawEndpoint, Boolean persistentProfile, String rawAllowHosts, String rawEngineMode) {
        String normalizedEndpoint = rawEndpoint != null ? normalizeCdpEndpoint(rawEndpoint) : null;
        String normalizedAllowHosts = rawAllowHosts != null ? normalizeAllowHosts(rawAllowHosts) : null;
        String explicitMode = normalizeEngineMode(rawEngineMode);
        // 先看新旧值合起来能不能用，别把其他项都保存了才发现没有调试地址。
        String nextEndpoint = normalizedEndpoint != null ? normalizedEndpoint : cdpEndpoint.get();
        Checks.isTrue(!(MODE_CDP.equals(explicitMode) && nextEndpoint.isEmpty()),
            "切换至本机 Chrome (CDP) 模式前请先填写有效的本机回环 CDP 端点");

        // 没传就沿用原值，传空字符串则表示用户要清掉旧值。
        if (normalizedEndpoint != null) {
            applyCdpEndpoint(normalizedEndpoint);
        }
        if (persistentProfile != null) {
            updatePersistentProfile(persistentProfile);
        }
        if (normalizedAllowHosts != null) {
            applyCdpAllowHosts(normalizedAllowHosts);
        }
        // 用户明确选的引擎优先，旧版界面只传地址时才靠地址判断。
        if (explicitMode != null) {
            applyEngineMode(explicitMode);
        } else if (normalizedEndpoint != null) {
            applyEngineMode(normalizedEndpoint.isEmpty() ? MODE_BUILTIN : MODE_CDP);
        }
    }

    /** 归一化放行主机清单：切分、去尾点、过滤非法条目并去重，最多保留 64 项 */
    public static String normalizeAllowHosts(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        // 按用户输入顺序保留不重复的有效主机，重复项不占名额。
        Set<String> hosts = new LinkedHashSet<>();
        for (String token : ALLOW_HOST_SPLIT.split(raw)) {
            if (hosts.size() >= MAX_ALLOW_HOSTS) {
                break;
            }
            String candidate = BrowserHostPolicy.sanitizeAllowHostToken(token);
            if (candidate != null) {
                hosts.add(candidate);
            }
        }
        return String.join(",", hosts);
    }

    /** 校验并归一化外部 CDP 端点，仅允许本机回环地址的 http/https 协议，防止 SSRF */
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

        // 这里只接调试服务的 HTTP 地址，不能在地址里夹带用户凭据。
        String scheme = Checks.isNotNull(uri.getScheme(), "CDP 端点必须包含 http:// 或 https:// 协议");
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(normalizedScheme) || "https".equals(normalizedScheme),
            "CDP 端点仅支持 http 或 https 协议，不支持：" + scheme);
        Checks.isTrue(uri.getRawUserInfo() == null, "CDP 端点不允许包含用户名或密码");

        String rawHost = uri.getHost();
        Checks.isTrue(rawHost != null && !rawHost.isBlank(), "CDP 端点缺少有效主机名，请填写如 http://127.0.0.1:9222");

        int port = uri.getPort();
        Checks.isTrue(port == -1 || (port >= 1 && port <= 65535), "CDP 端点端口必须在 1 到 65535 之间");

        // 确认指向本机后再拼出连接地址，路径和查询参数不带过去。
        String normalizedHost = Checks.isNotNull(normalizeLoopbackHost(rawHost),
            "出于安全限制，外部 CDP 端点仅允许本机回环地址（127.0.0.1、localhost、[::1]），已拒绝：" + rawHost);
        boolean defaultPort = port == -1 || ("http".equals(normalizedScheme) && port == 80)
            || ("https".equals(normalizedScheme) && port == 443);
        return defaultPort ? normalizedScheme + "://" + normalizedHost
            : normalizedScheme + "://" + normalizedHost + ":" + port;
    }

    /** 保存成功后才替换当前值，避免重启前后用的地址不一致。 */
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

    /** 恢复上次选择时，用户主动清空地址和从没设置过要区别对待。 */
    private String restore(String fallbackRaw) {
        String fallback = safeNormalize(fallbackRaw, "配置文件默认值");
        return store.find(KEY_CDP_ENDPOINT).map(saved -> {
            // 保存过空值表示用户已切回内置浏览器，这时不能再套用默认地址。
            if (saved == null || saved.isBlank()) {
                log.info("外部 Chrome CDP 端点使用库中保存的值: <builtin>");
                return "";
            }
            try {
                String normalized = normalizeCdpEndpoint(saved);
                log.info("外部 Chrome CDP 端点使用库中保存的值: {}", normalized);
                return normalized;
            } catch (IllegalArgumentException e) {
                // 地址格式有误才退回配置文件里的值。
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

    /** 默认地址配置有误时也要让服务能正常启动。 */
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

    /** 统一处理带方括号、缩写和完整写法的本机 IPv6 地址。 */
    private static String normalizeLoopbackHost(String rawHost) {
        String lower = rawHost.toLowerCase(Locale.ROOT);
        String stripped = lower.startsWith("[") && lower.endsWith("]") ? lower.substring(1, lower.length() - 1) : lower;
        if ("localhost".equals(stripped)) {
            return "localhost";
        }
        if ("::1".equals(stripped) || "0:0:0:0:0:0:0:1".equals(stripped)) {
            return "[::1]";
        }
        return isLoopbackIpv4(stripped) ? stripped : null;
    }

    /** 读回是否保留登录状态的开关，没法识别时尊重配置文件的选择。 */
    private boolean restorePersistentProfile(boolean fallback) {
        return store.find(KEY_PERSISTENT_PROFILE).map(saved -> {
            if (saved == null || saved.isBlank()) {
                return fallback;
            }
            // 兼容之前存成数字和存成布尔文本的两种写法。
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

    /** 旧设置只存了调试地址，升级后也得选回当时用的浏览器。 */
    private String restoreEngineMode(String restoredEndpoint) {
        String inferred = restoredEndpoint == null || restoredEndpoint.isEmpty() ? MODE_BUILTIN : MODE_CDP;
        return store.find(KEY_ENGINE_MODE).map(saved -> {
            try {
                String mode = normalizeEngineMode(saved);
                if (mode == null) {
                    return inferred;
                }
                // 清过地址后即便还记着外部模式，也只能先用内置浏览器。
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

    /** 只有四段都合法的 127 开头地址才按本机处理。 */
    private static boolean isLoopbackIpv4(String host) {
        String[] parts = DOT_SPLIT.split(host, -1);
        if (parts.length != 4 || !"127".equals(parts[0])) return false;
        for (int i = 1; i < 4; i++) {
            if (!isValidIpv4Octet(parts[i])) return false;
        }
        return true;
    }

    private static boolean isValidIpv4Octet(String part) {
        if (part.isEmpty() || part.length() > 3) return false;
        // 拒绝前导零（例如 01）与越界八位组，避免与各平台解析差异产生绕过
        if (part.length() > 1 && part.charAt(0) == '0') return false;
        int value = 0;
        for (int j = 0; j < part.length(); j++) {
            char c = part.charAt(j);
            if (c < '0' || c > '9') return false;
            value = value * 10 + (c - '0');
        }
        return value <= 255;
    }
}
