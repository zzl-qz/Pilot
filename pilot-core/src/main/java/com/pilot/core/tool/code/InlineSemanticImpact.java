package com.pilot.core.tool.code;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.tool.code.InlineCodeDiagnostics.BlockingError;
import com.pilot.core.tool.code.InlineCodeDiagnostics.SharedState;
import com.pilot.core.tool.code.InlineCodeDiagnostics.TargetFile;
import com.pilot.core.tool.code.InlineSymbolDelta.SymbolChange;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 编辑后低预算增量语义影响分析器（默认 ≤150ms）：基于已有代码索引与暖 LSP，
 * 仅汇报本次编辑引发符号移除或签名变更后的受影响引用与新增跨文件诊断（最多 5 条）
 */
@Slf4j
class InlineSemanticImpact {

    private static final int MAX_IMPACT_LINES = 5; // 单次语义影响报告最多返回的条目数
    private static final int MAX_REF_DIAG_FILES = 3; // 跨文件关联诊断最多检查的引用文件数
    private static final long BASELINE_BUDGET_CAP_MILLIS = 50L; // 写前采集符号与引用基线的最大耗时上限

    record BaselineData(Map<String, List<SymbolEntry>> symbolsByFileKey,
            Map<String, List<BlockingError>> refErrorsByFileKey) {
        static final BaselineData EMPTY = new BaselineData(Map.of(), Map.of());

        boolean isEmpty() {
            return symbolsByFileKey.isEmpty() && refErrorsByFileKey.isEmpty();
        }
    }

    /**
     * 单次语义影响收集上下文
     */
    @Getter
    private static class ImpactCollector {

        private final BaselineData baseline; // 写前采集的符号与引用错误基线
        private final List<String> lines; // 已收集的语义影响提示行
        private final Set<Path> candidateFiles; // 待检查跨文件新增诊断的引用文件集合
        private final long deadlineNanos; // 本次语义影响分析截止纳秒时间戳

        ImpactCollector(BaselineData baseline, List<String> lines, Set<Path> candidateFiles, long deadlineNanos) {
            this.baseline = baseline;
            this.lines = lines;
            this.candidateFiles = candidateFiles;
            this.deadlineNanos = deadlineNanos;
        }
    }

    private final PathValidator paths; // 工作区路径权限校验器
    private final LspManager lspManager; // 暖 LSP 客户端管理器
    private final SharedState state; // 跨 run 共享诊断与符号基线状态
    private final CodeIndex codeIndex; // 工作区代码符号与引用索引
    private final InlineLspImpactBridge lspBridge; // 暖 LSP 跨文件引用与诊断桥接器
    private final long budgetMillis; // 单次语义影响分析预算（毫秒）

    InlineSemanticImpact(PathValidator paths, LspManager lspManager, SharedState state, CodeIndex codeIndex,
            long budgetMillis) {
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
        Map<String, List<BlockingError>> refErrorBaselines = new LinkedHashMap<>();
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.min(BASELINE_BUDGET_CAP_MILLIS, budgetMillis));
        for (Path file : files) {
            if (System.nanoTime() >= deadlineNanos) {
                break;
            }
            captureFileBaseline(file, symbolBaselines, refErrorBaselines);
        }
        return new BaselineData(symbolBaselines, refErrorBaselines);
    }

    String collectReport(List<TargetFile> targets, BaselineData baseline, long outerDeadlineNanos) {
        long sliceMillis = resolveBudgetSlice(outerDeadlineNanos);
        if (sliceMillis <= 0L || targets.isEmpty()) {
            return "";
        }
        long semanticDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sliceMillis);
        ImpactCollector collector = new ImpactCollector(baseline == null ? BaselineData.EMPTY : baseline,
                new ArrayList<>(), new LinkedHashSet<>(), semanticDeadline);

        // 1. 刷新修改文件符号并识别移除或签名变更引发的受影响引用
        for (TargetFile target : targets) {
            if (isBudgetExhausted(collector.getLines(), semanticDeadline)) {
                break;
            }
            collectForTarget(target, collector);
        }

        // 2. 在剩余预算内拉取受影响引用文件的暖 LSP 新增诊断并格式化输出
        lspBridge.appendCrossFileDiagnostics(
                collector.getCandidateFiles(), collector.getBaseline(), collector.getLines(), semanticDeadline);
        return collector.getLines().isEmpty() ? "" : InlineLspImpactBridge.formatReport(collector.getLines());
    }

    static List<BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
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
            Map<String, List<BlockingError>> refErrorBaselines) {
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
            log.debug("读取文件符号基线失败 ({}): {}", relativePath, failure.getMessage());
            return List.of();
        }
    }

    private void captureReferencingLspBaselines(String editedPath, List<SymbolEntry> symbols,
            Map<String, List<BlockingError>> refErrorBaselines) {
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
            appendSymbolRefPaths(symbol.name(), editedPath, refPaths);
            if (refPaths.size() >= MAX_REF_DIAG_FILES) return refPaths;
        }
        return refPaths;
    }

    private void appendSymbolRefPaths(String symbolName, String editedPath, Set<String> refPaths) {
        for (String candidate : codeIndex.findFilesReferencing(symbolName)) {
            if (!candidate.equals(editedPath)) refPaths.add(candidate);
            if (refPaths.size() >= MAX_REF_DIAG_FILES) return;
        }
    }

    private void collectForTarget(TargetFile target, ImpactCollector collector) {
        CodeIndex activeIndex = resolveSymbolIndex(target.path());
        if (activeIndex == null) {
            return;
        }
        List<SymbolEntry> before = resolveBeforeSymbols(target.fileKey(), collector.getBaseline());
        List<SymbolEntry> after = refreshSymbols(activeIndex, target);
        state.semanticState().putSymbolBaseline(target.fileKey(), after);
        if (before == null || before.isEmpty()) {
            return;
        }
        recordTargetDeltas(target, InlineSymbolDelta.compute(before, after), collector);
    }

    private List<SymbolEntry> resolveBeforeSymbols(String fileKey, BaselineData baseline) {
        List<SymbolEntry> fromSnapshot = baseline.symbolsByFileKey().get(fileKey);
        return fromSnapshot != null ? fromSnapshot : state.semanticState().symbolBaseline(fileKey);
    }

    private void recordTargetDeltas(TargetFile target, List<SymbolChange> deltas, ImpactCollector collector) {
        for (SymbolChange delta : deltas) {
            if (isBudgetExhausted(collector.getLines(), collector.getDeadlineNanos())) {
                return;
            }
            Set<String> refPaths = findReferencesForDelta(target, delta, collector.getDeadlineNanos());
            if (!refPaths.isEmpty()) {
                collector.getLines().add(InlineLspImpactBridge.formatSymbolImpactLine(delta, refPaths));
                addCandidateFiles(refPaths, collector.getCandidateFiles());
            }
        }
    }

    private List<SymbolEntry> refreshSymbols(CodeIndex activeIndex, TargetFile target) {
        try {
            activeIndex.refreshFile(target.path());
            return List.copyOf(activeIndex.findSymbolsInFile(target.displayPath().replace('\\', '/')));
        } catch (RuntimeException failure) {
            log.debug("增量刷新文件符号失败 ({}): {}", target.displayPath(), failure.getMessage());
            return List.of();
        }
    }

    private Set<String> findReferencesForDelta(TargetFile target, SymbolChange delta, long deadlineNanos) {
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
            log.debug("跳过越权引用路径 ({}): {}", relativePath, invalidPath.getMessage());
            return false;
        }
    }
}
