package com.pilot.core.tool.code;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;

/**
 * 符号签名变更与基线状态管理：对比编辑前后文件符号，仅提取发生移除或签名变化的符号增量
 */
final class InlineSymbolDelta {

    private static final int MAX_SYMBOL_BASELINE_FILES = 256; // 符号基线 LRU 缓存容量上限

    record SymbolChange(String symbolName, String changeKind, SymbolEntry afterSymbol) {
    }

    /**
     * 跨 run 复用的符号基线缓存与单文件懒加载代码索引
     */
    static class SemanticState {

        private final Map<String, List<SymbolEntry>> symbolBaselines = Collections.synchronizedMap(
                new LinkedHashMap<>(32, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, List<SymbolEntry>> eldest) {
                        return size() > MAX_SYMBOL_BASELINE_FILES;
                    }
                }); // 按规范路径索引的文件符号快照 LRU 表
        private volatile CodeIndex lazySingleFileIndex; // 缺少全局索引时按需初始化的轻量单文件索引

        List<SymbolEntry> symbolBaseline(String fileKey) {
            return symbolBaselines.get(fileKey);
        }

        void putSymbolBaseline(String fileKey, List<SymbolEntry> symbols) {
            symbolBaselines.put(fileKey, symbols == null ? List.of() : List.copyOf(symbols));
        }

        /** 双重检查按需初始化轻量单文件索引，仅在没有全局索引且工作区目录有效时创建 */
        CodeIndex singleFileIndex(Path workspaceRoot) {
            CodeIndex existing = lazySingleFileIndex;
            if (existing != null || workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
                return existing;
            }
            synchronized (this) {
                if (lazySingleFileIndex == null) {
                    lazySingleFileIndex = new CodeIndex(workspaceRoot);
                }
                return lazySingleFileIndex;
            }
        }
    }

    private InlineSymbolDelta() {
    }

    /** 对比编辑前后的符号列表，挑出被删除或签名发生变化的符号（跳过长度 <= 2 的短名防噪音） */
    static List<SymbolChange> compute(List<SymbolEntry> before, List<SymbolEntry> after) {
        if (before == null || before.isEmpty()) {
            return List.of();
        }

        // 按“类型+所属容器+符号名”给写后符号分组，支持同名重载方法并存
        Map<String, List<SymbolEntry>> afterByIdentity = groupByIdentity(after);
        List<SymbolChange> deltas = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        // 逐个旧符号核对是否还在或签名是否变化，同一身份键只报一次避免重载重复刷屏
        for (SymbolEntry previous : before) {
            String key = symbolIdentityKey(previous);
            if (previous.name().length() > 2 && seenKeys.add(key)) {
                detectSingleSymbolDelta(previous, afterByIdentity.get(key), deltas);
            }
        }
        return List.copyOf(deltas);
    }

    /** 把符号按“kind|container|name”归组，保留同类同名重载列表 */
    private static Map<String, List<SymbolEntry>> groupByIdentity(List<SymbolEntry> entries) {
        Map<String, List<SymbolEntry>> grouped = new LinkedHashMap<>();
        if (entries == null) {
            return grouped;
        }
        for (SymbolEntry entry : entries) {
            grouped.computeIfAbsent(symbolIdentityKey(entry), ignored -> new ArrayList<>()).add(entry);
        }
        return grouped;
    }

    /** 检查单个旧符号在写后是否已彻底消失，或所有同名候选的规范化签名都变了 */
    private static void detectSingleSymbolDelta(SymbolEntry previous, List<SymbolEntry> matches,
            List<SymbolChange> deltas) {
        if (matches == null || matches.isEmpty()) {
            deltas.add(new SymbolChange(previous.name(), "已移除", null));
            return;
        }
        String previousSignature = normalizeSignature(previous.signature());
        boolean isUnchanged = matches.stream()
                .anyMatch(candidate -> normalizeSignature(candidate.signature()).equals(previousSignature));
        if (!isUnchanged) {
            deltas.add(new SymbolChange(previous.name(), "签名变更", matches.getFirst()));
        }
    }

    private static String symbolIdentityKey(SymbolEntry entry) {
        return entry.kind().name() + "|" + entry.containerName() + "|" + entry.name();
    }

    private static String normalizeSignature(String signature) {
        return signature == null ? "" : signature.replaceAll("\\s+", " ").strip();
    }
}
