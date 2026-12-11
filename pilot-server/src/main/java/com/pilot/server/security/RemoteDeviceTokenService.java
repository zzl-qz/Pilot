package com.pilot.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 远程浏览器按设备签发与撤销会话令牌的服务。
 *
 * <p>主工作台生成 5 分钟有效的一次性配对码，远端浏览器打开 {@code /connect?code=...} 或提交配对码后，
 * 换取独立的 {@code plt_dev_...} 令牌并持久化 SHA-256 哈希到 {@link SettingsStore}（键 {@code remote.devices}），
 * 明文仅在交换瞬间下发一次。撤销单个设备后下一次请求立即失效，不影响其他已连接设备。
 */
@Service
@Slf4j
public class RemoteDeviceTokenService {
    public static final String SETTINGS_KEY = "remote.devices";
    public static final String TOKEN_PREFIX = "plt_dev_";
    public static final Duration INVITE_TTL = Duration.ofMinutes(5);

    private static final int CODE_BYTES = 18;
    private static final int TOKEN_BYTES = 24;
    private static final int MAX_PENDING_INVITES = 32;
    private static final int MAX_DEVICES = 64;
    private static final int MAX_NAME_LENGTH = 80;
    private static final int MAX_USER_AGENT_LENGTH = 200;
    private static final int MAX_IP_LENGTH = 64;

    private static final SecureRandom RANDOM = new SecureRandom();

    public record Invite(String code, String pairUrl, Instant expiresAt, String deviceHint) {
    }

    public record DeviceView(String deviceId, String name, String userAgent, String remoteIp, Instant createdAt,
        Instant lastSeenAt, boolean revoked) {
    }

    public record ExchangeResult(String token, DeviceView device) {
    }

    record StoredDevice(String deviceId, String name, String tokenHash, String userAgent, String remoteIp,
        Instant createdAt, Instant lastSeenAt, boolean revoked) {
    }

    private record PendingInvite(String codeHash, Instant expiresAt, String deviceHint) {
    }

    private final SettingsStore settingsStore;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final ConcurrentHashMap<String, PendingInvite> pendingInvites = new ConcurrentHashMap<>();
    private final Object deviceLock = new Object();
    private String cachedRaw;
    private List<StoredDevice> cachedDevices = List.of();

    @Autowired
    public RemoteDeviceTokenService(SettingsStore settingsStore, ObjectMapper mapper) {
        this(settingsStore, mapper, Clock.systemUTC());
    }

    public RemoteDeviceTokenService(SettingsStore settingsStore, ObjectMapper mapper, Clock clock) {
        this.settingsStore = Objects.requireNonNull(settingsStore, "settingsStore must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 生成 5 分钟内有效、单次使用的一次性远程配对码与链接。 */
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

    /** 消费一次性配对码，签发唯一可独立撤销的设备会话令牌。 */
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
        if (!invite.expiresAt().isAfter(now)) {
            return Optional.empty();
        }
        String plainToken = TOKEN_PREFIX + randomHex(TOKEN_BYTES);
        String tokenHash = sha256Hex(plainToken);
        String cleanAgent = clip(userAgent, MAX_USER_AGENT_LENGTH);
        String cleanIp = clip(remoteIp, MAX_IP_LENGTH);
        String resolvedName = resolveDeviceName(deviceName, invite.deviceHint(), cleanAgent);
        String deviceId = "dev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        StoredDevice created =
            new StoredDevice(deviceId, resolvedName, tokenHash, cleanAgent, cleanIp, now, now, false);
        synchronized (deviceLock) {
            List<StoredDevice> devices = new ArrayList<>(loadDevicesLocked());
            devices.add(created);
            trimDevices(devices);
            saveDevicesLocked(devices);
        }
        return Optional.of(new ExchangeResult(plainToken, toView(created)));
    }

    /** 校验远程设备会话令牌，命中有效未撤销设备时更新最近活跃时间与来源信息。 */
    public Optional<DeviceView> authenticate(String rawToken, String remoteIp, String userAgent) {
        String token = extractDeviceToken(rawToken);
        if (token == null) {
            return Optional.empty();
        }
        byte[] expectedHash = sha256Hex(token).getBytes(StandardCharsets.UTF_8);
        Instant now = clock.instant();
        String cleanIp = clip(remoteIp, MAX_IP_LENGTH);
        String cleanAgent = clip(userAgent, MAX_USER_AGENT_LENGTH);
        synchronized (deviceLock) {
            List<StoredDevice> devices = loadDevicesLocked();
            int matchedIndex = findMatchedIndex(devices, expectedHash);
            if (matchedIndex < 0) {
                return Optional.empty();
            }
            StoredDevice current = devices.get(matchedIndex);
            if (current.revoked()) {
                return Optional.empty();
            }
            String nextIp = cleanIp.isEmpty() ? current.remoteIp() : cleanIp;
            String nextAgent = cleanAgent.isEmpty() ? current.userAgent() : cleanAgent;
            if (shouldUpdateMetadata(current, now, nextIp, nextAgent)) {
                StoredDevice updated = new StoredDevice(current.deviceId(), current.name(), current.tokenHash(),
                    nextAgent, nextIp, current.createdAt(), now, false);
                List<StoredDevice> nextList = new ArrayList<>(devices);
                nextList.set(matchedIndex, updated);
                saveDevicesLocked(nextList);
                return Optional.of(toView(updated));
            }
            return Optional.of(toView(current));
        }
    }

    public List<DeviceView> listDevices() {
        synchronized (deviceLock) {
            return loadDevicesLocked().stream().sorted(Comparator.comparing(StoredDevice::revoked)
                .thenComparing(StoredDevice::lastSeenAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(RemoteDeviceTokenService::toView).toList();
        }
    }

    public int activeDeviceCount() {
        synchronized (deviceLock) {
            int active = 0;
            for (StoredDevice device : loadDevicesLocked()) {
                if (!device.revoked()) {
                    active++;
                }
            }
            return active;
        }
    }

    /** 立即撤销指定设备会话；下一次请求即被拒绝。 */
    public boolean revokeDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return false;
        }
        String target = deviceId.strip();
        synchronized (deviceLock) {
            List<StoredDevice> devices = loadDevicesLocked();
            List<StoredDevice> updated = new ArrayList<>(devices.size());
            boolean found = false;
            boolean changed = false;
            for (StoredDevice device : devices) {
                if (target.equals(device.deviceId())) {
                    found = true;
                    if (!device.revoked()) {
                        updated.add(new StoredDevice(device.deviceId(), device.name(), device.tokenHash(),
                            device.userAgent(), device.remoteIp(), device.createdAt(), device.lastSeenAt(), true));
                        changed = true;
                        continue;
                    }
                }
                updated.add(device);
            }
            if (changed) {
                saveDevicesLocked(updated);
            }
            return found;
        }
    }

    public static boolean isDeviceToken(String value) {
        return extractDeviceToken(value) != null;
    }

    private static String extractDeviceToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String stripped = raw.regionMatches(true, 0, "Bearer ", 0, 7) ? raw.substring(7).strip() : raw.strip();
        return stripped.startsWith(TOKEN_PREFIX) && stripped.length() > TOKEN_PREFIX.length() ? stripped : null;
    }

    private static int findMatchedIndex(List<StoredDevice> devices, byte[] candidateHashBytes) {
        int matched = -1;
        for (int i = 0; i < devices.size(); i++) {
            String storedHash = devices.get(i).tokenHash();
            if (storedHash == null || storedHash.isEmpty()) {
                continue;
            }
            if (MessageDigest.isEqual(storedHash.getBytes(StandardCharsets.UTF_8), candidateHashBytes)) {
                matched = i;
            }
        }
        return matched;
    }

    private static boolean shouldUpdateMetadata(StoredDevice current, Instant now, String nextIp, String nextAgent) {
        if (current.lastSeenAt() == null || now.isAfter(current.lastSeenAt())) {
            return true;
        }
        return !Objects.equals(current.remoteIp(), nextIp) || !Objects.equals(current.userAgent(), nextAgent);
    }

    private void prunePendingInvites(Instant now) {
        pendingInvites.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
        while (pendingInvites.size() >= MAX_PENDING_INVITES) {
            String oldestKey = pendingInvites.entrySet().stream()
                .min(Comparator.comparing(entry -> entry.getValue().expiresAt())).map(Entry::getKey).orElse(null);
            if (oldestKey == null) {
                break;
            }
            pendingInvites.remove(oldestKey);
        }
    }

    private List<StoredDevice> loadDevicesLocked() {
        String raw = settingsStore.find(SETTINGS_KEY).orElse("");
        if (raw.equals(cachedRaw)) {
            return cachedDevices;
        }
        if (raw.isBlank()) {
            cachedRaw = raw;
            cachedDevices = List.of();
            return cachedDevices;
        }
        try {
            StoredDevice[] parsed = mapper.readValue(raw, StoredDevice[].class);
            List<StoredDevice> loaded =
                parsed == null ? List.of() : Arrays.stream(parsed).filter(Objects::nonNull).toList();
            cachedRaw = raw;
            cachedDevices = loaded;
            return loaded;
        } catch (RuntimeException e) {
            log.warn("读取远程设备列表失败，回退为空列表: {}", e.getMessage());
            cachedRaw = raw;
            cachedDevices = List.of();
            return cachedDevices;
        }
    }

    private void saveDevicesLocked(List<StoredDevice> devices) {
        String json = mapper.writeValueAsString(devices);
        settingsStore.save(SETTINGS_KEY, json);
        cachedRaw = json;
        cachedDevices = List.copyOf(devices);
    }

    private static void trimDevices(List<StoredDevice> devices) {
        while (devices.size() > MAX_DEVICES) {
            int drop = findDropCandidate(devices);
            if (drop < 0) {
                break;
            }
            devices.remove(drop);
        }
    }

    private static int findDropCandidate(List<StoredDevice> devices) {
        int candidate = -1;
        for (int i = 0; i < devices.size(); i++) {
            StoredDevice current = devices.get(i);
            if (candidate < 0) {
                candidate = i;
                continue;
            }
            StoredDevice best = devices.get(candidate);
            if (current.revoked() != best.revoked()) {
                if (current.revoked()) {
                    candidate = i;
                }
            } else if (compareInstant(current.lastSeenAt(), best.lastSeenAt()) < 0) {
                candidate = i;
            }
        }
        return candidate;
    }

    private static int compareInstant(Instant a, Instant b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        return a.compareTo(b);
    }

    private static DeviceView toView(StoredDevice stored) {
        return new DeviceView(stored.deviceId(), stored.name(), stored.userAgent(), stored.remoteIp(),
            stored.createdAt(), stored.lastSeenAt(), stored.revoked());
    }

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

    private static String inferNameFromUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "远程浏览器";
        }
        String lower = userAgent.toLowerCase(Locale.ROOT);
        String os = detectOs(lower);
        String browser = detectBrowser(lower);
        if (os.isEmpty() && browser.isEmpty()) {
            return "远程浏览器";
        }
        if (os.isEmpty()) {
            return browser;
        }
        return browser.isEmpty() ? os : os + " · " + browser;
    }

    private static String detectOs(String lower) {
        if (lower.contains("iphone")) {
            return "iPhone";
        }
        if (lower.contains("ipad")) {
            return "iPad";
        }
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

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }
}
