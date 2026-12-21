// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.nativebridge.PilotNativeWatcher;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 工作区增量代码索引：结合原生文件监听（{@code notify}）、mtime/size 快路径与 SHA-256 哈希跳过未改文件，
 * 优先通过 Rust {@code tree-sitter} 真 AST 并发安全提供符号定义与引用反查。
 */
public final class CodeIndex implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CodeIndex.class);

    private final Path workspaceRoot;
    private final List<LanguageSymbolExtractor> extractors;
    private final Map<String, FileIndexSnapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<String, List<SymbolEntry>> symbolsByName = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> filesByIdentifier = new ConcurrentHashMap<>();
    private final Object refreshLock = new Object();
    private volatile long lastRefreshNanos;
    private PilotNativeWatcher nativeWatcher;
    private boolean fullScanCompleted;
    private boolean closed;

    /**
     * 使用默认语言提取器（优先 Rust {@code tree-sitter} 多语言 AST，缺失时回退 Java / TypeScript / Python 内置提取器）构造工作区代码索引。
     *
     * <p>示例：{@code CodeIndex index = new CodeIndex(Path.of("/repo"));}
     */
    public CodeIndex(Path workspaceRoot) {
        this(workspaceRoot,
            List.of(new TreeSitterSymbolExtractor(), new JavaSymbolExtractor(), new TypeScriptSymbolExtractor(),
                new PythonSymbolExtractor(), new GoSymbolExtractor(), new RustSymbolExtractor()));
    }

    /**
     * 使用自定义语言提取器列表构造工作区代码索引。
     *
     * <p>示例：{@code CodeIndex index = new CodeIndex(root, List.of(new JavaSymbolExtractor()));}
     */
    public CodeIndex(Path workspaceRoot, List<LanguageSymbolExtractor> extractors) {
        Checks.isTrue(workspaceRoot != null && Files.isDirectory(workspaceRoot), () -> new IllegalArgumentException(
            "Workspace root \"" + workspaceRoot + "\" is invalid: expected an existing directory"));
        Checks.isTrue(extractors != null && !extractors.isEmpty(), () -> new IllegalArgumentException(
            "Extractors " + extractors + " are invalid: expected at least one LanguageSymbolExtractor"));
        this.workspaceRoot = CodeIndexDiskReader.resolveRealRoot(workspaceRoot);
        this.extractors = List.copyOf(extractors);
    }

    /**
     * 扫描工作区并仅重新解析新增或内容变更的源文件，同时移除已删除文件的索引项。
     *
     * <p>示例：{@code int updatedCount = index.refreshWorkspace();}
     */
    public int refreshWorkspace() throws IOException {
        return refreshWorkspace(Duration.ZERO);
    }

    /** 带最小刷新冷却窗口的全工作区增量扫描；在冷却窗口内利用原生 OS 文件监听即时消费增量变更，避免重复全盘遍历。 */
    public int refreshWorkspace(Duration cooldown) throws IOException {
        synchronized (refreshLock) {
            boolean positiveCooldown = cooldown != null && !cooldown.isZero() && !cooldown.isNegative();
            boolean inCooldown = positiveCooldown && lastRefreshNanos != 0L
                && (System.nanoTime() - lastRefreshNanos) < cooldown.toNanos();
            if (inCooldown) {
                if (fullScanCompleted && nativeWatcher != null) {
                    PilotNativeWatcher.DrainResult drained = nativeWatcher.drain();
                    if (!drained.active()) {
                        closeWatcherLocked();
                    } else if (!drained.overflowed()) {
                        if (drained.changedPaths().isEmpty()) {
                            return 0;
                        }
                        int incremental = applyWatcherDeltaLocked(drained.changedPaths());
                        if (incremental >= 0) {
                            return incremental;
                        }
                    }
                } else {
                    return 0;
                }
            }
            // 仅在未关闭且启用冷却窗口复用的长生命周期索引上挂载原生监听，避免短命索引或关闭后残留监听句柄。
            if (!closed && positiveCooldown && nativeWatcher == null) {
                nativeWatcher = PilotNativeWatcher.start(workspaceRoot).orElse(null);
            }
            Set<String> seenPaths = new HashSet<>();
            SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(workspaceRoot);
            WorkspaceIndexVisitor visitor = new WorkspaceIndexVisitor(seenPaths, sensitiveGuard);
            Files.walkFileTree(workspaceRoot, visitor);
            snapshots.keySet().stream().filter(path -> !seenPaths.contains(path)).toList()
                .forEach(this::removeSnapshotLocked);
            fullScanCompleted = true;
            if (nativeWatcher != null) {
                nativeWatcher.drain();
            }
            lastRefreshNanos = System.nanoTime();
            return visitor.reindexedCount;
        }
    }

    /** 应用监听增量变更；若忽略规则文件本身变更则返回 -1 触发全量重扫。 */
    private int applyWatcherDeltaLocked(List<String> changedPaths) {
        for (String rel : changedPaths) {
            String normalized = CodeIndexDiskReader.normalizeRelativeKey(rel);
            if (isIgnoreRuleFile(normalized)) {
                return -1;
            }
        }
        int updated = 0;
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(workspaceRoot);
        for (String rel : changedPaths) {
            String normalized = CodeIndexDiskReader.normalizeRelativeKey(rel);
            if (normalized.isEmpty() || hasSkippedAncestor(normalized)) {
                continue;
            }
            Path candidate = workspaceRoot.resolve(normalized).normalize();
            if (!candidate.startsWith(workspaceRoot)) {
                continue;
            }
            if (!Files.exists(candidate)) {
                updated += removeSubtreeSnapshotsLocked(normalized);
            } else if (!Files.isRegularFile(candidate) || sensitiveGuard.checkFile(normalized, candidate).blocked()) {
                if (removeSnapshotLocked(normalized)) {
                    updated++;
                }
            } else if (isRealPathInsideWorkspace(candidate)) {
                updated += indexRegularFile(candidate, normalized, false);
            }
        }
        return updated;
    }

    private int removeSubtreeSnapshotsLocked(String normalizedPath) {
        int removed = removeSnapshotLocked(normalizedPath) ? 1 : 0;
        String dirPrefix = normalizedPath.endsWith("/") ? normalizedPath : normalizedPath + "/";
        List<String> children = snapshots.keySet().stream().filter(k -> k.startsWith(dirPrefix)).toList();
        for (String child : children) {
            if (removeSnapshotLocked(child)) {
                removed++;
            }
        }
        return removed;
    }

    private static boolean isIgnoreRuleFile(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return false;
        }
        int slash = normalizedPath.lastIndexOf('/');
        String fileName = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        return ".gitignore".equals(fileName) || SensitiveFileGuard.IGNORE_FILE_NAMES.contains(fileName);
    }

    private static boolean hasSkippedAncestor(String normalizedPath) {
        String[] parts = normalizedPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (CodeIndexDiskReader.isSkippedDirectory(Path.of(parts[i]))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() {
        synchronized (refreshLock) {
            closed = true;
            closeWatcherLocked();
        }
    }

    private void closeWatcherLocked() {
        if (nativeWatcher != null) {
            nativeWatcher.close();
            nativeWatcher = null;
        }
    }

    /**
     * 按需增量刷新单个文件并返回更新计数（0 表示未变化，1 表示已更新或已清理已删文件）。
     *
     * <p>示例：{@code int updated = index.refreshFile(workspace.resolve("src/App.java"));}
     */
    public int refreshFile(Path filePath) {
        Checks.isNotNull(filePath,
            () -> new IllegalArgumentException("File path null is invalid: expected non-null Path"));
        synchronized (refreshLock) {
            Path canonical = CodeIndexDiskReader.canonicalizePath(filePath);
            assertInsideWorkspace(canonical);
            String relativePath = toRelativePath(canonical);
            if (!Files.isRegularFile(canonical)
                || SensitiveFileGuard.forWorkspace(workspaceRoot).checkFile(relativePath, canonical).blocked()) {
                return removeSnapshotLocked(relativePath) ? 1 : 0;
            }
            return indexRegularFile(canonical, relativePath, false);
        }
    }

    /**
     * 按符号名精确查找全工作区中的所有定义位置。
     *
     * <p>示例：{@code List<SymbolEntry> defs = index.findDefinitions("CodeIndex");}
     */
    public List<SymbolEntry> findDefinitions(String symbolName) {
        if (Texts.isBlank(symbolName)) {
            return List.of();
        }
        String target = symbolName.strip();
        List<SymbolEntry> indexed = symbolsByName.get(target);
        if (indexed == null || indexed.isEmpty()) {
            return List.of();
        }
        List<SymbolEntry> matches = new ArrayList<>(indexed);
        matches.sort(Comparator.comparing(SymbolEntry::relativePath).thenComparingInt(SymbolEntry::startLine));
        return List.copyOf(matches);
    }

    /**
     * 查询单个文件内已索引的全部符号列表。
     *
     * <p>示例：{@code List<SymbolEntry> symbols = index.findSymbolsInFile("src/App.java");}
     */
    public List<SymbolEntry> findSymbolsInFile(String relativePath) {
        FileIndexSnapshot snapshot = snapshots.get(CodeIndexDiskReader.normalizeRelativeKey(relativePath));
        return snapshot == null ? List.of() : snapshot.symbols();
    }

    /**
     * 反查引用了目标标识符的全部文件相对路径（基于倒排索引 O(1) 查找并按字典序稳定返回）。
     *
     * <p>示例：{@code List<String> callers = index.findFilesReferencing("calculateTotal");}
     */
    public List<String> findFilesReferencing(String identifier) {
        if (Texts.isBlank(identifier)) {
            return List.of();
        }
        Set<String> indexed = filesByIdentifier.get(identifier.strip());
        if (indexed == null || indexed.isEmpty()) {
            return List.of();
        }
        List<String> files = new ArrayList<>(indexed);
        files.sort(Comparator.naturalOrder());
        return List.copyOf(files);
    }

    /** 供同仓代码导航工具复用词法剥离能力，跳过注释与字符串字面量误报。 */
    public static List<String> stripCommentsAndStrings(List<String> lines, String extension) {
        return BraceBlockSupport.stripCommentsAndStrings(lines, extension);
    }

    /**
     * 返回指定文件的最新索引快照（若未索引则返回空）。
     *
     * <p>示例：{@code Optional<FileIndexSnapshot> snap = index.findSnapshot("src/App.java");}
     */
    public Optional<FileIndexSnapshot> findSnapshot(String relativePath) {
        return Optional.ofNullable(snapshots.get(CodeIndexDiskReader.normalizeRelativeKey(relativePath)));
    }

    /**
     * 返回当前已索引的全部文件路径集合（按字典序排序）。
     *
     * <p>示例：{@code List<String> paths = index.listIndexedPaths();}
     */
    public List<String> listIndexedPaths() {
        return snapshots.keySet().stream().sorted().toList();
    }

    /**
     * 返回当前索引中的文件总数。
     *
     * <p>示例：{@code int count = index.countIndexedFiles();}
     */
    public int countIndexedFiles() {
        return snapshots.size();
    }

    /**
     * 返回当前索引绑定的工作区规范根目录。
     *
     * <p>示例：{@code Path root = index.getWorkspaceRoot();}
     */
    public Path getWorkspaceRoot() {
        return workspaceRoot;
    }

    private final class WorkspaceIndexVisitor extends SimpleFileVisitor<Path> {
        private final Set<String> seenPaths;
        private final SensitiveFileGuard.WorkspaceGuard sensitiveGuard;
        private int reindexedCount;

        WorkspaceIndexVisitor(Set<String> seenPaths, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
            this.seenPaths = seenPaths;
            this.sensitiveGuard = sensitiveGuard;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
            if (!directory.equals(workspaceRoot) && (CodeIndexDiskReader.isSkippedDirectory(directory)
                || sensitiveGuard.isDirectoryBlocked(directory))) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            boolean isEligible = attributes.isRegularFile()
                && attributes.size() <= CodeIndexDiskReader.MAX_INDEXABLE_BYTES && findExtractor(file) != null;
            if (isEligible && isRealPathInsideWorkspace(file)) {
                String relativePath = toRelativePath(file);
                if (sensitiveGuard.checkFile(relativePath, file).blocked()) {
                    return FileVisitResult.CONTINUE;
                }
                seenPaths.add(relativePath);
                reindexedCount += indexRegularFile(file, relativePath, true);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exception) {
            LOGGER.warn("跳过不可读文件 {}", file, exception);
            return FileVisitResult.CONTINUE;
        }
    }

    private int indexRegularFile(Path file, String relativePath, boolean canUseMetadataFastPath) {
        LanguageSymbolExtractor extractor = findExtractor(file);
        if (extractor == null) {
            return 0;
        }
        try {
            return refreshRegularFileSnapshot(file, relativePath, extractor, canUseMetadataFastPath);
        } catch (IOException exception) {
            LOGGER.warn("增量索引读取文件 {} 失败", relativePath, exception);
            return 0;
        }
    }

    private int refreshRegularFileSnapshot(Path file, String relativePath, LanguageSymbolExtractor extractor,
        boolean canUseMetadataFastPath) throws IOException {
        Path realFile = file.toRealPath();
        assertInsideWorkspace(realFile);
        if (Files.size(realFile) > CodeIndexDiskReader.MAX_INDEXABLE_BYTES) {
            return removeSnapshotLocked(relativePath) ? 1 : 0;
        }
        FileIndexSnapshot existing = snapshots.get(relativePath);
        if (canUseMetadataFastPath && CodeIndexDiskReader.isMetadataUnchanged(realFile, existing)) {
            return 0;
        }
        LanguageSymbolExtractor fallback = findFallbackExtractor(realFile, extractor);
        FileIndexSnapshot updated =
            CodeIndexDiskReader.readIfChanged(realFile, relativePath, extractor, fallback, existing);
        if (updated == null) {
            return 0;
        }
        putSnapshotLocked(relativePath, updated);
        return 1;
    }

    private void putSnapshotLocked(String relativePath, FileIndexSnapshot updated) {
        removeIndexedSymbolsLocked(snapshots.put(relativePath, updated));
        for (SymbolEntry symbol : updated.symbols()) {
            symbolsByName.compute(symbol.name(), (ignored, current) -> {
                List<SymbolEntry> next = current == null ? new ArrayList<>(1) : new ArrayList<>(current);
                next.add(symbol);
                return List.copyOf(next);
            });
        }
        for (String identifier : updated.referencedIdentifiers()) {
            filesByIdentifier.computeIfAbsent(identifier, ignored -> ConcurrentHashMap.newKeySet()).add(relativePath);
        }
    }

    private boolean removeSnapshotLocked(String relativePath) {
        FileIndexSnapshot previous = snapshots.remove(relativePath);
        if (previous == null) {
            return false;
        }
        removeIndexedSymbolsLocked(previous);
        return true;
    }

    private void removeIndexedSymbolsLocked(FileIndexSnapshot previous) {
        if (previous == null) {
            return;
        }
        String targetPath = previous.relativePath();
        for (SymbolEntry symbol : previous.symbols()) {
            symbolsByName.computeIfPresent(symbol.name(), (ignored, current) -> {
                List<SymbolEntry> kept =
                    current.stream().filter(item -> !targetPath.equals(item.relativePath())).toList();
                return kept.isEmpty() ? null : kept;
            });
        }
        for (String identifier : previous.referencedIdentifiers()) {
            filesByIdentifier.computeIfPresent(identifier, (ignored, files) -> {
                files.remove(targetPath);
                return files.isEmpty() ? null : files;
            });
        }
    }

    private LanguageSymbolExtractor findExtractor(Path file) {
        for (LanguageSymbolExtractor extractor : extractors) {
            if (extractor.canExtractFile(file)) {
                return extractor;
            }
        }
        return null;
    }

    private LanguageSymbolExtractor findFallbackExtractor(Path file, LanguageSymbolExtractor primary) {
        if (!(primary instanceof TreeSitterSymbolExtractor)) {
            return null;
        }
        for (LanguageSymbolExtractor candidate : extractors) {
            if (candidate != primary && candidate.canExtractFile(file)) {
                return candidate;
            }
        }
        return null;
    }

    private void assertInsideWorkspace(Path path) {
        Checks.isTrue(path.startsWith(workspaceRoot), () -> new IllegalArgumentException(
            "File path \"" + path + "\" is outside workspace: expected path under " + workspaceRoot));
    }

    private boolean isRealPathInsideWorkspace(Path file) {
        try {
            return file.toRealPath().startsWith(workspaceRoot);
        } catch (IOException exception) {
            LOGGER.warn("跳过无法解析真实路径的文件 {}", file, exception);
            return false;
        }
    }

    private String toRelativePath(Path file) {
        return workspaceRoot.relativize(file).toString().replace('\\', '/');
    }
}
