package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.nativebridge.PilotNativeWatcher;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

/**
 * 轻量级工作区文件与多语言符号内存缓存：按工作区（LRU 上限 16）与文件 {@code (mtime, size)} 增量刷新，
 * 融合大仓原生文件监听增量更新、短 TTL 快照与显式失效机制，避免高频按键（如 {@code Cmd/Ctrl+P}）反复全盘扫描目录树。
 */
final class WorkspaceSymbolCache implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkspaceSymbolCache.class);
    private static final int MAX_WORKSPACES = 16;
    private static final int MAX_WORKSPACE_FILES = 30_000;
    private static final int MAX_WALK_DEPTH = 16;
    private static final int WATCHER_FAST_PATH_MIN_FILES = 500;
    private static final long WATCHER_FAST_PATH_WINDOW_NANOS = 5_000_000_000L;
    static final long DEFAULT_SNAPSHOT_TTL_MS = 3_000L;
    static final long MAX_SYMBOL_FILE_BYTES = 512L * 1024L;

    private static final Set<String> ALLOWED_DOT_DIRS = Set.of(".github", ".mvn");
    static final Set<String> SKIPPED_DIRS = Set.of(".git", ".gradle", ".idea", ".vscode", "node_modules", "target",
        "build", "dist", "out", ".next", ".nuxt", ".svelte-kit", ".turbo", ".cache", ".playwright-cli", ".pilot",
        ".pilot-eval", ".pilot-maintenance", ".pilot-tmp", ".tmp-check", ".venv", "venv", "__pycache__",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".pnpm-store", ".yarn", "coverage", "logs");
    static final Set<String> SKIPPED_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini");

    private final MultiLanguageSymbolExtractor extractor;
    private final long snapshotTtlMs;
    private final LongSupplier clockMillis;
    private final LinkedHashMap<String, WorkspaceEntry> workspaces = new LinkedHashMap<>(16, 0.75f, true);
    private volatile boolean closed;

    WorkspaceSymbolCache(MultiLanguageSymbolExtractor extractor) {
        this(extractor, DEFAULT_SNAPSHOT_TTL_MS, System::currentTimeMillis);
    }

    WorkspaceSymbolCache(MultiLanguageSymbolExtractor extractor, long snapshotTtlMs, LongSupplier clockMillis) {
        this.extractor = Objects.requireNonNull(extractor, "extractor must not be null");
        this.snapshotTtlMs = Math.max(0L, snapshotTtlMs);
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    record FileEntry(String path, String fileName, String parentDir, FileTime mtime, long size, int lineCount,
        boolean symbolsLoaded, List<MultiLanguageSymbolExtractor.ExtractedSymbol> symbols) {
    }

    record Snapshot(List<FileEntry> files, boolean truncated) {
    }

    record OutlineResult(String path, String language, int lineCount,
        List<MultiLanguageSymbolExtractor.ExtractedSymbol> symbols) {
    }

    /**
     * 刷新并返回工作区文件与可选符号快照：大仓窗口内优先消费原生监听增量更新，
     * 短 TTL 内且 {@code .pilotignore} 等忽略规则未变更时直接命中内存快照，过期或显式失效后按 {@code (mtime, size)} 增量刷新。
     */
    Snapshot snapshot(PathValidator validator, boolean includeSymbols) {
        Path root = validator.root();
        WorkspaceEntry workspace = getOrCreateWorkspace(root);
        boolean unscoped = validator.scope() == null;
        boolean cacheable = unscoped && snapshotTtlMs > 0L;
        String ignoreFingerprint = computeIgnoreFingerprint(root);
        synchronized (workspace.lock) {
            long nowMs = clockMillis.getAsLong();
            if (unscoped) {
                Snapshot watcherSnap =
                    tryWatcherFastPath(validator, workspace, includeSymbols, nowMs, ignoreFingerprint, cacheable);
                if (watcherSnap != null) {
                    return watcherSnap;
                }
                if (cacheable) {
                    Snapshot hit = workspace.cachedSnapshot(includeSymbols, nowMs, ignoreFingerprint);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
            SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(root);
            Set<String> seen = new HashSet<>();
            AtomicBoolean truncated = new AtomicBoolean(false);
            workspace.walkCount.incrementAndGet();
            walkWorkspace(validator, workspace, sensitiveGuard, includeSymbols, seen, truncated);
            List<FileEntry> ordered = collectOrderedEntries(workspace, seen, unscoped);
            Snapshot fresh = new Snapshot(List.copyOf(ordered), truncated.get());
            if (unscoped) {
                workspace.initialized = true;
                workspace.lastFullWalkNanos = System.nanoTime();
                workspace.lastTruncated = truncated.get();
                workspace.lastIgnoreFingerprint = ignoreFingerprint;
                if (includeSymbols) {
                    workspace.symbolsWarm = true;
                }
                if (!closed && !workspace.closed && workspace.watcher == null
                    && seen.size() >= WATCHER_FAST_PATH_MIN_FILES) {
                    workspace.watcher = PilotNativeWatcher.start(root).orElse(null);
                }
                if (workspace.watcher != null) {
                    workspace.watcher.drain();
                }
                if (cacheable) {
                    long expiresAt = clockMillis.getAsLong() + snapshotTtlMs;
                    workspace.storeSnapshot(includeSymbols, new CachedSnapshot(fresh, expiresAt, ignoreFingerprint));
                }
            }
            return fresh;
        }
    }

    private Snapshot tryWatcherFastPath(PathValidator validator, WorkspaceEntry workspace, boolean includeSymbols,
        long nowMs, String ignoreFingerprint, boolean cacheable) {
        boolean largeAndFresh = workspace.initialized && workspace.watcher != null
            && workspace.files.size() >= WATCHER_FAST_PATH_MIN_FILES && (!includeSymbols || workspace.symbolsWarm)
            && Objects.equals(workspace.lastIgnoreFingerprint, ignoreFingerprint)
            && (System.nanoTime() - workspace.lastFullWalkNanos) < WATCHER_FAST_PATH_WINDOW_NANOS;
        if (!largeAndFresh) {
            return null;
        }
        PilotNativeWatcher.DrainResult drained = workspace.watcher.drain();
        if (!drained.active()) {
            workspace.closeWatcherLocked();
            workspace.clearSnapshots();
            return null;
        }
        if (drained.overflowed()) {
            workspace.clearSnapshots();
            return null;
        }
        if (drained.changedPaths().isEmpty()) {
            if (cacheable) {
                Snapshot hit = workspace.cachedSnapshot(includeSymbols, nowMs, ignoreFingerprint);
                if (hit != null) {
                    return hit;
                }
            }
            return buildAndStoreSnapshot(workspace, includeSymbols, ignoreFingerprint, cacheable);
        }
        boolean applied = applyWatcherDelta(validator, workspace, includeSymbols, drained.changedPaths());
        if (!applied) {
            workspace.clearSnapshots();
            return null;
        }
        if (!includeSymbols) {
            workspace.symbolsWarm = false;
            workspace.symbolsSnapshot = null;
        }
        return buildAndStoreSnapshot(workspace, includeSymbols, ignoreFingerprint, cacheable);
    }

    private Snapshot buildAndStoreSnapshot(WorkspaceEntry workspace, boolean includeSymbols, String ignoreFingerprint,
        boolean cacheable) {
        List<FileEntry> ordered = new ArrayList<>(workspace.files.values());
        ordered.sort(Comparator.comparing(FileEntry::path, String.CASE_INSENSITIVE_ORDER));
        Snapshot snap = new Snapshot(List.copyOf(ordered), workspace.lastTruncated);
        if (cacheable) {
            long expiresAt = clockMillis.getAsLong() + snapshotTtlMs;
            workspace.storeSnapshot(includeSymbols, new CachedSnapshot(snap, expiresAt, ignoreFingerprint));
        }
        return snap;
    }

    private boolean applyWatcherDelta(PathValidator validator, WorkspaceEntry workspace, boolean includeSymbols,
        List<String> changedPaths) {
        Path root = validator.root();
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException e) {
            return false;
        }
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(root);
        for (String raw : changedPaths) {
            String relPath = raw.replace('\\', '/');
            String leaf = relPath.contains("/") ? relPath.substring(relPath.lastIndexOf('/') + 1) : relPath;
            if (SensitiveFileGuard.IGNORE_FILE_NAMES.contains(leaf)) {
                return false;
            }
            if (hasSkippedAncestorDir(relPath)) {
                continue;
            }
            Path file = root.resolve(relPath).normalize();
            if (!file.startsWith(root)) {
                continue;
            }
            if (!Files.exists(file)) {
                removeSubtreeEntries(workspace, relPath);
                continue;
            }
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || !validator.allows(file)
                || sensitiveGuard.checkFile(relPath, file).blocked()) {
                workspace.files.remove(relPath);
                continue;
            }
            String fileName = file.getFileName() == null ? "" : file.getFileName().toString();
            if (SKIPPED_FILES.contains(fileName.toLowerCase(Locale.ROOT))) {
                continue;
            }
            try {
                Path realFile = file.toRealPath();
                if (!realFile.startsWith(realRoot)) {
                    workspace.files.remove(relPath);
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                workspace.files.put(relPath, buildEntry(file, relPath, attrs, includeSymbols, workspace.parseCount));
            } catch (IOException e) {
                workspace.files.remove(relPath);
            }
        }
        return true;
    }

    private static boolean hasSkippedAncestorDir(String relPath) {
        String[] parts = relPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (isSkippedDirectoryName(parts[i])) {
                return true;
            }
        }
        return false;
    }

    private static void removeSubtreeEntries(WorkspaceEntry workspace, String relPath) {
        workspace.files.remove(relPath);
        String prefix = relPath.endsWith("/") ? relPath : relPath + "/";
        workspace.files.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** 仅针对单文件按 {@code (mtime, size)} 检查缓存并提取大纲，O(1) 避免全仓遍历。 */
    OutlineResult outlineForFile(PathValidator validator, Path file) {
        Path root = validator.root();
        String relPath = validator.display(file).replace('\\', '/');
        String ext = FileNames.extension(relPath);
        String language = extractor.languageForExtension(ext);
        WorkspaceEntry workspace = getOrCreateWorkspace(root);
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            LOGGER.debug("读取文件属性失败 {}: {}", relPath, e.getMessage());
            return new OutlineResult(relPath, language, 0, List.of());
        }
        if (!attrs.isRegularFile() || attrs.size() > MAX_SYMBOL_FILE_BYTES) {
            return new OutlineResult(relPath, language, 0, List.of());
        }
        synchronized (workspace.lock) {
            FileEntry cached = workspace.files.get(relPath);
            if (cached != null && isUnchanged(cached, attrs) && cached.symbolsLoaded()) {
                return new OutlineResult(relPath, language, cached.lineCount(), cached.symbols());
            }
            FileEntry refreshed = buildEntry(file, relPath, attrs, true, workspace.parseCount);
            workspace.files.put(relPath, refreshed);
            return new OutlineResult(relPath, language, refreshed.lineCount(), refreshed.symbols());
        }
    }

    /** 仅返回工作区文件相对路径列表（跳过噪音目录，不触发符号解析）。 */
    List<String> listWorkspaceFiles(PathValidator validator) {
        Snapshot snap = snapshot(validator, false);
        List<String> paths = new ArrayList<>(snap.files().size());
        for (FileEntry entry : snap.files()) {
            paths.add(entry.path());
        }
        return List.copyOf(paths);
    }

    /** 供单测断言增量缓存命中率与文件修改自动失效。 */
    long parseCount(Path workspaceRoot) {
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        return entry == null ? 0L : entry.parseCount.get();
    }

    /** 供单测断言 TTL 快照命中（零额外全盘 walkFileTree）。 */
    long walkCount(Path workspaceRoot) {
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        return entry == null ? 0L : entry.walkCount.get();
    }

    /**
     * 立即令指定工作区的目录快照与监听窗口失效，确保文件写入、创建、删除或重命名后下次检索立即可见；
     * 保留未变更单文件的 {@code (mtime, size)} 符号解析缓存与既有原生监听实例，避免全仓重复解析与频繁重建监听。
     */
    void invalidate(Path workspaceRoot) {
        if (workspaceRoot == null) {
            return;
        }
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        if (entry == null) {
            return;
        }
        synchronized (entry.lock) {
            entry.clearSnapshots();
            entry.initialized = false;
            entry.symbolsWarm = false;
            entry.lastFullWalkNanos = 0L;
        }
    }

    static boolean isSkippedDirectoryName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (SKIPPED_DIRS.contains(lower)) {
            return true;
        }
        return lower.startsWith(".") && !ALLOWED_DOT_DIRS.contains(lower);
    }

    private List<FileEntry> collectOrderedEntries(WorkspaceEntry workspace, Set<String> seen, boolean pruneMissing) {
        if (pruneMissing) {
            workspace.files.keySet().removeIf(path -> !seen.contains(path));
        }
        List<FileEntry> ordered = new ArrayList<>(seen.size());
        for (String path : seen) {
            FileEntry entry = workspace.files.get(path);
            if (entry != null) {
                ordered.add(entry);
            }
        }
        ordered.sort(Comparator.comparing(FileEntry::path, String.CASE_INSENSITIVE_ORDER));
        return ordered;
    }

    private void walkWorkspace(PathValidator validator, WorkspaceEntry workspace,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard, boolean includeSymbols, Set<String> seen,
        AtomicBoolean truncated) {
        Path root = validator.root();
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_WALK_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (seen.size() >= MAX_WORKSPACE_FILES) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root)) {
                        String dirName = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (attrs.isSymbolicLink() || attrs.isOther() || isSkippedDirectoryName(dirName)
                            || !validator.allowsDirectory(dir) || sensitiveGuard.isDirectoryBlocked(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (seen.size() >= MAX_WORKSPACE_FILES) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.isSymbolicLink() || !validator.allows(file)
                        || sensitiveGuard.isFileBlocked(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String fileName = file.getFileName() == null ? "" : file.getFileName().toString();
                    if (SKIPPED_FILES.contains(fileName.toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relPath = root.relativize(file).toString().replace('\\', '/');
                    seen.add(relPath);
                    FileEntry existing = workspace.files.get(relPath);
                    if (existing != null && isUnchanged(existing, attrs)
                        && (!includeSymbols || existing.symbolsLoaded())) {
                        return FileVisitResult.CONTINUE;
                    }
                    workspace.files.put(relPath,
                        buildEntry(file, relPath, attrs, includeSymbols, workspace.parseCount));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    LOGGER.debug("跳过不可访问文件 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOGGER.warn("扫描工作区 {} 失败: {}", root, e.getMessage());
        }
    }

    private FileEntry buildEntry(Path file, String relPath, BasicFileAttributes attrs, boolean loadSymbols,
        AtomicLong parseCount) {
        String fileName = file.getFileName() == null ? relPath : file.getFileName().toString();
        int slash = relPath.lastIndexOf('/');
        String parentDir = slash > 0 ? relPath.substring(0, slash) : "";
        if (!loadSymbols) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, false,
                List.of());
        }
        if (attrs.size() > MAX_SYMBOL_FILE_BYTES || !extractor.supports(file)) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, true,
                List.of());
        }
        String content = SourceLexHelper.readUtf8Bounded(file, MAX_SYMBOL_FILE_BYTES);
        if (content == null) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, true,
                List.of());
        }
        List<String> lines = SourceLexHelper.splitLines(content);
        List<MultiLanguageSymbolExtractor.ExtractedSymbol> symbols = extractor.extract(relPath, lines);
        parseCount.incrementAndGet();
        return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), lines.size(), true,
            symbols);
    }

    private static String computeIgnoreFingerprint(Path root) {
        StringBuilder sb = new StringBuilder(64);
        for (String name : SensitiveFileGuard.IGNORE_FILE_NAMES) {
            Path ignoreFile = root.resolve(name);
            sb.append(name).append('=');
            try {
                if (Files.isRegularFile(ignoreFile, LinkOption.NOFOLLOW_LINKS)) {
                    BasicFileAttributes attrs =
                        Files.readAttributes(ignoreFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    sb.append(attrs.lastModifiedTime().toInstant()).append(':').append(attrs.size());
                } else {
                    sb.append('-');
                }
            } catch (IOException e) {
                LOGGER.debug("读取忽略规则文件元数据失败 {}: {}", ignoreFile, e.getMessage());
                sb.append('?');
            }
            sb.append(';');
        }
        return sb.toString();
    }

    private static boolean isUnchanged(FileEntry cached, BasicFileAttributes attrs) {
        return cached.size() == attrs.size() && cached.mtime().equals(attrs.lastModifiedTime());
    }

    @Override
    public void close() {
        closed = true;
        List<WorkspaceEntry> snapshotEntries;
        synchronized (workspaces) {
            snapshotEntries = List.copyOf(workspaces.values());
            workspaces.clear();
        }
        for (WorkspaceEntry entry : snapshotEntries) {
            entry.closeWatcher();
        }
    }

    private WorkspaceEntry getOrCreateWorkspace(Path root) {
        String key = canonicalWorkspaceKey(root);
        WorkspaceEntry evicted = null;
        WorkspaceEntry result;
        synchronized (workspaces) {
            result = workspaces.computeIfAbsent(key, ignored -> new WorkspaceEntry());
            if (workspaces.size() > MAX_WORKSPACES) {
                evicted = workspaces.pollFirstEntry().getValue();
            }
        }
        if (evicted != null) {
            evicted.closeWatcher();
        }
        return result;
    }

    private WorkspaceEntry findWorkspace(Path root) {
        if (root == null) {
            return null;
        }
        String key = canonicalWorkspaceKey(root);
        synchronized (workspaces) {
            return workspaces.get(key);
        }
    }

    private static String canonicalWorkspaceKey(Path root) {
        Path canonical = root.toAbsolutePath().normalize();
        try {
            if (Files.exists(canonical)) {
                canonical = canonical.toRealPath();
            }
        } catch (IOException e) {
            LOGGER.debug("规范化缓存键失败 {}: {}", root, e.getMessage());
        }
        return workspaceKey(canonical);
    }

    private static String workspaceKey(Path normalizedRoot) {
        String raw = normalizedRoot.toString().replace('\\', '/');
        return HostOs.isWindows() ? raw.toLowerCase(Locale.ROOT) : raw;
    }

    private record CachedSnapshot(Snapshot snapshot, long expiresAtMs, String ignoreFingerprint) {
        boolean isValid(long nowMs, String currentFingerprint) {
            return nowMs < expiresAtMs && Objects.equals(ignoreFingerprint, currentFingerprint);
        }
    }

    private static final class WorkspaceEntry {
        final Object lock = new Object();
        final Map<String, FileEntry> files = new HashMap<>();
        final AtomicLong parseCount = new AtomicLong(0);
        final AtomicLong walkCount = new AtomicLong(0);
        PilotNativeWatcher watcher;
        boolean closed;
        boolean initialized;
        boolean symbolsWarm;
        boolean lastTruncated;
        long lastFullWalkNanos;
        String lastIgnoreFingerprint;
        CachedSnapshot filesSnapshot;
        CachedSnapshot symbolsSnapshot;

        Snapshot cachedSnapshot(boolean includeSymbols, long nowMs, String ignoreFingerprint) {
            if (symbolsSnapshot != null && symbolsSnapshot.isValid(nowMs, ignoreFingerprint)) {
                return symbolsSnapshot.snapshot();
            }
            if (!includeSymbols && filesSnapshot != null && filesSnapshot.isValid(nowMs, ignoreFingerprint)) {
                return filesSnapshot.snapshot();
            }
            return null;
        }

        void storeSnapshot(boolean includeSymbols, CachedSnapshot cached) {
            if (includeSymbols) {
                symbolsSnapshot = cached;
                filesSnapshot = cached;
            } else {
                filesSnapshot = cached;
            }
        }

        void clearSnapshots() {
            filesSnapshot = null;
            symbolsSnapshot = null;
        }

        void closeWatcher() {
            synchronized (lock) {
                closed = true;
                closeWatcherLocked();
            }
        }

        void closeWatcherLocked() {
            if (watcher != null) {
                watcher.close();
                watcher = null;
            }
        }
    }
}
