package com.pilot.core.tool.code;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Repo Map 单文件增量解析缓存：按规范化路径缓存 (mtime, size, contentHash, racy) 与纯静态解析产物，
 * 避免跨 run 重复扫描未改动文件并防范同时间戳快速覆写导致的陈旧命中
 */
class RepoMapCache {

    static final int DEFAULT_CAPACITY = 4_096; // 默认最大缓存文件数
    private static final long RACY_WINDOW_MILLIS = 2_000L; // 同时间戳快速覆写复核窗口（毫秒）
    private static final boolean WINDOWS = HostOs.isWindows(); // 是否 Windows 大小写不敏感路径
    private static final RepoMapCache SHARED = new RepoMapCache(DEFAULT_CAPACITY, System::currentTimeMillis); // 进程共享实例

    @FunctionalInterface
    interface FileParser {

        ParsedContent parse(String ext, byte[] bytes);
    }

    /**
     * 单文件静态解析产物（不含任何权限作用域状态）
     */
    @Getter
    static class ParsedContent {

        private final int lineCount; // 文件总行数
        private final List<FileOutline.Symbol> symbols; // 提取到的结构符号列表
        private final Set<String> identifiers; // 去重代码标识符集合
        private final List<RouteExtractor.RouteEndpoint> routes; // 提取到的 HTTP 路由列表
        private final Set<RouteExtractor.ArchRole> roles; // 识别到的架构角色集合

        ParsedContent(int lineCount, List<FileOutline.Symbol> symbols, Set<String> identifiers,
                      List<RouteExtractor.RouteEndpoint> routes, Set<RouteExtractor.ArchRole> roles) {
            this.lineCount = lineCount;
            this.symbols = symbols;
            this.identifiers = identifiers;
            this.routes = routes;
            this.roles = roles;
        }
    }

    /**
     * 带文件元信息与内容哈希的缓存条目
     */
    @Getter
    static class ParsedFile {

        private final FileTime lastModified; // 文件最后修改时间
        private final long size; // 文件字节数
        private final long contentHash; // FNV-1a 64 位内容哈希
        private final boolean racy; // 写入时是否处于 racy 时间窗口内
        private final int lineCount; // 文件总行数
        private final List<FileOutline.Symbol> symbols; // 提取到的结构符号列表
        private final Set<String> identifiers; // 去重代码标识符集合
        private final List<RouteExtractor.RouteEndpoint> routes; // 提取到的 HTTP 路由列表
        private final Set<RouteExtractor.ArchRole> roles; // 识别到的架构角色集合

        ParsedFile(FileTime lastModified, long size, long contentHash, boolean racy, int lineCount,
                   List<FileOutline.Symbol> symbols, Set<String> identifiers,
                   List<RouteExtractor.RouteEndpoint> routes, Set<RouteExtractor.ArchRole> roles) {
            this.lastModified = lastModified;
            this.size = size;
            this.contentHash = contentHash;
            this.racy = racy;
            this.lineCount = lineCount;
            this.symbols = symbols;
            this.identifiers = identifiers;
            this.routes = routes;
            this.roles = roles;
        }
    }

    private final Map<String, ParsedFile> entries; // LRU 缓存表（外部通过 synchronized 保护）
    private final LongSupplier clockMillis; // 当前毫秒时钟（测试可注入）
    private final AtomicLong hits = new AtomicLong(); // 缓存命中次数
    private final AtomicLong misses = new AtomicLong(); // 缓存未命中次数

    RepoMapCache(int capacity) {
        this(capacity, System::currentTimeMillis);
    }

    RepoMapCache(int capacity, LongSupplier clockMillis) {
        int bound = Math.max(16, capacity);
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.entries = new LinkedHashMap<>(Math.min(256, bound), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ParsedFile> eldest) {
                return size() > bound;
            }
        };
    }

    static RepoMapCache shared() {
        return SHARED;
    }

    /**
     * 命中有效缓存时零解析返回；磁盘读取带字节上界保护且全程在锁外执行，避免并发读阻塞
     */
    ParsedFile getOrParse(Path file, BasicFileAttributes attrs, String ext, long maxBytes, FileParser parser) {
        String key = cacheKey(file);
        FileTime mtime = attrs.lastModifiedTime();
        long size = attrs.size();
        long now = clockMillis.getAsLong();
        boolean outsideRacyWindow = Math.abs(now - mtime.toMillis()) >= RACY_WINDOW_MILLIS;

        // 1. 元信息一致且不在 racy 窗口内，直接零读盘返回缓存
        ParsedFile cached = get(key);
        boolean statMatches = cached != null && cached.getSize() == size && mtime.equals(cached.getLastModified());
        if (statMatches && !cached.isRacy() && outsideRacyWindow) {
            hits.incrementAndGet();
            return cached;
        }

        // 2. 在锁外带字节上限读取文件内容并跳过超限或二进制文件
        int limit = (int) Math.min(Integer.MAX_VALUE - 1L, Math.max(0L, maxBytes));
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(limit + 1);
        } catch (IOException e) {
            return null;
        }
        if (bytes.length > maxBytes || Texts.isBinary(bytes)) {
            return null;
        }

        // 3. 复核内容哈希；一致时视窗口状态清除 racy 标记后命中返回
        long hash = fnv1a64(bytes);
        if (statMatches && cached.getContentHash() == hash) {
            ParsedFile result = cached;
            if (cached.isRacy() && outsideRacyWindow) {
                result = new ParsedFile(cached.getLastModified(), cached.getSize(), cached.getContentHash(), false,
                        cached.getLineCount(), cached.getSymbols(), cached.getIdentifiers(),
                        cached.getRoutes(), cached.getRoles());
                put(key, result);
            }
            hits.incrementAndGet();
            return result;
        }

        // 4. 触发静态解析并回填缓存
        ParsedContent parsed = parser.parse(ext, bytes);
        boolean entryRacy = Math.abs(clockMillis.getAsLong() - mtime.toMillis()) < RACY_WINDOW_MILLIS;
        ParsedFile updated = new ParsedFile(mtime, bytes.length, hash, entryRacy, parsed.getLineCount(),
                List.copyOf(parsed.getSymbols()), Set.copyOf(parsed.getIdentifiers()),
                List.copyOf(parsed.getRoutes()), Set.copyOf(parsed.getRoles()));
        put(key, updated);
        misses.incrementAndGet();
        return updated;
    }

    long hits() {
        return hits.get();
    }

    long misses() {
        return misses.get();
    }

    int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private ParsedFile get(String key) {
        synchronized (entries) {
            return entries.get(key);
        }
    }

    private void put(String key, ParsedFile value) {
        synchronized (entries) {
            entries.put(key, value);
        }
    }

    /** 跨平台规范化缓存键（Windows 大小写不敏感统一转小写） */
    private static String cacheKey(Path file) {
        String raw = file.toAbsolutePath().normalize().toString().replace('\\', '/');
        return WINDOWS ? raw.toLowerCase(Locale.ROOT) : raw;
    }

    /** 计算 64 位 FNV-1a 内容指纹，用于 racy 窗口内复核文件是否真被覆写 */
    private static long fnv1a64(byte[] bytes) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            hash ^= (b & 0xffL);
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
