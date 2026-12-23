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

    List<SymbolEntry> findSymbolsInFile(String relativePath) {
        FileIndexSnapshot snapshot = snapshots.get(CodeIndexDiskReader.normalizeRelativeKey(relativePath));
        return snapshot == null ? List.of() : snapshot.symbols();
    }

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

    void putSnapshot(String relativePath, FileIndexSnapshot updated) {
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

    boolean removeSnapshot(String relativePath) {
        FileIndexSnapshot previous = snapshots.remove(relativePath);
        if (previous == null) {
            return false;
        }
        removeIndexedSymbols(previous);
        return true;
    }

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

    void removeUnseen(Set<String> seenPaths) {
        snapshots.keySet().stream().filter(path -> !seenPaths.contains(path)).toList().forEach(this::removeSnapshot);
    }

    private void removeIndexedSymbols(FileIndexSnapshot previous) {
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
}
