package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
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
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.nativebridge.PilotNativeWatcher;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

/**
 * 轻量级工作区文件与多语言符号内存缓存：按工作区（LRU 上限 16）与文件 {@code (mtime, size)} 增量刷新，
 * 避免每次按键全盘读盘解析，并在文件新增、修改或删除时自动失效重建。
 */
final class WorkspaceSymbolCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkspaceSymbolCache.class);
    private static final int MAX_WORKSPACES = 16;
    private static final int MAX_WORKSPACE_FILES = 30_000;
    private static final int MAX_WALK_DEPTH = 16;
    private static final int WATCHER_FAST_PATH_MIN_FILES = 500;
    private static final long WATCHER_FAST_PATH_WINDOW_NANOS = 5_000_000_000L;
    static final long MAX_SYMBOL_FILE_BYTES = 512L * 1024L;

    private static final Set<String> ALLOWED_DOT_DIRS = Set.of(".github", ".mvn");
    static final Set<String> SKIPPED_DIRS = Set.of(".git", ".gradle", ".idea", ".vscode", "node_modules", "target",
        "build", "dist", "out", ".next", ".nuxt", ".svelte-kit", ".turbo", ".cache", ".playwright-cli", ".pilot",
        ".pilot-eval", ".pilot-maintenance", ".pilot-tmp", ".tmp-check", ".venv", "venv", "__pycache__",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".pnpm-store", ".yarn", "coverage", "logs");
    private static final Set<String> SKIPPED_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini");

    private final MultiLanguageSymbolExtractor extractor;
    private final Map<String, WorkspaceEntry> workspaces = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, WorkspaceEntry> eldest) {
            if (size() > MAX_WORKSPACES) {
                eldest.getValue().closeWatcher();
                return true;
            }
            return false;
        }
    };

    WorkspaceSymbolCache(MultiLanguageSymbolExtractor extractor) {
        this.extractor = extractor;
    }

    record FileEntry(String path, String fileName, String parentDir, FileTime mtime, long size, int lineCount,
        boolean symbolsLoaded, List<MultiLanguageSymbolExtractor.ExtractedSymbol> symbols) {
    }

    record Snapshot(List<FileEntry> files, boolean truncated) {
    }

    record OutlineResult(String path, String language, int lineCount,
        List<MultiLanguageSymbolExtractor.ExtractedSymbol> symbols) {
    }

    /** 刷新并返回工作区文件与可选符号快照；未修改文件直接复用内存缓存，大仓在窗口内由原生监听增量更新。 */
    Snapshot snapshot(PathValidator validator, boolean includeSymbols) {
        Path root = validator.root();
        WorkspaceEntry workspace = getOrCreateWorkspace(root);
        synchronized (workspace.lock) {
            boolean largeAndFresh = workspace.initialized && workspace.watcher != null
                && workspace.files.size() >= WATCHER_FAST_PATH_MIN_FILES && (!includeSymbols || workspace.symbolsWarm)
                && (System.nanoTime() - workspace.lastFullWalkNanos) < WATCHER_FAST_PATH_WINDOW_NANOS;
            if (largeAndFresh) {
                PilotNativeWatcher.DrainResult drained = workspace.watcher.drain();
                if (drained.active() && !drained.overflowed()) {
                    boolean applied = drained.changedPaths().isEmpty()
                        || applyWatcherDelta(validator, workspace, includeSymbols, drained.changedPaths());
                    if (applied) {
                        List<FileEntry> ordered = new ArrayList<>(workspace.files.values());
                        ordered.sort(Comparator.comparing(FileEntry::path, String.CASE_INSENSITIVE_ORDER));
                        return new Snapshot(List.copyOf(ordered), workspace.lastTruncated);
                    }
                }
            }
            if (workspace.watcher == null) {
                workspace.watcher = PilotNativeWatcher.start(root).orElse(null);
            }
            Set<String> seen = new HashSet<>();
            AtomicBoolean truncated = new AtomicBoolean(false);
            walkWorkspace(validator, workspace, includeSymbols, seen, truncated);
            workspace.files.keySet().removeIf(path -> !seen.contains(path));
            workspace.initialized = true;
            workspace.lastFullWalkNanos = System.nanoTime();
            workspace.lastTruncated = truncated.get();
            if (includeSymbols) {
                workspace.symbolsWarm = true;
            }
            if (workspace.watcher != null) {
                workspace.watcher.drain();
            }
            List<FileEntry> ordered = new ArrayList<>(workspace.files.values());
            ordered.sort(Comparator.comparing(FileEntry::path, String.CASE_INSENSITIVE_ORDER));
            return new Snapshot(List.copyOf(ordered), truncated.get());
        }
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

    void invalidate(Path workspaceRoot) {
        if (workspaceRoot == null) {
            return;
        }
        String key = canonicalWorkspaceKey(workspaceRoot);
        WorkspaceEntry removed;
        synchronized (workspaces) {
            removed = workspaces.remove(key);
        }
        if (removed != null) {
            removed.closeWatcher();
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

    private void walkWorkspace(PathValidator validator, WorkspaceEntry workspace, boolean includeSymbols,
        Set<String> seen, AtomicBoolean truncated) {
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
                            || !validator.allowsDirectory(dir)) {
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
                    if (!attrs.isRegularFile() || attrs.isSymbolicLink() || !validator.allows(file)) {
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

    private static boolean isUnchanged(FileEntry cached, BasicFileAttributes attrs) {
        return cached.size() == attrs.size() && cached.mtime().equals(attrs.lastModifiedTime());
    }

    private WorkspaceEntry getOrCreateWorkspace(Path root) {
        String key = workspaceKey(root);
        synchronized (workspaces) {
            return workspaces.computeIfAbsent(key, ignored -> new WorkspaceEntry());
        }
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

    private static final class WorkspaceEntry {
        final Object lock = new Object();
        final Map<String, FileEntry> files = new HashMap<>();
        final AtomicLong parseCount = new AtomicLong(0);
        PilotNativeWatcher watcher;
        boolean initialized;
        boolean symbolsWarm;
        boolean lastTruncated;
        long lastFullWalkNanos;

        void closeWatcher() {
            synchronized (lock) {
                if (watcher != null) {
                    watcher.close();
                    watcher = null;
                }
            }
        }
    }
}
