package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;

import lombok.extern.slf4j.Slf4j;

/**
 * 工作区文件扫描与增量更新执行器：负责受深度与数量上限保护的目录树遍历、原生文件监听增量合并、
 * 忽略规则指纹计算，以及按 {@code (mtime, size)} 构造单文件符号条目。
 */
@Slf4j
class WorkspaceSymbolScanner {

    private static final int MAX_WORKSPACE_FILES = 30_000; // 单工作区最大索引文件数
    private static final int MAX_WALK_DEPTH = 16; // 目录遍历最大深度

    private final MultiLanguageSymbolExtractor extractor; // 多语言符号提取器

    WorkspaceSymbolScanner(MultiLanguageSymbolExtractor extractor) {
        this.extractor = Checks.isNotNull(extractor, "extractor 不能为空");
    }

    /** 遍历工作区目录树并按 (mtime, size) 增量刷新未命中或已变更的文件条目 */
    void walkWorkspace(PathValidator validator, Map<String, FileEntry> files, AtomicLong parseCount,
        boolean includeSymbols, Set<String> seen, AtomicBoolean truncated) {
        Path root = validator.root();
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(root);
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_WALK_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (seen.size() >= MAX_WORKSPACE_FILES) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    String dirName = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    // 进入目录前就检查访问权限和忽略规则，命中后整棵子树都不用再看。
                    if (attrs.isSymbolicLink() || attrs.isOther()
                        || WorkspaceSymbolCache.isSkippedDirectoryName(dirName) || !validator.allowsDirectory(dir)
                        || sensitiveGuard.isDirectoryBlocked(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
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
                    if (WorkspaceSymbolCache.SKIPPED_FILES.contains(fileName.toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 复用旧记录的文件也算这次见过，不能在清理旧缓存时误删。
                    String relPath = root.relativize(file).toString().replace('\\', '/');
                    seen.add(relPath);
                    FileEntry existing = files.get(relPath);
                    // 文件没变还要看上次有没有读过符号，只缓存路径满足不了符号搜索。
                    if (existing != null && isUnchanged(existing, attrs)
                        && (!includeSymbols || existing.symbolsLoaded())) {
                        return FileVisitResult.CONTINUE;
                    }
                    files.put(relPath, buildEntry(file, relPath, attrs, includeSymbols, parseCount));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("跳过不可访问文件 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("扫描工作区 {} 失败: {}", root, e.getMessage());
        }
    }

    /** 将原生监听上报的变更路径增量合入缓存；若忽略规则变更或根目录不可解析则返回 false 触发全量重扫 */
    boolean applyWatcherDelta(PathValidator validator, Map<String, FileEntry> files, AtomicLong parseCount,
        boolean includeSymbols, List<String> changedPaths) {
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
            // 忽略规则的变化可能影响整棵目录树，这时单看变动列表不够。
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
            // 目录删除可能只收到一条通知，下层所有文件也要从列表里移除。
            if (!Files.exists(file)) {
                removeSubtreeEntries(files, relPath);
                continue;
            }
            // 原来可读的文件现在可能被保护，旧的搜索记录也得删掉。
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || !validator.allows(file)
                || sensitiveGuard.checkFile(relPath, file).blocked()) {
                files.remove(relPath);
                continue;
            }
            String fileName = file.getFileName() == null ? "" : file.getFileName().toString();
            if (WorkspaceSymbolCache.SKIPPED_FILES.contains(fileName.toLowerCase(Locale.ROOT))) continue;
            refreshChangedFile(file, relPath, realRoot, files, parseCount, includeSymbols);
        }
        return true;
    }

    /** 监听只给了路径，跟随实际目录检查仍在工作区内才重新读取。 */
    private void refreshChangedFile(Path file, String relPath, Path realRoot, Map<String, FileEntry> files,
        AtomicLong parseCount, boolean includeSymbols) {
        try {
            Path realFile = file.toRealPath();
            if (!realFile.startsWith(realRoot)) {
                files.remove(relPath);
                return;
            }
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            files.put(relPath, buildEntry(file, relPath, attrs, includeSymbols, parseCount));
        } catch (IOException e) {
            files.remove(relPath);
        }
    }

    /** 构造单文件缓存条目，按需读取受大小上限保护的文本并提取多语言符号 */
    FileEntry buildEntry(Path file, String relPath, BasicFileAttributes attrs, boolean loadSymbols,
        AtomicLong parseCount) {
        String fileName = file.getFileName() == null ? relPath : file.getFileName().toString();
        int slash = relPath.lastIndexOf('/');
        String parentDir = slash > 0 ? relPath.substring(0, slash) : "";
        // 只搜文件名时不要打开文件，留个“还没解析”的标记方便以后补读。
        if (!loadSymbols) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, false,
                List.of());
        }
        // 过大或不支持的文件仍可按名字找到，但不用每次搜索都尝试解析。
        if (attrs.size() > WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES || !extractor.supports(file)) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, true,
                List.of());
        }
        String content = SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
        if (content == null) {
            return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), 0, true,
                List.of());
        }
        List<String> lines = SourceLexHelper.splitLines(content);
        List<ExtractedSymbol> symbols = extractor.extract(relPath, lines);
        parseCount.incrementAndGet();
        return new FileEntry(relPath, fileName, parentDir, attrs.lastModifiedTime(), attrs.size(), lines.size(), true,
            symbols);
    }

    /** 按需裁剪已删除条目并返回按路径大小写不敏感排序的快照文件列表 */
    static List<FileEntry> collectOrderedEntries(Map<String, FileEntry> files, Set<String> seen, boolean pruneMissing) {
        if (pruneMissing) {
            files.keySet().removeIf(path -> !seen.contains(path));
        }
        List<FileEntry> ordered = new ArrayList<>(seen.size());
        for (String path : seen) {
            FileEntry entry = files.get(path);
            if (entry != null) {
                ordered.add(entry);
            }
        }
        ordered.sort(Comparator.comparing(FileEntry::path, String.CASE_INSENSITIVE_ORDER));
        return ordered;
    }

    /** 计算工作区根目录忽略规则文件元数据指纹，用于快速检测 .pilotignore 等变更 */
    static String computeIgnoreFingerprint(Path root) {
        StringBuilder sb = new StringBuilder(64);
        for (String name : SensitiveFileGuard.IGNORE_FILE_NAMES) {
            Path ignoreFile = root.resolve(name);
            sb.append(name).append('=');
            appendIgnoreFileToken(sb, ignoreFile);
            sb.append(';');
        }
        return sb.toString();
    }

    /** 用修改时间和大小判断忽略规则是否变了，区分文件不存在和读取失败。 */
    private static void appendIgnoreFileToken(StringBuilder sb, Path ignoreFile) {
        try {
            if (!Files.isRegularFile(ignoreFile, LinkOption.NOFOLLOW_LINKS)) {
                sb.append('-');
                return;
            }
            BasicFileAttributes attrs =
                Files.readAttributes(ignoreFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            sb.append(attrs.lastModifiedTime().toInstant()).append(':').append(attrs.size());
        } catch (IOException e) {
            log.debug("读取忽略规则文件元数据失败 {}: {}", ignoreFile, e.getMessage());
            sb.append('?');
        }
    }

    static boolean isUnchanged(FileEntry cached, BasicFileAttributes attrs) {
        return cached.size() == attrs.size() && cached.mtime().equals(attrs.lastModifiedTime());
    }

    /** 文件监听可能直接报出深层路径，沿途任何一级被排除都要跳过。 */
    private static boolean hasSkippedAncestorDir(String relPath) {
        String[] parts = relPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (WorkspaceSymbolCache.isSkippedDirectoryName(parts[i])) {
                return true;
            }
        }
        return false;
    }

    /** 删子目录时给前缀补上分隔符，删 src 不能连带删掉 src2。 */
    private static void removeSubtreeEntries(Map<String, FileEntry> files, String relPath) {
        files.remove(relPath);
        String prefix = relPath.endsWith("/") ? relPath : relPath + "/";
        files.keySet().removeIf(k -> k.startsWith(prefix));
    }
}
