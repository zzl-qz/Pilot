package com.pilot.core.index;

import com.pilot.core.nativebridge.PilotNativeWatcher;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 工作区增量代码索引：结合原生文件监听、mtime/size 快路径与 SHA-256 哈希跳过未改文件，
 * 优先通过 Rust tree-sitter 真 AST 提供并发安全的符号定义与引用反查
 */
@Slf4j
public class CodeIndex implements AutoCloseable {

    private final Path workspaceRoot; // 规范化后的工作区根目录
    private final List<LanguageSymbolExtractor> extractors; // 按优先级排列的符号提取器列表
    private final CodeIndexStore store = new CodeIndexStore(); // 内存并发倒排索引存储
    private final Object refreshLock = new Object(); // 全量与增量刷新互斥锁
    private volatile long lastRefreshNanos; // 上次完成刷新的单调时钟纳秒
    private PilotNativeWatcher nativeWatcher; // 长生命周期索引挂载的原生文件监听器
    private boolean fullScanCompleted; // 是否已完成至少一次全盘扫描
    private boolean closed; // 索引是否已关闭

    /** 使用默认提取器链构造索引：优先 tree-sitter 原生解析，失败时按语言回退到内置提取器 */
    public CodeIndex(Path workspaceRoot) {
        this(workspaceRoot,
                List.of(new TreeSitterSymbolExtractor(), new JavaSymbolExtractor(), new TypeScriptSymbolExtractor(),
                        new PythonSymbolExtractor(), new GoSymbolExtractor(), new RustSymbolExtractor()));
    }

    /** 使用自定义符号提取器链构造索引，并把工作区根目录解析成真实路径防软链接越界 */
    public CodeIndex(Path workspaceRoot, List<LanguageSymbolExtractor> extractors) {
        Checks.isTrue(workspaceRoot != null && Files.isDirectory(workspaceRoot), "工作区根目录必须是已存在的目录");
        Checks.isTrue(extractors != null && !extractors.isEmpty(), "符号提取器列表不能为空");
        this.workspaceRoot = CodeIndexDiskReader.resolveRealRoot(workspaceRoot);
        this.extractors = List.copyOf(extractors);
    }

    /**
     * 扫描工作区并仅重新解析新增或变更的源文件，同时移除已删除文件的索引项
     */
    public int refreshWorkspace() throws IOException {
        return refreshWorkspace(Duration.ZERO);
    }

    /**
     * 带冷却窗口的工作区增量扫描：窗口内优先消费原生文件监听增量事件，避免重复全盘遍历
     */
    public int refreshWorkspace(Duration cooldown) throws IOException {
        synchronized (refreshLock) {
            boolean positiveCooldown = cooldown != null && !cooldown.isZero() && !cooldown.isNegative();
            int cachedDelta = tryRefreshInCooldownLocked(positiveCooldown, cooldown);
            if (cachedDelta >= 0) return cachedDelta;

            // 仅在未关闭且启用冷却复用的长生命周期索引上挂载原生监听，避免短命索引残留句柄
            if (!closed && positiveCooldown && nativeWatcher == null) {
                nativeWatcher = PilotNativeWatcher.start(workspaceRoot).orElse(null);
            }

            // 全盘遍历可见源码文件并清理已删除快照
            Set<String> seenPaths = new HashSet<>();
            SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(workspaceRoot);
            WorkspaceIndexVisitor visitor = new WorkspaceIndexVisitor(seenPaths, sensitiveGuard);
            Files.walkFileTree(workspaceRoot, visitor);
            store.removeUnseen(seenPaths);
            fullScanCompleted = true;
            if (nativeWatcher != null) {
                nativeWatcher.drain();
            }
            lastRefreshNanos = System.nanoTime();
            return visitor.reindexedCount;
        }
    }

    /** 判断是否仍在冷却期内；未过冷却就尝试只消费原生监听增量，否则返回 -1 走全量扫描 */
    private int tryRefreshInCooldownLocked(boolean positiveCooldown, Duration cooldown) {
        if (!positiveCooldown || lastRefreshNanos == 0L
                || (System.nanoTime() - lastRefreshNanos) >= cooldown.toNanos()) {
            return -1;
        }
        return tryDrainWatcherInCooldownLocked();
    }

    /**
     * 在冷却窗口内消费原生监听增量；返回非负数表示可直接复用结果，返回 -1 表示需要回退全量重扫
     */
    private int tryDrainWatcherInCooldownLocked() {
        // 还没跑过全扫或没挂上监听器，直接按 0 改动跳过冷却期内的重复扫描
        if (!fullScanCompleted || nativeWatcher == null) {
            return 0;
        }

        // 拉取监听积压事件；监听器异常断掉或事件队列溢出都必须退回全量重扫，避免漏文件
        PilotNativeWatcher.DrainResult drained = nativeWatcher.drain();
        if (!drained.active()) {
            closeWatcherLocked();
            return -1;
        }
        if (drained.overflowed()) {
            return -1;
        }
        if (drained.changedPaths().isEmpty()) {
            return 0;
        }
        return applyWatcherDeltaLocked(drained.changedPaths());
    }

    /**
     * 应用监听增量变更；若忽略规则文件本身变更则返回 -1 触发全量重扫
     */
    private int applyWatcherDeltaLocked(List<String> changedPaths) {
        // 顺序不能乱：只要本次变更动了 .gitignore 或敏感忽略规则，可见集可能大变，必须先退回全扫
        for (String rel : changedPaths) {
            String normalized = CodeIndexDiskReader.normalizeRelativeKey(rel);
            if (CodeIndexDiskReader.isIgnoreRuleFile(normalized)) {
                return -1;
            }
        }

        // 逐个处理变更路径：已删除的清子树，变成敏感文件或非普通文件的删快照，正常源码则增量重索引
        int updated = 0;
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(workspaceRoot);
        for (String rel : changedPaths) {
            String normalized = CodeIndexDiskReader.normalizeRelativeKey(rel);
            if (normalized.isEmpty() || CodeIndexDiskReader.hasSkippedAncestor(normalized)) {
                continue;
            }
            Path candidate = workspaceRoot.resolve(normalized).normalize();
            if (!candidate.startsWith(workspaceRoot)) {
                continue;
            }
            if (!Files.exists(candidate)) {
                updated += store.removeSubtree(normalized);
                continue;
            }
            if (!Files.isRegularFile(candidate) || sensitiveGuard.checkFile(normalized, candidate).blocked()) {
                updated += store.removeSnapshot(normalized) ? 1 : 0;
                continue;
            }
            if (isRealPathInsideWorkspace(candidate)) {
                updated += indexRegularFile(candidate, normalized, false);
            }
        }
        return updated;
    }

    /** 关闭索引并释放原生文件监听句柄，防止长生命周期资源泄漏 */
    @Override
    public void close() {
        synchronized (refreshLock) {
            closed = true;
            closeWatcherLocked();
        }
    }

    /** 在持锁状态下安全关闭并清空原生文件监听器 */
    private void closeWatcherLocked() {
        if (nativeWatcher != null) {
            nativeWatcher.close();
            nativeWatcher = null;
        }
    }

    /**
     * 按需增量刷新单个文件（0 表示未变化，1 表示已更新或已清理已删文件）
     */
    public int refreshFile(Path filePath) {
        Checks.isNotNull(filePath, "文件路径不能为空");
        synchronized (refreshLock) {
            Path canonical = CodeIndexDiskReader.canonicalizePath(filePath);
            assertInsideWorkspace(canonical);
            String relativePath = toRelativePath(canonical);
            if (!Files.isRegularFile(canonical)
                    || SensitiveFileGuard.forWorkspace(workspaceRoot).checkFile(relativePath, canonical).blocked()) {
                return store.removeSnapshot(relativePath) ? 1 : 0;
            }
            return indexRegularFile(canonical, relativePath, false);
        }
    }

    /**
     * 按符号名精确查找全工作区中的所有定义位置
     */
    public List<SymbolEntry> findDefinitions(String symbolName) {
        return store.findDefinitions(symbolName);
    }

    /**
     * 查询单个文件内已索引的全部符号列表
     */
    public List<SymbolEntry> findSymbolsInFile(String relativePath) {
        return store.findSymbolsInFile(relativePath);
    }

    /**
     * 反查引用了目标标识符的全部文件相对路径（按字典序稳定返回）
     */
    public List<String> findFilesReferencing(String identifier) {
        return store.findFilesReferencing(identifier);
    }

    /**
     * 供同仓代码导航工具复用词法剥离能力，跳过注释与字符串字面量误报
     */
    public static List<String> stripCommentsAndStrings(List<String> lines, String extension) {
        return BraceBlockSupport.stripCommentsAndStrings(lines, extension);
    }

    public Optional<FileIndexSnapshot> findSnapshot(String relativePath) {
        return store.findSnapshot(relativePath);
    }

    public List<String> listIndexedPaths() {
        return store.listIndexedPaths();
    }

    public int countIndexedFiles() {
        return store.countIndexedFiles();
    }

    public Path getWorkspaceRoot() {
        return workspaceRoot;
    }

    /** 全盘扫描访问器：跳过构建目录与敏感路径，逐文件触发增量索引 */
    private class WorkspaceIndexVisitor extends SimpleFileVisitor<Path> {

        private final Set<String> seenPaths; // 本次扫描已见的可见相对路径集合
        private final SensitiveFileGuard.WorkspaceGuard sensitiveGuard; // 工作区敏感文件守卫
        private int reindexedCount; // 本次扫描实际更新的快照计数

        /** 绑定本次扫描的可见路径集合与敏感目录守卫 */
        WorkspaceIndexVisitor(Set<String> seenPaths, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
            this.seenPaths = seenPaths;
            this.sensitiveGuard = sensitiveGuard;
        }

        /** 进入目录前先剪枝：跳过构建缓存目录与敏感守卫拦截的目录 */
        @Override
        public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
            if (!directory.equals(workspaceRoot) && (CodeIndexDiskReader.isSkippedDirectory(directory)
                    || sensitiveGuard.isDirectoryBlocked(directory))) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            return FileVisitResult.CONTINUE;
        }

        /** 过滤普通源码文件并做软链接越界与敏感规则复核，通过后计入 seenPaths 并刷新索引 */
        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            boolean isEligible = attributes.isRegularFile()
                    && attributes.size() <= CodeIndexDiskReader.MAX_INDEXABLE_BYTES && findExtractor(file) != null;
            if (!isEligible || !isRealPathInsideWorkspace(file)) return FileVisitResult.CONTINUE;
            String relativePath = toRelativePath(file);
            if (sensitiveGuard.checkFile(relativePath, file).blocked()) return FileVisitResult.CONTINUE;
            seenPaths.add(relativePath);
            reindexedCount += indexRegularFile(file, relativePath, true);
            return FileVisitResult.CONTINUE;
        }

        /** 遇到权限不足或并发消失的文件只打告警，不中断整轮工作区扫描 */
        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exception) {
            log.warn("跳过不可读文件 {}", file, exception);
            return FileVisitResult.CONTINUE;
        }
    }

    /** 对单个普通源码文件执行索引更新，读取异常就地消化避免拖垮全盘扫描 */
    private int indexRegularFile(Path file, String relativePath, boolean canUseMetadataFastPath) {
        LanguageSymbolExtractor extractor = findExtractor(file);
        if (extractor == null) {
            return 0;
        }
        try {
            return refreshRegularFileSnapshot(file, relativePath, extractor, canUseMetadataFastPath);
        } catch (IOException exception) {
            log.warn("增量索引读取文件 {} 失败", relativePath, exception);
            return 0;
        }
    }

    /** 按 realpath 校验边界后刷新单文件快照：全扫走 mtime/size 快路径，内容确实变了才重解析入库 */
    private int refreshRegularFileSnapshot(Path file, String relativePath, LanguageSymbolExtractor extractor,
            boolean canUseMetadataFastPath) throws IOException {
        // 先校验真实路径落在工作区内，超限大文件直接清掉旧快照不再索引
        Path realFile = file.toRealPath();
        assertInsideWorkspace(realFile);
        if (Files.size(realFile) > CodeIndexDiskReader.MAX_INDEXABLE_BYTES) {
            return store.removeSnapshot(relativePath) ? 1 : 0;
        }

        // 全盘扫描允许用 mtime + size 快速跳过未改文件；精准刷新则跳过快路径直接算哈希兜底
        FileIndexSnapshot existing = store.getSnapshot(relativePath);
        if (canUseMetadataFastPath && CodeIndexDiskReader.isMetadataUnchanged(realFile, existing)) {
            return 0;
        }

        // 读盘算 SHA-256 并在内容有变时解析符号，拿到新快照后写回倒排存储
        LanguageSymbolExtractor fallback = findFallbackExtractor(realFile, extractor);
        FileIndexSnapshot updated =
                CodeIndexDiskReader.readIfChanged(realFile, relativePath, extractor, fallback, existing);
        if (updated == null) {
            return 0;
        }
        store.putSnapshot(relativePath, updated);
        return 1;
    }

    /** 按优先级找到第一个支持该文件后缀的符号提取器 */
    private LanguageSymbolExtractor findExtractor(Path file) {
        for (LanguageSymbolExtractor extractor : extractors) {
            if (extractor.canExtractFile(file)) {
                return extractor;
            }
        }
        return null;
    }

    /** 当主提取器是 tree-sitter 时，为其挑出同语言的纯 Java 兜底提取器 */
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

    /** 断言规范化后的路径必须落在工作区根目录下 */
    private void assertInsideWorkspace(Path path) {
        Checks.isTrue(path.startsWith(workspaceRoot), "文件路径超出工作区范围");
    }

    /** 解析文件真实路径并判断是否仍在工作区内，防软链接逃逸或失效链接报错 */
    private boolean isRealPathInsideWorkspace(Path file) {
        try {
            return file.toRealPath().startsWith(workspaceRoot);
        } catch (IOException exception) {
            log.warn("跳过无法解析真实路径的文件 {}", file, exception);
            return false;
        }
    }

    private String toRelativePath(Path file) {
        return workspaceRoot.relativize(file).toString().replace('\\', '/');
    }
}
