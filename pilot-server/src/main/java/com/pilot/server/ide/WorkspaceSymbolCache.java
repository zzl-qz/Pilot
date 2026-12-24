package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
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

import com.pilot.core.nativebridge.PilotNativeWatcher;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 轻量级工作区文件与多语言符号内存缓存：按工作区（LRU 上限 16）维护短 TTL 快照与原生监听快速通道，
 * 具体的目录遍历、单文件符号提取与增量变更合并委托给 {@link WorkspaceSymbolScanner}。
 */
@Slf4j
class WorkspaceSymbolCache implements AutoCloseable {

    private static final int MAX_WORKSPACES = 16; // LRU 缓存最大工作区数量
    private static final int WATCHER_FAST_PATH_MIN_FILES = 500; // 启用原生监听快速通道的文件数阈值
    private static final long WATCHER_FAST_PATH_WINDOW_NANOS = 5_000_000_000L; // 原生监听增量窗口（纳秒）
    static final long DEFAULT_SNAPSHOT_TTL_MS = 3_000L; // 默认内存快照 TTL（毫秒）
    static final long MAX_SYMBOL_FILE_BYTES = 512L * 1024L; // 参与符号提取的单文件体积上限

    private static final Set<String> ALLOWED_DOT_DIRS = Set.of(".github", ".mvn"); // 允许扫描的点号目录白名单
    static final Set<String> SKIPPED_DIRS = Set.of(".git", ".gradle", ".idea", ".vscode", "node_modules", "target",
        "build", "dist", "out", ".next", ".nuxt", ".svelte-kit", ".turbo", ".cache", ".playwright-cli", ".pilot",
        ".pilot-eval", ".pilot-maintenance", ".pilot-tmp", ".tmp-check", ".venv", "venv", "__pycache__",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".pnpm-store", ".yarn", "coverage", "logs"); // 跳过的构建与噪音目录
    static final Set<String> SKIPPED_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini"); // 跳过的系统元文件

    private final WorkspaceSymbolScanner scanner; // 文件遍历与增量刷新执行器
    private final long snapshotTtlMs; // 快照缓存有效期（毫秒）
    private final LongSupplier clockMillis; // 可注入毫秒时钟（便于单测推进 TTL）
    private final LinkedHashMap<String, WorkspaceEntry> workspaces = new LinkedHashMap<>(16, 0.75f, true); // 按访问顺序维护的 LRU 映射
    private volatile boolean closed; // 缓存关闭标记

    WorkspaceSymbolCache(MultiLanguageSymbolExtractor extractor) {
        this(extractor, DEFAULT_SNAPSHOT_TTL_MS, System::currentTimeMillis);
    }

    WorkspaceSymbolCache(MultiLanguageSymbolExtractor extractor, long snapshotTtlMs, LongSupplier clockMillis) {
        MultiLanguageSymbolExtractor checked = Checks.isNotNull(extractor, "extractor 不能为空");
        this.scanner = new WorkspaceSymbolScanner(checked);
        this.snapshotTtlMs = Math.max(0L, snapshotTtlMs);
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    record FileEntry(String path, String fileName, String parentDir, FileTime mtime, long size, int lineCount,
        boolean symbolsLoaded, List<ExtractedSymbol> symbols) {
    }

    record Snapshot(List<FileEntry> files, boolean truncated) {
    }

    record OutlineResult(String path, String language, int lineCount, List<ExtractedSymbol> symbols) {
    }

    /** 刷新并返回工作区文件与可选符号快照：优先消费原生监听增量或 TTL 内存快照，未命中时按 (mtime, size) 增量扫描 */
    Snapshot snapshot(PathValidator validator, boolean includeSymbols) {
        Path root = validator.root();
        WorkspaceEntry workspace = getOrCreateWorkspace(root);
        boolean unscoped = validator.scope() == null;
        // 有访问范围限制的请求只能看自己的文件，不能套用整个工作区的快照。
        boolean cacheable = unscoped && snapshotTtlMs > 0L;
        String ignoreFingerprint = WorkspaceSymbolScanner.computeIgnoreFingerprint(root);

        synchronized (workspace.lock) {
            // 1. 无范围限制时优先尝试大仓原生监听快速通道与 TTL 缓存命中
            long nowMs = clockMillis.getAsLong();
            Snapshot cached =
                tryFastSnapshot(validator, workspace, unscoped, includeSymbols, nowMs, ignoreFingerprint, cacheable);
            if (cached != null) return cached;

            // 2. 执行全量目录树扫描并复用未变更文件的符号缓存
            Set<String> seen = new HashSet<>();
            AtomicBoolean truncated = new AtomicBoolean(false);
            workspace.walkCount.incrementAndGet();
            scanner.walkWorkspace(validator, workspace.files, workspace.parseCount, includeSymbols, seen, truncated);
            List<FileEntry> ordered = WorkspaceSymbolScanner.collectOrderedEntries(workspace.files, seen, unscoped);
            Snapshot fresh = new Snapshot(List.copyOf(ordered), truncated.get());

            // 3. 更新工作区状态、按需启动大仓原生监听并写入短 TTL 快照
            if (unscoped) {
                updateUnscopedWorkspaceState(root, workspace, includeSymbols, seen.size(), truncated.get(),
                    ignoreFingerprint, fresh, cacheable);
            }
            return fresh;
        }
    }

    /** 仅针对单文件按 (mtime, size) 检查缓存并提取大纲，避免全仓遍历 */
    OutlineResult outlineForFile(PathValidator validator, Path file) {
        Path root = validator.root();
        String relPath = validator.display(file).replace('\\', '/');
        String ext = FileNames.extension(relPath);
        String language = MultiLanguageSymbolExtractor.languageForExtension(ext);
        WorkspaceEntry workspace = getOrCreateWorkspace(root);
        // 先查单个文件的最新属性，打开大纲不需要重新遍历整个项目。
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            log.debug("读取文件属性失败 {}: {}", relPath, e.getMessage());
            return new OutlineResult(relPath, language, 0, List.of());
        }
        if (!attrs.isRegularFile() || attrs.size() > MAX_SYMBOL_FILE_BYTES) {
            return new OutlineResult(relPath, language, 0, List.of());
        }
        synchronized (workspace.lock) {
            FileEntry cached = workspace.files.get(relPath);
            // 上次只搜文件名时可能没有解析符号，即使文件没变也要补一次。
            if (cached != null && WorkspaceSymbolScanner.isUnchanged(cached, attrs) && cached.symbolsLoaded()) {
                return new OutlineResult(relPath, language, cached.lineCount(), cached.symbols());
            }
            FileEntry refreshed = scanner.buildEntry(file, relPath, attrs, true, workspace.parseCount);
            workspace.files.put(relPath, refreshed);
            return new OutlineResult(relPath, language, refreshed.lineCount(), refreshed.symbols());
        }
    }

    /** 仅返回工作区文件相对路径列表（跳过噪音目录，不触发符号解析） */
    List<String> listWorkspaceFiles(PathValidator validator) {
        Snapshot snap = snapshot(validator, false);
        List<String> paths = new ArrayList<>(snap.files().size());
        for (FileEntry entry : snap.files()) {
            paths.add(entry.path());
        }
        return List.copyOf(paths);
    }

    /** 供单测断言增量缓存命中率与文件修改自动失效 */
    long parseCount(Path workspaceRoot) {
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        return entry == null ? 0L : entry.parseCount.get();
    }

    /** 供单测断言 TTL 快照命中（零额外全盘 walkFileTree） */
    long walkCount(Path workspaceRoot) {
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        return entry == null ? 0L : entry.walkCount.get();
    }

    /** 立即令指定工作区的目录快照与监听窗口失效，保留未变更单文件的符号解析缓存与既有监听实例 */
    void invalidate(Path workspaceRoot) {
        if (workspaceRoot == null) {
            return;
        }
        WorkspaceEntry entry = findWorkspace(workspaceRoot);
        if (entry == null) {
            return;
        }
        synchronized (entry.lock) {
            // 文件树变了，下一次得重新走目录。单个文件的解析结果仍然可以复用。
            entry.clearSnapshots();
            entry.initialized = false;
            entry.symbolsWarm = false;
            entry.lastFullWalkNanos = 0L;
        }
    }

    /** 默认略过隐藏目录，只有明确列出的点目录会继续扫描。 */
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

    /** 先从缓存里取走各工作区，再逐个关闭文件监听，避免持锁等待。 */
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

    /** 记下这次完整扫描的范围，后面才知道还能不能沿用它。 */
    private void updateUnscopedWorkspaceState(Path root, WorkspaceEntry workspace, boolean includeSymbols, int seenSize,
        boolean truncated, String ignoreFingerprint, Snapshot fresh, boolean cacheable) {
        workspace.initialized = true;
        workspace.lastFullWalkNanos = System.nanoTime();
        workspace.lastTruncated = truncated;
        workspace.lastIgnoreFingerprint = ignoreFingerprint;
        if (includeSymbols) {
            workspace.symbolsWarm = true;
        }
        // 文件量达到阈值才开监听，启动不了仍可以按原方式重扫。
        if (!closed && !workspace.closed && workspace.watcher == null && seenSize >= WATCHER_FAST_PATH_MIN_FILES) {
            workspace.watcher = PilotNativeWatcher.start(root).orElse(null);
        }
        if (workspace.watcher != null) {
            workspace.watcher.drain();
        }
        // 文件列表和带符号的列表能满足的请求不同，存的时候要分清。
        if (cacheable) {
            long expiresAt = clockMillis.getAsLong() + snapshotTtlMs;
            workspace.storeSnapshot(includeSymbols, new CachedSnapshot(fresh, expiresAt, ignoreFingerprint));
        }
    }

    /** 只有能看完整工作区的请求，才可以从监听记录或短期缓存里直接取结果。 */
    private Snapshot tryFastSnapshot(PathValidator validator, WorkspaceEntry workspace, boolean unscoped,
        boolean includeSymbols, long nowMs, String ignoreFingerprint, boolean cacheable) {
        if (!unscoped) return null;
        Snapshot watcherSnap =
            tryWatcherFastPath(validator, workspace, includeSymbols, nowMs, ignoreFingerprint, cacheable);
        if (watcherSnap != null) return watcherSnap;
        if (!cacheable) return null;
        return workspace.cachedSnapshot(includeSymbols, nowMs, ignoreFingerprint);
    }

    /** 尝试只更新监听到的文件。无法确认记录完整时交给外层重新扫描。 */
    private Snapshot tryWatcherFastPath(PathValidator validator, WorkspaceEntry workspace, boolean includeSymbols,
        long nowMs, String ignoreFingerprint, boolean cacheable) {
        // 忽略规则变了，或者离上次全量扫描太久，不能只看最近变动的文件。
        boolean largeAndFresh = workspace.initialized && workspace.watcher != null
            && workspace.files.size() >= WATCHER_FAST_PATH_MIN_FILES && (!includeSymbols || workspace.symbolsWarm)
            && Objects.equals(workspace.lastIgnoreFingerprint, ignoreFingerprint)
            && (System.nanoTime() - workspace.lastFullWalkNanos) < WATCHER_FAST_PATH_WINDOW_NANOS;
        if (!largeAndFresh) return null;
        PilotNativeWatcher.DrainResult drained = workspace.watcher.drain();
        if (!drained.active()) {
            workspace.closeWatcherLocked();
            workspace.clearSnapshots();
            return null;
        }
        // 队列溢出意味着可能漏掉了变化，旧快照也不能继续使用。
        if (drained.overflowed()) {
            workspace.clearSnapshots();
            return null;
        }
        if (drained.changedPaths().isEmpty()) {
            return resolveUnchangedWatcherSnapshot(workspace, includeSymbols, nowMs, ignoreFingerprint, cacheable);
        }
        boolean applied = scanner.applyWatcherDelta(validator, workspace.files, workspace.parseCount, includeSymbols,
            drained.changedPaths());
        if (!applied) {
            workspace.clearSnapshots();
            return null;
        }
        // 这次只更新了文件信息，旧符号可能已经对不上新的内容。
        if (!includeSymbols) {
            workspace.symbolsWarm = false;
            workspace.symbolsSnapshot = null;
        }
        return buildAndStoreSnapshot(workspace, includeSymbols, ignoreFingerprint, cacheable);
    }

    /** 没有新变动时即便快照已过期，也可以拿已知的文件列表重新组装。 */
    private Snapshot resolveUnchangedWatcherSnapshot(WorkspaceEntry workspace, boolean includeSymbols, long nowMs,
        String ignoreFingerprint, boolean cacheable) {
        Snapshot hit = cacheable ? workspace.cachedSnapshot(includeSymbols, nowMs, ignoreFingerprint) : null;
        if (hit != null) return hit;
        return buildAndStoreSnapshot(workspace, includeSymbols, ignoreFingerprint, cacheable);
    }

    /** 增量更新可能改变文件插入顺序，返回时仍按路径排序。 */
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

    /** 同一目录只留一份缓存，超过工作区数量上限时还要回收监听。 */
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
        // 关监听可能要等工作区自己的锁，先放开所有项目共用的锁。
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

    /** 尽量把不同入口指向的同一目录认作同一个工作区。 */
    private static String canonicalWorkspaceKey(Path root) {
        Path canonical = root.toAbsolutePath().normalize();
        try {
            if (Files.exists(canonical)) {
                canonical = canonical.toRealPath();
            }
        } catch (IOException e) {
            log.debug("规范化缓存键失败 {}: {}", root, e.getMessage());
        }
        return workspaceKey(canonical);
    }

    private static String workspaceKey(Path normalizedRoot) {
        String raw = normalizedRoot.toString().replace('\\', '/');
        return HostOs.isWindows() ? raw.toLowerCase(Locale.ROOT) : raw;
    }

    @Getter
    private static class CachedSnapshot {
        private final Snapshot snapshot; // 缓存的工作区快照
        private final long expiresAtMs; // 过期时间戳（毫秒）
        private final String ignoreFingerprint; // 忽略规则文件元数据指纹

        CachedSnapshot(Snapshot snapshot, long expiresAtMs, String ignoreFingerprint) {
            this.snapshot = snapshot;
            this.expiresAtMs = expiresAtMs;
            this.ignoreFingerprint = ignoreFingerprint;
        }

        boolean isValid(long nowMs, String currentFingerprint) {
            return nowMs < expiresAtMs && Objects.equals(ignoreFingerprint, currentFingerprint);
        }
    }

    private static class WorkspaceEntry {
        final Object lock = new Object(); // 单工作区串行刷新锁
        final Map<String, FileEntry> files = new HashMap<>(); // 相对路径到单文件缓存条目映射
        final AtomicLong parseCount = new AtomicLong(0); // 符号解析累计次数
        final AtomicLong walkCount = new AtomicLong(0); // 全盘遍历累计次数
        PilotNativeWatcher watcher; // 大仓原生文件监听器
        boolean closed; // 该工作区是否已驱逐或关闭
        boolean initialized; // 是否已完成至少一次全量扫描
        boolean symbolsWarm; // 符号缓存是否已预热
        boolean lastTruncated; // 上次全量扫描是否触发文件数截断
        long lastFullWalkNanos; // 上次全量扫描完成时间（纳秒）
        String lastIgnoreFingerprint; // 上次全量扫描时的忽略规则指纹
        CachedSnapshot filesSnapshot; // 仅文件列表短 TTL 快照
        CachedSnapshot symbolsSnapshot; // 含符号短 TTL 快照

        /** 带符号的结果也能用来只搜文件，反过来则不行。 */
        Snapshot cachedSnapshot(boolean includeSymbols, long nowMs, String ignoreFingerprint) {
            if (symbolsSnapshot != null && symbolsSnapshot.isValid(nowMs, ignoreFingerprint)) {
                return symbolsSnapshot.getSnapshot();
            }
            if (!includeSymbols && filesSnapshot != null && filesSnapshot.isValid(nowMs, ignoreFingerprint)) {
                return filesSnapshot.getSnapshot();
            }
            return null;
        }

        /** 完整快照可以同时替换两份记录，只查了文件名就只更新文件列表。 */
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

        /** 先标记工作区已关闭，以免未结束的扫描又为它开一个监听。 */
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
