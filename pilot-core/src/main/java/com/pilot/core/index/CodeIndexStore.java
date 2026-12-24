package com.pilot.core.index;

import com.pilot.core.util.Texts;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存并发倒排索引存储：维护文件快照、按符号名分组的定义表以及标识符到引用文件的倒排映射
 */
class CodeIndexStore {

    private final Map<String, FileIndexSnapshot> snapshots = new ConcurrentHashMap<>(); // 相对路径 -> 文件索引快照
    private final Map<String, List<SymbolEntry>> symbolsByName = new ConcurrentHashMap<>(); // 符号名 -> 全仓定义列表
    private final Map<String, Set<String>> filesByIdentifier = new ConcurrentHashMap<>(); // 标识符 -> 引用文件路径集合

    /** 按符号名查全仓定义，按相对路径与起始行号排序返回不可变快照 */
    List<SymbolEntry> findDefinitions(String symbolName) {
        if (Texts.isBlank(symbolName)) {
            return List.of();
        }
        List<SymbolEntry> indexed = symbolsByName.get(symbolName.strip());
        if (indexed == null || indexed.isEmpty()) {
            return List.of();
        }
        List<SymbolEntry> matches = new ArrayList<>(indexed);
        matches.sort(Comparator.comparing(SymbolEntry::relativePath).thenComparingInt(SymbolEntry::startLine));
        return List.copyOf(matches);
    }

    /** 查单个文件内已索引的全部符号列表 */
    List<SymbolEntry> findSymbolsInFile(String relativePath) {
        FileIndexSnapshot snapshot = snapshots.get(CodeIndexDiskReader.normalizeRelativeKey(relativePath));
        return snapshot == null ? List.of() : snapshot.symbols();
    }

    /** 按标识符反查所有引用了它的文件相对路径（按字典序稳定返回） */
    List<String> findFilesReferencing(String identifier) {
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

    Optional<FileIndexSnapshot> findSnapshot(String relativePath) {
        return Optional.ofNullable(snapshots.get(CodeIndexDiskReader.normalizeRelativeKey(relativePath)));
    }

    FileIndexSnapshot getSnapshot(String relativePath) {
        return snapshots.get(relativePath);
    }

    List<String> listIndexedPaths() {
        return snapshots.keySet().stream().sorted().toList();
    }

    int countIndexedFiles() {
        return snapshots.size();
    }

    /** 写入或替换单文件快照，并同步刷新符号定义表和标识符引用倒排表 */
    void putSnapshot(String relativePath, FileIndexSnapshot updated) {
        // 顺序不能乱：先把旧快照对应的倒排项全拆掉，再把新符号和新引用写进去，防残留幽灵项
        removeIndexedSymbols(snapshots.put(relativePath, updated));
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

    /** 移除单文件快照及关联的所有倒排索引项 */
    boolean removeSnapshot(String relativePath) {
        FileIndexSnapshot previous = snapshots.remove(relativePath);
        if (previous == null) {
            return false;
        }
        removeIndexedSymbols(previous);
        return true;
    }

    /** 删掉指定路径本身及其下所有子文件路径的索引（用于目录整棵被删除或重命名时） */
    int removeSubtree(String normalizedPath) {
        int removed = removeSnapshot(normalizedPath) ? 1 : 0;
        String dirPrefix = normalizedPath.endsWith("/") ? normalizedPath : normalizedPath + "/";
        List<String> children = snapshots.keySet().stream().filter(k -> k.startsWith(dirPrefix)).toList();
        for (String child : children) {
            if (removeSnapshot(child)) {
                removed++;
            }
        }
        return removed;
    }

    /** 全盘扫描收尾：清理磁盘上已经不存在的旧文件索引 */
    void removeUnseen(Set<String> seenPaths) {
        snapshots.keySet().stream().filter(path -> !seenPaths.contains(path)).toList().forEach(this::removeSnapshot);
    }

    /** 从符号表和引用倒排表中摘除旧快照登记的全部条目，空桶顺手回收避免内存泄漏 */
    private void removeIndexedSymbols(FileIndexSnapshot previous) {
        if (previous == null) {
            return;
        }

        // 先按文件路径摘掉旧快照定义过的符号，列表变空时返回 null 顺手移除整个 key
        String targetPath = previous.relativePath();
        for (SymbolEntry symbol : previous.symbols()) {
            symbolsByName.computeIfPresent(symbol.name(), (ignored, current) -> {
                List<SymbolEntry> kept =
                        current.stream().filter(item -> !targetPath.equals(item.relativePath())).toList();
                return kept.isEmpty() ? null : kept;
            });
        }

        // 再从标识符倒排集合里移除该文件，集合变空同样回收桶位
        for (String identifier : previous.referencedIdentifiers()) {
            filesByIdentifier.computeIfPresent(identifier, (ignored, files) -> {
                files.remove(targetPath);
                return files.isEmpty() ? null : files;
            });
        }
    }
}
