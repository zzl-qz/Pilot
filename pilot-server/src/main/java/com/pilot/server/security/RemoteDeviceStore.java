package com.pilot.server.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 远程设备令牌哈希仓储：负责 SettingsStore 读写缓存、常量时间哈希匹配、活跃元数据刷新、撤销与容量淘汰。
 */
@Slf4j
class RemoteDeviceStore {

    private static final int MAX_DEVICES = 64; // 持久化保留的最大远程设备记录数

    private final SettingsStore settingsStore; // 键值设置存储（键 remote.devices）
    private final ObjectMapper mapper; // 设备列表 JSON 编解码器
    private final Object deviceLock = new Object(); // 保护缓存与读写一致性
    private String cachedRaw; // 最近一次成功解析或写入的原始 JSON
    private List<StoredDevice> cachedDevices = List.of(); // 与 cachedRaw 对应的只读设备快照

    @Getter
    @Setter
    static class StoredDevice {
        private String deviceId; // 设备唯一标识
        private String name; // 设备展示名称
        private String tokenHash; // 设备令牌 SHA-256 十六进制哈希
        private String userAgent; // 最近一次请求的 User-Agent
        private String remoteIp; // 最近一次请求的来源 IP
        private Instant createdAt; // 首次配对签发时间
        private Instant lastSeenAt; // 最近一次活跃时间
        private boolean revoked; // 是否已被撤销

        public StoredDevice() {
        }

        StoredDevice(String deviceId, String name, String tokenHash, String userAgent, String remoteIp,
            Instant createdAt, Instant lastSeenAt, boolean revoked) {
            this.deviceId = deviceId;
            this.name = name;
            this.tokenHash = tokenHash;
            this.userAgent = userAgent;
            this.remoteIp = remoteIp;
            this.createdAt = createdAt;
            this.lastSeenAt = lastSeenAt;
            this.revoked = revoked;
        }
    }

    RemoteDeviceStore(SettingsStore settingsStore, ObjectMapper mapper) {
        this.settingsStore = Checks.isNotNull(settingsStore, "settingsStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 新增一条已配对设备记录并按容量上限裁剪历史记录 */
    RemoteDeviceTokenService.DeviceView registerDevice(String deviceId, String name, String tokenHash, String userAgent,
        String remoteIp, Instant now) {
        StoredDevice created = new StoredDevice(deviceId, name, tokenHash, userAgent, remoteIp, now, now, false);
        synchronized (deviceLock) {
            List<StoredDevice> devices = new ArrayList<>(loadDevicesLocked());
            devices.add(created);
            trimDevices(devices);
            saveDevicesLocked(devices);
        }
        return toView(created);
    }

    /** 常量时间匹配设备令牌哈希；命中未撤销设备时按需更新最近活跃时间与来源信息 */
    Optional<RemoteDeviceTokenService.DeviceView> authenticate(byte[] expectedHash, Instant now, String cleanIp,
        String cleanAgent) {
        synchronized (deviceLock) {
            List<StoredDevice> devices = loadDevicesLocked();
            int matchedIndex = findMatchedIndex(devices, expectedHash);
            if (matchedIndex < 0) {
                return Optional.empty();
            }
            StoredDevice current = devices.get(matchedIndex);
            // 凭据能对上也要再看撤销状态，已退出的设备不能靠旧令牌重新登录。
            if (current.isRevoked()) {
                return Optional.empty();
            }
            // 这次请求没带地址或浏览器信息时，保留上次记录的值。
            String nextIp = cleanIp.isEmpty() ? current.getRemoteIp() : cleanIp;
            String nextAgent = cleanAgent.isEmpty() ? current.getUserAgent() : cleanAgent;
            if (!shouldUpdateMetadata(current, now, nextIp, nextAgent)) return Optional.of(toView(current));
            StoredDevice updated = new StoredDevice(current.getDeviceId(), current.getName(),
                current.getTokenHash(), nextAgent, nextIp, current.getCreatedAt(), now, false);
            List<StoredDevice> nextList = new ArrayList<>(devices);
            nextList.set(matchedIndex, updated);
            saveDevicesLocked(nextList);
            return Optional.of(toView(updated));
        }
    }

    /** 返回按「未撤销优先 + 最近活跃倒序」排序的设备视图列表 */
    List<RemoteDeviceTokenService.DeviceView> listDevices() {
        synchronized (deviceLock) {
            return loadDevicesLocked().stream().sorted(Comparator.comparing(StoredDevice::isRevoked)
                .thenComparing(StoredDevice::getLastSeenAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(RemoteDeviceStore::toView).toList();
        }
    }

    /** 统计当前未撤销的活跃远程设备数量 */
    int activeDeviceCount() {
        synchronized (deviceLock) {
            int active = 0;
            for (StoredDevice device : loadDevicesLocked()) {
                if (!device.isRevoked()) {
                    active++;
                }
            }
            return active;
        }
    }

    /** 将指定设备标记为已撤销；返回是否找到该设备 */
    boolean revokeDevice(String deviceId) {
        synchronized (deviceLock) {
            List<StoredDevice> devices = loadDevicesLocked();
            List<StoredDevice> updated = new ArrayList<>(devices.size());
            boolean found = false;
            boolean changed = false;
            for (StoredDevice device : devices) {
                if (!deviceId.equals(device.getDeviceId())) {
                    updated.add(device);
                    continue;
                }
                // 已经撤销过也算找到了设备，但不必把原记录再写一次。
                found = true;
                if (device.isRevoked()) {
                    updated.add(device);
                    continue;
                }
                updated.add(markRevoked(device));
                changed = true;
            }
            if (changed) saveDevicesLocked(updated);
            return found;
        }
    }

    private static StoredDevice markRevoked(StoredDevice device) {
        return new StoredDevice(device.getDeviceId(), device.getName(), device.getTokenHash(), device.getUserAgent(),
            device.getRemoteIp(), device.getCreatedAt(), device.getLastSeenAt(), true);
    }

    /** 从设置里取回设备列表，只有原始记录没变时才使用上次的解析结果。 */
    private List<StoredDevice> loadDevicesLocked() {
        String raw = settingsStore.find(RemoteDeviceTokenService.SETTINGS_KEY).orElse("");
        if (raw.equals(cachedRaw)) {
            return cachedDevices;
        }
        // 设置已被清空时，内存里也不能继续认可原来的设备。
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
            // 损坏的数据不能用来授权，也不能退回加载之前的旧令牌。
            log.warn("读取远程设备列表失败，回退为空列表: {}", e.getMessage());
            cachedRaw = raw;
            cachedDevices = List.of();
            return cachedDevices;
        }
    }

    /** 先保存设备记录，再同步更新内存里的原文和解析结果。 */
    private void saveDevicesLocked(List<StoredDevice> devices) {
        String json = mapper.writeValueAsString(devices);
        settingsStore.save(RemoteDeviceTokenService.SETTINGS_KEY, json);
        cachedRaw = json;
        cachedDevices = List.copyOf(devices);
    }

    /** 找到对应设备后也继续比较，避免因提前返回暴露它在列表中的位置。 */
    private static int findMatchedIndex(List<StoredDevice> devices, byte[] candidateHashBytes) {
        int matched = -1;
        for (int i = 0; i < devices.size(); i++) {
            String storedHash = devices.get(i).getTokenHash();
            if (storedHash == null || storedHash.isEmpty()) {
                continue;
            }
            if (MessageDigest.isEqual(storedHash.getBytes(StandardCharsets.UTF_8), candidateHashBytes)) {
                matched = i;
            }
        }
        return matched;
    }

    /** 时间没往前走时，设备地址或浏览器信息变化也值得记下来。 */
    private static boolean shouldUpdateMetadata(StoredDevice current, Instant now, String nextIp, String nextAgent) {
        if (current.getLastSeenAt() == null || now.isAfter(current.getLastSeenAt())) {
            return true;
        }
        return !Objects.equals(current.getRemoteIp(), nextIp) || !Objects.equals(current.getUserAgent(), nextAgent);
    }

    /** 超过设备数量限制时，按撤销状态和最近使用时间逐个腾出位置。 */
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
            if (shouldDropBefore(current, best)) candidate = i;
        }
        return candidate;
    }

    /** 先移除已经撤销的设备，状态相同再看哪台更久没用。 */
    private static boolean shouldDropBefore(StoredDevice current, StoredDevice best) {
        if (current.isRevoked() != best.isRevoked()) return current.isRevoked();
        return compareInstant(current.getLastSeenAt(), best.getLastSeenAt()) < 0;
    }

    /** 没有访问记录的设备排在已有记录的设备前面。 */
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

    /** 给页面看的设备信息不包含令牌及其摘要。 */
    private static RemoteDeviceTokenService.DeviceView toView(StoredDevice stored) {
        return new RemoteDeviceTokenService.DeviceView(stored.getDeviceId(), stored.getName(), stored.getUserAgent(),
            stored.getRemoteIp(), stored.getCreatedAt(), stored.getLastSeenAt(), stored.isRevoked());
    }
}
