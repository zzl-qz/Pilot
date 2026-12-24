package com.pilot.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;

/**
 * 远程浏览器按设备签发与撤销会话令牌服务：
 * 主工作台生成 5 分钟有效的一次性配对码，远端换取独立的 plt_dev_... 令牌并仅持久化 SHA-256 哈希；
 * 明文令牌仅在交换瞬间下发一次，撤销单个设备后下一次请求立即失效且不影响其他设备，
 * 持久化读写、常量时间哈希比对与容量裁剪委托给 RemoteDeviceStore。
 */
@Service
public class RemoteDeviceTokenService {

    public static final String SETTINGS_KEY = "remote.devices"; // SettingsStore 中的远程设备列表存储键
    public static final String TOKEN_PREFIX = "plt_dev_"; // 按设备会话令牌前缀
    public static final Duration INVITE_TTL = Duration.ofMinutes(5); // 一次性配对码有效期

    private static final int CODE_BYTES = 18; // 配对码随机字节数（144 bit）
    private static final int TOKEN_BYTES = 24; // 设备令牌随机字节数（192 bit）
    private static final int MAX_PENDING_INVITES = 32; // 内存中同时保留的最大未消费配对码数量
    private static final int MAX_NAME_LENGTH = 80; // 设备名称与提示最大长度
    private static final int MAX_USER_AGENT_LENGTH = 200; // 持久化保存的 User-Agent 最大长度
    private static final int MAX_IP_LENGTH = 64; // 持久化保存的来源 IP 最大长度
    private static final SecureRandom RANDOM = new SecureRandom(); // 高熵随机数生成器

    public record Invite(String code, String pairUrl, Instant expiresAt, String deviceHint) {
    }

    public record DeviceView(String deviceId, String name, String userAgent, String remoteIp, Instant createdAt,
        Instant lastSeenAt, boolean revoked) {
    }

    public record ExchangeResult(String token, DeviceView device) {
    }

    @Getter
    private static class PendingInvite {
        private final String codeHash; // 一次性配对码的 SHA-256 哈希
        private final Instant expiresAt; // 配对码过期时间
        private final String deviceHint; // 生成邀请时填写的默认设备名提示

        PendingInvite(String codeHash, Instant expiresAt, String deviceHint) {
            this.codeHash = codeHash;
            this.expiresAt = expiresAt;
            this.deviceHint = deviceHint;
        }
    }

    private final RemoteDeviceStore deviceStore; // 设备令牌哈希持久化仓储
    private final Clock clock; // 时间源（测试可注入可变时钟）
    private final ConcurrentHashMap<String, PendingInvite> pendingInvites = new ConcurrentHashMap<>(); // 待消费的一次性配对码表

    @Autowired
    public RemoteDeviceTokenService(SettingsStore settingsStore, ObjectMapper mapper) {
        this(settingsStore, mapper, Clock.systemUTC());
    }

    public RemoteDeviceTokenService(SettingsStore settingsStore, ObjectMapper mapper, Clock clock) {
        SettingsStore checkedStore = Checks.isNotNull(settingsStore, "settingsStore 不能为空");
        ObjectMapper checkedMapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.deviceStore = new RemoteDeviceStore(checkedStore, checkedMapper);
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 生成 5 分钟内有效、单次使用的一次性远程配对码与链接 */
    public Invite createInvite(String deviceHint, String baseUrl) {
        Instant now = clock.instant();
        prunePendingInvites(now);
        String code = randomUrlToken(CODE_BYTES);
        Instant expiresAt = now.plus(INVITE_TTL);
        String hint = clip(deviceHint, MAX_NAME_LENGTH);
        String codeHash = sha256Hex(code);
        pendingInvites.put(codeHash, new PendingInvite(codeHash, expiresAt, hint));
        String prefix = normalizeBaseUrl(baseUrl);
        String pairUrl = prefix + "/connect?code=" + code;
        return new Invite(code, pairUrl, expiresAt, hint);
    }

    /** 消费一次性配对码，签发唯一可独立撤销的设备会话令牌 */
    public Optional<ExchangeResult> exchangeCode(String rawCode, String deviceName, String userAgent, String remoteIp) {
        if (rawCode == null || rawCode.isBlank()) {
            return Optional.empty();
        }
        String codeHash = sha256Hex(rawCode.strip());
        PendingInvite invite = pendingInvites.remove(codeHash);
        if (invite == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        if (!invite.getExpiresAt().isAfter(now)) {
            return Optional.empty();
        }

        // 生成设备明文令牌与哈希，落盘时仅保留哈希
        String plainToken = TOKEN_PREFIX + randomHex(TOKEN_BYTES);
        String tokenHash = sha256Hex(plainToken);
        String cleanAgent = clip(userAgent, MAX_USER_AGENT_LENGTH);
        String cleanIp = clip(remoteIp, MAX_IP_LENGTH);
        String resolvedName = resolveDeviceName(deviceName, invite.getDeviceHint(), cleanAgent);
        String deviceId = "dev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DeviceView view = deviceStore.registerDevice(deviceId, resolvedName, tokenHash, cleanAgent, cleanIp, now);
        return Optional.of(new ExchangeResult(plainToken, view));
    }

    /** 校验远程设备会话令牌，命中有效未撤销设备时更新最近活跃时间与来源信息 */
    public Optional<DeviceView> authenticate(String rawToken, String remoteIp, String userAgent) {
        String token = extractDeviceToken(rawToken);
        if (token == null) {
            return Optional.empty();
        }
        byte[] expectedHash = sha256Hex(token).getBytes(StandardCharsets.UTF_8);
        Instant now = clock.instant();
        String cleanIp = clip(remoteIp, MAX_IP_LENGTH);
        String cleanAgent = clip(userAgent, MAX_USER_AGENT_LENGTH);
        return deviceStore.authenticate(expectedHash, now, cleanIp, cleanAgent);
    }

    /** 列出所有远程设备会话（未撤销优先，按最近活跃时间倒序） */
    public List<DeviceView> listDevices() {
        return deviceStore.listDevices();
    }

    /** 统计当前未撤销的活跃远程设备数量 */
    public int activeDeviceCount() {
        return deviceStore.activeDeviceCount();
    }

    /** 立即撤销指定设备会话；下一次请求即被拒绝 */
    public boolean revokeDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return false;
        }
        return deviceStore.revokeDevice(deviceId.strip());
    }

    /** 判断凭据值是否带有按设备会话令牌前缀 */
    public static boolean isDeviceToken(String value) {
        return extractDeviceToken(value) != null;
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }

    /** 先移除已过期的配对码，还没腾出名额就移除最先到期的那一个。 */
    private void prunePendingInvites(Instant now) {
        pendingInvites.entrySet().removeIf(entry -> !entry.getValue().getExpiresAt().isAfter(now));
        while (pendingInvites.size() >= MAX_PENDING_INVITES) {
            String oldestKey = pendingInvites.entrySet().stream()
                .min(Comparator.comparing(entry -> entry.getValue().getExpiresAt())).map(Entry::getKey).orElse(null);
            if (oldestKey == null) {
                break;
            }
            pendingInvites.remove(oldestKey);
        }
    }

    /** 兼容带 Bearer 前缀和直接提交的令牌，只有设备令牌才交给设备列表验证。 */
    private static String extractDeviceToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String stripped = raw.regionMatches(true, 0, "Bearer ", 0, 7) ? raw.substring(7).strip() : raw.strip();
        return stripped.startsWith(TOKEN_PREFIX) && stripped.length() > TOKEN_PREFIX.length() ? stripped : null;
    }

    /** 先用用户自己取的名字，其次看配对时的备注，最后从浏览器信息里猜。 */
    private static String resolveDeviceName(String explicitName, String hint, String userAgent) {
        String cleaned = clip(explicitName, MAX_NAME_LENGTH);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        String cleanedHint = clip(hint, MAX_NAME_LENGTH);
        if (!cleanedHint.isEmpty()) {
            return cleanedHint;
        }
        return inferNameFromUserAgent(userAgent);
    }

    /** 用户没填设备名时，让设备列表尽量能看出是哪台机器、哪个浏览器。 */
    private static String inferNameFromUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "远程浏览器";
        }
        String lower = userAgent.toLowerCase(Locale.ROOT);
        String os = detectOs(lower);
        String browser = detectBrowser(lower);
        // 只认出系统或浏览器时就只显示那一项，都认不出才用通用名称。
        if (os.isEmpty() && browser.isEmpty()) {
            return "远程浏览器";
        }
        if (os.isEmpty()) {
            return browser;
        }
        return browser.isEmpty() ? os : os + " · " + browser;
    }

    /** 同一段浏览器信息里可能同时出现手机系统和桌面系统的名字。 */
    private static String detectOs(String lower) {
        // 先认 iPhone 和 iPad，它们的浏览器信息里也会提到 Mac OS。
        if (lower.contains("iphone")) {
            return "iPhone";
        }
        if (lower.contains("ipad")) {
            return "iPad";
        }
        // Android 的浏览器信息通常也带 Linux，要先识别 Android。
        if (lower.contains("android")) {
            return "Android";
        }
        if (lower.contains("macintosh") || lower.contains("mac os")) {
            return "macOS";
        }
        if (lower.contains("windows")) {
            return "Windows";
        }
        return lower.contains("linux") ? "Linux" : "";
    }

    /** Edge 可能也写着 Chrome，Chrome 又可能带 Safari，先看更具体的标识。 */
    private static String detectBrowser(String lower) {
        if (lower.contains("edg/")) {
            return "Edge";
        }
        if (lower.contains("chrome/") || lower.contains("crios/")) {
            return "Chrome";
        }
        if (lower.contains("firefox/") || lower.contains("fxios/")) {
            return "Firefox";
        }
        return lower.contains("safari/") ? "Safari" : "";
    }

    /** 配对链接还要在后面拼路径，先去掉末尾多余的斜杠。 */
    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String clip(String value, int limit) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String stripped = value.strip();
        return stripped.length() <= limit ? stripped : stripped.substring(0, limit);
    }

    private static String randomUrlToken(int bytes) {
        byte[] data = new byte[bytes];
        RANDOM.nextBytes(data);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        RANDOM.nextBytes(data);
        return HexFormat.of().formatHex(data);
    }
}
