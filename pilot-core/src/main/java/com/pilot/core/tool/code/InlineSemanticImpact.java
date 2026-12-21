// 已遵守 Clean Code 规范版本：v1.0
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
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * 编辑后低预算增量语义影响分析器（默认 ≤150ms）：
 * 基于已有 {@link CodeIndex}/{@link CodeGraph} 与暖 {@link LspManager}，
 * 仅汇报本次编辑引发符号移除或签名变更后的受影响引用与新增跨文件诊断（最多 5 条）。
 */
final class InlineSemanticImpact {
    private static final Logger LOGGER = LoggerFactory.getLogger(InlineSemanticImpact.class);
    private static final int MAX_IMPACT_LINES = 5;
    private static final int MAX_REF_DIAG_FILES = 3;
    private static final long BASELINE_BUDGET_CAP_MILLIS = 50L;

    record SymbolDelta(String symbolName, String changeKind, SymbolEntry afterSymbol) {
    }

    record BaselineData(Map<String, List<SymbolEntry>> symbolsByFileKey,
        Map<String, List<InlineCodeDiagnostics.BlockingError>> refErrorsByFileKey) {
        static final BaselineData EMPTY = new BaselineData(Map.of(), Map.of());

        boolean isEmpty() {
            return symbolsByFileKey.isEmpty() && refErrorsByFileKey.isEmpty();
        }
    }

    private record ImpactCollector(BaselineData baseline, List<String> lines, Set<Path> candidateFiles,
        long deadlineNanos) {
    }

    static final class SemanticState {
        private final Map<String, List<SymbolEntry>> symbolBaselines =
            Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<SymbolEntry>> eldest) {
                    return size() > 256;
                }
            });
        private volatile CodeIndex lazySingleFileIndex;

        List<SymbolEntry> symbolBaseline(String fileKey) {
            return symbolBaselines.get(fileKey);
        }

        void putSymbolBaseline(String fileKey, List<SymbolEntry> symbols) {
            symbolBaselines.put(fileKey, symbols == null ? List.of() : List.copyOf(symbols));
        }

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

    private final PathValidator paths;
    private final LspManager lspManager;
    private final InlineCodeDiagnostics.SharedState state;
    private final CodeIndex codeIndex;
    private final InlineLspImpactBridge lspBridge;
    private final long budgetMillis;

    InlineSemanticImpact(PathValidator paths, LspManager lspManager, InlineCodeDiagnostics.SharedState state,
        CodeIndex codeIndex, long budgetMillis) {
        this.paths = paths;
        this.lspManager = lspManager;
        this.state = state;
        this.codeIndex = codeIndex;
        this.lspBridge = new InlineLspImpactBridge(paths, lspManager, state);
        this.budgetMillis = Math.max(0L, budgetMillis);
    }

    BaselineData captureBaseline(List<Path> files) {
        if (budgetMillis <= 0L || files == null || files.isEmpty()) {
            return BaselineData.EMPTY;
        }
        Map<String, List<SymbolEntry>> symbolBaselines = new LinkedHashMap<>();
        Map<String, List<InlineCodeDiagnostics.BlockingError>> refErrorBaselines = new LinkedHashMap<>();
        long deadlineNanos =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(BASELINE_BUDGET_CAP_MILLIS, budgetMillis));
        for (Path file : files) {
            if (System.nanoTime() >= deadlineNanos) {
                break;
            }
            captureFileBaseline(file, symbolBaselines, refErrorBaselines);
        }
        return new BaselineData(symbolBaselines, refErrorBaselines);
    }

    String collectReport(List<InlineCodeDiagnostics.TargetFile> targets, BaselineData baseline,
        long outerDeadlineNanos) {
        long sliceMillis = resolveBudgetSlice(outerDeadlineNanos);
        if (sliceMillis <= 0L || targets.isEmpty()) {
            return "";
        }
        long semanticDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sliceMillis);
        ImpactCollector collector = new ImpactCollector(baseline == null ? BaselineData.EMPTY : baseline,
            new ArrayList<>(), new LinkedHashSet<>(), semanticDeadline);
        for (InlineCodeDiagnostics.TargetFile target : targets) {
            if (isBudgetExhausted(collector.lines(), semanticDeadline)) {
                break;
            }
            collectForTarget(target, collector);
        }
        lspBridge.appendCrossFileDiagnostics(collector.candidateFiles(), collector.baseline(), collector.lines(),
            semanticDeadline);
        return collector.lines().isEmpty() ? "" : InlineLspImpactBridge.formatReport(collector.lines());
    }

    static List<InlineCodeDiagnostics.BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
        return InlineLspImpactBridge.extractLspErrors(displayPath, nodes);
    }

    static String canonicalPathKey(Path path, boolean isWindows) {
        return InlineLspImpactBridge.canonicalPathKey(path, isWindows);
    }

    private long resolveBudgetSlice(long outerDeadlineNanos) {
        if (budgetMillis <= 0L || Thread.currentThread().isInterrupted()) {
            return 0L;
        }
        long outerRemaining = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(outerDeadlineNanos - System.nanoTime()));
        return Math.min(outerRemaining, budgetMillis);
    }

    private static boolean isBudgetExhausted(List<String> lines, long deadlineNanos) {
        return lines.size() >= MAX_IMPACT_LINES || System.nanoTime() >= deadlineNanos
            || Thread.currentThread().isInterrupted();
    }

    private void captureFileBaseline(Path file, Map<String, List<SymbolEntry>> symbolBaselines,
        Map<String, List<InlineCodeDiagnostics.BlockingError>> refErrorBaselines) {
        if (file == null || !Files.isRegularFile(file) || !paths.allows(file)) {
            return;
        }
        CodeIndex activeIndex = resolveSymbolIndex(file);
        if (activeIndex == null) {
            return;
        }
        List<SymbolEntry> symbols = loadSymbols(activeIndex, file);
        if (symbols.isEmpty()) {
            return;
        }
        String fileKey = InlineCodeDiagnostics.canonicalFileKey(file);
        symbolBaselines.put(fileKey, symbols);
        state.semanticState().putSymbolBaseline(fileKey, symbols);
        captureReferencingLspBaselines(paths.display(file).replace('\\', '/'), symbols, refErrorBaselines);
    }

    private List<SymbolEntry> loadSymbols(CodeIndex activeIndex, Path file) {
        String relativePath = paths.display(file).replace('\\', '/');
        List<SymbolEntry> existing = activeIndex.findSymbolsInFile(relativePath);
        if (!existing.isEmpty()) {
            return List.copyOf(existing);
        }
        try {
            activeIndex.refreshFile(file);
            return List.copyOf(activeIndex.findSymbolsInFile(relativePath));
        } catch (RuntimeException failure) {
            LOGGER.debug("读取文件符号基线失败 ({}): {}", relativePath, failure.getMessage());
            return List.of();
        }
    }

    private void captureReferencingLspBaselines(String editedPath, List<SymbolEntry> symbols,
        Map<String, List<InlineCodeDiagnostics.BlockingError>> refErrorBaselines) {
        if (lspManager == null || codeIndex == null || codeIndex.countIndexedFiles() == 0) {
            return;
        }
        for (String refPath : collectInitialRefPaths(editedPath, symbols)) {
            lspBridge.cacheWarmBaseline(refPath, refErrorBaselines);
        }
    }

    private Set<String> collectInitialRefPaths(String editedPath, List<SymbolEntry> symbols) {
        Set<String> refPaths = new LinkedHashSet<>();
        for (SymbolEntry symbol : symbols) {
            for (String candidate : codeIndex.findFilesReferencing(symbol.name())) {
                if (!candidate.equals(editedPath)) {
                    refPaths.add(candidate);
                }
                if (refPaths.size() >= MAX_REF_DIAG_FILES) {
                    return refPaths;
                }
            }
        }
        return refPaths;
    }

    private void collectForTarget(InlineCodeDiagnostics.TargetFile target, ImpactCollector collector) {
        CodeIndex activeIndex = resolveSymbolIndex(target.path());
        if (activeIndex == null) {
            return;
        }
        List<SymbolEntry> before = resolveBeforeSymbols(target.fileKey(), collector.baseline());
        List<SymbolEntry> after = refreshSymbols(activeIndex, target);
        state.semanticState().putSymbolBaseline(target.fileKey(), after);
        if (before == null || before.isEmpty()) {
            return;
        }
        recordTargetDeltas(target, computeSymbolDeltas(before, after), collector);
    }

    private List<SymbolEntry> resolveBeforeSymbols(String fileKey, BaselineData baseline) {
        List<SymbolEntry> fromSnapshot = baseline.symbolsByFileKey().get(fileKey);
        return fromSnapshot != null ? fromSnapshot : state.semanticState().symbolBaseline(fileKey);
    }

    private void recordTargetDeltas(InlineCodeDiagnostics.TargetFile target, List<SymbolDelta> deltas,
        ImpactCollector collector) {
        for (SymbolDelta delta : deltas) {
            if (isBudgetExhausted(collector.lines(), collector.deadlineNanos())) {
                return;
            }
            Set<String> refPaths = findReferencesForDelta(target, delta, collector.deadlineNanos());
            if (!refPaths.isEmpty()) {
                collector.lines().add(InlineLspImpactBridge.formatSymbolImpactLine(delta, refPaths));
                addCandidateFiles(refPaths, collector.candidateFiles());
            }
        }
    }

    private List<SymbolEntry> refreshSymbols(CodeIndex activeIndex, InlineCodeDiagnostics.TargetFile target) {
        try {
            activeIndex.refreshFile(target.path());
            return List.copyOf(activeIndex.findSymbolsInFile(target.displayPath().replace('\\', '/')));
        } catch (RuntimeException failure) {
            LOGGER.debug("增量刷新文件符号失败 ({}): {}", target.displayPath(), failure.getMessage());
            return List.of();
        }
    }

    private Set<String> findReferencesForDelta(InlineCodeDiagnostics.TargetFile target, SymbolDelta delta,
        long deadlineNanos) {
        String editedPath = target.displayPath().replace('\\', '/');
        if (codeIndex != null && codeIndex.countIndexedFiles() > 0) {
            return findCodeGraphReferences(delta.symbolName(), editedPath);
        }
        return lspBridge.findReferences(target, delta.afterSymbol(), deadlineNanos);
    }

    private Set<String> findCodeGraphReferences(String symbolName, String editedPath) {
        Set<String> visibleRefs = new LinkedHashSet<>();
        for (String candidate : codeIndex.findFilesReferencing(symbolName)) {
            if (!candidate.equals(editedPath) && isVisibleRelativePath(candidate)) {
                visibleRefs.add(candidate);
            }
        }
        return visibleRefs;
    }

    static List<SymbolDelta> computeSymbolDeltas(List<SymbolEntry> before, List<SymbolEntry> after) {
        if (before == null || before.isEmpty()) {
            return List.of();
        }
        Map<String, List<SymbolEntry>> afterByIdentity = groupByIdentity(after);
        List<SymbolDelta> deltas = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        for (SymbolEntry previous : before) {
            String key = symbolIdentityKey(previous);
            if (previous.name().length() > 2 && seenKeys.add(key)) {
                detectSingleSymbolDelta(previous, afterByIdentity.get(key), deltas);
            }
        }
        return List.copyOf(deltas);
    }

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

    private static void detectSingleSymbolDelta(SymbolEntry previous, List<SymbolEntry> matches,
        List<SymbolDelta> deltas) {
        if (matches == null || matches.isEmpty()) {
            deltas.add(new SymbolDelta(previous.name(), "已移除", null));
            return;
        }
        String oldSig = normalizeSignature(previous.signature());
        if (matches.stream().noneMatch(candidate -> normalizeSignature(candidate.signature()).equals(oldSig))) {
            deltas.add(new SymbolDelta(previous.name(), "签名变更", matches.getFirst()));
        }
    }

    private CodeIndex resolveSymbolIndex(Path file) {
        if (codeIndex != null) {
            return codeIndex;
        }
        return lspManager != null && lspManager.runningClientFor(file) != null
            ? state.semanticState().singleFileIndex(paths.root()) : null;
    }

    private void addCandidateFiles(Set<String> refPaths, Set<Path> candidateFiles) {
        for (String relativePath : refPaths) {
            if (candidateFiles.size() >= MAX_REF_DIAG_FILES) {
                return;
            }
            Path resolved = lspBridge.resolveAllowedFile(relativePath);
            if (resolved != null) {
                candidateFiles.add(resolved);
            }
        }
    }

    private boolean isVisibleRelativePath(String relativePath) {
        try {
            return paths.allows(paths.resolve(relativePath));
        } catch (RuntimeException invalidPath) {
            LOGGER.debug("跳过越权引用路径 ({}): {}", relativePath, invalidPath.getMessage());
            return false;
        }
    }

    private static String symbolIdentityKey(SymbolEntry entry) {
        return entry.kind().name() + "|" + entry.containerName() + "|" + entry.name();
    }

    private static String normalizeSignature(String signature) {
        return signature == null ? "" : signature.replaceAll("\\s+", " ").strip();
    }
}
