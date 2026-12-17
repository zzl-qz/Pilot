package com.pilot.core.tool.code;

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

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;

/**
 * Repo Map 单文件增量解析缓存：按规范化文件路径原地覆盖保存 {@code (mtime, size, contentHash, racy)} 与解析产物，
 * 避免跨 run 重复扫描未改动文件，同时严格控制内存上界并防范同时间戳快速覆写（racy-git 场景）导致的陈旧命中。
 *
 * <p>仅缓存纯文件内容决定的静态符号与标识符集合，绝不缓存整仓渲染结果，确保 {@code AgentScope} 权限隔离在每次构建时实时生效。
 */
final class RepoMapCache {
    static final int DEFAULT_CAPACITY = 4_096;
    private static final long RACY_WINDOW_MILLIS = 2_000L;
    private static final boolean WINDOWS = HostOs.isWindows();
    private static final RepoMapCache SHARED = new RepoMapCache(DEFAULT_CAPACITY, System::currentTimeMillis);

    @FunctionalInterface
    interface FileParser {
        ParsedContent parse(String ext, byte[] bytes);
    }

    record ParsedContent(int lineCount, List<FileOutline.Symbol> symbols, Set<String> identifiers,
        List<RouteExtractor.RouteEndpoint> routes, Set<RouteExtractor.ArchRole> roles) {
    }

    record ParsedFile(FileTime lastModified, long size, long contentHash, boolean racy, int lineCount,
        List<FileOutline.Symbol> symbols, Set<String> identifiers, List<RouteExtractor.RouteEndpoint> routes,
        Set<RouteExtractor.ArchRole> roles) {
    }

    private final Map<String, ParsedFile> entries;
    private final LongSupplier clockMillis;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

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

    /** 命中有效缓存时零解析返回；磁盘读取带字节上界保护且全程在锁外执行，避免并发读相互阻塞。 */
    ParsedFile getOrParse(Path file, BasicFileAttributes attrs, String ext, long maxBytes, FileParser parser) {
        String key = cacheKey(file);
        FileTime mtime = attrs.lastModifiedTime();
        long size = attrs.size();
        long now = clockMillis.getAsLong();
        boolean outsideRacyWindow = Math.abs(now - mtime.toMillis()) >= RACY_WINDOW_MILLIS;
        ParsedFile cached = get(key);
        boolean statMatches = cached != null && cached.size() == size && mtime.equals(cached.lastModified());
        if (statMatches && !cached.racy() && outsideRacyWindow) {
            hits.incrementAndGet();
            return cached;
        }
        int limit = (int)Math.min(Integer.MAX_VALUE - 1L, Math.max(0L, maxBytes));
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(limit + 1);
        } catch (IOException e) {
            return null;
        }
        if (bytes.length > maxBytes || Texts.isBinary(bytes)) {
            return null;
        }
        long hash = fnv1a64(bytes);
        if (statMatches && cached.contentHash() == hash) {
            ParsedFile result = cached;
            if (cached.racy() && outsideRacyWindow) {
                result = new ParsedFile(cached.lastModified(), cached.size(), cached.contentHash(), false,
                    cached.lineCount(), cached.symbols(), cached.identifiers(), cached.routes(), cached.roles());
                put(key, result);
            }
            hits.incrementAndGet();
            return result;
        }
        ParsedContent parsed = parser.parse(ext, bytes);
        boolean entryRacy = Math.abs(clockMillis.getAsLong() - mtime.toMillis()) < RACY_WINDOW_MILLIS;
        ParsedFile updated =
            new ParsedFile(mtime, bytes.length, hash, entryRacy, parsed.lineCount(), List.copyOf(parsed.symbols()),
                Set.copyOf(parsed.identifiers()), List.copyOf(parsed.routes()), Set.copyOf(parsed.roles()));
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

    private static String cacheKey(Path file) {
        String raw = file.toAbsolutePath().normalize().toString().replace('\\', '/');
        return WINDOWS ? raw.toLowerCase(Locale.ROOT) : raw;
    }

    private static long fnv1a64(byte[] bytes) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            hash ^= (b & 0xffL);
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
