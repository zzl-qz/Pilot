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

/**
 * 浏览器多账号隔离档案与会话下载抽屉存储：独立于用户系统 Chrome，落盘在 browserHome/profiles 目录下。
 */
@Service
@Slf4j
public class BrowserProfileService {

    public static final String DEFAULT_PROFILE_ID = "default"; // 默认不可删除账号档案 ID

    private static final int MAX_PROFILES = 32; // 最大隔离档案数量
    private static final int MAX_DOWNLOADS = 50; // 单会话保留的最大下载记录条数
    private static final Pattern SAFE_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$"); // 合法档案 ID
    private static final Pattern SAFE_HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$"); // 合法主机名
    private static final Pattern NON_SEGMENT = Pattern.compile("[^a-z0-9_-]+"); // 下载目录名非法字符

    public record BrowserProfile(String id, String label, Instant createdAt, Instant lastUsedAt,
        boolean hasStorageState) {
    }

    public record ProfileCatalog(List<BrowserProfile> profiles, String activeProfileId,
        Map<String, String> siteBindings) {
    }

    public record DownloadRecord(String id, String filename, String url, String savedPath, long bytes, String mime,
        String state, String securityStatus, String securityReason, String timestamp) {
    }

    private final Path browserHomeDir; // 浏览器运行根目录
    private final Path profilesRoot; // 多账号档案根目录
    private final Path catalogFile; // 档案清单持久化文件
    private final ObjectMapper mapper; // JSON 编解码器
    private final Object lock = new Object(); // 档案读写互斥锁
    private final LinkedHashMap<String, BrowserProfile> profiles = new LinkedHashMap<>(); // 有序账号档案表
    private final Map<String, String> siteBindings = new LinkedHashMap<>(); // 域名到档案 ID 绑定表
    private final ConcurrentMap<String, List<DownloadRecord>> downloads = new ConcurrentHashMap<>(); // 会话下载抽屉缓存
    private String activeProfileId = DEFAULT_PROFILE_ID; // 当前激活的默认档案 ID

    @Autowired
    public BrowserProfileService(BrowserHome browserHome, ObjectMapper mapper) {
        this(Checks.isNotNull(browserHome, "BrowserHome 不能为空").directory(), mapper);
    }

    public BrowserProfileService(Path browserHomeDir, ObjectMapper mapper) {
        this.browserHomeDir = Checks.isNotNull(browserHomeDir, "浏览器运行目录不能为空").toAbsolutePath().normalize();
        this.profilesRoot = this.browserHomeDir.resolve("profiles").normalize();
        this.catalogFile = this.profilesRoot.resolve("profiles.json").normalize();
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        loadCatalog();
    }

    public Path browserHomeDirectory() {
        return browserHomeDir;
    }

    /** 返回全部账号档案、当前激活档案与站点绑定快照（实时探测 storage-state.json 存在性） */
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

    /** 创建新的隔离账号档案并可选绑定初始站点域名列表 */
    public BrowserProfile createProfile(String rawId, String rawLabel, List<String> sites) {
        String id = validateProfileId(rawId);
        String raw = Copies.trimmedOr(rawLabel, id);
        synchronized (lock) {
            // 检查重名和创建档案放在同一把锁里，避免两个请求同时占用一个名字。
            ensureDefault();
            Checks.isTrue(!profiles.containsKey(id), "账号档案已存在：" + id);
            Checks.isTrue(profiles.size() < MAX_PROFILES, "账号档案数量已达上限（最多 " + MAX_PROFILES + " 个）");
            try {
                Files.createDirectories(profileDirectory(id));
            } catch (IOException e) {
                throw new IllegalStateException("创建浏览器档案目录失败：" + e.getMessage(), e);
            }
            Instant now = Instant.now();
            BrowserProfile created = new BrowserProfile(id, raw.substring(0, Math.min(48, raw.length())), now, now,
                Files.isRegularFile(storageStatePath(id)));
            profiles.put(id, created);
            // 站点绑定跟新档案一起保存，重启后才能按站点选回账号。
            Copies.list(sites).stream().map(BrowserProfileService::normalizeHost).filter(h -> !h.isEmpty())
                .forEach(h -> siteBindings.put(h, id));
            persistCatalog();
            return created;
        }
    }

    /** 将指定域名绑定到已存在的账号档案 */
    public Map<String, String> bindSite(String rawProfileId, String rawHostOrUrl) {
        String id = validateProfileId(rawProfileId);
        String host = normalizeHost(rawHostOrUrl);
        Checks.isTrue(!host.isEmpty(), "请输入有效的站点域名或地址");
        synchronized (lock) {
            touchLocked(id);
            siteBindings.put(host, id);
            persistCatalog();
            return Map.copyOf(siteBindings);
        }
    }

    /** 按域名逐级回退匹配绑定档案，未命中时返回当前激活档案 */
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

    /** 切换当前激活档案并刷新最近使用时间 */
    public String setActiveProfile(String rawProfileId) {
        String id = validateProfileId(rawProfileId);
        synchronized (lock) {
            touchLocked(id);
            activeProfileId = id;
            persistCatalog();
            return activeProfileId;
        }
    }

    /** 删除指定非默认档案及其孤立目录，并清理关联站点绑定 */
    public boolean deleteProfile(String rawProfileId) {
        String id = validateProfileId(rawProfileId);
        Checks.isTrue(!DEFAULT_PROFILE_ID.equals(id), "默认档案不能删除");
        Path dir;
        synchronized (lock) {
            ensureDefault();
            if (!profiles.containsKey(id)) {
                return false;
            }
            dir = profileDirectory(id);
            profiles.remove(id);
            // 删掉账号后，站点和当前选择都不能再指向这个账号。
            siteBindings.entrySet().removeIf(entry -> id.equals(entry.getValue()));
            activeProfileId = id.equals(activeProfileId) ? DEFAULT_PROFILE_ID : activeProfileId;
            persistCatalog();
        }
        // 先让清单生效，再在锁外清磁盘，清理失败单独留日志。
        try {
            FileTrees.deleteIfExists(dir);
        } catch (IOException e) {
            log.warn("清理浏览器档案目录失败（{}）：{}", dir, e.getMessage());
        }
        return true;
    }

    /** 校验档案 ID 合法且存在，不存在时抛出 IllegalStateException */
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

    /** 会话号先处理成单个目录名，下载文件要留在浏览器的下载目录里。 */
    public Path sessionDownloadsDir(String sessionId) {
        String collapsed = NON_SEGMENT.matcher(Copies.trimmed(sessionId).toLowerCase(Locale.ROOT)).replaceAll("-");
        String safe = stripEdgeChar(collapsed, '-');
        String leaf = safe.isEmpty() ? DEFAULT_PROFILE_ID : safe.substring(0, Math.min(48, safe.length()));
        return containedChild(browserHomeDir.resolve("downloads").normalize(), leaf, "会话下载目录越界");
    }

    public List<DownloadRecord> listDownloads(String sessionId) {
        return downloads.getOrDefault(Copies.trimmed(sessionId), List.of());
    }

    public void recordDownload(String sessionId, DownloadRecord record) {
        mergeDownloads(sessionId, record == null ? List.of() : List.of(record));
    }

    /** 浏览器没返回新的下载项时，页面还要能看到以前的记录。 */
    public List<DownloadRecord> mergeSidecarDownloadsJson(String sessionId, String rawJson) {
        JsonNode arr = readJson(rawJson).path("downloads");
        List<DownloadRecord> parsed = new ArrayList<>();
        if (arr.isArray()) {
            arr.forEach(n -> parsed.add(mapper.convertValue(n, DownloadRecord.class)));
        }
        return parsed.isEmpty() ? listDownloads(sessionId) : mergeDownloads(sessionId, parsed);
    }

    /** 按下载编号合并，同一项没编号时改用文件名和时间区分。 */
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

    /** 档案 ID 同时用作目录名，和用户看到的显示名称分开限制。 */
    public static String validateProfileId(String rawId) {
        String candidate = Copies.trimmed(rawId);
        Checks.isTrue(SAFE_ID.matcher(candidate).matches(), "无效的档案 ID（仅允许小写字母、数字、下划线或连字符，长度 1-32）");
        return candidate;
    }

    /** 绑定账号只看主机名，用户粘贴一整个网址也可以。 */
    public static String normalizeHost(String raw) {
        String text = Copies.trimmed(raw);
        if (text.isEmpty()) {
            return "";
        }
        try {
            String host = URI.create(text.contains("://") ? text : "http://" + text).getHost();
            String clean = host == null ? "" : stripTrailingChar(host.strip().toLowerCase(Locale.ROOT), '.');
            return "localhost".equals(clean) || SAFE_HOST.matcher(clean).matches() ? clean : "";
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    /** 保留协议和非默认端口，去掉路径和参数，让同一站点得到同一个来源地址。 */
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

    /** 目录名不能指回根目录本身，也不能走到根目录外。 */
    private static Path containedChild(Path root, String leaf, String message) {
        Path resolved = root.resolve(leaf).normalize();
        Checks.isTrue(resolved.startsWith(root) && !resolved.equals(root), message);
        return resolved;
    }

    private static String stripEdgeChar(String text, char target) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == target) {
            start++;
        }
        while (end > start && text.charAt(end - 1) == target) {
            end--;
        }
        return text.substring(start, end);
    }

    private static String stripTrailingChar(String text, char target) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == target) {
            end--;
        }
        return text.substring(0, end);
    }

    /** 浏览器可能只回了一句说明，读不成对象时让调用方按空结果处理。 */
    private JsonNode readJson(String raw) {
        try {
            return raw != null && raw.startsWith("{") ? mapper.readTree(raw) : mapper.createObjectNode();
        } catch (RuntimeException ignored) {
            return mapper.createObjectNode();
        }
    }

    /** 第一次运行或清单损坏时也要有可选的默认档案。 */
    private void loadCatalog() {
        synchronized (lock) {
            readCatalogLocked();
            ensureDefault();
        }
    }

    private void readCatalogLocked() {
        if (!Files.isRegularFile(catalogFile)) return;
        try {
            ProfileCatalog s =
                mapper.readValue(Files.readString(catalogFile, StandardCharsets.UTF_8), ProfileCatalog.class);
            applyLoadedCatalogLocked(s);
        } catch (IOException | RuntimeException e) {
            log.warn("读取浏览器档案清单失败，回落至默认档案（{}）：{}", catalogFile, e.getMessage());
        }
    }

    /** 还原清单时先把有效账号找齐，再恢复它们的站点绑定。 */
    private void applyLoadedCatalogLocked(ProfileCatalog s) {
        for (BrowserProfile p : Copies.list(s.profiles())) {
            String id = Copies.trimmed(p.id());
            // 磁盘里的编号同样要检查，不能把任意字符串拿来拼路径。
            if (!SAFE_ID.matcher(id).matches()) continue;
            profiles.put(id, new BrowserProfile(id, Copies.trimmedOr(p.label(), p.id()),
                p.createdAt() == null ? Instant.now() : p.createdAt(),
                p.lastUsedAt() == null ? Instant.now() : p.lastUsedAt(), false));
        }
        for (Map.Entry<String, String> entry : Copies.map(s.siteBindings()).entrySet()) {
            String normalizedHost = normalizeHost(entry.getKey());
            String targetProfile = Copies.trimmed(entry.getValue());
            // 清单里可能还留着已经删除的账号，这种绑定不要带回来。
            if (normalizedHost.isEmpty() || !profiles.containsKey(targetProfile)) continue;
            siteBindings.put(normalizedHost, targetProfile);
        }
        activeProfileId = Copies.trimmedOr(s.activeProfileId(), DEFAULT_PROFILE_ID);
    }

    private void touchLocked(String id) {
        ensureDefault();
        BrowserProfile cur = Checks.isNotNull(profiles.get(id), () -> new IllegalStateException("找不到账号档案：" + id));
        profiles.put(id, new BrowserProfile(cur.id(), cur.label(), cur.createdAt(), Instant.now(), false));
    }

    /** 旧账号已不存在时，把当前选择切回默认档案。 */
    private void ensureDefault() {
        if (!profiles.containsKey(DEFAULT_PROFILE_ID)) {
            Instant now = Instant.now();
            profiles.putFirst(DEFAULT_PROFILE_ID, new BrowserProfile(DEFAULT_PROFILE_ID, "默认", now, now, false));
        }
        activeProfileId = profiles.containsKey(activeProfileId) ? activeProfileId : DEFAULT_PROFILE_ID;
    }

    /** 账号列表、当前选择和站点绑定一起写，避免重启后对不上。 */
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
