package com.pilot.server.browser;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** 浏览器多账号隔离档案与会话下载抽屉存储（独立于用户系统 Chrome，落盘在 {@code <browserHome>/profiles/}）。 */
@Service
@Slf4j
public class BrowserProfileService {
    public static final String DEFAULT_PROFILE_ID = "default";
    private static final int MAX_PROFILES = 32;
    private static final int MAX_DOWNLOADS = 50;
    private static final Pattern SAFE_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");
    private static final Pattern SAFE_HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");
    private static final Pattern NON_SEGMENT = Pattern.compile("[^a-z0-9_-]+");

    public record BrowserProfile(String id, String label, Instant createdAt, Instant lastUsedAt,
        boolean hasStorageState) {
    }

    public record ProfileCatalog(List<BrowserProfile> profiles, String activeProfileId,
        Map<String, String> siteBindings) {
    }

    public record DownloadRecord(String id, String filename, String url, String savedPath, long bytes, String mime,
        String state, String securityStatus, String securityReason, String timestamp) {
    }

    private final Path browserHomeDir;
    private final Path profilesRoot;
    private final Path catalogFile;
    private final ObjectMapper mapper;
    private final Object lock = new Object();
    private final LinkedHashMap<String, BrowserProfile> profiles = new LinkedHashMap<>();
    private final Map<String, String> siteBindings = new LinkedHashMap<>();
    private final ConcurrentMap<String, List<DownloadRecord>> downloads = new ConcurrentHashMap<>();
    private String activeProfileId = DEFAULT_PROFILE_ID;

    @Autowired
    public BrowserProfileService(BrowserHome browserHome, ObjectMapper mapper) {
        this(browserHome.directory(), mapper);
    }

    public BrowserProfileService(Path browserHomeDir, ObjectMapper mapper) {
        this.browserHomeDir = browserHomeDir.toAbsolutePath().normalize();
        this.profilesRoot = this.browserHomeDir.resolve("profiles").normalize();
        this.catalogFile = this.profilesRoot.resolve("profiles.json").normalize();
        this.mapper = mapper;
        loadCatalog();
    }

    public Path browserHomeDirectory() {
        return browserHomeDir;
    }

    public ProfileCatalog catalog() {
        synchronized (lock) {
            ensureDefault();
            return new ProfileCatalog(
                profiles.values().stream()
                    .map(p -> new BrowserProfile(p.id(), p.label(), p.createdAt(), p.lastUsedAt(),
                        Files.isRegularFile(storageStatePath(p.id()))))
                    .toList(),
                activeProfileId, Map.copyOf(siteBindings));
        }
    }

    public BrowserProfile createProfile(String rawId, String rawLabel, List<String> sites) {
        String id = validateProfileId(rawId);
        String raw = Copies.trimmedOr(rawLabel, id);
        synchronized (lock) {
            ensureDefault();
            Checks.isTrue(!profiles.containsKey(id), () -> new IllegalArgumentException("账号档案已存在：" + id));
            Checks.isTrue(profiles.size() < MAX_PROFILES,
                () -> new IllegalArgumentException("账号档案数量已达上限（最多 " + MAX_PROFILES + " 个）"));
            try {
                Files.createDirectories(profileDirectory(id));
            } catch (IOException e) {
                throw new IllegalStateException("创建浏览器档案目录失败：" + e.getMessage(), e);
            }
            Instant now = Instant.now();
            BrowserProfile created = new BrowserProfile(id, raw.substring(0, Math.min(48, raw.length())), now, now,
                Files.isRegularFile(storageStatePath(id)));
            profiles.put(id, created);
            Copies.list(sites).stream().map(BrowserProfileService::normalizeHost).filter(h -> !h.isEmpty())
                .forEach(h -> siteBindings.put(h, id));
            persistCatalog();
            return created;
        }
    }

    public Map<String, String> bindSite(String rawProfileId, String rawHostOrUrl) {
        String id = validateProfileId(rawProfileId);
        String host = normalizeHost(rawHostOrUrl);
        Checks.isTrue(!host.isEmpty(), () -> new IllegalArgumentException("请输入有效的站点域名或地址"));
        synchronized (lock) {
            touchLocked(id);
            siteBindings.put(host, id);
            persistCatalog();
            return Map.copyOf(siteBindings);
        }
    }

    public String resolveProfileForHost(String rawHostOrUrl) {
        synchronized (lock) {
            ensureDefault();
            for (String host = normalizeHost(rawHostOrUrl); !host.isEmpty();) {
                String matched = siteBindings.get(host);
                if (matched != null && profiles.containsKey(matched)) {
                    return matched;
                }
                int dot = host.indexOf('.');
                host = dot > 0 && dot < host.length() - 1 ? host.substring(dot + 1) : "";
            }
            return activeProfileId;
        }
    }

    public String setActiveProfile(String rawProfileId) {
        String id = validateProfileId(rawProfileId);
        synchronized (lock) {
            touchLocked(id);
            activeProfileId = id;
            persistCatalog();
            return activeProfileId;
        }
    }

    public boolean deleteProfile(String rawProfileId) {
        String id = validateProfileId(rawProfileId);
        Checks.isTrue(!DEFAULT_PROFILE_ID.equals(id), () -> new IllegalArgumentException("默认档案不能删除"));
        Path dir;
        synchronized (lock) {
            ensureDefault();
            if (!profiles.containsKey(id)) {
                return false;
            }
            dir = profileDirectory(id);
            profiles.remove(id);
            siteBindings.entrySet().removeIf(entry -> id.equals(entry.getValue()));
            activeProfileId = id.equals(activeProfileId) ? DEFAULT_PROFILE_ID : activeProfileId;
            persistCatalog();
        }
        try {
            FileTrees.deleteIfExists(dir);
        } catch (IOException e) {
            log.warn("清理浏览器档案目录失败（{}）：{}", dir, e.getMessage());
        }
        return true;
    }

    public String requireExistingProfileId(String rawId) {
        String id = validateProfileId(rawId);
        synchronized (lock) {
            ensureDefault();
            Checks.isNotNull(profiles.get(id), () -> new IllegalStateException("找不到账号档案：" + id));
            return id;
        }
    }

    public Path profileDirectory(String rawProfileId) {
        return containedChild(profilesRoot, validateProfileId(rawProfileId), "档案目录越界，已拒绝：" + rawProfileId);
    }

    public Path storageStatePath(String rawProfileId) {
        return profileDirectory(rawProfileId).resolve("storage-state.json").normalize();
    }

    public Path sessionDownloadsDir(String sessionId) {
        String safe = NON_SEGMENT.matcher(Copies.trimmed(sessionId).toLowerCase(Locale.ROOT)).replaceAll("-")
            .replaceAll("^-+|-+$", "");
        String leaf = safe.isEmpty() ? DEFAULT_PROFILE_ID : safe.substring(0, Math.min(48, safe.length()));
        return containedChild(browserHomeDir.resolve("downloads").normalize(), leaf, "会话下载目录越界");
    }

    public List<DownloadRecord> listDownloads(String sessionId) {
        return downloads.getOrDefault(Copies.trimmed(sessionId), List.of());
    }

    public void recordDownload(String sessionId, DownloadRecord record) {
        mergeDownloads(sessionId, record == null ? List.of() : List.of(record));
    }

    public List<DownloadRecord> mergeSidecarDownloadsJson(String sessionId, String rawJson) {
        JsonNode arr = readJson(rawJson).path("downloads");
        List<DownloadRecord> parsed = new ArrayList<>();
        if (arr.isArray()) {
            arr.forEach(n -> parsed.add(mapper.convertValue(n, DownloadRecord.class)));
        }
        return parsed.isEmpty() ? listDownloads(sessionId) : mergeDownloads(sessionId, parsed);
    }

    public List<DownloadRecord> mergeDownloads(String sessionId, List<DownloadRecord> incoming) {
        String key = Copies.trimmed(sessionId);
        return key.isEmpty() ? List.of() : downloads.compute(key, (ignored, existing) -> {
            Map<String, DownloadRecord> merged = new LinkedHashMap<>();
            List<DownloadRecord> all = new ArrayList<>(Copies.list(incoming));
            all.addAll(Copies.list(existing));
            all.stream().filter(i -> i != null).forEach(i -> merged
                .putIfAbsent(Copies.trimmed(i.id()).isEmpty() ? i.filename() + ":" + i.timestamp() : i.id(), i));
            return merged.values().stream().limit(MAX_DOWNLOADS).toList();
        });
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> parseJsonObject(String raw) {
        JsonNode node = readJson(raw);
        return node.isObject() ? mapper.convertValue(node, LinkedHashMap.class) : new LinkedHashMap<>();
    }

    public static String validateProfileId(String rawId) {
        String candidate = Copies.trimmed(rawId);
        Checks.isTrue(SAFE_ID.matcher(candidate).matches(),
            () -> new IllegalArgumentException("无效的档案 ID（仅允许小写字母、数字、下划线或连字符，长度 1-32）"));
        return candidate;
    }

    public static String normalizeHost(String raw) {
        String text = Copies.trimmed(raw);
        if (text.isEmpty()) {
            return "";
        }
        try {
            String host = URI.create(text.contains("://") ? text : "http://" + text).getHost();
            String clean = host == null ? "" : host.strip().toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
            return "localhost".equals(clean) || SAFE_HOST.matcher(clean).matches() ? clean : "";
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    public static String normalizeHttpOrigin(String raw) {
        try {
            URI uri = URI.create(Copies.trimmed(raw));
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (uri.getHost() == null || (!"http".equals(scheme) && !"https".equals(scheme))) {
                return "";
            }
            int port = uri.getPort();
            boolean def = port < 0 || ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (def ? "" : ":" + port);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static Path containedChild(Path root, String leaf, String message) {
        Path resolved = root.resolve(leaf).normalize();
        Checks.isTrue(resolved.startsWith(root) && !resolved.equals(root), () -> new IllegalArgumentException(message));
        return resolved;
    }

    private JsonNode readJson(String raw) {
        try {
            return raw != null && raw.startsWith("{") ? mapper.readTree(raw) : mapper.createObjectNode();
        } catch (RuntimeException ignored) {
            return mapper.createObjectNode();
        }
    }

    private void loadCatalog() {
        synchronized (lock) {
            if (Files.isRegularFile(catalogFile)) {
                try {
                    ProfileCatalog s =
                        mapper.readValue(Files.readString(catalogFile, StandardCharsets.UTF_8), ProfileCatalog.class);
                    Copies.list(s.profiles()).stream().filter(p -> SAFE_ID.matcher(Copies.trimmed(p.id())).matches())
                        .forEach(p -> profiles.put(Copies.trimmed(p.id()),
                            new BrowserProfile(Copies.trimmed(p.id()), Copies.trimmedOr(p.label(), p.id()),
                                p.createdAt() == null ? Instant.now() : p.createdAt(),
                                p.lastUsedAt() == null ? Instant.now() : p.lastUsedAt(), false)));
                    Copies.map(s.siteBindings()).forEach((k, v) -> {
                        if (!normalizeHost(k).isEmpty() && profiles.containsKey(Copies.trimmed(v))) {
                            siteBindings.put(normalizeHost(k), Copies.trimmed(v));
                        }
                    });
                    activeProfileId = Copies.trimmedOr(s.activeProfileId(), DEFAULT_PROFILE_ID);
                } catch (IOException | RuntimeException e) {
                    log.warn("读取浏览器档案清单失败，回落至默认档案（{}）：{}", catalogFile, e.getMessage());
                }
            }
            ensureDefault();
        }
    }

    private void touchLocked(String id) {
        ensureDefault();
        BrowserProfile cur = Checks.isNotNull(profiles.get(id), () -> new IllegalStateException("找不到账号档案：" + id));
        profiles.put(id, new BrowserProfile(cur.id(), cur.label(), cur.createdAt(), Instant.now(), false));
    }

    private void ensureDefault() {
        if (!profiles.containsKey(DEFAULT_PROFILE_ID)) {
            Instant now = Instant.now();
            profiles.putFirst(DEFAULT_PROFILE_ID, new BrowserProfile(DEFAULT_PROFILE_ID, "默认", now, now, false));
        }
        activeProfileId = profiles.containsKey(activeProfileId) ? activeProfileId : DEFAULT_PROFILE_ID;
    }

    private void persistCatalog() {
        try {
            FileTrees.writeAtomic(catalogFile,
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    new ProfileCatalog(List.copyOf(profiles.values()), activeProfileId, Map.copyOf(siteBindings)))
                    + "\n");
        } catch (IOException e) {
            throw new IllegalStateException("写入浏览器档案配置失败：" + e.getMessage(), e);
        }
    }
}
